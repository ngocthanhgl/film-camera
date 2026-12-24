#!/usr/bin/env python3
"""T8 validation v2: Mode B replica vs Fuji in-camera JPEG (same RAF).

Per external-review T8: compare ONLY the slot matching the RAF FilmMode
(caller selects via --slot, from exiftool tags), fit one global EV offset
per pair (scan -1.5..+1.5 EV) and report dE2000 before/after to separate
metering error from colour/tone error. Optional --sharpen / --grain toggles
run the on/off ablations (no blaming without numbers). Center-crop (50%)
dE reported alongside full-frame (lens-correction-free decode vs in-camera
correction inflates edges).

Chain (python replica of the engine's bastibe-core path, documented):
LibRaw linear ProPhoto (camera WB) -> aeScale x2^0.3 -> optional
placement-lite replica -> log2 encode -> pack tetra grid -> sRGB encode.
Grain/sharpening variants approximate engine formulas (distribution-level,
RNG realization differs).

Usage:
  rafdecode in.RAF lin.u16
  python3 tools/modeb_raf_validate.py --lin lin.u16 --w 6246 --h 4170 \
      --jpeg embedded.jpg --packs <packs_sim root> --slot bastibe_provia \
      --iso 160 [--sharpen] [--grain] [--placement]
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


def srgb_dec(enc):
    enc = np.clip(enc, 0, None)
    return np.where(enc <= 0.04045, enc / 12.92, ((enc + 0.055) / 1.055) ** 2.4)


def iso_sq(iso: float) -> float:
    if iso <= 0:
        return 1.0
    r = iso / 72.0
    varx = (1.14 / (959.0 ** 2)) * r * r + (0.0381 / 959.0) * 0.18 * r
    sigd = 0.219 * np.sqrt(varx) / 0.18
    f = 1.0 / np.sqrt(1.0 + (sigd / 0.0151) ** 2)
    return float(np.clip(f, 0.30, 1.0) ** 2)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--lin", required=True)
    ap.add_argument("--w", type=int, required=True)
    ap.add_argument("--h", type=int, required=True)
    ap.add_argument("--jpeg", required=True)
    ap.add_argument("--packs", required=True)
    ap.add_argument("--slot", required=True, help="only this pack dir (FilmMode match)")
    ap.add_argument("--iso", type=float, default=0.0, help="RAF ISO for grain isoSq")
    ap.add_argument("--down", type=int, default=6)
    ap.add_argument("--placement", action="store_true")
    ap.add_argument("--sharpen", action="store_true", help="add pack unsharp replica")
    ap.add_argument("--grain", action="store_true", help="add synthetic grain replica (pack amt x0.35)")
    args = ap.parse_args()

    import colour
    from scipy.ndimage import gaussian_filter

    d = args.down
    w, h = args.w // d, args.h // d
    lin = np.fromfile(args.lin, dtype="<u2").reshape(args.h, args.w, 3)
    lin = lin[:h * d, :w * d].reshape(h, d, w, d, 3)
    lin = lin.mean(axis=(1, 3)).astype(np.float64) / 65535.0
    lin = lin[::2, ::2]
    # Orientation: rotate sensor-space linear to display orientation using the
    # embedded JPEG EXIF tag (LibRaw output is unrotated sensor-native; the
    # in-camera JPEG is stored sideways with EXIF orientation, e.g. DSCF0074).
    from PIL import ImageOps
    _im0 = Image.open(args.jpeg)
    orient = _im0.getexif().get(274, 1) or 1
    if orient == 6:
        lin = np.rot90(lin, -1)
    elif orient == 8:
        lin = np.rot90(lin, 1)
    elif orient == 3:
        lin = np.rot90(lin, 2)
    elif orient == 2:
        lin = lin[:, ::-1]
    elif orient == 4:
        lin = lin[::-1, :]
    elif orient == 5:
        lin = np.transpose(lin, (1, 0, 2))
    elif orient == 7:
        lin = np.transpose(lin, (1, 0, 2))[:, ::-1, :]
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
        lum = v50 * 2.0 ** g
        print(f"placement replica: need={need:+.2f} applied={g:+.2f}")

    ref = np.asarray(ImageOps.exif_transpose(Image.open(args.jpeg)).convert("RGB")).astype(np.float64) / 255.0
    ref_small = np.asarray(Image.fromarray((ref * 255).astype(np.uint8)).resize((w, h), Image.LANCZOS),
                           dtype=np.float64) / 255.0
    d50 = np.array([0.3457, 0.3585]); d65 = np.array([0.3127, 0.3290])
    lab_ref = colour.XYZ_to_Lab(colour.RGB_to_XYZ(srgb_dec(ref_small), colourspace="sRGB",
                                                  illuminant=d65, apply_cctf_encoding=False), illuminant=d65)
    ch, cw = h // 4, w // 4
    lab_ref_c = lab_ref[ch:3 * ch, cw:3 * cw]

    pack = Path(args.packs) / args.slot
    sb = (pack / "sim.bin").read_bytes()
    res = int(np.frombuffer(sb[12:16], dtype="<u4")[0])
    f = np.frombuffer(sb[20:20 + 96 * 4], dtype="<f4")
    grid = np.fromfile(pack / "sim_lut.f16", dtype="<f2").reshape(res, res, res, 3).astype(np.float64)
    log_min, log_max = float(f[0]), float(f[1])

    def render(ev_extra: float, sharpen: bool, grain: bool) -> np.ndarray:
        lr = np.log2(np.maximum(lin * 2.0 ** ev_extra / ref_lum, 1e-10))
        u = np.clip((lr - log_min) / (log_max - log_min), 0, 1)
        out = tetra_sample(grid, u.reshape(-1, 3)).reshape(h, w, 3)
        if sharpen and f[23] > 0 and f[22] > 0:
            Y = out @ np.array([0.288, 0.712, 0.0001])
            Yb = gaussian_filter(Y, f[22])
            delta = (f[23] * 0.5) * (Y - Yb)
            out = out + delta[:, :, None]
        if grain and f[8] > 0:
            rng = np.random.default_rng(42)
            amt = float(f[8]) * 0.35 * iso_sq(args.iso)
            L = np.clip(out @ np.array([0.288, 0.712, 0.0001]), 0, 1)
            env = np.clip(4 * L * (1 - L), 0, 1)
            for c in range(3):
                cm = float(f[10]) if c != 1 else 1.0
                noise = rng.normal(size=(h, w)) * amt * cm * env
                noise = gaussian_filter(noise, float(f[9]) * 0.8)
                out[:, :, c] += noise
        xyz = colour.RGB_to_XYZ(np.clip(out, 0, None), colourspace="ProPhoto RGB",
                                illuminant=d50, apply_cctf_encoding=False)
        srgb_lin = colour.XYZ_to_RGB(xyz, colourspace="sRGB", illuminant=d50,
                                     apply_cctf_encoding=False)
        return srgb_enc(srgb_lin)

    def de_at(ev_extra: float, sharpen: bool, grain: bool):
        enc = render(ev_extra, sharpen, grain)
        lab = colour.XYZ_to_Lab(colour.RGB_to_XYZ(srgb_dec(enc), colourspace="sRGB",
                                                  illuminant=d65, apply_cctf_encoding=False), illuminant=d65)
        de = colour.delta_E(lab, lab_ref, method="CIE 2000")
        dec = colour.delta_E(lab[ch:3 * ch, cw:3 * cw], lab_ref_c, method="CIE 2000")
        return de, dec

    variants = [("plain", False, False)]
    if args.sharpen:
        variants.append(("sharpen", True, False))
    if args.grain:
        variants.append(("grain", False, True))
    if args.sharpen and args.grain:
        variants.append(("sharpen+grain", True, True))

    print(f"slot={args.slot} frame={w}x{h} (from {args.w}x{args.h} down={d} stride2)")
    for name, shp, gr in variants:
        de0, dec0 = de_at(0.0, shp, gr)
        best_ev, best_de = 0.0, float(de0.mean())
        for ev in np.arange(-1.5, 1.51, 0.25):
            if ev == 0:
                continue
            m = float(de_at(float(ev), shp, gr)[0].mean())
            if m < best_de:
                best_ev, best_de = float(ev), m
        print(f"{name:14s} dE@0 mean={de0.mean():.3f} p50={np.percentile(de0,50):.3f} p95={np.percentile(de0,95):.3f} "
              f"centerMean={dec0.mean():.3f} | bestEV={best_ev:+.2f} dE@best={best_de:.3f}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
