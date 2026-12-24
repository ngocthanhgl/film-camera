#!/usr/bin/env python3
"""T0 stage-stats for Mode B (Digital Sim): reproducible sky/black measurements.

Builds tools/modeb_harness.cpp + tools/dumpraw.cpp from current repo sources
(g++), renders DR100/200/400 for one DNG through one sim pack, and prints
per-stage statistics:

  S0 RAW decode linear (dumpraw, Mode A decode path: wavelet denoise ON;
     note Mode B decode skips wavelet by design - see MODEB_PIPELINE.md)
  S1 post-exposure/placement linear (engine FC_STAGE_DUMP/postexp.raw)
  S2 post-DR linear (engine FC_STAGE_DUMP/postdr.raw, per DR mode)
  S3 final JPEG (sRGB encoded)

Sky rect: x in [10%,90%] of width, y in [0,13%] of height (documented mask;
the pre-T0 reports used two different masks - full-width rows<450 vs this
rect - one source of the 0.0000 vs 0.65/0.92 discrepancy, together with
different builds: pre-p75-placement + inventory-fold (modeB2/B3) vs
p75-keyed placement (modeB5)).

Linear-stage sky fractions use the pack's own LUT-white threshold: the EV
(where neutral LUT output reaches sRGB enc 0.98) measured from the pack
neutral diagonal - not an absolute 0.98 on linear values.

Usage:
  python3 tools/modeb_stage_stats.py --dng Raw4.dng --pack <sim pack dir> \
      --grain 0.35 --gsize 0.8 --out /tmp/modeb_stats [--turbo-lib PATH] [--keep]
"""
from __future__ import annotations

import argparse
import json
import struct
import subprocess
import sys
from pathlib import Path

import numpy as np
from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
CPP = ROOT / "app/src/main/cpp"


def build_tools(out: Path, turbo_lib: str) -> tuple[Path, Path]:
    out.mkdir(parents=True, exist_ok=True)
    common = ["-O2", "-std=c++17", f"-I{CPP}",
              f"-I{CPP}/third_party/libjpeg-turbo/src"]
    srcs = [str(CPP / n) for n in ("engine.cpp", "dng.cpp", "color.cpp",
                                   "grain.cpp", "pack.cpp", "spatial.cpp")]
    harness = out / "modeb_harness"
    subprocess.run(["g++", *common, str(ROOT / "tools/modeb_harness.cpp"), *srcs,
                    "-pthread", "-lz", turbo_lib, "-I", str(Path(turbo_lib).parent),
                    "-o", str(harness)], check=True)
    dumpraw = out / "dumpraw"
    subprocess.run(["g++", "-O2", "-std=c++17", f"-I{CPP}",
                    str(ROOT / "tools/dumpraw.cpp"),
                    str(CPP / "dng.cpp"), str(CPP / "color.cpp"),
                    str(CPP / "spatial.cpp"), "-pthread", "-lz",
                    "-o", str(dumpraw)], check=True)
    return harness, dumpraw


def load_raw(path: Path) -> np.ndarray:
    return np.fromfile(path, dtype="<f4")


def frame_shape(rgba_len: int) -> tuple[int, int]:
    # dumps are full-frame; shape recovered from the matching JPEG render by caller
    raise RuntimeError("unreachable")


def stage_stats(arr: np.ndarray, w: int, h: int, ref_lum: float,
                ev_white98: float, sky: tuple[int, int, int, int]) -> dict:
    img = arr.reshape(h, w, 3).astype(np.float64)
    lum = img @ np.array([0.288, 0.712, 0.0001])
    x0, x1, y0, y1 = sky
    s = lum[y0:y1, x0:x1]
    ev = np.log2(np.maximum(s, 1e-9) / ref_lum)
    return {
        "sky_ev_p50": float(np.percentile(ev, 50)),
        "sky_ev_p99": float(np.percentile(ev, 99)),
        "sky_frac_ev_ws_gt": float((ev >= ev_white98).mean()),
        "black_p0.1": float(np.percentile(lum, 0.1)),
        "black_p1": float(np.percentile(lum, 1)),
    }


def lut_diagonal(pack: Path) -> tuple[float, float]:
    """(midgrey enc at ev=0, ev where neutral enc reaches 0.98) from sim_lut."""
    sb = (pack / "sim.bin").read_bytes()
    res = struct.unpack_from("<I", sb, 12)[0]
    f = struct.unpack_from("<96f", sb, 20)
    ref_lum = f[2]
    lut = np.fromfile(pack / "sim_lut.f16", dtype="<f2").reshape(res, res, res, 3).astype(np.float64)
    idx = np.arange(res)
    diag = lut[idx, idx, idx, :]  # neutral nodes, any axis order equivalent
    y = diag @ np.array([0.288, 0.712, 0.0001])
    evs = f[0] + idx * (f[1] - f[0]) / (res - 1)

    def enc(v):
        v = np.clip(v, 0, None)
        return np.where(v <= 0.0031308, 12.92 * v, 1.055 * np.power(np.maximum(v, 1e-12), 1 / 2.4) - 0.055)

    enc_y = enc(y)
    mid = float(np.interp(0.0, evs, enc_y))
    above = np.where(enc_y >= 0.98)[0]
    evw = float(np.interp(0.98, enc_y[above[0] - 1:above[0] + 1], evs[above[0] - 1:above[0] + 1])) if len(above) and above[0] > 0 else float("inf")
    return mid, evw


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dng", required=True)
    ap.add_argument("--pack", required=True, help="sim pack dir (sim.bin + sim_lut.f16)")
    ap.add_argument("--grain", default="0.35")
    ap.add_argument("--gsize", default="0.8")
    ap.add_argument("--out", default="/tmp/modeb_stats")
    ap.add_argument("--turbo-lib", default="/data/data/com.termux/files/usr/tmp/opencode/ljt_build2/libturbojpeg.a")
    ap.add_argument("--keep", action="store_true", help="keep raw stage dumps")
    args = ap.parse_args()

    pack = Path(args.pack)
    out = Path(args.out)
    build = out / "build"
    harness, dumpraw = build_tools(build, args.turbo_lib)
    midgrey_enc, ev_white98 = lut_diagonal(pack)
    sb = (pack / "sim.bin").read_bytes()
    ref_lum = struct.unpack_from("<96f", sb, 20)[2]

    results = {"pack": str(pack), "refLum": ref_lum, "evWhite98": ev_white98,
               "midgrey_enc": midgrey_enc, "stages": {}}

    # S0 RAW decode (full frame, then read shape from first render)
    subprocess.run([str(dumpraw), args.dng, str(out / "raw.raw")], check=True,
                   capture_output=True, text=True)
    raw_len = (out / "raw.raw").stat().st_size // 4 // 3

    def sky_rect(w: int, h: int):
        return (int(w * 0.10), int(w * 0.90), 0, int(h * 0.13))

    per_dr = {}
    for dr in (100, 200, 400):
        stage_dir = out / f"stage_dr{dr}"
        stage_dir.mkdir(parents=True, exist_ok=True)
        jpg = out / f"render_dr{dr}.jpg"
        env = {"FC_STAGE_DUMP": str(stage_dir), "PATH": "/usr/bin:/bin"}
        subprocess.run([str(harness), args.dng, str(pack), str(jpg),
                        args.grain, args.gsize, str(dr)],
                       check=True, capture_output=True, text=True, env=env)
        im = Image.open(jpg)
        w, h = im.size
        per_dr[dr] = (jpg, w, h, stage_dir)

    _, w0, h0, _ = per_dr[100]
    assert raw_len == w0 * h0, (raw_len, w0, h0)
    sky = sky_rect(w0, h0)
    results["stages"]["S0_raw_decode"] = stage_stats(load_raw(out / "raw.raw"), w0, h0, ref_lum, ev_white98, sky)
    if not args.keep:
        (out / "raw.raw").unlink()

    for dr in (100, 200, 400):
        jpg, w, h, stage_dir = per_dr[dr]
        postexp = stage_stats(load_raw(stage_dir / "postexp.raw"), w, h, ref_lum, ev_white98, sky)
        postdr = stage_stats(load_raw(stage_dir / "postdr.raw"), w, h, ref_lum, ev_white98, sky)
        a = np.asarray(Image.open(jpg), dtype=np.float64) / 255.0
        lum = a @ np.array([0.299, 0.587, 0.114])
        x0, x1, y0, y1 = sky
        s = lum[y0:y1, x0:x1]
        fin = {
            "sky_p50": float(np.percentile(s, 50)),
            "sky_p99": float(np.percentile(s, 99)),
            "sky_frac_ge_0.98": float((s >= 0.98).mean()),
            "black_p0.1": float(np.percentile(lum, 0.1)),
            "black_p1": float(np.percentile(lum, 1)),
        }
        results["stages"][f"DR{dr}"] = {"postexp": postexp, "postdr": postdr, "final_jpeg": fin}
        if not args.keep:
            for fn in ("postexp.raw", "postdr.raw"):
                (stage_dir / fn).unlink()

    print(f"pack={pack} refLum={ref_lum} evWhite98={ev_white98:.3f} midgrey_enc={midgrey_enc:.4f} frame={w0}x{h0} sky={sky}")
    print(f"{'stage':24s} {'skyEvP50':>9s} {'skyEvP99':>9s} {'sky>white98':>12s} {'skyEncP50':>10s} {'sky>=.98':>10s} {'blkP0.1':>9s} {'blkP1':>9s}")
    s0 = results["stages"]["S0_raw_decode"]
    print(f"{'S0 raw decode':24s} {s0['sky_ev_p50']:+9.2f} {s0['sky_ev_p99']:+9.2f} {s0['sky_frac_ev_ws_gt']:12.4f} {'-':>10s} {'-':>10s} {s0['black_p0.1']:9.4f} {s0['black_p1']:9.4f}")
    for dr in (100, 200, 400):
        r = results["stages"][f"DR{dr}"]
        pe, pd, fj = r["postexp"], r["postdr"], r["final_jpeg"]
        print(f"{'S1 postexp (DR'+str(dr)+')':24s} {pe['sky_ev_p50']:+9.2f} {pe['sky_ev_p99']:+9.2f} {pe['sky_frac_ev_ws_gt']:12.4f} {'-':>10s} {'-':>10s} {pe['black_p0.1']:9.4f} {pe['black_p1']:9.4f}")
        print(f"{'S2 postDR'+str(dr):24s} {pd['sky_ev_p50']:+9.2f} {pd['sky_ev_p99']:+9.2f} {pd['sky_frac_ev_ws_gt']:12.4f} {'-':>10s} {'-':>10s} {pd['black_p0.1']:9.4f} {pd['black_p1']:9.4f}")
        print(f"{'S3 JPEG DR'+str(dr):24s} {'-':>9s} {'-':>9s} {'-':>12s} {fj['sky_p50']:10.3f} {fj['sky_frac_ge_0.98']:10.4f} {fj['black_p0.1']:9.4f} {fj['black_p1']:9.4f}")
    (out / "stats.json").write_text(json.dumps(results, indent=1))
    print(f"json: {out / 'stats.json'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
