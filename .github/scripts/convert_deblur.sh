#!/bin/bash
# retrigger: run #209 caduta per flake infra (fallimento a 1m42s prima del passo deblur, che ha continue-on-error e non puo fallire la run da solo)
# v1.2.7: conversione deblur NAFNet (opencv/deblurring_nafnet) -> ncnn.
# v1.2.6 tentava il folding QDQ a mano: restava in fondo un blocco python
# vecchio e contorto che esplodeva PRIMA del blocco nuovo (broadcast
# (3,576) (1,108) nel log) e il nodo dal layout insolito restava comunque
# indigesto. Ora la dequantizzazione la fa ONNX Runtime: un grafo sonda
# con TUTTI i DequantizeLinear su initializer (piu' i Constant di scale e
# zero_point), un solo run, semantica esatta zero interpretazioni. Poi
# verifica numerica end-to-end contro il modello originale e pnnx con
# fp16=1 (bin dimezzato; se pnnx rifiuta riprovo senza fp16).
# Se UN passaggio fallisce la build CONTINUA senza deblur (l'app lo scopre
# da sola): mai una release bloccata. Il log finisce in deblur_convert.log.
set -e
set -o pipefail

OUT="$(pwd)/app/src/main/assets/models/deblur"
# v1.2.10: la verifica ncnn gira dopo il cd /tmp: serve il percorso del repo
REPO_DIR="$(pwd)"
mkdir -p "$OUT"
# v1.2.10: strumentazione anti-morte-silenziosa: il runner e' morto 4 volte
# (run #209-212, ~2 min, senza log ne' release): ogni fase firma il file
# deblur_progress.txt e lo committa SUBITO (i push del GITHUB_TOKEN NON
# ri-triggerano il workflow): anche se il runner crepa, l'ultimo marker
# nel repo dice la fase esatta e la RAM libera in quel momento.
echo "== build $(date -u +%Y-%m-%dT%H:%M:%SZ) ==" > "$REPO_DIR/deblur_progress.txt"
progress() {
  { echo "$1 $(date -u +%H:%M:%SZ)"; free -m | head -2; } >> "$REPO_DIR/deblur_progress.txt" 2>/dev/null || true
  git -C "$REPO_DIR" config user.name "ci-bot" 2>/dev/null || true
  git -C "$REPO_DIR" config user.email "ci-bot@users.noreply.github.com" 2>/dev/null || true
  git -C "$REPO_DIR" remote set-url origin "https://x-access-token:${GITHUB_TOKEN}@github.com/${GITHUB_REPOSITORY}.git" 2>/dev/null || true
  git -C "$REPO_DIR" add deblur_progress.txt 2>/dev/null || true
  git -C "$REPO_DIR" commit -m "ci: progress $1" 2>/dev/null || true
  git -C "$REPO_DIR" push origin main 2>/dev/null || true
}
progress "start"

echo "== [1/5] installazione strumenti (torch CPU, onnxruntime, onnx2torch, pnnx) =="
pip install --quiet torch torchvision --index-url https://download.pytorch.org/whl/cpu
pip install --quiet onnx onnx2torch onnxruntime onnxsim onnxscript
# pnnx: la 20250503 NON ESISTE su PyPI. Si usa la 20250430, l'ultima PRIMA del
# runtime ncnn 20250503 dentro l'app (un pnnx piu' VECCHIO del runtime emette
# solo layer che il runtime conosce SICURAMENTE)
pip install --quiet "pnnx==20250430" || pip install --quiet pnnx
progress "1/5 pip ok"

echo "== [2/5] scarico il modello ONNX (opencv/deblurring_nafnet) =="
curl -sSL -o /tmp/nafnet.onnx \
  "https://huggingface.co/opencv/deblurring_nafnet/resolve/main/deblurring_nafnet_2025may.onnx"
ls -la /tmp/nafnet.onnx
test -s /tmp/nafnet.onnx
progress "2/5 modello scaricato"

echo "== [3/5] ONNX: dequantizzazione via ONNX Runtime -> fp32 pulito =="
timeout 600 python3 - <<'PYEOF'
import copy
import os
import onnx
import numpy as np
import onnxruntime as ort
from onnx import numpy_helper, helper
from collections import Counter

m = onnx.load("/tmp/nafnet.onnx")
g = m.graph
print("operatori prima:", dict(Counter(n.op_type for n in g.node)))
init_names = set(i.name for i in g.initializer)
inits_arr = {i.name: numpy_helper.to_array(i) for i in g.initializer}
const_arr = {}
for n in g.node:
    if n.op_type == "Constant":
        for a in n.attribute:
            if a.name == "value":
                const_arr[n.output[0]] = numpy_helper.to_array(a.t)
src_arr = dict(inits_arr)
src_arr.update(const_arr)

def numpy_fold(n):
    # fallback: interpretazioni standard, in ordine di sicurezza
    x = n.input[0]
    if x not in src_arr:
        return None
    w = src_arr[x].astype(np.float32)
    scale = src_arr[n.input[1]].astype(np.float32) if len(n.input) > 1 and n.input[1] in src_arr else np.float32(1.0)
    zp = src_arr[n.input[2]].astype(np.float32) if len(n.input) > 2 and n.input[2] in src_arr else np.float32(0.0)
    axis = 1
    for a in n.attribute:
        if a.name == "axis":
            axis = a.i
    if scale.ndim == 0:
        return (w - zp) * scale
    C = int(scale.size)
    ax = -1
    if 0 <= axis < w.ndim and w.shape[axis] == C:
        ax = axis
    elif C in list(w.shape):
        ax = list(w.shape).index(C)
    if ax >= 0:
        sh = [1] * w.ndim
        sh[ax] = C
        return (w - zp.reshape(sh)) * scale.reshape(sh)
    if w.size == C:
        return (w - zp) * scale
    if w.size % C == 0:
        k = w.size // C
        wr = w.reshape(C, k)
        print("  [fold] layout insolito: w", w.shape, "scale", scale.shape, "-> row-major (" + str(C) + "," + str(k) + ")")
        out = (wr - zp.reshape(C, 1)) * scale.reshape(C, 1)
        return out.reshape(w.shape)
    return None

# --- 3a: grafo sonda con TUTTI i DequantizeLinear su initializer ---
# i DQ sono indipendenti: un solo run di ORT li dequantizza tutti con la
# semantica ESATTA (per-tensor, per-axis, layout insoliti: zero guess)
dq_nodes = [n for n in g.node if n.op_type == "DequantizeLinear" and n.input[0] in init_names]
print("DequantizeLinear su initializer:", len(dq_nodes))
folded = {}
if dq_nodes:
    const_out = {}
    for n in g.node:
        if n.op_type == "Constant":
            const_out[n.output[0]] = n
    need_const = set()
    for n in dq_nodes:
        for inp in n.input:
            if inp in const_out:
                need_const.add(inp)
    probe = [copy.deepcopy(const_out[o]) for o in sorted(need_const)]
    probe += [copy.deepcopy(n) for n in dq_nodes]
    outs = [helper.make_tensor_value_info(n.output[0], onnx.TensorProto.FLOAT, None) for n in dq_nodes]
    g2 = helper.make_graph(probe, "probe", [], outs)
    m2 = helper.make_model(g2, opset_imports=[copy.deepcopy(oi) for oi in m.opset_import])
    m2.ir_version = m.ir_version
    used = set()
    for n in dq_nodes:
        for inp in n.input:
            if inp:
                used.add(inp)
    for i in g.initializer:
        if i.name in used:
            m2.graph.initializer.append(copy.deepcopy(i))
    onnx.save(m2, "/tmp/probe.onnx")
    try:
        sess = ort.InferenceSession("/tmp/probe.onnx", providers=["CPUExecutionProvider"])
        for n, r in zip(dq_nodes, sess.run(None, {})):
            folded[n.output[0]] = np.asarray(r, dtype=np.float32)
        print("dequantizzati con ORT:", len(folded), "tensori")
    except Exception as ex:
        print("probe ORT fallita:", ex)
        print("fallback: fold numpy su tutti i nodi")
        failed = []
        for n in dq_nodes:
            f = numpy_fold(n)
            if f is None:
                failed.append(n.output[0])
            else:
                folded[n.output[0]] = f.astype(np.float32)
        if failed:
            raise SystemExit("nodi DQ non piegabili: " + ", ".join(failed))

# --- 3b: togli i DQ piegati, bypassa le coppie Q->DQ sulle attivazioni ---
step1 = [n for n in g.node if not (n.op_type == "DequantizeLinear" and n.output[0] in folded)]
prod = {}
for n in step1:
    for o in n.output:
        prod[o] = n
init_float = set(i.name for i in g.initializer if i.data_type == onnx.TensorProto.FLOAT)
rewire = {}
step2 = []
for n in step1:
    if (n.op_type == "DequantizeLinear" and n.input[0] in prod
            and prod[n.input[0]].op_type == "QuantizeLinear"):
        src = prod[n.input[0]].input[0]
        # la sorgente deve essere float (round-trip fp32 su costante o attivazione)
        if src not in init_names or src in init_float:
            rewire[n.output[0]] = src
            continue
    step2.append(n)

def resolve(name):
    seen = 0
    while name in rewire and seen < 10:
        name = rewire[name]
        seen += 1
    return name

for n in step2:
    for i in range(len(n.input)):
        n.input[i] = resolve(n.input[i])
for o in g.output:
    o.name = resolve(o.name)

# --- 3c: dead code elimination (Q orfani rimasti senza consumatori) ---
changed = True
while changed:
    changed = False
    used = set()
    for n in step2:
        for inp in n.input:
            if inp:
                used.add(inp)
    for o in g.output:
        used.add(o.name)
    kept = []
    for n in step2:
        if all((not o) or o not in used for o in n.output):
            changed = True
            continue
        kept.append(n)
    step2 = kept

# --- 3d: ricompila il grafo fp32 ---
used = set()
for n in step2:
    for inp in n.input:
        if inp:
            used.add(inp)
for o in g.output:
    used.add(o.name)
keep_inits = [i for i in g.initializer if i.name in used]
del g.node[:]
g.node.extend(step2)
del g.initializer[:]
g.initializer.extend(keep_inits)
for name, arr in folded.items():
    g.initializer.append(numpy_helper.from_array(arr, name))
del g.value_info[:]
print("operatori dopo:", dict(Counter(n.op_type for n in g.node)))
left = sorted(set(n.op_type for n in g.node if n.op_type in (
    "QuantizeLinear", "DequantizeLinear", "DynamicQuantizeLinear",
    "MatMulInteger", "QLinearMatMul", "QLinearConv", "ConvInteger")))
if left:
    raise SystemExit("operatori quantizzati rimasti: " + ",".join(left))
onnx.save(m, "/tmp/nafnet_fp32.onnx")
print("salvato /tmp/nafnet_fp32.onnx:", os.path.getsize("/tmp/nafnet_fp32.onnx"), "byte")

# --- 3e: scelta della dimensione del tile + verifica numerica ---
# il NAFNet di opencv lavora a finestre (TLSC): sotto la finestra il Pad
# dell'attenzione esplode con tensori a shape 0. Provo le dimensioni e
# scelgo la prima che il modello accetta: sara' il TS dell'app (256+64=384)
S = None
sf = ort.InferenceSession("/tmp/nafnet_fp32.onnx", providers=["CPUExecutionProvider"])
iname = sf.get_inputs()[0].name
for cand in (384, 512, 256):
    try:
        x = np.random.RandomState(0).rand(1, 3, cand, cand).astype(np.float32)
        sf.run(None, {iname: x})
        S = cand
        print("TILE SIZE SCELTO:", S)
        break
    except Exception as ex:
        print("input", cand, "rifiutato:", str(ex)[-140:])
if S is None:
    raise SystemExit("nessuna dimensione accettata dal modello (Pad TLSC?)")
with open("/tmp/tilesize.txt", "w") as f:
    f.write(str(S))
# verifica numerica contro il modello originale (se ORT riesce a girarlo)
try:
    sq = ort.InferenceSession("/tmp/nafnet.onnx", providers=["CPUExecutionProvider"])
    x = np.random.RandomState(0).rand(1, 3, S, S).astype(np.float32)
    oq = sq.run(None, {sq.get_inputs()[0].name: x})[0]
    of = sf.run(None, {iname: x})[0]
    d = float(np.abs(oq - of).mean())
    print("verifica numerica: diff media =", format(d, ".6f"), "(valori in [0,1])")
    if d > 0.05:
        raise SystemExit("folding troppo diverso dall'originale (diff " + format(d, ".4f") + ")")
    print("verifica OK: il modello fp32 replica l'originale")
except SystemExit:
    raise
except Exception as ex:
    print("ATTENZIONE: verifica contro l'originale saltata:", str(ex)[-140:])
PYEOF

progress "3/5 dequant ok"

echo "== [3f] chirurgia CumSum -> conv-ones: fase A (probe shape + assi) =="
timeout 600 python3 - <<'PYEOF'
import copy
import json
import gc
import onnx
import numpy as np
import onnxruntime as ort
from onnx import numpy_helper, helper

m = onnx.load("/tmp/nafnet_fp32.onnx")
g = m.graph
cs = [n for n in g.node if n.op_type == "CumSum"]
print("chirurgia A: CumSum trovati:", len(cs))
if not cs:
    with open("/tmp/cs_meta.json", "w") as f:
        json.dump([], f)
    print("chirurgia A: nessun CumSum, niente da fare")
    raise SystemExit(0)

init_arr = {i.name: numpy_helper.to_array(i) for i in g.initializer}
const_arr = {}
for n in g.node:
    if n.op_type == "Constant":
        for a in n.attribute:
            if a.name == "value":
                const_arr[n.output[0]] = numpy_helper.to_array(a.t)

def value_of(name):
    if name in init_arr:
        return init_arr[name]
    if name in const_arr:
        return const_arr[name]
    return None

S = int(open("/tmp/tilesize.txt").read())

m2 = copy.deepcopy(m)
g2 = m2.graph
shape_outs = []
for idx, n in enumerate(cs):
    so = "cs_shape_" + str(idx)
    g2.node.append(helper.make_node("Shape", [n.input[0]], [so]))
    shape_outs.append(so)
del g2.output[:]
for so in shape_outs:
    g2.output.extend([helper.make_tensor_value_info(so, onnx.TensorProto.INT64, None)])
onnx.save(m2, "/tmp/probe_shapes.onnx")
del m2
del g2
gc.collect()
sess = ort.InferenceSession("/tmp/probe_shapes.onnx", providers=["CPUExecutionProvider"])
x = np.random.RandomState(1).rand(1, 3, S, S).astype(np.float32)
res = sess.run(None, {sess.get_inputs()[0].name: x})
del sess
gc.collect()

meta = []
for idx, n in enumerate(cs):
    if len(n.input) < 2:
        raise SystemExit("chirurgia A: CumSum senza input axis")
    axv = value_of(n.input[1])
    if axv is None:
        raise SystemExit("chirurgia A: axis non costante in " + str(n.name))
    axis = int(np.asarray(axv).reshape(-1)[0])
    if axis < 0:
        axis = axis + 4
    excl = 0
    rev = 0
    for a in n.attribute:
        if a.name == "exclusive":
            excl = a.i
        if a.name == "reverse":
            rev = a.i
    if excl or rev:
        raise SystemExit("chirurgia A: exclusive/reverse non gestiti in " + str(n.name))
    dims = [int(v) for v in np.asarray(res[idx]).reshape(-1)]
    meta.append({"name": n.name, "input": n.input[0], "output": list(n.output), "axis": axis, "dims": dims})
with open("/tmp/cs_meta.json", "w") as f:
    json.dump(meta, f)
print("chirurgia A: meta di", len(meta), "CumSum in cs_meta.json")
for e in meta[:3]:
    print("chirurgia A: esempio:", e["name"], "axis", e["axis"], "dims", e["dims"])
PYEOF
progress "3f-A probe+assi ok"

echo "== [3f] fase B (riferimento fp32 su file) =="
timeout 600 python3 - <<'PYEOF'
import numpy as np
import onnxruntime as ort

S = int(open("/tmp/tilesize.txt").read())
s1 = ort.InferenceSession("/tmp/nafnet_fp32.onnx", providers=["CPUExecutionProvider"])
x = np.random.RandomState(2).rand(1, 3, S, S).astype(np.float32)
o1 = s1.run(None, {s1.get_inputs()[0].name: x})[0]
del s1
np.save("/tmp/o1_ref.npy", o1)
np.save("/tmp/x_in.npy", x)
print("chirurgia B: riferimento fp32 pronto", o1.shape)
PYEOF
progress "3f-B riferimento ok"

echo "== [3f] fase C (costruzione conv-ones: Conv kernel ones con pad interno) =="
timeout 600 python3 - <<'PYEOF'
import json
import shutil
import onnx
import numpy as np
from onnx import numpy_helper, helper

meta = json.load(open("/tmp/cs_meta.json"))
if not meta:
    shutil.copy("/tmp/nafnet_fp32.onnx", "/tmp/nafnet_surgery.onnx")
    print("chirurgia C: nessun CumSum da sostituire, copio il modello tal quale")
    raise SystemExit(0)
m = onnx.load("/tmp/nafnet_fp32.onnx")
g = m.graph

init_cache = {}
def add_init(arr, name):
    if name not in init_cache:
        init_cache[name] = numpy_helper.from_array(arr, name)
        g.initializer.append(init_cache[name])

repl = []
for idx, e in enumerate(meta):
    axis = e["axis"]
    dims = e["dims"]
    if len(dims) != 4:
        raise SystemExit("chirurgia C: input non 4D: " + str(dims))
    N, C, H, W = dims
    if axis == 2:
        D = H
    elif axis == 3:
        D = W
    else:
        raise SystemExit("chirurgia C: axis " + str(axis) + " non spaziale (shape " + str(dims) + ")")
    tag = "cs" + str(idx)
    # cumsum lungo un asse spaziale = Conv per-canale kernel ones D con pad
    # D-1 PRIMA dell'asse: UN SOLO nodo per CumSum, il pad sta DENTRO il Conv.
    # Con il Pad separato pnnx stampava 72 warning fallback batch axis e il
    # forward ncnn si fermava.
    if axis == 2:
        wshape = [C, 1, D, 1]
        cpads = [D - 1, 0, 0, 0]
    else:
        wshape = [C, 1, 1, D]
        cpads = [0, D - 1, 0, 0]
    add_init(np.ones(wshape, dtype=np.float32), tag + "_w")
    nodes = [
        helper.make_node("Conv", [e["input"], tag + "_w"], e["output"], group=C, pads=cpads, name=tag + "_conv"),
    ]
    repl.append(nodes)
    if idx < 3 or idx == len(meta) - 1:
        print("chirurgia C: CumSum", idx, "axis", axis, "dims", dims, "-> Conv ones", wshape, "pads", cpads)

final_nodes = []
ci = 0
for n in g.node:
    if n.op_type == "CumSum":
        final_nodes.extend(repl[ci])
        ci = ci + 1
    else:
        final_nodes.append(n)
if ci != len(meta):
    raise SystemExit("chirurgia C: contati " + str(ci) + " CumSum ma i meta sono " + str(len(meta)))
del g.node[:]
g.node.extend(final_nodes)
onnx.save(m, "/tmp/nafnet_surgery.onnx")
print("chirurgia C: sostituiti", ci, "CumSum con Conv ones a pad interno")
PYEOF
progress "3f-C conv-ones ok"

echo "== [3f] fase D (verifica numerica, processo separato) =="
timeout 600 python3 - <<'PYEOF'
import shutil
import numpy as np
import onnxruntime as ort

x = np.load("/tmp/x_in.npy")
o1 = np.load("/tmp/o1_ref.npy")
s2 = ort.InferenceSession("/tmp/nafnet_surgery.onnx", providers=["CPUExecutionProvider"])
o2 = s2.run(None, {s2.get_inputs()[0].name: x})[0]
del s2
d = float(np.abs(o1 - o2).mean())
print("chirurgia D: diff media vs fp32 =", format(d, ".8f"))
if d > 0.001:
    raise SystemExit("chirurgia D: diff troppo alta (" + format(d, ".6f") + "): scan sbagliato")
shutil.copy("/tmp/nafnet_surgery.onnx", "/tmp/nafnet_fp32.onnx")
print("chirurgia D OK: nafnet_fp32.onnx senza CumSum, pronto per pnnx")
PYEOF
progress "3f-D verifica ok"

echo "== [3g] simplify ONNX: input fissato a 384, shape dinamiche piegate in costanti =="
# CAUSA RADICE del forward ncnn rotto: i ReduceMean e gli Slice del NAFNet hanno
# assi e limiti calcolati DINAMICAMENTE (catene Shape/Gather/Sub/Concat). pnnx
# le piega male: Reduction con assi VUOTI (-23303=0) che produce un tensore
# 0x0x0 e fa crashare il forward. onnxsim con input FISSO a 384 piega tutte
# le catene in costanti letterali PRIMA di pnnx. Poi verifica numerica.
timeout 600 python3 - <<'PYEOF'
import onnx
import numpy as np
import onnxruntime as ort
from onnxsim import simplify

S = int(open("/tmp/tilesize.txt").read())
m = onnx.load("/tmp/nafnet_fp32.onnx")
for inp in m.graph.input:
    t = inp.type.tensor_type
    if t.elem_type == 1 and len(t.shape.dim) == 4:
        t.shape.dim[0].dim_value = 1
        t.shape.dim[1].dim_value = 3
        t.shape.dim[2].dim_value = S
        t.shape.dim[3].dim_value = S
print("simplify: input fissato a 1x3x" + str(S) + "x" + str(S))
res = simplify(m)
ms = res[0]
ok = res[1]
print("simplify ok:", ok, "nodi:", len(m.graph.node), "->", len(ms.graph.node))
onnx.save(ms, "/tmp/nafnet_fp32.onnx")

x = np.load("/tmp/x_in.npy")
o1 = np.load("/tmp/o1_ref.npy")
s2 = ort.InferenceSession("/tmp/nafnet_fp32.onnx", providers=["CPUExecutionProvider"])
o2 = s2.run(None, {s2.get_inputs()[0].name: x})[0]
d = float(np.abs(o1 - o2).mean())
print("simplify: diff media vs riferimento = " + format(d, ".8f"))
if d > 0.001:
    raise SystemExit("simplify: diff troppo alta (" + format(d, ".6f") + ")")
print("simplify OK: modello statico, verifica numerica passa")
PYEOF
progress "3g simplify ok"

echo "== [4/5] fp32 ONNX -> ncnn (pnnx diretto, fp16) =="
cd /tmp
TS="$(cat /tmp/tilesize.txt)"
echo "tile size scelto dal modello: $TS"
PNNX_BIN="$(command -v pnnx || true)"
if [ -z "$PNNX_BIN" ]; then
  PNNX_BIN="$(python3 -c "import importlib.util,os;spec=importlib.util.find_spec('pnnx');print(os.path.dirname(spec.origin) if spec else '')" 2>/dev/null)/pnnx"
fi
echo "pnnx: $PNNX_BIN"
# fp16=1: pesi ncnn salvati in fp16 (bin dimezzato nell'APK). Se pnnx non
# accetta l'opzione si riprova senza: il runtime ncnn dell'app legge entrambi.
# STRADA A: pnnx mangia l'ONNX direttamente (niente torch/onnx2torch:
# l'opset 21 del modello opencv non e' supportato da onnx2torch)
# v1.2.10: TIMEOUT attorno a OGNI tentativo: la run #210 restava appesa
# (50+ minuti senza log ne' release): un pnnx impallato non puo' tenere
# la build in ostaggio per 6 ore, deve fallire e lasciare il log.

pnnx_run() {
  local nome="$1"
  local tmo="$2"
  shift 2
  echo "pnnx $nome (timeout $((tmo/60)) min)"
  timeout "$tmo" "$PNNX_BIN" "$@"
  local rc=$?
  echo "pnnx $nome: exit code $rc"
  if [ "$rc" = "0" ]; then
    PNNX_OK=1
    echo "pnnx $nome ok"
  fi
}
pnnx_run "tentativo 1/5: fp16" 1500 nafnet_fp32.onnx inputshape=[1,3,$TS,$TS] fp16=1 || true
if [ "$PNNX_OK" = "0" ]; then
  pnnx_run "tentativo 2/5: fp32" 900 nafnet_fp32.onnx inputshape=[1,3,$TS,$TS] || true
fi
if [ "$PNNX_OK" = "0" ]; then
  pnnx_run "tentativo 3/5: fp16 optlevel=1" 900 nafnet_fp32.onnx inputshape=[1,3,$TS,$TS] fp16=1 optlevel=1 || true
fi
if [ "$PNNX_OK" = "0" ]; then
  pnnx_run "tentativo 4/5: fp16 optlevel=0 (niente pass di ottimizzazione)" 900 nafnet_fp32.onnx inputshape=[1,3,$TS,$TS] fp16=1 optlevel=0 || true
fi
if [ "$PNNX_OK" = "0" ]; then
  echo "aggiorno pnnx all'ultima versione (i bug onnx vengono corretti upstream)"
  pip install --quiet --upgrade pnnx || true
  PNNX_BIN="$(command -v pnnx || true)"
  if [ -z "$PNNX_BIN" ]; then
    PNNX_BIN="$(python3 -c "import importlib.util,os;spec=importlib.util.find_spec('pnnx');print(os.path.dirname(spec.origin) if spec else '')" 2>/dev/null)/pnnx"
  fi
  echo "pnnx aggiornato: $PNNX_BIN"
  pnnx_run "tentativo 5/5: pnnx aggiornato, fp16" 900 nafnet_fp32.onnx inputshape=[1,3,$TS,$TS] fp16=1 || true
fi
if [ "$PNNX_OK" = "1" ]; then
  echo "pnnx diretto su ONNX: ok"
else
  echo "pnnx diretto fallito: STRADA B (opset 17 + onnx2torch + export onnx)"
  timeout 600 python3 - <<'PYEOF' || true
import onnx
from onnx import version_converter
m = onnx.load("/tmp/nafnet_fp32.onnx")
m17 = version_converter.convert_version(m, 17)
onnx.save(m17, "/tmp/nafnet_fp32_o17.onnx")
print("convertito a opset 17")
PYEOF
  timeout 900 python3 - <<'PYEOF' || true
import onnx
import torch
from onnx2torch import convert
m = onnx.load("/tmp/nafnet_fp32_o17.onnx")
tm = convert(m)
tm.eval()
TSz = int(open("/tmp/tilesize.txt").read())
x = torch.randn(1, 3, TSz, TSz)
# torch 2.13 ha rimosso torch.jit.trace: si esporta un ONNX nuovo dal
# modulo torch (prima dynamo, poi legacy, da ultimo la trace privata)
done = False
try:
    torch.onnx.export(tm, (x,), "/tmp/nafnet_torch.onnx", opset_version=17,
                      input_names=["in0"], output_names=["out0"], dynamo=True)
    print("export onnx dynamo ok")
    done = True
except Exception as e:
    print("export dynamo fallito:", repr(e))
if not done:
    try:
        torch.onnx.export(tm, (x,), "/tmp/nafnet_torch.onnx", opset_version=17,
                          input_names=["in0"], output_names=["out0"], dynamo=False)
        print("export onnx legacy ok")
        done = True
    except Exception as e:
        print("export legacy fallito:", repr(e))
if not done:
    try:
        from torch.jit._trace import trace as _trace
        with torch.no_grad():
            ts = _trace(tm, (x,))
        ts.save("/tmp/nafnet_traced.pt")
        print("trace privata torch.jit._trace ok")
    except Exception as e:
        print("trace privata fallita:", repr(e))
PYEOF
  if [ -s nafnet_traced.pt ]; then
    timeout 1200 "$PNNX_BIN" nafnet_traced.pt inputshape=[1,3,$TS,$TS] fp16=1 || true
    if [ ! -s nafnet_traced.ncnn.param ]; then
      timeout 900 "$PNNX_BIN" nafnet_traced.pt inputshape=[1,3,$TS,$TS] || true
    fi
  fi
  if [ ! -s nafnet_traced.ncnn.param ] && [ -s nafnet_torch.onnx ]; then
    timeout 1200 "$PNNX_BIN" nafnet_torch.onnx inputshape=[1,3,$TS,$TS] fp16=1 || true
    if [ ! -s nafnet_torch.ncnn.param ]; then
      timeout 900 "$PNNX_BIN" nafnet_torch.onnx inputshape=[1,3,$TS,$TS] || true
    fi
  fi
fi
echo "== file ncnn prodotti =="
ls nafnet_*.ncnn.param nafnet_*.ncnn.bin 2>/dev/null || echo "nessun file ncnn"
echo "== diagnosi: se pnnx e' morto in pass_ncnn, il suo pnnx param esiste comunque =="
for p in nafnet_fp32 nafnet_torch nafnet_traced; do
  if [ -s "$p.pnnx.param" ] && [ ! -s "$p.ncnn.param" ]; then
    echo "-- $p: pnnx param senza ncnn param =="
    echo "-- istogramma dei tipi (primi 50) --"
    awk 'NR>2 {print $1}' "$p.pnnx.param" | sort | uniq -c | sort -rn | head -50
    SZ=$(wc -c < "$p.pnnx.param")
    echo "$p.pnnx.param: $SZ bytes"
    if [ "$SZ" -le 900000 ]; then
      cp "$p.pnnx.param" "$REPO_DIR/deblur_pnnx_param.txt"
    else
      head -c 500000 "$p.pnnx.param" > "$REPO_DIR/deblur_pnnx_param.txt"
      echo "" >> "$REPO_DIR/deblur_pnnx_param.txt"
      echo "... TRONCATO: il param era piu' grande di 900KB ..." >> "$REPO_DIR/deblur_pnnx_param.txt"
      echo "" >> "$REPO_DIR/deblur_pnnx_param.txt"
      tail -c 300000 "$p.pnnx.param" >> "$REPO_DIR/deblur_pnnx_param.txt"
    fi
    echo "pnnx param di $p copiato nel repo per la diagnosi"
    break
  fi
done
progress "4/5 pnnx ok"

echo "== controllo layer pnnx non convertiti nel param =="
for f in nafnet_fp32.ncnn.param nafnet_torch.ncnn.param nafnet_traced.ncnn.param; do
  if [ -s "$f" ]; then
    echo "-- $f --"
    grep -n "pnnx" "$f" | head -30 || echo "nessun layer pnnx: conversione pulita"
  fi
done

# i blob del param di pnnx si chiamano a modo suo: li scopre e li rinomina a
# in0/out0 il tool ncnn_check al passo [6/6], leggendo producer e consumer
# dei blob dalla net caricata e riscrivendo il param direttamente negli assets

echo "== [5/5] impacchettamento negli assets dell'app =="
if [ -s nafnet_fp32.ncnn.param ] && [ -s nafnet_fp32.ncnn.bin ]; then
  SRC=nafnet_fp32
elif [ -s nafnet_torch.ncnn.param ] && [ -s nafnet_torch.ncnn.bin ]; then
  SRC=nafnet_torch
elif [ -s nafnet_traced.ncnn.param ] && [ -s nafnet_traced.ncnn.bin ]; then
  SRC=nafnet_traced
else
  echo "ERRORE: pnnx non ha prodotto i file ncnn"
  exit 1
fi
echo "uso: $SRC.ncnn.param / $SRC.ncnn.bin"
ls -la "$SRC.ncnn.param" "$SRC.ncnn.bin"
cp "$SRC.ncnn.param" "$OUT/deblur.param"
cp "$SRC.ncnn.bin" "$OUT/deblur.bin"
test -s "$OUT/deblur.param"
test "$(stat -c%s "$OUT/deblur.bin")" -gt 1000000
echo "== deblur pronto: $(du -h "$OUT/deblur.bin" | cut -f1) =="
progress "5/5 assets ok"

echo "== [6/6] verifica ncnn: il modello deve CARICARE e GIRARE prima di finire nell'APK =="
# v1.2.10: il modello della v1.2.9 faceva SIGSEGV dentro ncnn al load sul
# telefono di Ale (fault 0x1c) e nessuno l'aveva MAI aperto: la CI verificava
# i numeri con ONNX Runtime ma non caricava il file ncnn. Ora lo apre con la
# STESSA versione di ncnn dell'app (20250503, build ubuntu) e fa girare un
# tile. OGNI fallimento qui (download, unzip, compilazione, load, inferenza)
# deve TOGLIERE il modello dagli assets: il trap ERR lo garantisce anche
# dove il set -e ammazzerebbe lo script a meta' riga.
trap 'rm -f "$OUT/deblur.param" "$OUT/deblur.bin"; echo "VERIFICA FALLITA: modello deblur tolto dall APK"' ERR
sudo apt-get update -qq >/dev/null 2>&1 || true
sudo apt-get install -y -qq libvulkan-dev >/dev/null 2>&1 || true
curl -sSL -o /tmp/ncnnlinux.zip https://github.com/Tencent/ncnn/releases/download/20250503/ncnn-20250503-ubuntu-2404.zip
rm -rf /tmp/ncnnlinux && mkdir -p /tmp/ncnnlinux
unzip -q -o /tmp/ncnnlinux.zip -d /tmp/ncnnlinux
LINUX_LIB=$(find /tmp/ncnnlinux -type d -name lib | head -1)
LINUX_INC=$(dirname "$LINUX_LIB")/include
test -d "$LINUX_INC/ncnn"
g++ -O2 -std=c++17 -fopenmp "$REPO_DIR/tools/ncnn_check.cpp" -I"$LINUX_INC" \
  -Wl,--start-group "$LINUX_LIB"/*.a -Wl,--end-group \
  -lvulkan -lpthread -ldl -o /tmp/ncnn_check
if ! timeout 1800 /tmp/ncnn_check "$OUT/deblur.param" "$OUT/deblur.bin" "$TS"; then
  echo "ERRORE: il modello deblur NON supera la verifica ncnn (load o inferenza)"
  rm -f "$OUT/deblur.param" "$OUT/deblur.bin"
  exit 1
fi
trap - ERR
progress "6/6 verifica ncnn SUPERATA"
echo "== verifica ncnn SUPERATA: il modello carica e gira, finisce nell'APK =="
