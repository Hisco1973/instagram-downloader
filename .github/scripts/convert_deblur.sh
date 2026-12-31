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

echo "== [3/5] ONNX -> TorchScript =="
python3 - <<'PYEOF'
import onnx
import torch
from onnx2torch import convert

m = onnx.load("/tmp/nafnet.onnx")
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
