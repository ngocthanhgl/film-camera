#!/usr/bin/env python3
"""T8 validation (external review): Mode B replica vs Fuji in-camera JPEG.

Pipeline: LibRaw-decoded linear ProPhoto (rafdecode.cpp: camera WB, no
auto-bright, gamma 1) -> aeScale x2^0.3 -> optional placement-lite replica
(T4 clamp, off by default) -> log2 encode -> pack grid tetra sample
(validate.tetra_sample, engine-equivalent coords) -> sRGB encode.
Compare vs embedded JPEG extracted from the same RAF (downscaled to the
replica size). Reports dE2000 mean/p50/p95 per slot and best-fit global EV
offset (diagnostic only). This validates the LUT+chain against a real Fuji
render on decoded linear data - NOT the engine binary end-to-end (engine
takes DNG paths; RAF injection is not supported).

Usage:
  rafdecode DSCF0267.RAF lin.u16        # tools built from tools/dumpraw-like src
  python3 tools/modeb_raf_validate.py --lin lin.u16 --w 6246 --h 4170 \
      --jpeg embedded.jpg --packs /path/to/packs_sim_root
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import numpy as np
from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "bake"))
from validate import tetra_sample  # noqa: E402


def srgb_enc(lin):
    lin = np.clip(lin, 0, None)
    return np.where(lin <= 0.0031308, 12.92 * lin,
                    1.055 * np.power(np.maximum(lin, 1e-12), 1 / 2.4) - 0.055)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--lin", required=True, help="linear ProPhoto uint16 raw")
    ap.add_argument("--w", type=int, required=True)
    ap.add_argument("--h", type=int, required=True)
    ap.add_argument("--jpeg", required=True, help="embedded in-camera JPEG")
    ap.add_argument("--packs", required=True, help="root containing <slot>/sim_lut.f16")
    ap.add_argument("--down", type=int, default=3)
    ap.add_argument("--placement", action="store_true", help="enable placement-lite replica")
    args = ap.parse_args()

    import colour
    d = args.down
    w, h = args.w // d, args.h // d
    lin = np.fromfile(args.lin, dtype="<u2").reshape(args.h // d, d, args.w // d, d, 3)
    lin = lin.mean(axis=(1, 3)).astype(np.float64) / 65535.0  # (h,w,3) ProPhoto lin
    lin = lin[::2, ::2]  # 2px stride for tractable tetra sampling (documented)
    h, w = lin.shape[0], lin.shape[1]
    lin *= 2.0 ** 0.3  # aeScale restore (appliedAeBiasEv=-0.3)
    ref_lum = 0.18

    lum = lin @ np.array([0.288, 0.712, 0.0001])
    if args.placement:
        v50 = np.percentile(lum, 50)
        v75 = np.percentile(lum, 75)
        need = min(np.log2(ref_lum / max(v50, 1e-9)), np.log2(ref_lum / max(v75, 1e-9)))
        g = float(np.clip(need, -0.3, 0.7))
        lin *= 2.0 ** g
        print(f"placement-lite replica: need={need:+.2f}EV applied={g:+.2f}EV")

    ref = np.asarray(Image.open(args.jpeg).convert("RGB")).astype(np.float64) / 255.0
    ref_small = np.asarray(Image.fromarray((ref * 255).astype(np.uint8)).resize((w, h), Image.LANCZOS),
                           dtype=np.float64) / 255.0
    d50 = np.array([0.3457, 0.3585]); d65 = np.array([0.3127, 0.3290])
    lab_ref = colour.XYZ_to_Lab(colour.RGB_to_XYZ(np.clip(
        np.where(ref_small <= 0.04045, ref_small / 12.92, ((ref_small + 0.055) / 1.055) ** 2.4), 0, None),
        colourspace="sRGB", illuminant=d65, apply_cctf_encoding=False), illuminant=d65)

    lr_all = np.log2(np.maximum(lin / ref_lum, 1e-10))
    print(f"{'slot':24s} {'dEmean':>7s} {'dEp50':>7s} {'dEp95':>7s} {'bestEV':>7s} {'dE@best':>8s}")
    for pack in sorted(Path(args.packs).iterdir()):
        lut_file = pack / "sim_lut.f16"
        if not lut_file.exists():
            continue
        sb = (pack / "sim.bin").read_bytes()
        res = int(np.frombuffer(sb[12:16], dtype="<u4")[0])
        f = np.frombuffer(sb[20:20 + 96 * 4], dtype="<f4")
        grid = np.fromfile(lut_file, dtype="<f2").reshape(res, res, res, 3).astype(np.float64)
        log_min, log_max = float(f[0]), float(f[1])

        def render(ev_extra: float):
            lr = lr_all + ev_extra
            u = (lr - log_min) / (log_max - log_min)
            u = np.clip(u, 0, 1)
            out = tetra_sample(grid, u.reshape(-1, 3)).reshape(h, w, 3)
            # ProPhoto lin -> XYZ(D50) -> sRGB lin (CAT02 via colour default) -> enc
            xyz = colour.RGB_to_XYZ(np.clip(out, 0, None), colourspace="ProPhoto RGB",
                                    illuminant=d50, apply_cctf_encoding=False)
            srgb_lin = colour.XYZ_to_RGB(xyz, colourspace="sRGB", illuminant=d50,
                                         apply_cctf_encoding=False)
            return srgb_enc(srgb_lin)

        def de_at(ev_extra: float):
            enc = render(ev_extra)
            lab = colour.XYZ_to_Lab(colour.RGB_to_XYZ(np.clip(
                np.where(enc <= 0.04045, enc / 12.92, ((np.clip(enc, 0, None) + 0.055) / 1.055) ** 2.4), 0, None),
                colourspace="sRGB", illuminant=d65, apply_cctf_encoding=False), illuminant=d65)
            return colour.delta_E(lab, lab_ref, method="CIE 2000")

        de0 = de_at(0.0)
        best_ev, best_de = 0.0, de0.mean()
        for ev in (-0.6, -0.4, -0.2, 0.2, 0.4, 0.6):
            m = de_at(ev).mean()
            if m < best_de:
                best_ev, best_de = ev, m
        print(f"{pack.name:24s} {de0.mean():7.3f} {np.percentile(de0,50):7.3f} "
              f"{np.percentile(de0,95):7.3f} {best_ev:+7.1f} {best_de:8.3f}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
