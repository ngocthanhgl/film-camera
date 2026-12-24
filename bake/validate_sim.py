#!/usr/bin/env python3
"""Validate baked digital-sim packs vs the parametric source model.

Checks per sim (design section 5): tetra-LUT parity vs parametric model
(DeltaE00 mean/max in Lab), gray-axis monotonicity, +/-2EV push robustness
(no explosions/NaN), f16 banding (max |LUT-model| on ramps), and held-out
patch deltas (skin/foliage/sky authored linear values -- PROVISIONAL
targets: no Fuji body exists for ground truth; patch deltas here measure
LUT approximation error and character-vs-identity, not Fuji accuracy).

Usage: python3 bake/validate_sim.py [--packs <root>] [--quick] [--only <profileId>]
"""
from __future__ import annotations

import argparse
import json
import math
import struct
import sys
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "bake"))
import bake_sim  # noqa: E402


def load_lut(path: Path, res: int) -> np.ndarray:
    raw = path.read_bytes()
    arr = np.frombuffer(raw, dtype="<f2").astype(np.float64)
    assert arr.size == res * res * res * 3, (path, arr.size)
    return arr.reshape(res, res, res, 3)


def tetra_sample(tab: np.ndarray, coords: np.ndarray) -> np.ndarray:
    """Vectorized mirror of engine.cpp tetraSampleChannel (res from tab)."""
    res = tab.shape[0]
    co = np.clip(coords, 0.0, 1.0) * (res - 1)
    base = np.minimum(np.floor(co).astype(int), res - 2)
    frac = co - base  # C++ tetra: frac from CLAMPED base (top face u=1 -> node res-1)
    # clamp base>=0 (coords clipped so co>=0)
    order = np.argsort(-frac, axis=1)  # descending fractions per row
    out = np.empty((coords.shape[0], 3))
    for perm in [(0, 1, 2), (0, 2, 1), (1, 0, 2), (1, 2, 0), (2, 0, 1), (2, 1, 0)]:
        m = np.all(order == np.array(perm)[None, :], axis=1)
        if not m.any():
            continue
        idx = np.where(m)[0]
        b = base[idx]
        f = frac[idx]
        fa = f[:, perm[0]]
        fb = f[:, perm[1]]
        fc = f[:, perm[2]]

        def corner(off):
            ii = b[:, 0] + off[0]
            jj = b[:, 1] + off[1]
            kk = b[:, 2] + off[2]
            return tab[ii, jj, kk]

        def off_for(axes):
            o = [0, 0, 0]
            for a in axes:
                o[a] = 1
            return o

        c000 = corner((0, 0, 0))
        ca = corner(off_for([perm[0]]))
        cb = corner(off_for([perm[0], perm[1]]))
        c111 = corner((1, 1, 1))
        out[idx] = c000 + (fa - fb)[:, None] * (ca - c000) + (fb - fc)[:, None] * (cb - c000) + fc[:, None] * (c111 - c000)
    return out


# --- Lab (D50) from linear ProPhoto + CIEDE2000 ---
_PP_PRIM = [(0.7347, 0.2653), (0.1596, 0.8404), (0.0366, 0.0001)]


def _rgb2xyz(prim, white):
    P = np.array([[c[0] / c[1], 1.0, (1 - c[0] - c[1]) / c[1]] for c in prim]).T
    W = np.array([white[0] / white[1], 1.0, (1 - white[0] - white[1]) / white[1]])
    S = np.linalg.solve(P, W)
    return P * S[None, :]


PP2XYZ = _rgb2xyz(_PP_PRIM, (0.3457, 0.3585))


def to_lab(rgb_lin: np.ndarray) -> np.ndarray:
    xyz = rgb_lin @ PP2XYZ.T
    white = np.array([0.3457 / 0.3585, 1.0, (1 - 0.3457 - 0.3585) / 0.3585])
    t = xyz / white

    def f(tt):
        return np.where(tt > 0.008856, np.cbrt(tt), 7.787 * tt + 16.0 / 116.0)

    ft = f(np.clip(t, 0, None))
    return np.stack([116 * ft[:, 1] - 16, 500 * (ft[:, 0] - ft[:, 1]), 200 * (ft[:, 1] - ft[:, 2])], axis=1)


def delta_e00(lab1: np.ndarray, lab2: np.ndarray) -> np.ndarray:
    L1, a1, b1 = lab1[:, 0], lab1[:, 1], lab1[:, 2]
    L2, a2, b2 = lab2[:, 0], lab2[:, 1], lab2[:, 2]
    C1 = np.hypot(a1, b1)
    C2 = np.hypot(a2, b2)
    Cbar = (C1 + C2) / 2
    G = 0.5 * (1 - np.sqrt(Cbar ** 7 / (Cbar ** 7 + 25 ** 7 + 1e-18)))
    a1p = a1 * (1 + G)
    a2p = a2 * (1 + G)
    C1p = np.hypot(a1p, b1)
    C2p = np.hypot(a2p, b2)

    def hp(ap, b):
        h = np.degrees(np.arctan2(b, ap)) % 360
        return np.where((ap == 0) & (b == 0), 0.0, h)

    h1p, h2p = hp(a1p, b1), hp(a2p, b2)
    dLp = L2 - L1
    dCp = C2p - C1p
    dhp = h2p - h1p
    dhp = np.where((C1p * C2p) == 0, 0.0, np.where(dhp > 180, dhp - 360, np.where(dhp < -180, dhp + 360, dhp)))
    dHp = 2 * np.sqrt(C1p * C2p) * np.sin(np.radians(dhp / 2))
    Lbar = (L1 + L2) / 2
    Cbarp = (C1p + C2p) / 2
    hbar = np.where(np.abs(h1p - h2p) > 180,
                    np.where(h1p + h2p < 360, (h1p + h2p + 360) / 2, (h1p + h2p - 360) / 2),
                    (h1p + h2p) / 2)
    hbar = np.where((C1p * C2p) == 0, h1p + h2p, hbar)
    T = 1 - 0.17 * np.cos(np.radians(hbar - 30)) + 0.24 * np.cos(np.radians(2 * hbar)) \
        + 0.32 * np.cos(np.radians(3 * hbar + 6)) - 0.20 * np.cos(np.radians(4 * hbar - 63))
    dtheta = 30 * np.exp(-((hbar - 275) / 25) ** 2)
    Rc = 2 * np.sqrt(Cbarp ** 7 / (Cbarp ** 7 + 25 ** 7 + 1e-18))
    Sl = 1 + (0.015 * (Lbar - 50) ** 2) / np.sqrt(20 + (Lbar - 50) ** 2)
    Sc = 1 + 0.045 * Cbarp
    Sh = 1 + 0.015 * Cbarp * T
    Rt = -np.sin(np.radians(2 * dtheta)) * Rc
    return np.sqrt((dLp / Sl) ** 2 + (dCp / Sc) ** 2 + (dHp / Sh) ** 2 + Rt * (dCp / Sc) * (dHp / Sh))


PATCHES = {
    "skin_light": [0.52, 0.34, 0.24],
    "skin_mid": [0.38, 0.24, 0.16],
    "skin_deep": [0.16, 0.09, 0.06],
    "foliage": [0.06, 0.22, 0.05],
    "sky": [0.20, 0.35, 0.62],
    "red_post": [0.55, 0.08, 0.06],
    "neutral_18": [0.18, 0.18, 0.18],
}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--packs", default=str(ROOT / "app/src/main/assets/packs_sim"))
    ap.add_argument("--quick", action="store_true")
    ap.add_argument("--only", default=None)
    args = ap.parse_args()
    sources = json.loads((ROOT / "bake/sim_sources.json").read_text(encoding="utf-8"))
    packs_root = Path(args.packs)
    rng = np.random.default_rng(7)
    overall_fail = 0
    for pid, entry in sorted(sources.items()):
        if pid.startswith("_"):
            continue
        if args.only and pid != args.only:
            continue
        d = packs_root / pid
        P = bake_sim.build_params(entry, pid)
        _lp = d / "sim_lut.f16"
        _res = int(round((_lp.stat().st_size // 2 // 3) ** (1.0 / 3.0)))  # per-slot res (beta.74: 64 for gold)
        lut = load_lut(_lp, _res)
        # parity samples: random log-uniform points in-range
        n = 800 if args.quick else 4000
        u = rng.random((n, 3))
        lin = bake_sim.REF * np.power(2.0, bake_sim.LOG_MIN + u * (bake_sim.LOG_MAX - bake_sim.LOG_MIN))
        ref = bake_sim.eval_model(lin, P)
        got = tetra_sample(lut, u)
        de = delta_e00(to_lab(ref), to_lab(got))
        # gray monotonicity
        lv = np.linspace(-7, 7, 281)
        gray = np.repeat((bake_sim.REF * np.power(2.0, lv))[:, None], 3, axis=1)
        gout = tetra_sample(lut, np.clip((lv - bake_sim.LOG_MIN) / (bake_sim.LOG_MAX - bake_sim.LOG_MIN), 0, 1)[:, None].repeat(3, axis=1))
        mono_viol = int(np.sum(np.diff(gout, axis=0) < -1e-6))
        # +-2EV push robustness
        push_ok = True
        for stops in (-2.0, 2.0):
            shifted = lin * (2.0 ** stops)
            o = bake_sim.eval_model(shifted, P)
            if not np.all(np.isfinite(o)) or float(np.max(o)) > 2.0:
                push_ok = False
        # banding: gradient ramp max |LUT-model|
        ramp_u = np.linspace(0, 1, 257)
        ramp_lin = bake_sim.REF * np.power(2.0, bake_sim.LOG_MIN + ramp_u * (bake_sim.LOG_MAX - bake_sim.LOG_MIN))
        ramp = np.stack([ramp_lin, ramp_lin * 0.7, ramp_lin * 0.45], axis=1)
        ramp_ref = bake_sim.eval_model(ramp, P)
        ramp_u3 = np.stack([ramp_u, np.clip(ramp_u * 0.97, 0, 1), np.clip(ramp_u * 0.94, 0, 1)], axis=1)
        # note: LUT coords for ramp channels use their own log positions
        ramp_u3 = (np.log2(np.maximum(ramp, 1e-10) / bake_sim.REF) - bake_sim.LOG_MIN) / (bake_sim.LOG_MAX - bake_sim.LOG_MIN)
        ramp_got = tetra_sample(lut, np.clip(ramp_u3, 0, 1))
        band = float(np.max(np.abs(ramp_got - ramp_ref)))
        # held-out patches: LUT parity dE + character delta vs identity
        patch_lin = np.array(list(PATCHES.values()), dtype=np.float64)
        patch_u = np.clip((np.log2(np.maximum(patch_lin, 1e-10) / bake_sim.REF) - bake_sim.LOG_MIN)
                          / (bake_sim.LOG_MAX - bake_sim.LOG_MIN), 0, 1)
        patch_ref = bake_sim.eval_model(patch_lin, P)
        patch_got = tetra_sample(lut, patch_u)
        patch_de = delta_e00(to_lab(patch_ref), to_lab(patch_got))
        char_de = delta_e00(to_lab(patch_lin), to_lab(patch_ref))
        status = "OK" if (float(np.mean(de)) < 4.0 and mono_viol == 0 and push_ok) else "CHECK"
        if status != "OK":
            overall_fail = 1
        print(f"{pid:24s} {'TUNED' if entry['tuned'] else 'prov '} dEmean={float(np.mean(de)):.3f} dEmax={float(np.max(de)):.3f} "
              f"monoViol={mono_viol} pushOK={push_ok} bandMax={band:.5f} patchDEmax={float(np.max(patch_de)):.3f} "
              f"charDE(skin/foliage/sky)={char_de[1]:.1f}/{char_de[3]:.1f}/{char_de[4]:.1f} [{status}]")
    print("validate_sim:", "FAIL" if overall_fail else "PASS (all within gates; patch targets provisional — no Fuji body)")
    return overall_fail


if __name__ == "__main__":
    raise SystemExit(main())
