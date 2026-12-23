#!/usr/bin/env python3
"""Bake digital-simulation (Mode B) packs from ONLINE preset sources.

Sources (all license-clean, values extracted into bake/sim_sources.json):
  - peva3/EmulsionPresets (MIT, https://github.com/peva3/EmulsionPresets,
    pinned commit 4312c978a3331ed69f87fd47c98a9c2a3caa2d26): Lightroom XMP
    preset slider values + tone curves per named film stock.
  - Cross-check only (not baked): GLTR87 RawTherapee Fuji-inspired pp3
    presets (Unlicense) for Classic Chrome / Velvia character; pp3 curve
    encoding is ambiguous, so its values are consulted, not transcribed.
Rejected sources (see PROVENANCE.txt emitted per pack + docs/VERIFY.md
beta.61 entry): official Fuji .cube LUTs (private use), Dehancer/
FilmConvert exports (no redistribution), CC-BY-SA HaldCLUT collection,
GPL darktable LUTs (app is GPLv3 so compatible in principle, but MIT/PD
sources covered every slot -- GPL assets not shipped).

Conversion (documented approximation, per design v2 section 5):
  Source presets are DISPLAY-referred (Lightroom sliders/curves). They are
  NOT shipped raw. Each source's values are converted into our parametric
  model (per-channel log-domain tone splines + neutral-pinned 3x3 matrix +
  luminance-banded hue/saturation/luminance twists), which is then sampled
  onto the log2 grid (33^3) -> sim_lut.f16. Runtime Mode B does log2 encode
  -> one tetra LUT -> parametric post (fade/split/veil/BW/grain/glow are
  runtime, sidecar-driven). Slider->parameter formulas are documented in
  build_params() below; everything not in the source XMP (glow base, band
  shrink factors, grain-size mapping) is a bake-authored constant, flagged
  as such in scalars.json/PROVENANCE.txt. No Spektrafilm pack data is used
  anywhere in this pipeline (separate runtime, separate assets).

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
import struct
import sys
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


def smoothstep(a: float, b: float, x: np.ndarray) -> np.ndarray:
    t = np.clip((x - a) / (b - a), 0.0, 1.0)
    return t * t * (3 - 2 * t)


def slider_spline_knots(A: dict) -> np.ndarray:
    """Slider-derived shared log-domain spline knots (documented mapping)."""
    mid_slope = 1.0 + A.get("Contrast2012", 0.0) / 100.0 * 0.35
    shoulder_slope = float(np.clip(1.0 + A.get("Highlights2012", 0.0) / 150.0, 0.25, 1.10))
    white_off = math.log2(max(0.55, 1.0 + A.get("Whites2012", 0.0) / 100.0 * 0.25))
    toe_slope = float(np.clip(1.0 - A.get("Shadows2012", 0.0) / 300.0, 0.45, 1.30))
    toe_lift = A.get("Shadows2012", 0.0) / 100.0 * 0.9 + A.get("Blacks2012", 0.0) / 100.0 * 0.45
    black_floor = -6.8 + A.get("Blacks2012", 0.0) / 100.0 * 2.5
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


# LR base-render lift (stops): source presets are display-referred on top of
# Lightroom's base render, which lifts raw midtones ~+1.15 stops vs raw
# linear (0.18 raw -> ~0.40 display-linear). Converted splines add this lift
# (then soft-cap), documented conversion constant -- without it Mode B
# renders ~1+ stop darker than the source preset's intended display result.
BASE_LIFT_STOPS = 1.15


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
    fade_amount = float(np.clip(sh_sat / 100.0 * 0.35 + max(0.0, sh_lum) / 100.0 * 0.3
                                + max(0.0, A.get("Blacks2012", 0.0)) / 100.0 * 0.2, 0.0, 0.6))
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
    return P


def eval_model(rgb: np.ndarray, P: dict) -> np.ndarray:
    """Parametric model: linear ProPhoto (...,3) -> display-linear out."""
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
    return f.astype("<f4").tobytes()


def bake_slot(pid: str, entry: dict, out_root: Path):
    P = build_params(entry, pid)
    # Sample log grid (33^3, axes R,G,B)
    u = np.linspace(0.0, 1.0, LUT_RES)
    logv = LOG_MIN + u * (LOG_MAX - LOG_MIN)
    lin_axis = REF * np.power(2.0, logv)
    RR, GG, BB = np.meshgrid(lin_axis, lin_axis, lin_axis, indexing="ij")
    grid = np.stack([RR.ravel(), GG.ravel(), BB.ravel()], axis=1)
    out = eval_model(grid, P).reshape(LUT_RES, LUT_RES, LUT_RES, 3)
    lut_bytes = out.astype("<f2").tobytes()
    header = struct.pack("<8sIII", b"FCSIM1\0\0", 1, LUT_RES, int(round((LOG_MAX - LOG_MIN) * 100)))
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
                    for k, v in P.items() if k not in ("knots_x", "knots_y", "twist_sat", "twist_lum", "twist_hue", "matrix")},
    }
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
    (d / "PROVENANCE.txt").write_text(prov, encoding="utf-8")
    return P


def grain_defaults(entry: dict, pid: str):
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


def emit_kotlin_defaults(sources: dict, repo_root: Path):
    rows = []
    for pid in sources:
        gs, gsz = grain_defaults(sources[pid], pid)
        rows.append(f'        "{pid}" -> Defaults({gs:.3f}f, {gsz:.3f}f)')
    body = "\n".join(rows)
    kt = f'''package com.filmcamera.domain

/**
 * GENERATED by bake/bake_sim.py from bake/sim_sources.json — do not edit by hand.
 * Per-film Digital Sim (Mode B) grain defaults (design section 4): grainScale
 * 0.35 (Classic Chrome / Velvia slots) .. 1.0, grainSize 0.8..1.2. All other
 * Mode B sheet defaults are uniform (scannerBlur 0, veil 0, autoPrint off,
 * halation/gamma/DIR 1) and live in the sheet/worker plumbing.
 */
object DigitalSimDefaults {{
    data class Defaults(val grainScale: Float, val grainSize: Float)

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
    for pid, entry in sorted(sources.items()):
        if args.only and pid != args.only:
            continue
        bake_slot(pid, entry, out_root)
        print(f"baked {pid} ({entry['simId']}{' TUNED' if entry['tuned'] else ''})")
    if not args.assets_only and not args.no_kotlin and not args.only:
        dest = emit_kotlin_defaults(sources, ROOT)
        print(f"wrote {dest}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
