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
base = os.path.basename(src)[:-len(".onnx")]  # htdemucs / htdemucs_6s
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

# Pass 1: which tensors cross each cut.
part_io = []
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
    part_io.append((lo, hi, ins, outs))

# Tensors that don't depend on the audio (Constant/Shape chains): passing them
# between parts as inputs makes e.g. Reshape targets "unknown" to the NPU, so
# they are baked into the consuming part as initializers instead.
# Shape/Size outputs are constant too: every shape in this model is static.
dyn = set(graph_inputs)
for n in nodes:
    if n.op_type in ("Shape", "Size"):
        continue
    if any(i in dyn for i in n.input if i):
        dyn.update(n.output)

# Pass 2: concrete shapes of every cut tensor, by running the full model with
# all of them exposed as outputs. NPUs need static shapes; without them QNN
# rejects nodes with "Cannot get shape" and ORT can't fuse e.g. Erf -> Gelu.
cut = []
for _, _, ins, outs in part_io:
    for t in ins + outs:
        if t not in cut:
            cut.append(t)
probe = onnx.load(src)
existing = {o.name for o in probe.graph.output}
for t in cut:
    if t not in existing and t not in graph_inputs:
        probe.graph.output.append(onnx.ValueInfoProto(name=t))
so = ort.SessionOptions()
so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL
probe_sess = ort.InferenceSession(probe.SerializeToString(), so, providers=["CPUExecutionProvider"])
rng = np.random.default_rng(0)
feeds = {}
for i in probe_sess.get_inputs():
    feeds[i.name] = (rng.standard_normal([d if isinstance(d, int) else 1 for d in i.shape]) * 0.1).astype(np.float32)
names = [o.name for o in probe_sess.get_outputs()]
vals = dict(zip(names, probe_sess.run(names, feeds)))
vals.update(feeds)
shapes = {t: (vals[t].shape, onnx.helper.np_dtype_to_tensor_dtype(vals[t].dtype)) for t in cut}
const_vals = {t: vals[t] for t in cut if t not in dyn and t not in graph_inputs}
print(f"{len(cut)} cut tensors, {len(const_vals)} constant (baked in)")
del probe, probe_sess, vals

def set_static(vi):
    shape, dtype = shapes[vi.name]
    vi.type.tensor_type.elem_type = dtype
    dims = vi.type.tensor_type.shape
    while len(dims.dim):
        dims.dim.pop()
    for d in shape:
        dims.dim.add().dim_value = int(d)

parts = []
for p, (lo, hi, ins, outs) in enumerate(part_io):
    name = f"{base}.part{len(parts)}.onnx"  # consecutive names, skipped parts leave no gap
    path = os.path.join(out_dir, name)
    utils.extract_model(src, path, ins, outs, check_model=False)
    m = onnx.load(path)
    from onnx import numpy_helper
    for vi in list(m.graph.input):
        if vi.name in const_vals:
            m.graph.input.remove(vi)
            m.graph.initializer.append(numpy_helper.from_array(const_vals[vi.name], vi.name))
    for vi in list(m.graph.output):
        if vi.name in const_vals and vi.name not in graph_outputs:
            m.graph.output.remove(vi)
    if len(m.graph.output) == 0:
        # Only computes constants (e.g. positional embeddings), which are
        # already baked into the parts that use them: nothing to run.
        os.remove(path)
        print(f"part {p}: nodes {lo}-{hi}: constant-only, skipped")
        continue
    for vi in list(m.graph.input) + list(m.graph.output):
        if vi.name in shapes:
            set_static(vi)
    m = onnx.shape_inference.infer_shapes(m)
    onnx.save(m, path)
    size = os.path.getsize(path) / 1e6
    dyn_ins = [t for t in ins if t not in const_vals]
    in_desc = ", ".join(f"{t}{list(shapes[t][0])}" for t in dyn_ins[:3])
    print(f"part {p}: nodes {lo}-{hi}, {len(dyn_ins)} inputs, {len(outs)} outputs, {size:.1f} MB; e.g. {in_desc}")
    manifest.append("part " + name)
    parts.append(path)

with open(os.path.join(out_dir, f"{base}_parts.txt"), "w") as f:
    f.write("\n".join(manifest) + "\n")

# Equivalence check (same random input as the shape probe).
full = ort.InferenceSession(src, providers=["CPUExecutionProvider"])
ref = dict(zip([o.name for o in full.get_outputs()], full.run(None, feeds)))
values = dict(feeds)
for path in parts:
    s = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
    for i in s.get_inputs():  # every part input must now be fully static
        assert all(isinstance(d, int) for d in i.shape), f"{path}: dynamic input {i.name} {i.shape}"
    res = s.run(None, {i.name: values[i.name] for i in s.get_inputs()})
    values.update(zip([o.name for o in s.get_outputs()], res))
for name, r in ref.items():
    d = float(np.max(np.abs(values[name] - r)))
    print(f"output {name}: max abs diff parts vs full = {d:.3g}")
    assert d < 1e-3, "split model differs from the full model"
print("split OK")
