#!/usr/bin/env python3
"""Cast audit (external review, last round item 1+2): neutral grey ramp and
per-category a/b after EACH stage, to find where a colour cast enters.

Stages on the LibRaw-decoded linear ProPhoto of a Fuji RAF:
  A decode      : LibRaw output as-is (WB + matrix applied by LibRaw)
  B pre-curve   : x2^0.7 gain -> Rec2020 -> darktable sigmoid -> back to ProPhoto
  C direct LUT  : B -> sRGB enc -> bastibe Hald sample -> decode -> ProPhoto
  D baked grid  : runtime-equivalent log encode + tetra pack sample -> ProPhoto
Reference: embedded in-camera JPEG. Categories from REFERENCE Lab.
Reports mean signed (dL, da, db) vs reference per category per stage.
Synthetic neutral ramp (ev -4..+3, exact grey in ProPhoto lin) also run
through B/C/D to isolate curve/LUT-introduced cast from decode cast.

Usage:
  python3 tools/modeb_cast_audit.py --lin lin.u16 --w 6246 --h 4170 \
      --jpeg embedded.jpg --pack <pack> --slot <sim_sources slot id>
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


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--lin", required=True)
    ap.add_argument("--w", type=int, required=True)
    ap.add_argument("--h", type=int, required=True)
    ap.add_argument("--jpeg", required=True)
    ap.add_argument("--pack", required=True, help="baked sim pack dir (grid path)")
    ap.add_argument("--slot", required=True, help="sim_sources slot id (direct Hald path)")
    ap.add_argument("--down", type=int, default=6)
    args = ap.parse_args()

    import colour
    d50 = np.array([0.3457, 0.3585]); d65 = np.array([0.3127, 0.3290])

    def to_lab(lin_pro: np.ndarray) -> np.ndarray:
        xyz = colour.RGB_to_XYZ(np.clip(lin_pro, 0, None), colourspace="ProPhoto RGB",
                                illuminant=d50, apply_cctf_encoding=False)
        return colour.XYZ_to_Lab(xyz, illuminant=d50)

    d = args.down
    w, h = args.w // d, args.h // d
    lin = np.fromfile(args.lin, dtype="<u2").reshape(args.h, args.w, 3)
    lin = lin[:h * d, :w * d].reshape(h, d, w, d, 3).mean(axis=(1, 3)).astype(np.float64) / 65535.0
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

    ref = np.asarray(ImageOps.exif_transpose(Image.open(args.jpeg)).convert("RGB")).astype(np.float64) / 255.0
    ref_small = np.asarray(Image.fromarray((ref * 255).astype(np.uint8)).resize((w, h), Image.LANCZOS),
                           dtype=np.float64) / 255.0

    def enc_dec(e):
        return np.where(e <= 0.04045, e / 12.92, ((np.clip(e, 0, None) + 0.055) / 1.055) ** 2.4)

    lab_ref = colour.XYZ_to_Lab(colour.RGB_to_XYZ(enc_dec(ref_small), colourspace="sRGB",
                                                  illuminant=d65, apply_cctf_encoding=False), illuminant=d65)
    L, a, b = lab_ref[:, :, 0], lab_ref[:, :, 1], lab_ref[:, :, 2]
    C = np.hypot(a, b)
    H = (np.degrees(np.arctan2(b, a)) + 360) % 360
    cats = {
        "neutral": C < 8,
        "skin": (H > 12) & (H < 55) & (L > 25) & (L < 75) & (C > 5),
        "green": (H > 95) & (H < 175) & (C > 8),
        "blue_sky": (H > 195) & (H < 275) & (L > 45) & (C > 5),
        "red": ((H < 35) | (H > 330)) & (L > 18) & (L < 72) & (C > 12),
    }

    # Stage B: gain -> Rec2020 -> sigmoid -> back to ProPhoto
    gain = 2.0 ** 0.7
    flat = lin.reshape(-1, 3) * gain
    r2020 = flat @ bs.M_PRO_TO_REC2020_LIN.T
    sig = bs._sigmoid_apply(r2020)
    stage_b = (sig @ np.linalg.inv(bs.M_PRO_TO_REC2020_LIN).T).reshape(h, w, 3)

    # Stage C: direct Hald (bastibe entry)
    entry = find_entry(args.slot)
    hald_grid = bs.load_hald_grid(bs.fetch_hald(entry["hald"]))
    lin_srgb_b = np.clip(sig @ bs.M_REC2020_TO_SRGB_LIN.T, 0, None)
    enc_b = bs.srgb_encode(lin_srgb_b)
    out_enc = bs.sample_hald(hald_grid, enc_b)
    stage_c = np.clip(bs.srgb_decode(np.clip(out_enc, 0, None)) @ bs.M_SRGB_TO_PRO_LIN.T, 0, None).reshape(h, w, 3)

    # Stage D: baked grid (runtime-equivalent)
    ref_lum = 0.18
    sb = (Path(args.pack) / "sim.bin").read_bytes()
    res = int(np.frombuffer(sb[12:16], dtype="<u4")[0])
    f = np.frombuffer(sb[20:20 + 96 * 4], dtype="<f4")
    grid = np.fromfile(Path(args.pack) / "sim_lut.f16", dtype="<f2").reshape(res, res, res, 3).astype(np.float64)
    lr = np.log2(np.maximum(lin / ref_lum, 1e-10))
    u = np.clip((lr - f[0]) / (f[1] - f[0]), 0, 1)
    stage_d = tetra_sample(grid, u.reshape(-1, 3)).reshape(h, w, 3)

    stages = {"A decode": lin, "B +sigmoid": stage_b, "C directLUT": stage_c, "D grid": stage_d}
    print(f"cast audit: slot={args.slot} frame={w}x{h} (refLum={ref_lum})")
    print("stage        category    n        dL     da     db    dE")
    for sname, arr in stages.items():
        lab = to_lab(arr)
        de = colour.delta_E(lab, lab_ref, method="CIE 2000")
        dlab = lab - lab_ref
        for cname, m in cats.items():
            if m.sum() > 50:
                print(f"{sname:12s} {cname:10s} {int(m.sum()):7d} {dlab[:,:,0][m].mean():+6.2f} {dlab[:,:,1][m].mean():+6.2f} {dlab[:,:,2][m].mean():+6.2f} {de[m].mean():6.2f}")
        print(f"{sname:12s} {'ALL':10s} {int(lab_ref.shape[0]*lab_ref.shape[1]):7d} {dlab[:,:,0].mean():+6.2f} {dlab[:,:,1].mean():+6.2f} {dlab[:,:,2].mean():+6.2f} {de.mean():6.2f}")

    # Synthetic neutral ramp through B/C/D (cast introduced by curve/LUT alone)
    evs = np.linspace(-6, 4, 21)
    ramp = np.stack([ref_lum * np.power(2.0, evs)] * 3, axis=1)
    r2020r = (ramp * gain) @ bs.M_PRO_TO_REC2020_LIN.T
    sigr = bs._sigmoid_apply(r2020r)
    stage_br = sigr @ np.linalg.inv(bs.M_PRO_TO_REC2020_LIN).T
    enc_r = bs.srgb_encode(np.clip(sigr @ bs.M_REC2020_TO_SRGB_LIN.T, 0, None))
    stage_cr = np.clip(bs.srgb_decode(np.clip(bs.sample_hald(hald_grid, enc_r), 0, None)) @ bs.M_SRGB_TO_PRO_LIN.T, 0, None)
    ur = np.clip((np.log2(np.maximum(ramp / ref_lum, 1e-10)) - f[0]) / (f[1] - f[0]), 0, 1)
    stage_dr = tetra_sample(grid, ur)
    print("\nsynthetic neutral ramp (input a=b=0): mean a/b per stage over ramp")
    for nm, arr in [("B sigmoid", stage_br), ("C directLUT", stage_cr), ("D grid", stage_dr)]:
        lab = to_lab(arr.reshape(-1, 1, 3)).reshape(-1, 3)
        print(f"  {nm:12s} mean_a={lab[:,1].mean():+.3f} mean_b={lab[:,2].mean():+.3f} "
              f"max|a|={np.abs(lab[:,1]).max():.3f} max|b|={np.abs(lab[:,2]).max():.3f}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
