#!/usr/bin/env python3
"""Recover the per-layer low-rank edit between two checkpoints of the same model.

The uncensored build changes every writer of the residual stream on some layers as

    W' = W - c * B @ B.T @ W          (B: hidden x rank, orthonormal)

A block's output is linear in its writers, so the same edit can be applied to the
block output at run time:  y' = y - c * B @ (B.T @ y).  This script reads only the
tensors it needs (HTTP range requests), recovers B and c per layer, checks them
against the other writers of that layer, and writes one small file.

File format (little endian): b"PKDIR001", u32 hidden, u32 rank, u32 n_layers, then per
layer: u32 layer, f32 strength, f32[rank][hidden] basis rows.
"""
import argparse, http.client, json, os, struct, sys, time, urllib.request
import numpy as np


class Repo:
    def __init__(self, repo, revision="main"):
        self.base = f"https://huggingface.co/{repo}/resolve/{revision}/"
        self.map = json.loads(self._get("model.safetensors.index.json"))["weight_map"]
        self.headers = {}

    def _get(self, name, a=None, b=None):
        req = urllib.request.Request(self.base + name)
        if a is not None:
            req.add_header("Range", f"bytes={a}-{b}")
        for attempt in range(5):
            try:
                return urllib.request.urlopen(req, timeout=120).read()
            except (OSError, http.client.HTTPException):
                if attempt == 4:
                    raise
                time.sleep(2 ** attempt)

    def tensor(self, name, first=None):
        """Read a BF16 tensor, or only its first `first` entries along axis 0."""
        f = self.map[name]
        if f not in self.headers:
            n = struct.unpack("<Q", self._get(f, 0, 7))[0]
            self.headers[f] = (n, json.loads(self._get(f, 8, 7 + n)))
        n, head = self.headers[f]
        t = head[name]
        if t["dtype"] != "BF16":
            raise SystemExit(f"{name}: expected BF16, got {t['dtype']}")
        shape = list(t["shape"])
        a, b = t["data_offsets"]
        if first:
            shape[0] = min(first, shape[0])
            b = a + 2 * int(np.prod(shape))
        raw = np.frombuffer(self._get(f, 8 + n + a, 8 + n + b - 1), np.uint16).astype(np.uint32) << 16
        return raw.view(np.float32).reshape(shape).astype(np.float64)


def fit(w, w2, rank):
    """Return (basis, strength, relative residual) or None when the tensors are identical."""
    d = w2 - w
    if not d.any():
        return None
    vals, vecs = np.linalg.eigh(d @ d.T)
    B = vecs[:, ::-1][:, :rank]
    c = -np.sum((B.T @ d) * (B.T @ w)) / np.sum((B.T @ w) ** 2)
    return B, c, np.linalg.norm(d + c * B @ (B.T @ w)) / np.linalg.norm(d)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--stock", default="Qwen/Qwen4-35B-A3B")
    ap.add_argument("--edited", default="OpenUncensored/Qwen4-35B-A3B-Uncensored")
    ap.add_argument("--prefix", default="model.language_model.layers")
    ap.add_argument("--layers", type=int, default=40)
    ap.add_argument("--rank", type=int, default=2)
    ap.add_argument("--experts", type=int, default=2, help="routed experts to verify per layer")
    ap.add_argument("--work", default=".direction-cache", help="finished layers are kept here, so a rerun resumes")
    ap.add_argument("out")
    a = ap.parse_args()
    s, u = Repo(a.stock), Repo(a.edited)
    os.makedirs(a.work, exist_ok=True)
    rows, hidden = [], 0
    for l in range(a.layers):
        saved = os.path.join(a.work, f"layer{l:02d}.npz")
        if os.path.exists(saved):
            z = np.load(saved)
            if z["basis"].size:
                hidden = z["basis"].shape[1]
                rows.append((l, float(z["strength"]), z["basis"]))
            continue
        p = f"{a.prefix}.{l}."
        mixer = next(p + n for n in ("linear_attn.out_proj.weight", "self_attn.o_proj.weight") if p + n in s.map)
        got = fit(s.tensor(mixer), u.tensor(mixer), a.rank)
        others = {"shared": (s.tensor(p + "mlp.shared_expert.down_proj.weight"), u.tensor(p + "mlp.shared_expert.down_proj.weight"))}
        es, eu = (r.tensor(p + "mlp.experts.down_proj", a.experts) for r in (s, u))
        for i in range(len(es)):
            others[f"expert{i}"] = (es[i], eu[i])
        if got is None:
            same = all(not (y - x).any() for x, y in others.values())
            print(f"layer {l:2d}: unchanged" + ("" if same else "  !! other writers differ"))
            if not same:
                sys.exit(1)
            np.savez(saved, strength=0.0, basis=np.zeros((0, 0), "<f4"))
            continue
        B, c, res = got
        hidden = B.shape[0]
        notes = []
        for k, (x, y) in others.items():
            d = y - x
            r = np.linalg.norm(d + c * B @ (B.T @ x)) / max(np.linalg.norm(d), 1e-30)
            notes.append(f"{k} {r:.3f}")
            if r > 0.10:
                print(f"layer {l}: {k} does not follow the same edit (residual {r:.3f})")
                sys.exit(1)
        print(f"layer {l:2d}: strength {c:.4f}  residual {res:.3f}  with the same basis: " + ", ".join(notes), flush=True)
        rows.append((l, c, B.T.astype("<f4")))
        np.savez(saved, strength=c, basis=rows[-1][2])
    with open(a.out, "wb") as f:
        f.write(b"PKDIR001" + struct.pack("<III", hidden, a.rank, len(rows)))
        for l, c, B in rows:
            f.write(struct.pack("<If", l, c) + B.tobytes())
    print(f"wrote {a.out}: {len(rows)} layers")


if __name__ == "__main__":
    main()
