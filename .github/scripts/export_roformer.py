#!/usr/bin/env python3
"""
Export BS-RoFormer (ZFTurbo Music-Source-Separation-Training) to a chain of
ONNX parts that the app runs with ONNX Runtime (CPU or Qualcomm NPU).

The STFT / iSTFT and the complex mask multiply stay outside the network (done
in C++ on the phone), so the parts are plain float tensors with static shapes:

  part 0          band split      x    (1, T, F*S*2)  -> h0   (1, T, B, D)
  part 1..depth   axial layer i   h{i} (1, T, B, D)   -> h{i+1}
  part depth+1..  mask head s     h    (1, T, B, D)   -> mask_s (1, T, F*S*2)

x / mask layout per frame: for f in 0..F-1, for s in 0..S-1 (stereo), (re, im).
That is exactly the model's own 'b (f s) t c -> b t ((f s) c)' layout.

The attention is re-implemented here (same weights, same math) so that the
time-axis attention can be computed in groups of bands: the full
(bands x heads x T x T) score tensor is too large for the NPU in one piece.

Usage:
  export_roformer.py --msst DIR --config cfg.yaml --ckpt model.ckpt --out OUT --frames 512 --groups 4
  export_roformer.py --msst DIR --random-small --out OUT        (no weights: tests the export)
"""
import argparse
import os
import sys

import numpy as np
import torch
import torch.nn.functional as F
from torch import nn


def load_model(args):
    sys.path.insert(0, args.msst)
    from models.bs_roformer.bs_roformer import BSRoformer
    if args.random_small:
        cfg = dict(dim=256, depth=args.depth or 2, stereo=True, num_stems=6, time_transformer_depth=1,
                   freq_transformer_depth=1, flash_attn=False)
        stems = ["bass", "drums", "other", "vocals", "guitar", "piano"]
        torch.manual_seed(0)
        model = BSRoformer(**cfg)
        # Random init gives near-zero masks; make the test meaningful.
        with torch.no_grad():
            for p in model.parameters():
                if p.ndim > 1:
                    p.normal_(0, 0.05)
        audio = dict(chunk_size=588800, n_fft=2048, hop_length=512)
        return model, stems, audio
    import yaml

    class Loader(yaml.FullLoader):
        pass

    Loader.add_constructor("tag:yaml.org,2002:python/tuple", lambda l, n: tuple(l.construct_sequence(n)))
    with open(args.config) as f:
        cfg = yaml.load(f, Loader=Loader)
    mcfg = dict(cfg["model"])
    mcfg["flash_attn"] = False
    model = BSRoformer(**mcfg)
    sd = torch.load(args.ckpt, map_location="cpu", weights_only=False)
    for k in ("state_dict", "model", "model_state_dict"):
        if isinstance(sd, dict) and k in sd and isinstance(sd[k], dict):
            sd = sd[k]
    sd = {k.removeprefix("module.").removeprefix("model."): v for k, v in sd.items()}
    missing, unexpected = model.load_state_dict(sd, strict=False)
    if missing:
        raise SystemExit(f"missing weights: {missing[:10]}")
    if unexpected:
        print("unexpected keys (ignored):", unexpected[:10])
    stems = list(cfg["training"]["instruments"])
    audio = dict(cfg.get("audio", {}))
    return model, stems, audio


def rms(x, norm):
    return F.normalize(x, dim=-1) * norm.scale * norm.gamma


def rope_tables(rot, n):
    seq = rot.get_seq_pos(n, device=torch.device("cpu"), dtype=torch.float32)
    freqs = rot.forward(seq, seq_len=n).float()
    return freqs.cos(), freqs.sin()


def rotate_half(x):
    x = x.reshape(*x.shape[:-1], -1, 2)
    x1, x2 = x[..., 0], x[..., 1]
    return torch.stack((-x2, x1), dim=-1).reshape(*x.shape[:-2], -1)


def attention(x, attn, cos, sin, groups):
    """x: (Bt, N, D). Same math as models/bs_roformer Attention (non-flash)."""
    h = attn.heads
    xn = rms(x, attn.norm)
    qkv = attn.to_qkv(xn)
    Bt, N, _ = qkv.shape
    qkv = qkv.reshape(Bt, N, 3, h, -1).permute(2, 0, 3, 1, 4)
    q, k, v = qkv[0], qkv[1], qkv[2]
    q = q * cos + rotate_half(q) * sin
    k = k * cos + rotate_half(k) * sin
    scale = q.shape[-1] ** -0.5
    outs = []
    size = (Bt + groups - 1) // groups
    for g in range(0, Bt, size):
        qg, kg, vg = q[g:g + size], k[g:g + size], v[g:g + size]
        a = torch.softmax(torch.matmul(qg, kg.transpose(-1, -2)) * scale, dim=-1)
        outs.append(torch.matmul(a, vg))
    out = torch.cat(outs, dim=0) if len(outs) > 1 else outs[0]
    gates = attn.to_gates(xn).sigmoid().permute(0, 2, 1).unsqueeze(-1)
    out = (out * gates).permute(0, 2, 1, 3).reshape(Bt, N, -1)
    return attn.to_out(out)


def transformer(x, tr, cos, sin, groups):
    for attn, ff in tr.layers:
        x = attention(x, attn, cos, sin, groups) + x
        x = ff(x) + x
    return tr.norm(x)


class BandSplitPart(nn.Module):
    def __init__(self, model):
        super().__init__()
        self.bs = model.band_split

    def forward(self, x):
        return self.bs(x)


class LayerPart(nn.Module):
    def __init__(self, block, T, B, groups):
        super().__init__()
        assert len(block) == 2, "linear-attention blocks are not supported"
        self.time_tr, self.freq_tr = block
        ct, st = rope_tables(self.time_tr.layers[0][0].rotary_embed, T)
        cf, sf = rope_tables(self.freq_tr.layers[0][0].rotary_embed, B)
        self.register_buffer("ct", ct)
        self.register_buffer("st", st)
        self.register_buffer("cf", cf)
        self.register_buffer("sf", sf)
        self.groups = groups

    def forward(self, h):
        _, T, B, D = h.shape
        x = h.permute(0, 2, 1, 3).reshape(B, T, D)                     # time attention per band
        x = transformer(x, self.time_tr, self.ct, self.st, self.groups)
        x = x.reshape(1, B, T, D).permute(0, 2, 1, 3).reshape(T, B, D)  # freq attention per frame
        x = transformer(x, self.freq_tr, self.cf, self.sf, 1)
        return x.reshape(1, T, B, D)


class HeadPart(nn.Module):
    def __init__(self, model, s):
        super().__init__()
        self.norm = model.final_norm
        self.head = model.mask_estimators[s]

    def forward(self, h):
        return self.head(rms(h, self.norm))


def export(module, inp, in_name, out_name, path):
    module.eval()
    with torch.no_grad():
        torch.onnx.export(module, (inp,), path, input_names=[in_name], output_names=[out_name],
                          opset_version=17, do_constant_folding=True, dynamo=False)
    # Keep big weights next to the graph only if the file would exceed 2 GB (never here).
    print(f"  {os.path.basename(path)}: {os.path.getsize(path) / 1e6:.1f} MB")


def fp16_weights(path, min_elems=4096):
    """Stores large float initializers as fp16 + a Cast back to fp32 (halves the
    file; ORT folds the Cast at load, so the math stays fp32 on the CPU)."""
    import onnx
    from onnx import helper, numpy_helper, TensorProto
    m = onnx.load(path)
    g = m.graph
    casts = []
    keep = []
    for init in g.initializer:
        if init.data_type == TensorProto.FLOAT and np.prod(init.dims) >= min_elems:
            arr = numpy_helper.to_array(init).astype(np.float16)
            h = numpy_helper.from_array(arr, init.name + "__fp16")
            keep.append(h)
            casts.append(helper.make_node("Cast", [h.name], [init.name], to=TensorProto.FLOAT,
                                          name=init.name + "__cast"))
        else:
            keep.append(init)
    del g.initializer[:]
    g.initializer.extend(keep)
    nodes = casts + list(g.node)
    del g.node[:]
    g.node.extend(nodes)
    onnx.save(m, path)
    print(f"  {os.path.basename(path)}: fp16 weights -> {os.path.getsize(path) / 1e6:.1f} MB")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--msst", required=True)
    ap.add_argument("--config")
    ap.add_argument("--ckpt")
    ap.add_argument("--out", required=True)
    ap.add_argument("--frames", type=int, default=512, help="STFT frames per chunk (static)")
    ap.add_argument("--groups", type=int, default=4, help="band groups for the time attention")
    ap.add_argument("--random-small", action="store_true")
    ap.add_argument("--depth", type=int, default=0)
    ap.add_argument("--fp16-weights", action="store_true")
    args = ap.parse_args()

    model, stems, audio = load_model(args)
    model.eval()
    os.makedirs(args.out, exist_ok=True)
    T = args.frames
    bands = len(model.band_split.dim_inputs)
    D = model.final_norm.gamma.shape[0]
    fin = sum(model.band_split.dim_inputs)
    n_fft = model.stft_kwargs["n_fft"]
    hop = model.stft_kwargs["hop_length"]
    print(f"bands={bands} dim={D} in={fin} depth={len(model.layers)} stems={stems} T={T} "
          f"chunk={(T - 1) * hop} samples")

    parts = []
    x = torch.randn(1, T, fin)
    name = "roformer_p00.onnx"
    export(BandSplitPart(model), x, "x", "h0", os.path.join(args.out, name))
    parts.append(name)
    h = torch.randn(1, T, bands, D)
    for i, block in enumerate(model.layers):
        name = f"roformer_p{i + 1:02d}.onnx"
        export(LayerPart(block, T, bands, args.groups), h, f"h{i}", f"h{i + 1}", os.path.join(args.out, name))
        parts.append(name)
    last = f"h{len(model.layers)}"
    for s in range(len(stems)):
        name = f"roformer_p{len(model.layers) + 1 + s:02d}.onnx"
        export(HeadPart(model, s), h, last, f"mask_{stems[s]}", os.path.join(args.out, name))
        parts.append(name)

    with open(os.path.join(args.out, "roformer_parts.txt"), "w") as f:
        f.write("arch roformer\n")
        f.write("inputs x\n")
        f.write("outputs " + " ".join(f"mask_{s}" for s in stems) + "\n")
        f.write("stems " + " ".join(stems) + "\n")
        f.write(f"frames {T}\n")
        f.write(f"stft {n_fft} {hop}\n")
        f.write(f"channels {model.audio_channels}\n")
        f.write(f"zero_dc {1 if model.zero_dc else 0}\n")
        f.write(f"trained_chunk {audio.get('chunk_size', 0)}\n")
        for p in parts:
            f.write(f"part {p}\n")
    if args.fp16_weights:
        for p in parts:
            fp16_weights(os.path.join(args.out, p))
    print("wrote", len(parts), "parts")


if __name__ == "__main__":
    main()
