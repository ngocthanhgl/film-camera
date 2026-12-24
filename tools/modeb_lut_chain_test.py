#!/usr/bin/env python3
"""T1 chain test: baked log-grid (res33/res65) vs direct continuous chain.

Direct chain = bake_sim.eval_model on the test colours themselves (sigmoid
pre-render + Hald, no grid). Baked chain = runtime-equivalent sampling:
log2 encode vs refLum, soft shoulder above u=0.9, tetrahedral grid sample
(validate.tetra_sample). Pass criterion (Claude T1): mean dE2000 < 2 proves
the bake/runtime chain only, NOT the Fuji match (see T8).

Usage: python3 tools/modeb_lut_chain_test.py [--slot fujifilm_provia_100f]
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "bake"))
sys.path.insert(0, str(ROOT / "bake"))  # validate import below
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


def runtime_sample(grid: np.ndarray, lin_rgb: np.ndarray, ref_lum: float,
                   log_min: float, log_max: float) -> np.ndarray:
    """Engine-equivalent: log2 encode + soft shoulder + tetra (validate)."""
    x = np.asarray(lin_rgb, dtype=np.float64).reshape(-1, 3)
    lr = np.log2(np.maximum(x / ref_lum, 1e-10))
    log_range = log_max - log_min
    u = (lr - log_min) / log_range
    us = np.where(u > 0.9, 0.9 + 0.1 * (1 - np.exp(-(u - 0.9) / 0.1)), u)
    return tetra_sample(grid, np.clip(us, 0, 1)).reshape(np.asarray(lin_rgb).shape)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--slot", default="fujifilm_provia_100f")
    args = ap.parse_args()

    entry = find_entry(args.slot)
    P = bs.build_params(entry, args.slot)
    ref_lum = bs.REF

    # test colours: grey ramp ev -6..+4 + sRGB patches -> linear ProPhoto
    greys = ref_lum * np.power(2.0, np.linspace(-6, 4, 21))
    grey_rgb = np.stack([greys] * 3, axis=1)
    srgb_patches = np.array([
        [0.83, 0.17, 0.12], [0.15, 0.45, 0.15], [0.12, 0.25, 0.70], [0.85, 0.65, 0.15],
        [0.55, 0.30, 0.45], [0.90, 0.75, 0.60], [0.70, 0.52, 0.42], [0.35, 0.55, 0.65],
        [0.95, 0.90, 0.80], [0.25, 0.35, 0.20], [0.60, 0.20, 0.20], [0.20, 0.30, 0.55],
        [0.98, 0.97, 0.95], [0.10, 0.10, 0.12], [0.45, 0.60, 0.85], [0.75, 0.35, 0.10],
    ])
    patch_lin_srgb = bs.srgb_decode(srgb_patches)
    patch_pro = patch_lin_srgb @ bs.M_SRGB_TO_PRO_LIN.T
    test_rgb = np.concatenate([grey_rgb, patch_pro], axis=0)

    direct = bs.eval_model(test_rgb.copy(), P)

    import colour
    d50 = np.array([0.3457, 0.3585])

    def de00(a_lin_pro, b_lin_pro):
        xa = colour.RGB_to_XYZ(np.clip(a_lin_pro, 0, None), colourspace="ProPhoto RGB",
                               illuminant=d50, apply_cctf_encoding=False)
        xb = colour.RGB_to_XYZ(np.clip(b_lin_pro, 0, None), colourspace="ProPhoto RGB",
                               illuminant=d50, apply_cctf_encoding=False)
        la = colour.XYZ_to_Lab(xa, illuminant=d50)
        lb = colour.XYZ_to_Lab(xb, illuminant=d50)
        return colour.delta_E(la, lb, method="CIE 2000")

    for res in (33, 65):
        u = np.linspace(0, 1, res)
        logv = bs.LOG_MIN + u * (bs.LOG_MAX - bs.LOG_MIN)
        lin_axis = bs.REF * np.power(2.0, logv)
        rr, gg, bb = np.meshgrid(lin_axis, lin_axis, lin_axis, indexing="ij")
        grid_in = np.stack([rr.ravel(), gg.ravel(), bb.ravel()], axis=1)
        grid = bs.eval_model(grid_in, P).reshape(res, res, res, 3)
        sampled = runtime_sample(grid, test_rgb, ref_lum, bs.LOG_MIN, bs.LOG_MAX)
        de = de00(sampled, direct)
        print(f"res={res}: dE00 mean={de.mean():.3f} p50={np.percentile(de,50):.3f} "
              f"p95={np.percentile(de,95):.3f} max={de.max():.3f} "
              f"(grey mean={de[:21].mean():.3f}, patches mean={de[21:].mean():.3f})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
