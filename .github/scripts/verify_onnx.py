"""Checks the exported model: prints its I/O and compares ONNX Runtime
against PyTorch on a random input."""
import sys
import numpy as np
import onnxruntime as ort
import torch
from torch.nn import functional as F
from demucs.pretrained import get_model
from demucs.htdemucs import standalone_spec, standalone_magnitude

path = sys.argv[1]
sess = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
for i in sess.get_inputs():
    print("input ", i.name, i.shape, i.type)
for o in sess.get_outputs():
    print("output", o.name, o.shape, o.type)

model = get_model(sys.argv[2] if len(sys.argv) > 2 else "htdemucs")
core = model.models[0] if hasattr(model, "models") else model
core.eval()
length = int(core.segment * core.samplerate)
torch.manual_seed(0)
wav = F.pad(torch.randn(1, 2, 343980) * 0.1, (0, length - 343980))
spec = standalone_magnitude(standalone_spec(wav))
with torch.no_grad():
    ref = core(wav, spec)
feeds = {sess.get_inputs()[0].name: wav.numpy(), sess.get_inputs()[1].name: spec.numpy()}
outs = sess.run(None, feeds)
for r, o in zip(ref, outs):
    r = r.numpy()
    print("shape", o.shape, "max abs diff vs torch", float(np.max(np.abs(r - o))),
          "ref max", float(np.max(np.abs(r))))
