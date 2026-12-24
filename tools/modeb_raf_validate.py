#!/usr/bin/env python3
"""T8 validation v3: Mode B replica vs Fuji in-camera JPEG (same RAF).

Per external-review T8 round 2:
- Compare ONLY the slot matching RAF FilmMode (caller passes --slot from
  exiftool MakerNotes read); report settings from EXIF alongside.
- Apply RawExposureBias correction (--rawev, e.g. 0.7 for Fuji RAF where
  tag reads -0.7) to linear BEFORE the tone curve; headline dE is WITH the
  correction applied and NO fitted offset. The EV scan remains as a
  diagnostic (best-fit offset separates metering from colour/tone error).
- --direct: direct darktable-equivalent chain (sigmoid + raw Hald sample,
  no baked grid) on the same decoded linear - separates LUT limits from
  engine/bake error.
- L/a/b error split per colour category (from REFERENCE pixel Lab):
  neutral, skin, green, blue-sky, red - mean signed dL/da/db.

Chain (replica): LibRaw linear ProPhoto (camera WB) -> x2^rawev ->
aeScale x2^0.3 -> optional placement-lite replica -> [grid tetra |
direct sigmoid+Hald] -> sRGB encode. Grain/sharpen toggles as before.

Usage:
  rafdecode in.RAF lin.u16   (tools/rafdecode.cpp)
  python3 tools/modeb_raf_validate.py --lin lin.u16 --w 6246 --h 4170 \
      --jpeg embedded.jpg --packs <packs_sim root> --slot bastibe_provia \
      --iso 160 --rawev 0.7 [--placement] [--sharpen] [--grain] [--direct]
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import numpy as np
from PIL import Image, ImageOps

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "bake"))
import bake_sim as bs  # noqa: E402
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


def find_entry(pid: str) -> dict:
    import json
    d = json.loads((ROOT / "bake/sim_sources.json").read_text())

    def walk(o):
        if isinstance(o, dict):
            if pid in o and isinstance(o[pid], dict) and "attrs" in o[pid]:
                return o[pid]
            for v in o.values():
                r = walk(v)
                if r is not None:
                    return r
        if isinstance(o, list):
            for x in o:
                r = walk(x)
                if r is not None:
                    return r
        return None

    e = walk(d)
    assert e is not None, pid
    return e


def categories(lab: np.ndarray):
    L, a, b = lab[:, :, 0], lab[:, :, 1], lab[:, :, 2]
    C = np.hypot(a, b)
    H = (np.degrees(np.arctan2(b, a)) + 360) % 360
    return {
        "neutral": C < 8,
        "skin": (H > 12) & (H < 55) & (L > 25) & (L < 75) & (C > 5),
        "green": (H > 95) & (H < 175) & (C > 8),
        "blue_sky": (H > 195) & (H < 275) & (L > 45) & (C > 5),
        "red": ((H < 35) | (H > 330)) & (L > 18) & (L < 72) & (C > 12),
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--lin", required=True)
    ap.add_argument("--w", type=int, required=True)
    ap.add_argument("--h", type=int, required=True)
    ap.add_argument("--jpeg", required=True)
    ap.add_argument("--packs", required=True)
    ap.add_argument("--slot", required=True, help="only this pack dir (FilmMode match)")
    ap.add_argument("--iso", type=float, default=0.0)
    ap.add_argument("--rawev", type=float, default=0.7,
                    help="RawExposureBias correction for the DIRECT chain (Fuji RAF: +0.7; grid path baked-in since T8 fix)")
    ap.add_argument("--down", type=int, default=6)
    ap.add_argument("--placement", action="store_true")
    ap.add_argument("--sharpen", action="store_true")
    ap.add_argument("--grain", action="store_true")
    ap.add_argument("--direct", action="store_true", help="also run direct sigmoid+Hald chain (LUT limit)")
    args = ap.parse_args()

    import colour
    from scipy.ndimage import gaussian_filter

    d = args.down
    w, h = args.w // d, args.h // d
    lin = np.fromfile(args.lin, dtype="<u2").reshape(args.h, args.w, 3)
    lin = lin[:h * d, :w * d].reshape(h, d, w, d, 3)
    lin = lin.mean(axis=(1, 3)).astype(np.float64) / 65535.0
    lin = lin[::2, ::2]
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
    # RawExposureBias gain is applied inside render_direct (darktable pipe);
    # the baked grid already contains it for bastibe cores (beta.82 T8 fix),
    # so the grid path must NOT re-apply it (would double-count).
    lin *= 2.0 ** 0.3              # aeScale restore (appliedAeBiasEv=-0.3)
    ref_lum = 0.18
    lum = lin @ np.array([0.288, 0.712, 0.0001])

    if args.placement:
        v50 = np.percentile(lum, 50)
        v75 = np.percentile(lum, 75)
        need = min(np.log2(ref_lum / max(v50, 1e-9)), np.log2(ref_lum / max(v75, 1e-9)))
        g = float(np.clip(need, -0.3, 0.7))
        lin *= 2.0 ** g
        print(f"placement replica: need={need:+.2f} applied={g:+.2f}")

    ref = np.asarray(ImageOps.exif_transpose(Image.open(args.jpeg)).convert("RGB")).astype(np.float64) / 255.0
    ref_small = np.asarray(Image.fromarray((ref * 255).astype(np.uint8)).resize((w, h), Image.LANCZOS),
                           dtype=np.float64) / 255.0
    d50 = np.array([0.3457, 0.3585]); d65 = np.array([0.3127, 0.3290])
    lab_ref = colour.XYZ_to_Lab(colour.RGB_to_XYZ(srgb_dec(ref_small), colourspace="sRGB",
                                                  illuminant=d65, apply_cctf_encoding=False), illuminant=d65)
    cats = categories(lab_ref)

    pack = Path(args.packs) / args.slot
    sb = (pack / "sim.bin").read_bytes()
    res = int(np.frombuffer(sb[12:16], dtype="<u4")[0])
    f = np.frombuffer(sb[20:20 + 96 * 4], dtype="<f4")
    grid = np.fromfile(pack / "sim_lut.f16", dtype="<f2").reshape(res, res, res, 3).astype(np.float64)
    log_min, log_max = float(f[0]), float(f[1])

    entry = find_entry(args.slot)
    hald_grid = bs.load_hald_grid(bs.fetch_hald(entry["hald"])) if entry.get("hald") else None

    def finish(out_lin: np.ndarray, sharpen: bool, grain: bool) -> np.ndarray:
        out = out_lin
        if sharpen and f[23] > 0 and f[22] > 0:
            Y = out @ np.array([0.288, 0.712, 0.0001])
            Yb = gaussian_filter(Y, float(f[22]))
            delta = (float(f[23]) * 0.5) * (Y - Yb)
            out = out + delta[:, :, None]
        if grain and f[8] > 0:
            rng = np.random.default_rng(42)
            amt = float(f[8]) * 0.35 * iso_sq(args.iso)
            L = np.clip(out @ np.array([0.288, 0.712, 0.0001]), 0, 1)
            env = np.clip(4 * L * (1 - L), 0, 1)
            out = out.copy()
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

    def lab_of(enc: np.ndarray):
        return colour.XYZ_to_Lab(colour.RGB_to_XYZ(srgb_dec(enc), colourspace="sRGB",
                                                  illuminant=d65, apply_cctf_encoding=False), illuminant=d65)

    def render_grid(ev_extra: float, sharpen: bool, grain: bool) -> np.ndarray:
        lr = np.log2(np.maximum(lin * 2.0 ** ev_extra / ref_lum, 1e-10))
        u = np.clip((lr - log_min) / (log_max - log_min), 0, 1)
        out = tetra_sample(grid, u.reshape(-1, 3)).reshape(h, w, 3)
        return finish(out, sharpen, grain)

    def render_direct(sharpen: bool, grain: bool) -> np.ndarray:
        # darktable-equivalent chain: lin x2^rawev -> Rec2020 -> sigmoid ->
        # sRGB enc -> raw Hald sample -> decode -> ProPhoto out.
        flat = (lin * 2.0 ** args.rawev).reshape(-1, 3)
        r2020 = flat @ bs.M_PRO_TO_REC2020_LIN.T
        sig = bs._sigmoid_apply(r2020)
        lin_srgb = np.clip(sig @ bs.M_REC2020_TO_SRGB_LIN.T, 0, None)
        enc = bs.srgb_encode(lin_srgb)
        out_enc = bs.sample_hald(hald_grid, enc)
        out_srgb = bs.srgb_decode(np.clip(out_enc, 0, None))
        out = np.clip(out_srgb @ bs.M_SRGB_TO_PRO_LIN.T, 0, None).reshape(h, w, 3)
        return finish(out, sharpen, grain)

    def report(tag: str, enc: np.ndarray):
        lab = lab_of(enc)
        de = colour.delta_E(lab, lab_ref, method="CIE 2000")
        dlab = lab - lab_ref
        ch, cw = h // 4, w // 4
        dec = colour.delta_E(lab[ch:3 * ch, cw:3 * cw], lab_ref[ch:3 * ch, cw:3 * cw], method="CIE 2000")
        print(f"{tag:28s} dE mean={de.mean():.3f} p50={np.percentile(de,50):.3f} p95={np.percentile(de,95):.3f} center={dec.mean():.3f}")
        for cname, m in cats.items():
            if m.sum() > 50:
                print(f"    {cname:9s} n={int(m.sum()):6d} dL={dlab[:,:,0][m].mean():+.2f} da={dlab[:,:,1][m].mean():+.2f} db={dlab[:,:,2][m].mean():+.2f} dE={de[m].mean():.2f}")
        return float(de.mean())

    print(f"slot={args.slot} frame={w}x{h} rawev={args.rawev:+.2f} placement={'on' if args.placement else 'off'}")
    base = render_grid(0.0, False, False)
    report("grid plain @0EV", base)
    if args.sharpen:
        report("grid sharpen @0EV", render_grid(0.0, True, False))
    if args.grain:
        report("grid grain @0EV", render_grid(0.0, False, True))
    # diagnostic EV scan (metering separation only; headline is @0)
    best_ev, best_m = 0.0, float(colour.delta_E(lab_of(base), lab_ref, method="CIE 2000").mean())
    for ev in np.arange(-1.5, 1.51, 0.25):
        if ev == 0:
            continue
        m = float(colour.delta_E(lab_of(render_grid(float(ev), False, False)), lab_ref, method="CIE 2000").mean())
        if m < best_m:
            best_ev, best_m = float(ev), m
    print(f"diagnostic EV-fit: bestEV={best_ev:+.2f} dE@best={best_m:.3f} (headline stays @0)")
    if args.direct:
        report("DIRECT sigmoid+Hald @0EV", render_direct(False, False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
