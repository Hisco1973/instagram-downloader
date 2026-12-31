#!/bin/bash
# v1.2.6 (richiesta di Ale: la catena del Rendi 4K doveva essere deblur ->
# upscale 4x -> micro-contrasto, ma il deblur era stato rimandato): converte
# il modello NAFNet deblur (ONNX di opencv/deblurring_nafnet: input RGB in
# [0,1], dimensione libera) in formato ncnn per il motore nativo dell'app.
# Se UN passaggio fallisce la build CONTINUA senza deblur: l'app lo scopre
# da sola (assets mancanti) e la catena diventa upscale + micro-contrasto.
# Il log di questo script finisce in deblur_convert.log nel repo.
set -e
set -o pipefail

OUT="$(pwd)/app/src/main/assets/models/deblur"
mkdir -p "$OUT"

echo "== [1/5] installazione strumenti (torch CPU, onnx2torch, pnnx) =="
pip install --quiet torch torchvision --index-url https://download.pytorch.org/whl/cpu
pip install --quiet onnx onnx2torch
# pnnx: la 20250503 NON ESISTE su PyPI (log CI: versions ...20250430, 20250530...).
# Si usa la 20250430, l'ultima PRIMA del runtime ncnn 20250503 dentro l'app:
# un pnnx piu' VECCHIO del runtime emette solo layer che il runtime conosce
# SICURAMENTE (mai il contrario)
pip install --quiet "pnnx==20250430" || pip install --quiet pnnx

echo "== [2/5] scarico il modello ONNX (opencv/deblurring_nafnet) =="
curl -sSL -o /tmp/nafnet.onnx \
  "https://huggingface.co/opencv/deblurring_nafnet/resolve/main/deblurring_nafnet_2025may.onnx"
ls -la /tmp/nafnet.onnx
test -s /tmp/nafnet.onnx

echo "== [3/5] ONNX: folding della quantizzazione (QDQ) -> TorchScript =="
# Il modello opencv e' quantizzato (DequantizeLinear): onnx2torch non lo
# supporta. Si "piegano" i nodi di quantizzazione: i pesi quantizzati
# diventano initializer float, le coppie QuantizeLinear->DequantizeLinear
# sulle attivazioni si bypassano. Il risultato e' un ONNX fp32 pulito.
python3 - <<'PYEOF'
import onnx
import numpy as np
from onnx import numpy_helper
from collections import Counter

m = onnx.load("/tmp/nafnet.onnx")
g = m.graph
print("operatori prima:", dict(Counter(n.op_type for n in g.node)))
inits = {i.name: numpy_helper.to_array(i) for i in g.initializer}
nodes = list(g.node)

def fold_dq(n):
    # DequantizeLinear su un initializer (peso/bias): calcola il float
    x = n.input[0]
    if x not in inits:
        return None
    w = inits[x].astype(np.float32)
    scale = inits[n.input[1]].astype(np.float32) if len(n.input) > 1 and n.input[1] in inits else np.float32(1.0)
    zp = inits[n.input[2]].astype(np.float32) if len(n.input) > 2 and n.input[2] in inits else np.float32(0.0)
    axis = 1
    for a in n.attribute:
        if a.name == "axis":
            axis = a.i
    if np.ndim(scale) == 0:
        return (w - zp) * scale
    sh = [1] * w.ndim
    sh[axis if axis >= 0 else w.ndim + axis] = -1
    return (w - zp.reshape(sh)) * scale.reshape(sh)

# 1) fold dei DequantizeLinear che mangiano initializer
folded = {}
nodes = [n for n in nodes if not (n.op_type == "DequantizeLinear" and (folded.setdefault(n.output[0], fold_dq(n)) is not None and n.output[0] in folded and folded[n.output[0]] is not None))]
# nota: la riga sopra e' contorta, si rifà sotto in modo esplicito
PYEOF
python3 - <<'PYEOF'
import onnx
import numpy as np
from onnx import numpy_helper
from collections import Counter

m = onnx.load("/tmp/nafnet.onnx")
g = m.graph
inits = {i.name: numpy_helper.to_array(i) for i in g.initializer}

def fold_dq(n):
    x = n.input[0]
    if x not in inits:
        return None
    w = inits[x].astype(np.float32)
    scale = inits[n.input[1]].astype(np.float32) if len(n.input) > 1 and n.input[1] in inits else np.float32(1.0)
    zp = ints = inits[n.input[2]].astype(np.float32) if len(n.input) > 2 and n.input[2] in inits else np.float32(0.0)
    axis = 1
    for a in n.attribute:
        if a.name == "axis":
            axis = a.i
    if np.ndim(scale) == 0:
        return (w - zp) * scale
    sh = [1] * w.ndim
    sh[axis if axis >= 0 else w.ndim + axis] = -1
    return (w - zp.reshape(sh)) * scale.reshape(sh)

folded = {}
step1 = []
for n in g.node:
    if n.op_type == "DequantizeLinear":
        f = fold_dq(n)
        if f is not None:
            folded[n.output[0]] = f
            continue
    step1.append(n)

prod = {}
for n in step1:
    for o in n.output:
        prod[o] = n
rewire = {}
step2 = []
for n in step1:
    if n.op_type == "DequantizeLinear" and n.input[0] in prod and prod[n.input[0]].op_type == "QuantizeLinear":
        rewire[n.output[0]] = prod[n.input[0]].input[0]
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

used = set()
for n in step2:
    used.update(n.input)
for i in list(g.initializer):
    if i.name not in used:
        g.initializer.remove(i)
for name, arr in folded.items():
    g.initializer.append(numpy_helper.from_array(arr.astype(np.float32), name))

del g.node[:]
g.node.extend(step2)
del g.value_info[:]
print("operatori dopo:", dict(Counter(n.op_type for n in g.node)))
left = sorted(set(n.op_type for n in g.node if n.op_type in ("QuantizeLinear", "DequantizeLinear", "DynamicQuantizeLinear", "MatMulInteger", "QLinearMatMul", "QLinearConv", "ConvInteger")))
if left:
    raise SystemExit("operatori quantizzati rimasti: " + ",".join(left))
onnx.save(m, "/tmp/nafnet_fp32.onnx")
import os
print("salvato /tmp/nafnet_fp32.onnx:", os.path.getsize("/tmp/nafnet_fp32.onnx"), "byte")
PYEOF
python3 - <<'PYEOF'
import onnx
import torch
from onnx2torch import convert

m = onnx.load("/tmp/nafnet_fp32.onnx")
tm = convert(m)
tm.eval()
x = torch.randn(1, 3, 256, 256)
with torch.no_grad():
    ts = torch.jit.trace(tm, (x,))
ts.save("/tmp/nafnet_traced.pt")
print("trace ok")
PYEOF

echo "== [4/5] TorchScript -> ncnn (pnnx) =="
cd /tmp
PNNX_BIN="$(command -v pnnx || true)"
if [ -z "$PNNX_BIN" ]; then
  PNNX_BIN="$(python3 -c "import importlib.util,os;spec=importlib.util.find_spec('pnnx');print(os.path.dirname(spec.origin) if spec else '')" 2>/dev/null)/pnnx"
fi
echo "pnnx: $PNNX_BIN"
"$PNNX_BIN" nafnet_traced.pt inputshape=[1,3,256,256]
ls -la nafnet_traced.ncnn.param nafnet_traced.ncnn.bin

echo "== [5/5] impacchettamento negli assets dell'app =="
cp nafnet_traced.ncnn.param "$OUT/deblur.param"
cp nafnet_traced.ncnn.bin "$OUT/deblur.bin"
test -s "$OUT/deblur.param"
test "$(stat -c%s "$OUT/deblur.bin")" -gt 1000000
echo "== deblur pronto: $(du -h "$OUT/deblur.bin" | cut -f1) =="
