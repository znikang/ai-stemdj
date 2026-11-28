#!/usr/bin/env python3
"""
Checks the exported RoFormer parts against the PyTorch model, end to end:
numpy STFT -> ONNX parts (onnxruntime CPU) -> complex mask -> numpy iSTFT,
compared with model(raw_audio). The numpy STFT/iSTFT here is the reference
for the C++ implementation on the phone (torch.stft center=True, reflect pad,
periodic Hann, not normalized).

Also times each part on the CPU.
"""
import argparse
import gc
import os
import resource
import sys
import time

import numpy as np
import onnxruntime as ort
import torch

sys.path.insert(0, os.path.dirname(__file__))
from export_roformer import load_model  # noqa: E402


def read_manifest(path):
    m = {"parts": []}
    for line in open(path):
        w = line.split()
        if not w:
            continue
        if w[0] == "part":
            m["parts"].append(os.path.join(os.path.dirname(path), w[1]))
        else:
            m[w[0]] = w[1:]
    return m


def stft(x, n_fft, hop):
    """x: (L,) -> (F, T) complex, like torch.stft(center=True, reflect, hann periodic)."""
    win = np.hanning(n_fft + 1)[:-1]
    pad = n_fft // 2
    xp = np.pad(x, (pad, pad), mode="reflect")
    T = 1 + (len(xp) - n_fft) // hop
    frames = np.stack([xp[t * hop:t * hop + n_fft] * win for t in range(T)], axis=1)
    return np.fft.rfft(frames, axis=0)


def istft(X, n_fft, hop, length):
    win = np.hanning(n_fft + 1)[:-1]
    T = X.shape[1]
    frames = np.fft.irfft(X, n=n_fft, axis=0) * win[:, None]
    out = np.zeros(n_fft + hop * (T - 1))
    wsum = np.zeros_like(out)
    for t in range(T):
        out[t * hop:t * hop + n_fft] += frames[:, t]
        wsum[t * hop:t * hop + n_fft] += win ** 2
    pad = n_fft // 2
    out = out[pad:pad + length]
    wsum = wsum[pad:pad + length]
    return out / np.where(wsum > 1e-11, wsum, 1.0)


def rss_mb():
    with open("/proc/self/statm") as f:
        return int(f.read().split()[1]) * os.sysconf("SC_PAGE_SIZE") / 1e6


def peak_mb():
    return resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--msst", required=True)
    ap.add_argument("--config")
    ap.add_argument("--ckpt")
    ap.add_argument("--dir", required=True)
    ap.add_argument("--random-small", action="store_true")
    ap.add_argument("--depth", type=int, default=0)
    ap.add_argument("--threads", type=int, default=0)
    ap.add_argument("--audio", help="optional wav to test with (first chunk)")
    ap.add_argument("--tol", type=float, default=2e-3, help="max relative diff")
    args = ap.parse_args()

    m = read_manifest(os.path.join(args.dir, "roformer_parts.txt"))
    T = int(m["frames"][0])
    n_fft, hop = int(m["stft"][0]), int(m["stft"][1])
    stems = m["stems"]
    L = (T - 1) * hop

    rng = np.random.default_rng(1)
    if args.audio:
        import soundfile as sf
        a, sr = sf.read(args.audio, dtype="float32", always_2d=True)
        audio = a[:L].T.copy()
        if audio.shape[1] < L:
            audio = np.pad(audio, ((0, 0), (0, L - audio.shape[1])))
    else:
        audio = (rng.standard_normal((2, L)) * 0.1).astype(np.float32)

    # --- reference
    model, _, _ = load_model(args)
    model.eval()
    t0 = time.time()
    with torch.no_grad():
        ref = model(torch.from_numpy(audio)[None]).numpy()[0]  # (stems, 2, L)
    print(f"pytorch full model: {time.time() - t0:.2f} s, peak RSS {peak_mb():.0f} MB")
    del model
    gc.collect()

    # --- ONNX chain
    S = [stft(audio[c].astype(np.float64), n_fft, hop) for c in range(2)]  # (F, T) each
    Fq = S[0].shape[0]
    spec = np.stack(S, axis=1)                                   # (F, 2, T)
    x = np.stack([spec.real, spec.imag], axis=-1)                # (F, 2, T, 2)
    x = x.transpose(2, 0, 1, 3).reshape(1, T, Fq * 2 * 2).astype(np.float32)

    so = ort.SessionOptions()
    so.enable_cpu_mem_arena = False   # as on the phone (low-memory mode)
    so.enable_mem_pattern = False
    if args.threads:
        so.intra_op_num_threads = args.threads
    tensors = {"x": x}
    total = 0.0
    for p in m["parts"]:
        sess = ort.InferenceSession(p, so, providers=["CPUExecutionProvider"])
        feeds = {i.name: tensors[i.name] for i in sess.get_inputs()}
        t0 = time.time()
        outs = sess.run(None, feeds)
        dt = time.time() - t0
        total += dt
        for o, v in zip(sess.get_outputs(), outs):
            tensors[o.name] = v
        print(f"  {os.path.basename(p)}: {dt:.2f} s  ({os.path.getsize(p) / 1e6:.0f} MB) rss {rss_mb():.0f} MB", flush=True)
        del sess
    print(f"onnx parts total: {total:.2f} s for {L / 44100:.2f} s of audio, peak RSS {peak_mb():.0f} MB")

    worst = 0.0
    for si, s in enumerate(stems):
        mask = tensors[f"mask_{s}"].reshape(T, Fq, 2, 2).astype(np.float64)
        mask = mask[..., 0] + 1j * mask[..., 1]                   # (T, F, 2)
        for c in range(2):
            Y = S[c] * mask[:, :, c].T
            if m.get("zero_dc", ["1"])[0] == "1":
                Y[0, :] = 0
            y = istft(Y, n_fft, hop, L)
            d = np.abs(y - ref[si, c]).max()
            scale = np.abs(ref[si, c]).max() + 1e-9
            worst = max(worst, d / scale)
            print(f"  {s}[{c}]: max diff {d:.2e} (peak {scale:.2e})")
    print(f"worst relative diff {worst:.2e}")
    if worst > args.tol:
        raise SystemExit("MISMATCH")
    print("OK")


if __name__ == "__main__":
    main()
