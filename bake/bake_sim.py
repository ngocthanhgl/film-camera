#!/usr/bin/env python3
"""Bake digital-simulation (Mode B) packs from ONLINE preset sources.

Sources (all license-clean, values extracted into bake/sim_sources.json):
  - peva3/EmulsionPresets (MIT, https://github.com/peva3/EmulsionPresets,
    pinned commit 4312c978a3331ed69f87fd47c98a9c2a3caa2d26): Lightroom XMP
    preset slider values + tone curves per named film stock.
  - Cross-check only (not baked): GLTR87 RawTherapee Fuji-inspired pp3
    presets (Unlicense) for Classic Chrome / Velvia character; pp3 curve
    encoding is ambiguous, so its values are consulted, not transcribed.
  - beta.62: t3mujinpack HaldCLUTs (MIT, Joao Almeida; pinned commit in
    HALD_PIN below) bake the COLOR CORE of 12 slots (incl. Kodak Gold 200)
    from published files fetched+sha256-verified at bake time (never
    shipped). See sim_sources.json "_beta62_sources" for the full research
    record (official Fuji .cube = user-import only, rejected sources,
    Gold 200 recipe cross-check).
  - beta.65: Hald sampling is DOMAIN-CORRECT (ProPhoto->sRGB matrix chain in
    eval_model; the beta.62 componentwise encode twisted saturated blues
    mauve on negative styles -- sunny_dng evidence, root cause in VERIFY).
    Slide slots re-baked through the same correct conversion (their R
    channel was clipping to 0 under the old routing).
Rejected sources (see PROVENANCE.txt emitted per pack + docs/VERIFY.md
beta.61 entry): official Fuji .cube LUTs (private use), Dehancer/
FilmConvert exports (no redistribution), CC-BY-SA HaldCLUT collection,
GPL darktable LUTs (app is GPLv3 so compatible in principle, but MIT/PD
sources covered every slot -- GPL assets not shipped).

Conversion (documented approximation, per design v2 section 5; corrected
beta.62 for the device-reported wash -- see BASE_LIFT_STOPS/fade comments):
  Source presets are DISPLAY-referred (Lightroom sliders/curves). They are
  NOT shipped raw. Each source's values are converted into our parametric
  model (per-channel log-domain tone splines + neutral-pinned 3x3 matrix +
  luminance-banded hue/saturation/luminance twists), which is then sampled
  onto the log2 grid (33^3) -> sim_lut.f16. Runtime Mode B does log2 encode
  -> one tetra LUT -> parametric post (split/veil/BW/grain/glow are
  runtime, sidecar-driven; fade defaults 0 since beta.62). Slider->parameter
  formulas are documented in build_params() below; everything not in the
  source XMP (glow base, band shrink factors, grain-size mapping) is a
  bake-authored constant, flagged as such in scalars.json/PROVENANCE.txt.
  No Spektrafilm pack data is used anywhere in this pipeline (separate
  runtime, separate assets).

Outputs per slot (assets/packs_sim/<profileId>/):
  sim_lut.f16  33^3 float16 LE, index ((r*33)+g)*33+b, linear ProPhoto out
  sim.bin      FCSIM1 sidecar (header 20B + float32[96]; layout in pack.h)
  scalars.json full parametric source params (provenance/debugging)
  PROVENANCE.txt sources used / deliberately not consulted, conversion note
  pack.sha256  sha256(sim_lut.f16 || sim.bin) hex
Also emits ../app/src/main/java/com/filmcamera/domain/DigitalSimDefaults.kt
unless --assets-only (CI regenerates assets only; the Kotlin table is the
committed single source for Mode B grain defaults).

Usage: python3 bake/bake_sim.py [--assets-only] [--only <profileId>]
       [--out <packs_sim root>] [--no-kotlin]
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import struct
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parent.parent
REF = 0.18
LOG_MIN, LOG_MAX = -7.0, 7.0
LUT_RES = 33
KNOTS_X = np.array([-7, -5, -3.5, -2.5, -1.5, -0.75, 0, 0.75, 1.5, 2.5, 3.5, 5, 7], dtype=np.float64)

# sim.bin float32[96] layout (must match pack.h SimPack loader exactly):
#  0 logMin, 1 logMax, 2 refLum, 3 anchorEv, 4 glowBase, 5 glowSigmaUm,
#  6 glowKnee, 7 glowTailW, 8 grainAmount, 9 grainSizePx, 10 grainChromaRatio,
#  11 fadeAmount, 12..14 fadeColor, 15..17 splitLo, 18..20 splitHi,
#  21 splitAmount, 22 unsharpSigmaPx, 23 unsharpAmount, 24 bwM, 25 bwQ,
#  26 bwEnabled, 27 defaultScannerBlurUm, 28 defaultVeil, 29 shoulderStart

RANGES = ["Red", "Orange", "Yellow", "Green", "Aqua", "Blue", "Purple", "Magenta"]
RANGE_DEG = [0, 30, 60, 120, 180, 240, 270, 300]
SAT_BAND_SCALE = [0.55, 1.0, 0.85]
LUM_BAND_SCALE_SAT = [0.7, 1.0, 0.85]
LUM_BAND_SCALE_LUM = [0.7, 1.0, 0.85]

# Authored (non-source) glow bases per archetype group (linear amt at slider 1).
GLOW_BY_GROUP = {
    "portrait": 0.008, "neutral": 0.006, "consumer": 0.015,
    "vivid": 0.006, "cinema": 0.012, "bleach": 0.004,
}
SLOT_GROUP = {
    "kodak_portra_400": "portrait", "kodak_portra_160": "portrait",
    "kodak_portra_800": "portrait", "fujifilm_pro_400h": "portrait",
    "kodak_ektachrome_100": "neutral", "kodak_ektar_100": "neutral",
    "kodak_gold_200": "consumer", "kodak_ultramax_400": "consumer",
    "fujifilm_c200": "consumer", "fujifilm_xtra_400": "consumer",
    "fujifilm_provia_100f": "neutral", "fujifilm_velvia_100": "vivid",
    "kodak_kodachrome_64": "vivid", "kodak_vision3_50d": "cinema",
    "kodak_vision3_250d": "cinema", "kodak_vision3_200t": "cinema",
    "kodak_vision3_500t": "cinema", "kodak_verita_200d": "bleach",
}


def srgb_encode(lin: np.ndarray) -> np.ndarray:
    lin = np.clip(lin, 0.0, None)
    return np.where(lin <= 0.0031308, lin * 12.92, 1.055 * np.power(lin, 1.0 / 2.4) - 0.055)


def srgb_decode(enc: np.ndarray) -> np.ndarray:
    enc = np.clip(enc, 0.0, None)
    return np.where(enc <= 0.04045, enc / 12.92, np.power((enc + 0.055) / 1.055, 2.4))


# --- beta.82 T1: darktable sigmoid pre-render for bastibe measured LUTs ---
# Bastibe LUTs were fit source=darktable sigmoid renders (scene-referred
# default pipe: sigmoid per-channel, contrast 1.5, skew 0, hue preservation
# 50% per panel README usage; darktable 4.8-tested) -> target=Fuji JPEGs.
# Feeding linear->sRGB-enc directly (pre-T1 bake) mismatched the training
# domain. Implemented here from the published sigmoid math (generalized
# log-logistic fit via _compute_curve relations + per-channel curve +
# _preserve_hue_and_energy blend; darktable GPL-3.0, repo is GPL-3.0):
# constants contrast=1.5, skew=0.0, white target=1.0, black target=0.000152
# (0.0152% slider), MIDDLE_GREY=0.1845, hue preservation=0.5.
_SIG_MG = 0.1845


def _sig_params(contrast=1.5, skew=0.0, white=1.0, black=0.000152):
    def g(v, mag, pexp, fog, fpow, ppow):
        fr = np.power(np.clip(fog + v, 1e-12, None), fpow)
        return mag * np.power(fr / (pexp + fr), ppow)

    delta = 1e-6
    ref_pexp = np.power(_SIG_MG, contrast) * ((1.0 / _SIG_MG) - 1.0)
    ref_slope = (g(_SIG_MG + delta, 1.0, ref_pexp, 0.0, contrast, 1.0)
                 - g(_SIG_MG - delta, 1.0, ref_pexp, 0.0, contrast, 1.0)) / (2 * delta)
    paper_power = 5.0 ** (-skew)
    wgr = (white / _SIG_MG) ** (1.0 / paper_power) - 1.0
    temp_pexp = _SIG_MG * wgr
    temp_slope = (g(_SIG_MG + delta, white, temp_pexp, 0.0, 1.0, paper_power)
                  - g(_SIG_MG - delta, white, temp_pexp, 0.0, 1.0, paper_power)) / (2 * delta)
    film_power = ref_slope / temp_slope
    wbr = (black / white) ** (-1.0 / paper_power) - 1.0
    film_fog = (_SIG_MG * wgr ** (1.0 / film_power)
                / (wbr ** (1.0 / film_power) - wgr ** (1.0 / film_power)))
    paper_exp = (film_fog + _SIG_MG) ** film_power * wgr
    return film_fog, film_power, paper_exp, paper_power, white


def _sigmoid_apply(lin: np.ndarray, hue_pres: float = 0.5) -> np.ndarray:
    """Darktable sigmoid per-channel + hue preservation (own implementation
    from the published math). Input: (...,3) linear Rec2020 working pixels."""
    fog, fpow, pexp, ppow, white = _sig_params()
    x = np.asarray(lin, dtype=np.float64).reshape(-1, 3)
    # _desaturate_negative_values equivalent
    avg = np.maximum(x.mean(axis=1), 0.0)
    mn = x.min(axis=1)
    sat = np.ones_like(avg)
    valid = (mn < 0) & (avg > 0)
    sat[valid] = np.clip(-avg[valid] / (mn[valid] - avg[valid]), 0.0, 1.0)
    sat[(mn < 0) & (avg <= 0)] = 0.0
    x = avg[:, None] + sat[:, None] * (x - avg[:, None])
    x = np.clip(x, 0.0, None)
    fr = np.power(fog + x, fpow)
    per = white * np.power(fr / (pexp + fr), ppow)
    if hue_pres <= 0.0:
        return per.reshape(np.asarray(lin).shape)
    # _preserve_hue_and_energy (vectorized)
    order = np.argsort(-x, axis=1)  # max, mid, min indices per pixel
    n = x.shape[0]
    rows = np.arange(n)
    in_max = x[rows, order[:, 0]]; in_mid = x[rows, order[:, 1]]; in_min = x[rows, order[:, 2]]
    pc_max = per[rows, order[:, 0]]; pc_mid = per[rows, order[:, 1]]; pc_min = per[rows, order[:, 2]]
    chroma = in_max - in_min
    midscale = np.where(chroma != 0, (in_mid - in_min) / np.where(chroma == 0, 1, chroma), 0.0)
    full_corr = pc_min + (pc_max - pc_min) * midscale
    naive_mid = (1 - hue_pres) * pc_mid + hue_pres * full_corr
    e_per = pc_min + pc_mid + pc_max
    e_naive = pc_min + naive_mid + pc_max
    denom = in_min + in_mid
    blend = np.where(denom != 0, 2.0 * in_min / np.where(denom == 0, 1, denom), 0.0)
    e_target = blend * e_per + (1 - blend) * e_naive
    hp = hue_pres
    lo_case = naive_mid <= pc_mid
    corr_mid_lo = ((1 - hp) * pc_mid + hp * (midscale * pc_max + (1 - midscale) * (e_target - pc_max))) / (1 + hp * (1 - midscale))
    corr_mid_hi = ((1 - hp) * pc_mid + hp * (pc_min * (1 - midscale) + midscale * (e_target - pc_min))) / (1 + hp * midscale)
    corr_mid = np.where(lo_case, corr_mid_lo, corr_mid_hi)
    out_min = np.where(lo_case, e_target - pc_max - corr_mid, pc_min)
    out_max = np.where(lo_case, pc_max, e_target - pc_min - corr_mid)
    out = np.empty_like(per)
    out[rows, order[:, 0]] = out_max
    out[rows, order[:, 1]] = corr_mid
    out[rows, order[:, 2]] = out_min
    return out.reshape(np.asarray(lin).shape)


# --- beta.62: real published HaldCLUT core (t3mujinpack, MIT) ---
# Slots whose sim_sources entry carries a "hald" object bake their COLOR CORE
# from that published HaldCLUT PNG (display-referred sRGB-encoded in/out,
# 1728x1728 px = 144^3 grid, pixel order R fastest then G then B -- verified
# against the repo's Hald_CLUT_Identity.tif, max identity error 0.0036).
# The PNG is FETCHED at bake time from the pinned commit, sha256-verified
# against sim_sources.json, and never committed/shipped: only the sampled
# log-grid derivative (sim_lut.f16) + sidecar ship. Domain conversion
# (documented): linear grid value -> sRGB encode (clip 0..1) -> trilinear
# Hald sample -> sRGB decode -> linear LUT node. Sidecar params (glow/fade/
# split/grain/anchor) remain the beta.61 peva3-derived values.
HALD_PIN = "0b421f3e25209ed78253d1724a29cc6255c5e7fe"


def _hald_cache_dir() -> Path:
    env = os.environ.get("FILMCAMERA_HALD_CACHE")
    d = Path(env) if env else Path(tempfile.gettempdir()) / "filmcamera_t3mujin_halds"
    d.mkdir(parents=True, exist_ok=True)
    return d


def fetch_hald(hald: dict) -> Path:
    name = hald["file"]
    dest = _hald_cache_dir() / f"{hashlib.sha256(name.encode()).hexdigest()[:12]}-{name}"
    want = hald["sha256"].lower()

    def ok(p: Path) -> bool:
        return p.exists() and hashlib.sha256(p.read_bytes()).hexdigest() == want

    if ok(dest):
        return dest
    url = hald["url"]
    last_err = None
    for attempt in range(5):
        try:
            data = urllib.request.urlopen(url, timeout=180).read()
            break
        except urllib.error.HTTPError as e:
            last_err = e
            if e.code not in (429, 500, 502, 503) or attempt == 4:
                raise
            delay = float(e.headers.get("Retry-After", 0) or 0) or (2.0 ** attempt)
            print(f"fetch {name}: HTTP {e.code}, retry in {delay:.0f}s")
            time.sleep(delay)
        except urllib.error.URLError as e:
            last_err = e
            if attempt == 4:
                raise
            print(f"fetch {name}: {e}, retry in {2.0 ** attempt:.0f}s")
            time.sleep(2.0 ** attempt)
    else:
        raise last_err
    got = hashlib.sha256(data).hexdigest()
    if got != want:
        raise RuntimeError(f"HaldCLUT sha256 mismatch for {name}: got {got}, want {want} ({url})")
    tmp = dest.with_suffix(".part")
    tmp.write_bytes(data)
    tmp.replace(dest)
    return dest


def load_hald_grid(path: Path) -> np.ndarray:
    from PIL import Image

    a = np.array(Image.open(path).convert("RGB")).astype(np.float64) / 255.0
    px = a.reshape(-1, 3)
    n = int(round(px.shape[0] ** (1.0 / 3.0)))
    if n ** 3 != px.shape[0]:
        raise RuntimeError(f"HaldCLUT {path} pixel count {px.shape[0]} is not a cube")
    # file order: R fastest, then G, then B -> axes (B, G, R)
    return px.reshape(n, n, n, 3)


def sample_hald(grid: np.ndarray, enc_rgb: np.ndarray) -> np.ndarray:
    """Trilinear sample of a Hald grid (B,G,R axes) at encoded coords (...,3) RGB."""
    n = grid.shape[0]
    rgb = np.asarray(enc_rgb, dtype=np.float64).reshape(-1, 3)
    co = np.clip(rgb, 0.0, 1.0) * (n - 1)
    base = np.minimum(np.floor(co).astype(int), n - 2)
    f = co - base
    r0, g0, b0 = base[:, 0], base[:, 1], base[:, 2]
    tr, tg, tb = f[:, 0], f[:, 1], f[:, 2]
    out = np.zeros_like(rgb)
    for dr in (0, 1):
        wr = tr if dr else 1 - tr
        for dg in (0, 1):
            wg = tg if dg else 1 - tg
            for db in (0, 1):
                wb = tb if db else 1 - tb
                out += (wr * wg * wb)[:, None] * grid[b0 + db, g0 + dg, r0 + dr]
    return out.reshape(np.asarray(enc_rgb).shape)


# --- post-beta.83 local: PoLUT .cube color core (GPL-3.0) ---
# Slots whose entry carries "polutCube" bake their COLOR CORE from a PoLUT
# cascade .cube (scene-linear Adobe RGB encoded in/out, gamma 2.19921875;
# datasheet-digitized negative+paper cascade), mirror of the Hald branch:
# fetched pinned + sha256-verified at bake, sampled onto the log2 grid,
# never shipped. Domain conversion per node: linear ProPhoto -> linear
# Adobe RGB (clip >=0; Adobe encode clamps at linear 1.0 = the cube domain
# ceiling) -> Adobe encode -> trilinear cube -> Adobe decode -> linear
# ProPhoto. coreType stays 0 (scene-referred cascade, NOT the bastibe
# darktable-training domain: no sigmoid pre-chain).
def load_cube_grid(path: Path) -> np.ndarray:
    size = None
    rows = []
    for ln in Path(path).read_text().splitlines():
        t = ln.strip()
        if t.startswith("LUT_3D_SIZE"):
            size = int(t.split()[1])
        elif t and not t.startswith("#") and not t.startswith(("TITLE", "DOMAIN_MIN", "DOMAIN_MAX")):
            v = [float(x) for x in t.split()]
            if len(v) == 3:
                rows.append(v)
    if size is None or len(rows) != size ** 3:
        raise RuntimeError(f".cube {path}: expected LUT_3D_SIZE^3 rows, got size={size} rows={len(rows)}")
    a = np.asarray(rows, dtype=np.float64)
    if not np.isfinite(a).all():
        raise RuntimeError(f".cube {path}: non-finite values")
    # file order: R fastest, then G, then B -> axes (B, G, R), as load_hald_grid
    return a.reshape(size, size, size, 3)


def smoothstep(a: float, b: float, x: np.ndarray) -> np.ndarray:
    t = np.clip((x - a) / (b - a), 0.0, 1.0)
    return t * t * (3 - 2 * t)


def slider_spline_knots(A: dict) -> np.ndarray:
    """Slider-derived shared log-domain spline knots (documented mapping)."""
    mid_slope = 1.0 + A.get("Contrast2012", 0.0) / 100.0 * 0.35
    shoulder_slope = float(np.clip(1.0 + A.get("Highlights2012", 0.0) / 150.0, 0.25, 1.10))
    white_off = math.log2(max(0.55, 1.0 + A.get("Whites2012", 0.0) / 100.0 * 0.25))
    toe_slope = float(np.clip(1.0 - A.get("Shadows2012", 0.0) / 300.0, 0.45, 1.30))
    # beta.62 wash fix: Shadows2012/Blacks2012 are LR-display-relative lifts;
    # converting them into an absolute toe lift + raised black floor stacked
    # a second veil on top of the spline shape (device-verified "dust cover",
    # beta.61). Neutralized: toe keeps only its slope (shape), no additive
    # lift, black floor fixed at the grid bottom. Source ToneCurve knots (if
    # any) still encode their own toe -- that path is untouched here.
    toe_lift = 0.0
    black_floor = -6.8
    y = np.empty_like(KNOTS_X)
    for i, x in enumerate(KNOTS_X):
        if x >= 0:
            base = x * mid_slope if x <= 1.25 else 1.25 * mid_slope + (x - 1.25) * mid_slope * shoulder_slope \
                + white_off * float(smoothstep(1.25, 3.5, np.array(x)))
        elif x >= -2.0:
            base = x * mid_slope
        else:
            base = -2.0 * mid_slope + (x + 2.0) * toe_slope \
                + toe_lift * (1.0 - math.exp(-(-2.0 - x) / 1.2))
        y[i] = max(base, black_floor) if x < -2.0 else base
    # Soft-cap the top: display-linear white asymptote ~1.15 (log2 rel ref
    # 2.68); without this the extrapolated spline explodes at the grid top
    # (validate_sim caught push/banding failures from exactly this).
    y = np.where(y > 2.0, 2.0 + (y - 2.0) / (1.0 + (y - 2.0) / 0.7), y)
    y = np.minimum(y, 2.68)
    y = np.maximum.accumulate(y)
    y = y + np.arange(len(y)) * 1e-4  # strict increase
    return y


def curve_spline_knots(entry: dict) -> list[np.ndarray]:
    """Per-channel knots from source ToneCurvePV2012 curves (display 0..255)."""
    curves = entry.get("curves") or {}
    shared = curves.get("ToneCurvePV2012")
    out = []
    for ch, key in enumerate(["ToneCurvePV2012Red", "ToneCurvePV2012Green", "ToneCurvePV2012Blue"]):
        pts = curves.get(key) or shared
        if not pts:
            out.append(None)
            continue
        px = np.array([p[0] for p in pts], dtype=np.float64) / 255.0
        py = np.array([p[1] for p in pts], dtype=np.float64) / 255.0
        d_in = srgb_encode(REF * np.power(2.0, KNOTS_X))
        d_out = np.interp(d_in, px, py)
        lin_out = srgb_decode(np.clip(d_out, 0.0, 1.0))
        ky = np.log2(np.maximum(lin_out, 1e-9) / REF)
        ky = np.maximum.accumulate(ky) + np.arange(len(ky)) * 1e-4
        out.append(ky)
    return out


# beta.62 wash fix (was +1.15): the beta.61 conversion added a Lightroom
# base-render lift (+1.15 stops: 0.18 -> ~0.40 linear) INTO the spline knots.
# That was wrong for this engine: Mode B input is calibrated scene-linear
# (verified: neutral 18% card renders linY 0.175-0.223), NOT Lightroom's
# PV2012 display render, so the "lift" double-counted exposure -- measured
# +1.1 stops on the Classic Chrome packet vs the official Fuji render of the
# same scene (asphalt enc 168 vs 120), sky blown to 241, the device-reported
# grey dust cover. Reconciled: TOTAL exposure shift = the single documented
# engine-side term, anchorEv (source Exposure2012 slider, stops; 0 for Hald
# slots whose LUT is already display-referred). BASE_LIFT_STOPS is now 0 and
# retained only as the named constant so the before/after math is auditable.
BASE_LIFT_STOPS = 0.0


def _lift_cap(y: np.ndarray) -> np.ndarray:
    y = y + BASE_LIFT_STOPS
    y = np.where(y > 2.0, 2.0 + (y - 2.0) / (1.0 + (y - 2.0) / 0.7), y)
    y = np.minimum(y, 2.68)
    return np.maximum.accumulate(y) + np.arange(len(y)) * 1e-4


def build_params(entry: dict, pid: str):
    A = entry["attrs"]
    knots_shared = slider_spline_knots(A)
    chan_knots = curve_spline_knots(entry)
    knots = []
    for c in range(3):
        if chan_knots[c] is not None:
            # Compose: source channel curve sampled through the shared slider
            # spline shape is overkill; the curve knots ARE the channel spline
            # when the source authored curves. Slider spline is the fallback.
            knots.append(_lift_cap(chan_knots[c]))
        else:
            knots.append(_lift_cap(knots_shared))
    # Twist tables from HSL adjustments (24 sectors x 3 sat bands x 3 lum bands)
    sat_adj = np.array([A.get(f"SaturationAdjustment{c}", 0.0) for c in RANGES])
    lum_adj = np.array([A.get(f"LuminanceAdjustment{c}", 0.0) for c in RANGES])
    hue_adj = np.array([A.get(f"HueAdjustment{c}", 0.0) for c in RANGES])
    twist_sat = np.ones((24, 3, 3))
    twist_lum = np.ones((24, 3, 3))
    twist_hue = np.zeros((24, 3, 3))
    gsat = 1.0 + A.get("Saturation", 0.0) / 100.0 * 0.7
    vib = A.get("Vibrance", 0.0)
    for s in range(24):
        phi = s * 15.0 + 7.5
        w = []
        for cdeg in RANGE_DEG:
            d = abs((phi - cdeg + 180) % 360 - 180)
            w.append(max(0.0, 1.0 - d / 45.0))
        w = np.array(w)
        if w.sum() <= 0:
            continue
        w = w / w.sum()
        sa = float(w @ sat_adj)
        la = float(w @ lum_adj)
        ha = float(w @ hue_adj)
        for sb in range(3):
            for lb in range(3):
                g = 1.0 + sa / 100.0 * 0.7 * SAT_BAND_SCALE[sb] * LUM_BAND_SCALE_SAT[lb]
                g *= gsat
                if sb == 0:
                    g *= 1.0 + vib / 100.0 * 0.5
                twist_sat[s, sb, lb] = max(0.05, g)
                twist_lum[s, sb, lb] = max(0.05, 1.0 + la / 100.0 * 0.5 * LUM_BAND_SCALE_LUM[lb])
                twist_hue[s, sb, lb] = ha * 0.35 * SAT_BAND_SCALE[sb]
    # Fade / split from ColorGrade (documented mapping)
    def grade_tint(hue_deg, sat):
        # multiplier tint around 1.0 from a grade hue/sat pair (sat 0..100)
        h = math.radians(hue_deg % 360)
        # simple RGB direction for the hue (max-1 chroma), scaled by sat/100*0.35
        prim = np.array([max(0.0, 1 - abs((h - 0) % (2 * math.pi) - math.pi) / math.pi),
                         max(0.0, 1 - abs((h - 2 * math.pi / 3) % (2 * math.pi) - math.pi) / math.pi),
                         max(0.0, 1 - abs((h - 4 * math.pi / 3) % (2 * math.pi) - math.pi) / math.pi)])
        prim = prim / max(prim.max(), 1e-9)
        return (1.0 + (prim - prim.mean()) * (sat / 100.0) * 0.35).tolist()

    sh_sat = A.get("ColorGradeShadowSat", 0.0)
    sh_lum = A.get("ColorGradeShadowLum", 0.0)
    # beta.62 wash fix: fade_amount was derived from ColorGrade shadow
    # sat/lum + Blacks (0.017..0.101 across slots) and blended every pixel
    # toward a near-neutral 0.18-luminance grey at runtime -- lifting blacks
    # to enc 0.09..0.16 (film reference 0.03..0.05) and desaturating: the
    # "dust cover". ColorGrade shadow sat/lum in LR are RELATIVE adjustments
    # on an already-rendered image, not an absolute veil. Defaults to 0 now;
    # the runtime preflash slider can still add fade interactively. Split
    # tints below keep the ColorGrade character (multipliers ~1, no lift).
    fade_amount = 0.0
    fade_color = grade_tint(A.get("ColorGradeShadowHue", 0.0), sh_sat) if sh_sat > 0 else [1.0, 1.0, 1.0]
    # fade color as lift target: desaturate toward its luminance for a lift tint
    fl = 0.2126 * fade_color[0] + 0.7152 * fade_color[1] + 0.0722 * fade_color[2]
    fade_rgb = [float(np.clip(c / max(fl, 1e-9) * 0.18, 0.0, 1.0)) for c in fade_color]
    split_lo = grade_tint(A.get("ColorGradeShadowHue", 0.0), sh_sat)
    split_hi = grade_tint(A.get("ColorGradeHighlightHue", 0.0), A.get("ColorGradeHighlightSat", 0.0))
    P = {
        "knots_x": KNOTS_X,
        "knots_y": knots,
        "channelStops": entry.get("channelStops", [0.0, 0.0, 0.0]),
        "matrix": np.eye(3),
        "twist_sat": twist_sat,
        "twist_lum": twist_lum,
        "twist_hue": twist_hue,
        "anchorEv": float(np.clip(A.get("Exposure2012", 0.0), -2.0, 2.0)),
        "glowBase": GLOW_BY_GROUP.get(SLOT_GROUP.get(pid, "neutral"), 0.01),
        "glowSigmaUm": 25.0,
        "glowKnee": 0.85,
        "glowTailW": 0.3,
        "grainAmount": A.get("GrainAmount", 25.0) / 100.0 * 0.055,
        "grainSizePx": 0.35 + A.get("GrainSize", 25.0) / 100.0 * 0.9,
        "grainChromaRatio": 0.7,
        "fadeAmount": fade_amount,
        "fadeColor": fade_rgb,
        "splitLo": [float(x) for x in split_lo],
        "splitHi": [float(x) for x in split_hi],
        "splitAmount": 0.5,
        "unsharpSigmaPx": 1.0,
        "unsharpAmount": A.get("Sharpness", 10.0) / 100.0 * 0.7 + 0.15,
        "bwM": 1.0, "bwQ": 0.0, "bwEnabled": 0.0,
        "defaultScannerBlurUm": 0.0, "defaultVeil": 0.0,
        "shoulderStart": 0.92,
    }
    if entry.get("pevaPipe"):
        # beta.77: gentle pipeline around fixed peva parametric core (hald
        # stripped by elif precedence; pipeline knobs in entry["pevaPipe"]).
        P["pevaPipe"] = entry["pevaPipe"]
        P["anchorEv"] = 0.0
    elif entry.get("warp10"):
        # beta.74: Loop10 OKLCh warp (FE + g5 spline + Fourier gain/shift +
        # notched f(h) + blue caps/bumps), fitted placement-invariant to the
        # sculpture reference + Gold patches. Precedence over density/hald.
        P["warp10"] = entry["warp10"]
        P["anchorEv"] = 0.0
    elif entry.get("density"):
        # beta.73: verified density-domain transform (FE + log-matrix/spline
        # + OKLab) fitted to measured Gold 200 / Portra 400 print patches.
        # Takes precedence over the t3mujinpack Hald core (kept in the entry
        # for provenance only). anchorEv = 0 (the fitted transform carries
        # its own midtone placement via the FE curve).
        P["density"] = entry["density"]
        P["anchorEv"] = 0.0
    elif entry.get("hald"):
        # beta.62: published HaldCLUT color core overrides the parametric core;
        # sidecar params above stay peva3-derived (documented hybrid) EXCEPT
        # anchorEv: the Hald is already display-referred (its midtone lift is
        # baked into the LUT), so stacking the peva3 Exposure2012 anchor on
        # top double-counted exposure (wash fix). Hald slots: anchorEv = 0.
        P["haldGrid"] = load_hald_grid(fetch_hald(entry["hald"]))
        P["haldFile"] = entry["hald"]["file"]
        P["coreType"] = 1 if str(entry["hald"].get("license", "")).startswith("GPL") else 0  # beta.82 bastibe measured LUT
        P["anchorEv"] = 0.0
    elif entry.get("polutCube"):
        # post-beta.83 local: PoLUT datasheet-cascade .cube core (GPL-3.0),
        # mirror of the Hald branch above. coreType stays 0 deliberately:
        # the cube is a scene-referred cascade (like Hald cores), not a
        # bastibe darktable-domain LUT -- no sigmoid pre-chain, no T5
        # sidecar zeroing beyond the entry's own inventory fields.
        P["polutGrid"] = load_cube_grid(fetch_hald(entry["polutCube"]))
        P["polutFile"] = entry["polutCube"]["file"]
        P["coreType"] = 0
        P["anchorEv"] = 0.0
        # The cascade LUT is the complete look (film + paper); the peva
        # split-tone would stack a second color grade on top (cf. density
        # branch). fadeAmount already 0 via attrs for this slot.
        P["splitAmount"] = 0.0
    # Stage 0a inventory (beta.64): baked values already inside this pack's LUT
    # + Fuji-recipe targets. Runtime applies (target-baked) deltas ONLY.
    for k in ("bakedH", "bakedS", "bakedDR", "bakedClarity", "fxDepth", "chromeDepth",
              "colorStep", "bloomAmt", "targetH", "targetS", "targetDREv", "packClaritySteps"):
        P[k] = float(entry.get(k, 0.0))
    if P.get("coreType") == 1:
        # beta.82: bastibe measured LUT already carries the camera tone curve
        # (H/S/DR/FX included); peva-era inventory deltas would stack a second
        # tone shaping on top (measured: provia slot had drDelta=-0.333,
        # hDelta=+1.0 double-apply). Zero them; Stage 1/2-4 stay inert.
        for k in ("bakedH", "bakedS", "bakedDR", "bakedClarity", "fxDepth", "chromeDepth",
                  "colorStep", "bloomAmt", "targetH", "targetS", "targetDREv", "packClaritySteps"):
            P[k] = 0.0
        # beta.82 T5: no analog-film sidecars on bastibe cores (split/fade/glow
        # peva leftovers zeroed; glowSigmaUm kept >0 for loader validation)
        P["fadeAmount"] = 0.0
        P["splitAmount"] = 0.0
        P["glowBase"] = 0.0
        P["glowTailW"] = 0.0
    P["whiteEv"] = probe_white_ev(P)
    if P.get("density") is not None or P.get("warp10") is not None or P.get("pevaPipe") is not None:
        # beta.73/74: the fitted transform IS the whole look -- zero every
        # runtime stage that would stack on top of it (inventory deltas,
        # FX/Chrome/Color, fade/split/unsharp). Split amount is hardcoded
        # 0.5 in build_params above; override here. whiteEv sentinel 9:
        # disables the Stage-1 shoulder remap (FE already rolls off
        # highlights) and falls back to legacy metering targets.
        for k in ("bakedH", "bakedS", "bakedDR", "bakedClarity", "fxDepth", "chromeDepth",
                  "colorStep", "bloomAmt", "targetH", "targetS", "targetDREv", "packClaritySteps"):
            P[k] = 0.0
        P["splitAmount"] = 0.0
        P["unsharpAmount"] = 0.0
        P["fadeAmount"] = 0.0
        P["whiteEv"] = 9.0
    return P


def probe_white_ev(P: dict) -> float:
    """First EV (re 18% grey, 1/32 steps to 9) where the neutral render reaches
    white -- Grain ToneModel.whiteEv method (>=0.985 encoded) on our eval_model
    (curve+LUT). Adaptation documented: our packs' paper whites asymptote
    BELOW 0.985 encoded by design (parametric soft-cap ~0.93, Hald whites
    ~0.96-1.00), so the threshold is 98.5% of the pack's own asymptote
    (value at e=9) -- same probe geometry, pack-relative white. 9.0 = sentinel
    when the ramp is degenerate (runtime falls back to legacy metering)."""
    es = np.arange(0.0, 9.0 + 1e-9, 1.0 / 32.0)
    encs = []
    for e in es:
        x = REF * (2.0 ** e)
        out = eval_model(np.array([[x, x, x]]), P)[0]
        encs.append(float(srgb_encode(np.maximum(out, 0.0)).mean()))
    encs = np.array(encs)
    top = float(encs[-1])
    if not np.isfinite(top) or top <= 0.05:
        return 9.0
    thr = 0.985 * top
    for e, v in zip(es, encs):
        if v >= thr:
            return float(e)
    return 9.0


def _prim_to_xyz(prims, white):
    Pm = np.zeros((3, 3))
    for i, (x, y) in enumerate(prims):
        Pm[0, i] = x / y; Pm[1, i] = 1.0; Pm[2, i] = (1 - x - y) / y
    W = np.array([white[0] / white[1], 1.0, (1 - white[0] - white[1]) / white[1]])
    S = np.linalg.solve(Pm, W)
    return Pm @ np.diag(S)


_D50 = (0.3457, 0.3585)
_D65 = (0.312713, 0.329000)
_PRO_PRIMS = [(0.7347, 0.2653), (0.1596, 0.8404), (0.0366, 0.0001)]
_SRGB_PRIMS = [(0.64, 0.33), (0.30, 0.60), (0.15, 0.06)]
_BFD = np.array([[0.8951, 0.2664, -0.1614], [-0.7502, 1.7135, 0.0367], [0.0389, -0.0685, 1.0296]])
_M_PRO = _prim_to_xyz(_PRO_PRIMS, _D50)
_M_SRGB = _prim_to_xyz(_SRGB_PRIMS, _D65)


def _adapt_d50_d65():
    def xw(w):
        return np.array([w[0] / w[1], 1.0, (1 - w[0] - w[1]) / w[1]])
    s = _BFD @ xw(_D50)
    d = _BFD @ xw(_D65)
    return np.linalg.inv(_BFD) @ np.diag(d / s) @ _BFD


# Linear ProPhoto (D50) <-> linear sRGB (D65), Bradford adaptation -- the same
# matrices the engine uses (color.h proPhotoToSrgb / inverse).
M_PRO_TO_SRGB_LIN = np.linalg.inv(_M_SRGB) @ _adapt_d50_d65() @ _M_PRO
M_SRGB_TO_PRO_LIN = np.linalg.inv(M_PRO_TO_SRGB_LIN)
# beta.82 T1: darktable working space (linear Rec2020, D65) for the sigmoid
# pre-render on bastibe slots (darktable scene-referred default working profile).
_REC2020_PRIMS = [(0.708, 0.292), (0.170, 0.797), (0.131, 0.046)]
_M_REC2020 = _prim_to_xyz(_REC2020_PRIMS, _D65)
M_PRO_TO_REC2020_LIN = np.linalg.inv(_M_REC2020) @ _adapt_d50_d65() @ _M_PRO
M_REC2020_TO_SRGB_LIN = np.linalg.inv(_M_SRGB) @ _M_REC2020
# Post-beta.83 local: PoLUT .cube working space (linear Adobe RGB 1998, D65;
# gamma 2.19921875 = PoLUT aenc/adec constants in generate_film_looks.py).
_ADOBE_PRIMS = [(0.64, 0.33), (0.21, 0.71), (0.15, 0.06)]
_M_ADOBE = _prim_to_xyz(_ADOBE_PRIMS, _D65)
M_PRO_TO_ADOBE_LIN = np.linalg.inv(_M_ADOBE) @ _adapt_d50_d65() @ _M_PRO
M_ADOBE_TO_PRO_LIN = np.linalg.inv(M_PRO_TO_ADOBE_LIN)
_ADOBE_GAMMA = 2.19921875


def adobe_encode(lin):
    return np.clip(lin, 0.0, 1.0) ** (1.0 / _ADOBE_GAMMA)


def adobe_decode(enc):
    return np.maximum(enc, 0.0) ** _ADOBE_GAMMA


# --- beta.73 density-domain verified transform (Gold 200 / Portra 400) ---
# Chain: ProPhoto lin -> sRGB lin (clip >= 0) -> FE ratio curve (max-norm,
# log2 window [-6, 6.6] re 0.18, smoothstep^2.209 * 0.98; mid 0.18 -> 0.18)
# -> log2(lin/0.18) -> A (rows sum to 1: grays exact-neutral) -> + delta
# spline (clamped outside knots) -> 0.18*2^v -> OKLab stage (chroma scale /
# hue rotation / L-shift proportional to C, tapers by L only -- NO chroma
# gates, which caused the beta.73-pre sticker-outline failure) -> clip 0..1
# -> ProPhoto lin. Fitted to measured print patches (see sim_sources.json
# _beta73_density); params live in entry["density"].
_FE_POW = 2.209
_OK_M1 = np.array([[0.4122214708, 0.5363325363, 0.0514459929],
                   [0.2119034982, 0.6806995451, 0.1073969566],
                   [0.0883024619, 0.2817188376, 0.6299787005]])
_OK_M2 = np.array([[0.2104542553, 0.7936177850, -0.0040720468],
                   [1.9779984951, -2.4285922050, 0.4505937099],
                   [0.0259040371, 0.7827717662, -0.8086757660]])
_OK_M2I = np.linalg.inv(_OK_M2)
_OK_M1I = np.linalg.inv(_OK_M1)


def _density_eval(rgb_pro: np.ndarray, D: dict) -> np.ndarray:
    arr = np.asarray(rgb_pro, dtype=np.float64)
    flat = arr.reshape(-1, 3)
    lin = np.clip(flat @ M_PRO_TO_SRGB_LIN.T, 0.0, None)
    # FE front-end (ratio curve on max-norm; grays stay gray)
    n = lin.max(axis=1, keepdims=True)
    x = np.clip(np.log2(np.maximum(n, 1e-9) / 0.18), -6.0, 6.6)
    t = (x + 6.0) / 12.6
    s = t * t * (3.0 - 2.0 * t)
    dout = 0.98 * np.power(s, _FE_POW)
    lin = lin * np.where(n > 1e-9, dout / np.maximum(n, 1e-9), 0.0)
    # density stage
    u = np.log2(np.clip(lin, 1e-6, None) / 0.18)
    v = u @ np.asarray(D["A"], dtype=np.float64).T
    v = v + np.interp(v.ravel(), np.asarray(D["knots_x"], dtype=np.float64),
                      np.asarray(D["delta_y"], dtype=np.float64)).reshape(v.shape)
    rgb2 = 0.18 * np.power(2.0, v)
    cbrt = np.cbrt(np.maximum(np.clip(rgb2, 0.0, None) @ _OK_M1.T, 0.0))
    lab = cbrt @ _OK_M2.T
    L, a, b = lab[:, 0], lab[:, 1], lab[:, 2]
    C = np.sqrt(a * a + b * b)
    h = np.arctan2(b, a)

    def ss(aa, bb, vv):
        tt = np.clip((vv - aa) / (bb - aa), 0.0, 1.0)
        return tt * tt * (3.0 - 2.0 * tt)

    cs_h = D["cs0"] + D["csA1"] * np.sin(h - D["csP1"]) + D["csA2"] * np.sin(2 * h - D["csP2"])
    taper = 1.0 - ss(0.72, 1.0, L)
    Cs = C * (1.0 + (cs_h - 1.0) * taper)
    hs = h + (D["hueA1"] * np.sin(h - D["hueP1"]) + D["hueA2"] * np.sin(2 * h - D["hueP2"])) * (1.0 - ss(0.85, 1.0, L))
    f = D["f"]
    fh = f[0] + f[1] * np.cos(h) + f[2] * np.sin(h) + f[3] * np.cos(2 * h) + f[4] * np.sin(2 * h)
    Ls = np.clip(L + C * fh * (1.0 - ss(0.80, 1.0, L)), 0.0, 1.0)
    out_lab = np.stack([Ls, Cs * np.cos(hs), Cs * np.sin(hs)], axis=1)
    lin_out = np.clip((out_lab @ _OK_M2I.T) ** 3 @ _OK_M1I.T, 0.0, 1.0)
    pro_out = np.clip(lin_out @ M_SRGB_TO_PRO_LIN.T, 0.0, None)
    return pro_out.reshape(arr.shape)


# --- beta.74 warp10 (Loop10 OKLCh warp, kodak_gold_200) ---
# Ported verbatim from the fitted reference implementation (lut10_eval.py,
# modeb_lut3): FE -> OKLab warp (g5 lightness spline + Fourier gain/shift +
# notched f(h) C-proportional lift + blue caps/bumps + gamut-margin cap).
# Hardcoded matrices below are the reference's own (bit-exact vs its LUT).
_W10_M_PRO = np.array([[2.0341469655567765, -0.7274499480720165, -0.30669701748475975], [-0.22883719517940415, 1.2317625938617693, -0.0029253986823651566], [-0.008560945603992072, -0.15327025132997518, 1.161831196933967]], dtype=np.float64)
_W10_M_SRGB = np.array([[0.5293339906249418, 0.3301026998236734, 0.14056330955138455], [0.09837990172716721, 0.8734507615967132, 0.028169336676119507], [0.01687879600356429, 0.1176590965812887, 0.8654621074151473]], dtype=np.float64)


def _w10_basis(h):
    return np.stack([np.ones_like(h), np.cos(h), np.sin(h), np.cos(2 * h), np.sin(2 * h), np.cos(3 * h), np.sin(3 * h)], axis=-1)


def _w10_blue_weight(h, cap):
    return np.power((np.cos(h - np.radians(cap["h0_deg"])) + 1) / 2, cap["p"])


def _w10_tauC(C):
    t = np.clip((C - 0.006) / 0.045, 0, 1)
    return t * t * (3 - 2 * t)


def _w10_cap_log(h, L, C, cap):
    t = np.clip((cap["L_hi"] - np.clip(L, 0, 1)) / cap["L_span"], 0, 1)
    taper = t * t * (3 - 2 * t)
    v = cap["cap_max"] - _w10_blue_weight(h, cap) * (cap["base_delta"] + taper * cap["low_delta"])
    if cap.get("highC_delta"):
        tc = np.clip((C - cap.get("C_lo", 0.05)) / cap.get("C_span", 0.06), 0, 1)
        tc = tc * tc * (3 - 2 * tc)
        v = v - _w10_blue_weight(h, cap) * tc * cap["highC_delta"]
    return v


def _w10_ss(x):
    t = np.clip(x, 0, 1)
    return t * t * (3 - 2 * t)


def _warp10_chunk(flat_pro, theta, gg_L, gg_v, cap, bump=None, huebump=None, notch=None, hitaper=0.25):
    lin = np.clip(flat_pro @ _W10_M_PRO.T, 0.0, None)
    # FE (identical to _density_eval front-end)
    n = lin.max(axis=1, keepdims=True)
    x = np.clip(np.log2(np.maximum(n, 1e-9) / 0.18), -6.0, 6.6)
    t = (x + 6.0) / 12.6
    s = t * t * (3.0 - 2.0 * t)
    dout = 0.98 * np.power(s, _FE_POW)
    fe = lin * np.where(n > 1e-9, dout / np.maximum(n, 1e-9), 0.0)
    lab = np.cbrt(np.maximum(np.clip(fe, 0.0, None) @ _OK_M1.T, 0.0)) @ _OK_M2.T
    L, a, b = lab[:, 0], lab[:, 1], lab[:, 2]
    C = np.hypot(a, b)
    h = np.arctan2(b, a)
    Lc = np.clip(L, 0, 1) - 0.5
    phi = np.tanh(C / 0.09)
    psi = np.tanh(C / 0.030)
    G = theta[:28].reshape(7, 4)
    S = theta[28:42].reshape(7, 2)
    FC = theta[42:49]
    F = _w10_basis(h)
    coef_g = G[:, 0] + G[:, 1] * Lc[:, None] + G[:, 2] * phi[:, None] + G[:, 3] * (Lc * phi)[:, None]
    lg_raw = np.sum(F * coef_g, axis=1)
    if cap is not None:
        wb_blue = _w10_blue_weight(h, cap)
        wb_grey = np.power((np.cos(h - np.radians(335.0)) + 1) / 2, 3)
        _tb = np.clip((np.clip(L, 0, 1) - 0.50) / 0.20, 0, 1)
        _tb = _tb * _tb * (3 - 2 * _tb)
        _tg = np.clip((np.clip(L, 0, 1) - 0.30) / 0.20, 0, 1)
        _tg = _tg * _tg * (3 - 2 * _tg)
        wb_in = np.maximum(wb_blue * _tb, wb_grey * _tg)
    else:
        wb_blue = np.zeros_like(C)
        wb_in = np.zeros_like(C)
    suppr = 1.0 - wb_in * (1.0 - _w10_tauC(C))
    lg_eff = lg_raw * suppr - hitaper * wb_blue * _w10_ss((np.clip(L, 0, 1) - 0.58) / 0.12)
    if cap is not None:
        cl = np.minimum(_w10_cap_log(h, L, C, cap), cap["cap_max"])
        loggain = np.clip(np.minimum(lg_eff, cl), -1.4, 1.8)
    else:
        loggain = np.clip(lg_eff, -1.4, 1.8)
    if bump is not None and bump.get("amp"):
        loggain = np.clip(loggain + bump["amp"] * wb_blue * np.exp(-0.5 * ((np.clip(L, 0, 1) - bump["center"]) / bump["sigma"]) ** 2), -1.4, 1.8)
    coef_s = S[:, 0] + S[:, 1] * Lc[:, None]
    shift = np.clip(psi * suppr * np.sum(F * coef_s, axis=1), -1.25, 1.25)
    if huebump is not None and huebump.get("amp"):
        shift = np.clip(shift + huebump["amp"] * wb_blue * np.exp(-0.5 * ((np.clip(L, 0, 1) - huebump["center"]) / huebump["sigma"]) ** 2), -1.25, 1.25)
    Cp = C * np.exp(loggain)
    hp = h + shift
    Lp0 = np.interp(np.clip(L, 0, 1), gg_L, gg_v)
    fval = np.clip(np.sum(F * FC, axis=1), -2.0, 4.0)
    if notch is not None and notch.get("plateau") is not None:
        _hd = np.degrees(h) % 360
        _tw = _w10_ss((_hd - notch["lo"]) / notch["edge"]) * _w10_ss((notch["hi"] - _hd) / notch["edge"])
        fval = (1 - _tw) * fval + _tw * notch["plateau"]
    tt = np.clip((Lp0 - 0.80) / 0.20, 0, 1)
    taper = 1.0 - tt * tt * (3 - 2 * tt)
    Lp = np.clip(Lp0 + C * fval * taper, 0, 1)
    if cap is not None and cap.get("gamut_margin"):
        wb = _w10_blue_weight(hp, cap)
        margin = cap["gamut_margin"] * wb
        act = wb > 0.2
        if np.any(act):
            a2 = Cp * np.cos(hp)
            b2 = Cp * np.sin(hp)
            lo = np.zeros(int(act.sum()))
            hi = np.ones(int(act.sum()))
            La = Lp[act]
            a2a = a2[act]
            b2a = b2[act]
            ma = margin[act]
            for _ in range(24):
                mid = 0.5 * (lo + hi)
                labm = np.stack([La, mid * a2a, mid * b2a], axis=1)
                raw = (labm @ _OK_M2I.T) ** 3 @ _OK_M1I.T
                ok = np.all(raw >= ma[:, None] - 1e-12, axis=1)
                lo = np.where(ok, mid, lo)
                hi = np.where(ok, hi, mid)
            Cp = Cp.copy()
            Cp[act] = Cp[act] * lo
    out_lab = np.stack([Lp, Cp * np.cos(hp), Cp * np.sin(hp)], axis=1)
    lin_out = np.clip((out_lab @ _OK_M2I.T) ** 3 @ _OK_M1I.T, 0.0, 1.0)
    return np.clip(lin_out @ _W10_M_SRGB.T, 0.0, None)


def _warp10_eval(rgb_pro: np.ndarray, D: dict) -> np.ndarray:
    arr = np.asarray(rgb_pro, dtype=np.float64)
    shp = arr.shape
    flat = arr.reshape(-1, 3)
    if "theta" in D:
        theta = np.asarray(D["theta"], dtype=np.float64)
    else:
        theta = np.concatenate([np.asarray(D["gain_coeffs_7x4"], dtype=np.float64).ravel(),
                                np.asarray(D["shift_coeffs_7x2"], dtype=np.float64).ravel(),
                                np.asarray(D["f_coeffs"], dtype=np.float64).ravel()])
    gg_v = np.asarray(D["g_grid_vals"], dtype=np.float64)
    gg_L = np.linspace(0.0, 1.0, len(gg_v))
    cap = D.get("cap")
    bump = D.get("bump")
    huebump = D.get("huebump")
    notch = D.get("notch")
    hitaper = D.get("hitaper", 0.25)
    out = np.empty_like(flat)
    for i in range(0, len(flat), 100000):
        out[i:i + 100000] = _warp10_chunk(flat[i:i + 100000], theta, gg_L, gg_v, cap, bump, huebump, notch, hitaper)
    return out.reshape(shp)


# --- beta.77 pevaPipe (gentle pipeline around fixed peva parametric core) ---
# Chain (peva_lib.peva_pipe, verified SHIP-READY on his DNGs for X-TRA 400):
# sRGB lin (from ProPhoto node) -> wb gains * 2^ev -> optional FE ratio curve
# (pow 2.209, grey-normalized so 0.18 -> 0.18) -> pre_sat (W709 luma mix) ->
# ProPhoto -> parametric eval (knots/matrix/twist, hald stripped) -> sRGB lin
# clip -> post_gain -> post_sat -> clip -> ProPhoto out.
_W709 = np.array([0.2126, 0.7152, 0.0722])


def _fe_pow_arr(rgb, pow_=2.209):
    rgb = np.clip(np.asarray(rgb, dtype=np.float64), 0, None)
    n = rgb.max(axis=-1, keepdims=True)
    x = np.clip(np.log2(np.maximum(n, 1e-9) / 0.18), -6.0, 6.6)
    t = (x + 6.0) / 12.6
    s = t * t * (3.0 - 2.0 * t)
    dout = 0.98 * np.power(s, pow_)
    return rgb * np.where(n > 1e-9, dout / np.maximum(n, 1e-9), 0.0)


_FE_SCALE = float(0.18 / _fe_pow_arr(np.array([[0.18, 0.18, 0.18]]))[0, 0])


def _satmix(codes, sat):
    lum = np.sum(codes * _W709, axis=-1, keepdims=True)
    return lum + sat * (codes - lum)


def _peva_pipe_eval(rgb_pro: np.ndarray, P: dict) -> np.ndarray:
    D = P["pevaPipe"]
    arr = np.asarray(rgb_pro, dtype=np.float64)
    shp = arr.shape
    flat = arr.reshape(-1, 3)
    lin = np.clip(flat @ M_PRO_TO_SRGB_LIN.T, 0.0, None)
    lin = np.clip(lin * np.asarray(D.get("wb", [1.0, 1.0, 1.0]), dtype=np.float64) * (2.0 ** float(D.get("ev", 0.0))), 0, None)
    if D.get("fam") == "FE":
        lin = _fe_pow_arr(lin, 2.209) * _FE_SCALE
    if float(D.get("pre_sat", 1.0)) != 1.0:
        lin = np.clip(_satmix(lin, float(D["pre_sat"])), 0, None)
    pro = np.clip(lin @ M_SRGB_TO_PRO_LIN.T, 0, None)
    P2 = dict(P)
    for _k in ("pevaPipe", "warp10", "density"):
        P2.pop(_k, None)
    po = eval_model(pro, P2)
    out = np.clip(po @ M_PRO_TO_SRGB_LIN.T, 0, 1)
    if float(D.get("post_gain", 1.0)) != 1.0:
        out = out * float(D["post_gain"])
    if float(D.get("post_sat", 1.0)) != 1.0:
        out = _satmix(out, float(D["post_sat"]))
    out = np.clip(out, 0, 1)
    return np.clip(out @ M_SRGB_TO_PRO_LIN.T, 0, None).reshape(shp)


def eval_model(rgb: np.ndarray, P: dict) -> np.ndarray:
    """Parametric model: linear ProPhoto (...,3) -> display-linear out."""
    if P.get("pevaPipe") is not None:
        return _peva_pipe_eval(rgb, P)
    if P.get("warp10") is not None:
        return _warp10_eval(rgb, P["warp10"])
    if P.get("density") is not None:
        return _density_eval(rgb, P["density"])
    if P.get("polutGrid") is not None:
        # PoLUT cascade domain (post-beta.83 local): linear ProPhoto ->
        # linear Adobe RGB (hard clip >=0; Adobe encode clamps at linear
        # 1.0, the cube domain ceiling ~grey+2.47EV) -> Adobe gamma encode
        # -> trilinear cube (native domain) -> Adobe decode -> linear
        # Adobe -> linear ProPhoto (clipped >=0).
        arr = np.asarray(rgb, dtype=np.float64)
        flat = arr.reshape(-1, 3)
        lin_adobe = np.clip(flat @ M_PRO_TO_ADOBE_LIN.T, 0.0, None)
        enc = adobe_encode(lin_adobe)
        out_enc = sample_hald(P["polutGrid"], enc)
        out_adobe = adobe_decode(np.clip(out_enc, 0.0, None))
        out_pro = np.clip(out_adobe @ M_ADOBE_TO_PRO_LIN.T, 0.0, None)
        return out_pro.reshape(arr.shape)
    if P.get("haldGrid") is not None:
        # beta.65 DOMAIN-CORRECT Hald conversion (fixes the negative-HALD blue
        # twist). ROOT CAUSE (measured, sunny_dng evidence): the beta.62 bake
        # sRGB-encoded the ProPhoto-linear node componentwise and fed that to
        # the Hald, inflating R for saturated blues (sky enc R 0.157 true vs
        # 0.238 componentwise) -> mauve R>=G skies on negative styles; the
        # Hald's own direct response is hue-correct. Correct chain per node:
        #   ProPhoto lin -> matrix -> sRGB lin (HARD CLIP per channel to the
        #   sRGB cube -- the Hald domain; out-of-gamut ProPhoto colors clip to
        #   the cube face, documented choice over soft-clip renorm) ->
        #   sRGB encode -> Hald trilinear (native domain) -> sRGB decode ->
        #   sRGB lin -> matrix -> ProPhoto lin (node output, clipped >= 0).
        arr = np.asarray(rgb, dtype=np.float64)
        flat = arr.reshape(-1, 3)
        if P.get("coreType") == 1:
            # beta.82 T1: bastibe LUTs were fit from darktable sigmoid renders.
            # Reproduce that training domain before the Hald lookup:
            # ProPhoto lin -> Rec2020 working lin -> darktable sigmoid
            # (per-channel log-logistic, contrast 1.5, skew 0, hue pres 50%)
            # -> sRGB lin -> encode -> Hald (rest identical to below).
            # beta.82 T1+T8: bastibe source renders went through darktable's
            # pipe, which applies Fuji RAF RawExposureBias (-0.7 EV stored,
            # exiftool-verified on samples) as +0.7 EV linear gain before
            # sigmoid. Bake the same gain so grid nodes live in the training
            # domain. (Vivo DNGs carry no BaselineExposure/RawExposureBias -
            # runtime input stays unbiased; placement anchors handle exposure.)
            lin_r2020 = (flat @ M_PRO_TO_REC2020_LIN.T) * (2.0 ** 0.7)
            sig = _sigmoid_apply(lin_r2020)
            lin_srgb = np.clip(sig @ M_REC2020_TO_SRGB_LIN.T, 0.0, None)
        else:
            lin_srgb = np.clip(flat @ M_PRO_TO_SRGB_LIN.T, 0.0, None)
        enc = srgb_encode(lin_srgb)
        out_enc = sample_hald(P["haldGrid"], enc)
        out_srgb = srgb_decode(np.clip(out_enc, 0.0, None))
        out_pro = np.clip(out_srgb @ M_SRGB_TO_PRO_LIN.T, 0.0, None)
        return out_pro.reshape(arr.shape)
    v = np.asarray(rgb, dtype=np.float64).reshape(-1, 3)
    stops = np.array(P["channelStops"], dtype=np.float64)
    logs = np.log2(np.maximum(v, 1e-10) / REF) + stops
    mapped = np.stack([np.interp(logs[:, c], P["knots_x"], P["knots_y"][c]) for c in range(3)], axis=1)
    v = REF * np.power(2.0, mapped)
    v = v @ np.asarray(P["matrix"], dtype=np.float64).T
    # Twist in grey+chroma decomposition (grey = mean component)
    Y = v.mean(axis=1)
    d = v - Y[:, None]
    R, G, B = v[:, 0], v[:, 1], v[:, 2]
    phi = np.degrees(np.arctan2(math.sqrt(3.0) * (G - B), 2 * R - G - B)) % 360.0
    sector = (np.floor(phi / 15.0).astype(int)) % 24
    srat = np.max(np.abs(d), axis=1) / np.maximum(Y, 1e-6)
    # Smooth band blending (beta.61 fix from validate_sim monotonicity):
    # hard band switches made gray-axis output non-monotone at band edges.
    def band_weights(v, edges):
        # edges = [(lo1,hi1),(lo2,hi2)] transition ranges for band0->1, 1->2
        w2 = smoothstep(edges[1][0], edges[1][1], v)
        w0 = 1.0 - smoothstep(edges[0][0], edges[0][1], v)
        w1 = np.clip(1.0 - w0 - w2, 0.0, 1.0)
        return [w0, w1, w2]

    lum_log = np.log2(np.maximum(Y, 1e-9) / REF)
    w_sat = band_weights(srat, [(0.08, 0.25), (0.30, 0.65)])
    w_lum = band_weights(lum_log, [(-2.0, -1.0), (0.5, 1.5)])
    sat_gain = np.zeros_like(Y)
    lum_gain = np.zeros_like(Y)
    hue_deg = np.zeros_like(Y)
    for sb in range(3):
        for lb in range(3):
            wgt = w_sat[sb] * w_lum[lb]
            sat_gain += wgt * P["twist_sat"][sector, sb, lb]
            lum_gain += wgt * P["twist_lum"][sector, sb, lb]
            hue_deg += wgt * P["twist_hue"][sector, sb, lb]
    hue_rot = np.radians(hue_deg)
    e1 = np.array([2.0, -1.0, -1.0]) / math.sqrt(6.0)
    e2 = np.array([0.0, 1.0, -1.0]) / math.sqrt(2.0)
    a = d @ e1
    b = d @ e2
    ca, sa = np.cos(hue_rot), np.sin(hue_rot)
    a2 = (ca * a - sa * b) * sat_gain
    b2 = (sa * a + ca * b) * sat_gain
    d2 = a2[:, None] * e1[None, :] + b2[:, None] * e2[None, :]
    out = (Y * lum_gain)[:, None] + d2
    return np.maximum(out, 0.0).reshape(np.asarray(rgb).shape)


def sidecar_f32(P: dict) -> bytes:
    f = np.zeros(96, dtype=np.float32)
    f[0], f[1], f[2], f[3] = LOG_MIN, LOG_MAX, REF, P["anchorEv"]
    f[4], f[5], f[6], f[7] = P["glowBase"], P["glowSigmaUm"], P["glowKnee"], P["glowTailW"]
    f[8], f[9], f[10] = P["grainAmount"], P["grainSizePx"], P["grainChromaRatio"]
    f[11] = P["fadeAmount"]
    f[12:15] = P["fadeColor"]
    f[15:18] = P["splitLo"]
    f[18:21] = P["splitHi"]
    f[21] = P["splitAmount"]
    f[22], f[23] = P["unsharpSigmaPx"], P["unsharpAmount"]
    f[24], f[25], f[26] = P["bwM"], P["bwQ"], P["bwEnabled"]
    f[27], f[28], f[29] = P["defaultScannerBlurUm"], P["defaultVeil"], P["shoulderStart"]
    # beta.64 Stage 0a inventory (layout in pack.h): baked values inside the
    # LUT, Fuji-recipe targets, and the whiteEv probe. Runtime = deltas only.
    f[30], f[31], f[32], f[33] = P["bakedH"], P["bakedS"], P["bakedDR"], P["bakedClarity"]
    f[34], f[35], f[36], f[37] = P["fxDepth"], P["chromeDepth"], P["colorStep"], P["bloomAmt"]
    f[38] = P["whiteEv"]
    f[39], f[40], f[41], f[42] = P["targetH"], P["targetS"], P["targetDREv"], P["packClaritySteps"]
    f[43] = float(P.get("coreType", 0))  # beta.82: 1 = bastibe measured LUT core
    return f.astype("<f4").tobytes()


def bake_slot(pid: str, entry: dict, out_root: Path):
    P = build_params(entry, pid)
    # Sample log grid (per-slot res, axes R,G,B; engine accepts 16..64)
    res = int(entry.get("lutRes", LUT_RES))
    u = np.linspace(0.0, 1.0, res)
    logv = LOG_MIN + u * (LOG_MAX - LOG_MIN)
    lin_axis = REF * np.power(2.0, logv)
    RR, GG, BB = np.meshgrid(lin_axis, lin_axis, lin_axis, indexing="ij")
    grid = np.stack([RR.ravel(), GG.ravel(), BB.ravel()], axis=1)
    out = eval_model(grid, P).reshape(res, res, res, 3)
    # Gray-diagonal monotonicity guard (beta.78): cumulative-max along the
    # neutral diagonal per channel. No-op when already monotonic; fixes
    # tetra-ramp wiggles from twist-sector transitions near gray (classic
    # pevaPipe WB-tinted grays) without touching off-diagonal nodes.
    _idx = np.arange(res)
    out[_idx, _idx, _idx, :] = np.maximum.accumulate(out[_idx, _idx, _idx, :], axis=0)
    lut_bytes = out.astype("<f2").tobytes()
    header = struct.pack("<8sIII", b"FCSIM1\0\0", 1, res, int(round((LOG_MAX - LOG_MIN) * 100)))
    sim_bin = header + sidecar_f32(P)
    d = out_root / pid
    d.mkdir(parents=True, exist_ok=True)
    (d / "sim_lut.f16").write_bytes(lut_bytes)
    (d / "sim.bin").write_bytes(sim_bin)
    digest = hashlib.sha256(lut_bytes + sim_bin).hexdigest()
    (d / "pack.sha256").write_text(digest + "\n", encoding="utf-8")
    scalars = {
        "profileId": pid,
        "simId": entry["simId"],
        "tuned": entry["tuned"],
        "sourceFile": entry["sourceFile"],
        "sourceRepo": "peva3/EmulsionPresets @ 4312c978a3331ed69f87fd47c98a9c2a3caa2d26 (MIT)",
        "attrs": entry["attrs"],
        "anchorEv": P["anchorEv"],
        "splineKnotsX": P["knots_x"].tolist(),
        "splineKnotsY": [k.tolist() for k in P["knots_y"]],
        "channelStops": P["channelStops"],
        "matrix": P["matrix"].tolist(),
        "twistSatMean": float(P["twist_sat"].mean()),
        "sidecar": {k: (v if not isinstance(v, np.ndarray) else v.tolist())
                    for k, v in P.items() if k not in ("knots_x", "knots_y", "twist_sat", "twist_lum", "twist_hue", "matrix", "haldGrid", "haldFile", "polutGrid", "polutFile")},
        "coreSource": "pevaPipe gentle pipeline beta.77 (fixed peva3 parametric core + FE/WB/sat pipeline knobs; artifact-gate verified on owner DNGs, see sim_sources _beta77_peva)" if P.get("pevaPipe") is not None else ("warp10 OKLCh transform beta.74 (FE + g5/ Fourier warp; placement-invariant fit to sculpture reference + Gold patches, see sim_sources _beta74_warp10)" if P.get("warp10") is not None else ("density-domain verified transform beta.73 (FE + log-matrix/spline + OKLab; fitted to measured print patches, see sim_sources _beta73_density)" if P.get("density") is not None else (("t3mujinpack HaldCLUT domain-correct conversion (beta.65): " + P["haldFile"]) if P.get("haldGrid") is not None else (("PoLUT cascade .cube domain-correct conversion (post-beta.83 local): " + P["polutFile"]) if P.get("polutGrid") is not None else "parametric peva3 model (beta.61)")))),
    }
    if entry.get("hald"):
        scalars["hald"] = entry["hald"]
    if entry.get("polutCube"):
        scalars["polutCube"] = entry["polutCube"]
    scalars["inventory"] = {
        k: P[k] for k in ("bakedH", "bakedS", "bakedDR", "bakedClarity", "fxDepth", "chromeDepth",
                         "colorStep", "bloomAmt", "targetH", "targetS", "targetDREv",
                         "packClaritySteps", "whiteEv")
    }
    scalars["invMethod"] = entry.get("invMethod", "")
    if "fallbackNote" in entry:
        scalars["fallbackNote"] = entry["fallbackNote"]
    (d / "scalars.json").write_text(json.dumps(scalars, indent=1, sort_keys=True), encoding="utf-8")
    prov = f"""Digital-sim pack provenance: {pid} (simId: {entry['simId']}, {'TUNED SLOT' if entry['tuned'] else 'provisional slot'})

SOURCE USED (license-clean, values extracted -- not shipped raw):
  peva3/EmulsionPresets, file: {entry['sourceFile']}
  Repository: https://github.com/peva3/EmulsionPresets @ 4312c978a3331ed69f87fd47c98a9c2a3caa2d26
  License: MIT (see upstream LICENSE; copyright holder peva3).
  Extracted: Lightroom XMP slider values + ToneCurvePV2012{'' if not entry.get('curves') else ' (non-identity curves present for this preset)'}
  into bake/sim_sources.json at bake time. No other source data baked.

CROSS-CHECKED (character only, values not transcribed):
  GLTR87/RawTherapee-presets-Fuji-inspired (Unlicense / public domain),
  FX Profiles/*.pp3 -- consulted for Classic Chrome / Velvia character;
  its pp3 curve encoding is ambiguous, so peva3 XMP values are the baked
  source and GLTR87 is provenance context only.

CONVERSION: source preset is display-referred (Lightroom). It was NOT
shipped raw. bake/bake_sim.py converts its slider/curve values into our
parametric model (log-domain per-channel tone splines + neutral-pinned
matrix + luminance-banded hue/sat/lum twists; formulas documented in
bake_sim.py build_params/eval_model) and samples that model onto the
log2 grid -> sim_lut.f16. Glow base/sigma, band shrink factors and the
grain-size mapping are bake-authored constants (no source equivalent);
authored items are flagged in scalars.json. This pack contains no
Spektrafilm data and no vendor LUT data.

BETA.62 WASH CORRECTION (device report on beta.61: "grey out put, like a
dust cover across the image"): quantified before fixing -- neutral-ramp
midtone enc 0.65 (parametric) vs film reference ~0.48, runtime fade blending
toward neutral 0.18 grey lifted blacks to enc 0.09..0.16, measured +1.1
stops and redwall saturation 0.39 vs 0.50 official on the same scene.
Removed double-counted display-referred terms: fadeAmount = 0, toe_lift = 0
and fixed black floor (toe slope shape kept), BASE_LIFT_STOPS 1.15 -> 0
(total exposure shift is now the single engine anchorEv; 0 on Hald slots).
Tone spline shape and hue/sat twists from the sources are kept.

DELIBERATELY NOT CONSULTED / NOT USED:
  - Official Fujifilm .cube LUTs (private-use only, no redistribution).
  - Dehancer / FilmConvert / Mastin / VSCO / RNI / Capture One commercial
    style exports (no redistribution rights; values never copied).
  - RawTherapee Film Simulation Collection HaldCLUTs (CC BY-SA 4.0 --
    avoided for shipped assets).
  - bastibe/darktable LUTs (GPL -- compatible with this app's GPLv3 in
    principle, but MIT/PD sources covered every slot, so not shipped).
  - Stuart Sowerby / rafaelfrancisco-dev LUT extractions (license unclear).
  - Any Spektrafilm pack data (separate pipeline by design).

Independent simulation look inspired by digital film-simulation cameras;
not affiliated with Fujifilm. Naming/trademark counsel review pending
(see docs/VERIFY.md beta.61).
"""
    if "fallbackNote" in entry:
        prov += f"\nFALLBACK NOTE: {entry['fallbackNote']}\n"
    prov += f"""
STAGE 0a INVENTORY (beta.64; runtime applies target-baked deltas only, sidecar f[30..42]):
  bakedH={P['bakedH']:+.2f} bakedS={P['bakedS']:+.2f} bakedDR={P['bakedDR']:+.2f} bakedClarity={P['bakedClarity']:+.2f} fxDepth={P['fxDepth']:.4f} chromeDepth={P['chromeDepth']:.4f} colorStep={P['colorStep']:+.1f} bloomAmt={P['bloomAmt']:.3f}
  targetH={P['targetH']:+.2f} targetS={P['targetS']:+.2f} targetDREv={P['targetDREv']:+.3f} packClaritySteps={P['packClaritySteps']:+.1f} whiteEv={P['whiteEv']:.3f} (probe: first EV re 18% neutral at 98.5% of pack asymptote enc; 9 = unavailable -> legacy metering target)
  Method: {entry.get('invMethod','')}
"""
    if entry.get("hald"):
        h = entry["hald"]
        if str(h.get("license", "")).startswith("GPL"):
            # beta.81: bastibe measured LUTs (GPL-3.0; repo LICENSE is GPL-3.0)
            prov += f"""
BAKED COLOR CORE (beta.81, bastibe measured LUT):
  bastibe HaldCLUT: {h['file']}
  Repository: {h['repo']}
  File: {h['url']}
  sha256 (verified at bake): {h['sha256']}
  License: {h['license']}
  What it is: 16^3 Hald LUT measured from colour-checker renders through a
  real Fujifilm camera film simulation (bastibe LUT-Maker method).
  Domain: display-referred, sRGB-encoded in/out, 64x64 PNG = 16^3 grid
  (R fastest, then G, then B).
  Pre-chain (beta.82 T1): node ProPhoto lin -> Rec2020 working lin ->
  darktable sigmoid (per-channel generalized log-logistic, contrast 1.5,
  skew 0, hue preservation 50%, white 1.0 / black 0.000152, MG 0.1845) ->
  sRGB lin, matching the darktable renders the LUT was fit from.
  Conversion (beta.65 domain-correct): per log-grid node (linear ProPhoto):
  matrix -> linear sRGB (HARD CLIP per channel to the sRGB cube, documented
  gamut choice) -> sRGB encode -> trilinear Hald (native domain) -> sRGB
  decode -> linear sRGB -> matrix -> linear ProPhoto node output. The PNG
  itself is fetched at bake time, sha256-verified, and NOT shipped. Sidecar
  params glow/split/grain remain beta.61 peva3-derived; fadeAmount=0 and
  anchorEv=0 (display-referred LUT -- no stacked lift).
"""
        else:
            prov += f"""
BAKED COLOR CORE (beta.62, real published LUT):
  t3mujinpack HaldCLUT: {h['file']}
  Repository: https://github.com/t3mujinpack/t3mujinpack @ {HALD_PIN}
  File: {h['url']}
  sha256 (verified at bake): {h['sha256']}
  License: MIT -- Copyright (c) 2017 Joao Almeida (LICENSE.txt upstream);
  attribution retained here and in docs/VERIFY.md beta.62.
  What it is: the author's HaldCLUT generated by running darktable-cli on
  Hald_CLUT_Identity.tif through his darktable Lab tone-curve style
  (G'MIC film-emulation inspired), per haldcluts/create_haldcluts_from_styles.sh.
  It is a published author's emulation LUT, NOT a measured film scan.
  Domain: display-referred, sRGB-encoded in/out, 1728x1728 PNG = 144^3 grid
  (R fastest, then G, then B; verified vs Hald_CLUT_Identity.tif).
  Conversion (beta.65 domain-correct): per log-grid node (linear ProPhoto):
  matrix -> linear sRGB (HARD CLIP per channel to the sRGB cube, documented
  gamut choice) -> sRGB encode -> trilinear Hald (native domain) -> sRGB
  decode -> linear sRGB -> matrix -> linear ProPhoto node output. The PNG
  itself is fetched at bake time, sha256-verified, and NOT shipped. Sidecar params glow/split/
  grain remain beta.61 peva3-derived; fadeAmount=0 and anchorEv=0 since the
  beta.62 wash fix (this LUT is display-referred -- no stacked lift).
"""
    if entry.get("polutCube"):
        c = entry["polutCube"]
        prov += f"""
BAKED COLOR CORE (post-beta.83 local, PoLUT datasheet cascade):
  PoLUT .cube: {c['file']}
  Repository: {c['repo']}
  File: {c['url']}
  sha256 (verified at bake): {c['sha256']}
  License: {c['license']}
  What it is: scene-linear -> display cascade LUT built by PoLUT from
  manufacturer datasheets digitized independently of spektrafilm (Kodak
  Gold 200 negative H&D curves + spectral sensitivities from Kodak Alaris
  publication E-7022, printed on Kodak Portra Endura RA-4 paper curves;
  Classic variant = no Helmholtz-Kohlrausch correction, Normal look =
  Portra Endura rung of the paper ladder).
  Domain: Adobe RGB (1998) encoded in/out (gamma 2.19921875), 33^3 .cube
  (R fastest, then G, then B); input ceiling encoded 1.0 = linear 1.0.
  Conversion (mirror of beta.65 Hald): per log-grid node (linear
  ProPhoto): matrix -> linear Adobe RGB (clip >=0; Adobe encode clamps
  above linear 1.0) -> Adobe encode -> trilinear cube (native domain) ->
  Adobe decode -> linear Adobe -> matrix -> linear ProPhoto node output.
  The .cube itself is fetched at bake time, sha256-verified, and NOT
  shipped. Sidecar params glow/split/grain remain beta.61 peva3-derived;
  fadeAmount=0 and anchorEv=0 (cascade output is display-referred -- no
  stacked lift). coreType stays 0 (scene-referred cascade, not the
  bastibe darktable training domain).
"""
    (d / "PROVENANCE.txt").write_text(prov, encoding="utf-8")
    return P


def grain_defaults(entry: dict, pid: str):
    # beta.82 T5: bastibe measured-LUT slots default grain OFF (user option via slider)
    if str((entry.get("hald") or {}).get("license", "")).startswith("GPL"):
        return 0.0, float(np.clip(0.8 + (entry["attrs"].get("GrainSize", 25.0) - 25.0) / 100.0 * 0.8, 0.8, 1.2))
    A = entry["attrs"]
    if pid in ("fujifilm_provia_100f", "fujifilm_velvia_100"):
        gs = 0.35
    elif pid == "kodak_portra_400":
        gs = 0.55
    elif pid == "kodak_ektachrome_100":
        gs = 0.5
    else:
        gs = float(np.clip(0.35 + A.get("GrainAmount", 25.0) / 100.0 * 0.65, 0.35, 1.0))
    gsize = float(np.clip(0.8 + (A.get("GrainSize", 25.0) - 25.0) / 100.0 * 0.8, 0.8, 1.2))
    return gs, gsize


def emit_kotlin_defaults(sources: dict, repo_root: Path, probed_white_ev: dict | None = None):
    probed_white_ev = probed_white_ev or {}
    rows = []
    for pid in sources:
        if pid.startswith("_"):
            continue
        gs, gsz = grain_defaults(sources[pid], pid)
        wv = float(probed_white_ev.get(pid, sources[pid].get("whiteEv", 0.0)))
        rows.append(f'        "{pid}" -> Defaults({gs:.3f}f, {gsz:.3f}f, {wv:.3f}f, {float(sources[pid].get("targetDREv", 0.0)):.3f}f)')
    body = "\n".join(rows)
    kt = f'''package com.filmcamera.domain

/**
 * GENERATED by bake/bake_sim.py from bake/sim_sources.json — do not edit by hand.
 * Per-film Digital Sim (Mode B) grain defaults (design section 4): grainScale
 * 0.35 (Classic Chrome / Velvia slots) .. 1.0, grainSize 0.8..1.2. All other
 * Mode B sheet defaults are uniform (scannerBlur 0, veil 0, autoPrint off,
 * halation/gamma/DIR 1) and live in the sheet/worker plumbing.
 * beta.64: whiteEv (bake probe, f[38]; 9 = unavailable -> legacy metering
 * target) and drEv (target DR bias in EV for capture metering, Mode B only).
 */
object DigitalSimDefaults {{
    data class Defaults(val grainScale: Float, val grainSize: Float, val whiteEv: Float = 0f, val drEv: Float = 0f)

    fun forFilm(film: Film): Defaults = when (film.profileId) {{
{body}
        else -> Defaults(0.5f, 0.9f)
    }}
}}
'''
    dest = repo_root / "app/src/main/java/com/filmcamera/domain/DigitalSimDefaults.kt"
    dest.write_text(kt, encoding="utf-8")
    return dest


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=str(ROOT / "app/src/main/assets/packs_sim"))
    ap.add_argument("--assets-only", action="store_true", help="skip DigitalSimDefaults.kt emit (CI)")
    ap.add_argument("--no-kotlin", action="store_true")
    ap.add_argument("--only", default=None)
    args = ap.parse_args()
    sources = json.loads((ROOT / "bake/sim_sources.json").read_text(encoding="utf-8"))
    out_root = Path(args.out)
    probed: dict[str, float] = {}
    for pid, entry in sorted(sources.items()):
        if pid.startswith("_"):
            continue
        if args.only and pid != args.only:
            continue
        P = bake_slot(pid, entry, out_root)
        probed[pid] = float(P["whiteEv"])
        print(f"baked {pid} ({entry['simId']}{' TUNED' if entry['tuned'] else ''}) whiteEv={P['whiteEv']:.3f}")
    if not args.assets_only and not args.no_kotlin and not args.only:
        dest = emit_kotlin_defaults(sources, ROOT, probed)
        print(f"wrote {dest}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
