"""Splits htdemucs.onnx into N consecutive parts (by topological node order) so
each part can be compiled for the NPU on its own: the whole graph runs out of
memory in QNN's HTP graph preparation on a phone.

Writes <out>/htdemucs.partK.onnx and <out>/htdemucs_parts.txt:
    inputs <graph input names...>
    outputs <graph output names...>
    part htdemucs.part0.onnx
    ...
Then checks with ONNX Runtime (CPU) that running the parts in order gives the
same outputs as the full model.
"""
import os
import sys
import numpy as np
import onnx
import onnxruntime as ort
from onnx import utils

src, out_dir, n_parts = sys.argv[1], sys.argv[2], int(sys.argv[3])
os.makedirs(out_dir, exist_ok=True)

model = onnx.load(src)
g = model.graph
nodes = list(g.node)
init_names = {i.name for i in g.initializer}
graph_inputs = [i.name for i in g.input if i.name not in init_names]
graph_outputs = [o.name for o in g.output]
producer = {}
for idx, n in enumerate(nodes):
    for o in n.output:
        producer[o] = idx
consumers = {}
for idx, n in enumerate(nodes):
    for i in n.input:
        if i:
            consumers.setdefault(i, []).append(idx)

bounds = [round(k * len(nodes) / n_parts) for k in range(n_parts + 1)]
manifest = ["inputs " + " ".join(graph_inputs), "outputs " + " ".join(graph_outputs)]
parts = []
for p in range(n_parts):
    lo, hi = bounds[p], bounds[p + 1]
    ins, outs = [], []
    for idx in range(lo, hi):
        for i in nodes[idx].input:
            if not i or i in init_names or i in ins:
                continue
            if i in graph_inputs or producer.get(i, -1) < lo:
                ins.append(i)
        for o in nodes[idx].output:
            if o in graph_outputs or any(c >= hi for c in consumers.get(o, [])):
                if o not in outs:
                    outs.append(o)
    name = f"htdemucs.part{p}.onnx"
    path = os.path.join(out_dir, name)
    utils.extract_model(src, path, ins, outs, check_model=False)
    size = os.path.getsize(path) / 1e6
    print(f"part {p}: nodes {lo}-{hi}, {len(ins)} inputs, {len(outs)} outputs, {size:.1f} MB")
    manifest.append("part " + name)
    parts.append(path)

with open(os.path.join(out_dir, "htdemucs_parts.txt"), "w") as f:
    f.write("\n".join(manifest) + "\n")

# Equivalence check on random input.
full = ort.InferenceSession(src, providers=["CPUExecutionProvider"])
feeds = {}
rng = np.random.default_rng(0)
for i in full.get_inputs():
    feeds[i.name] = (rng.standard_normal([d if isinstance(d, int) else 1 for d in i.shape]) * 0.1).astype(np.float32)
ref = dict(zip([o.name for o in full.get_outputs()], full.run(None, feeds)))
values = dict(feeds)
for path in parts:
    s = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
    res = s.run(None, {i.name: values[i.name] for i in s.get_inputs()})
    values.update(zip([o.name for o in s.get_outputs()], res))
for name, r in ref.items():
    d = float(np.max(np.abs(values[name] - r)))
    print(f"output {name}: max abs diff parts vs full = {d:.3g}")
    assert d < 1e-3, "split model differs from the full model"
print("split OK")
