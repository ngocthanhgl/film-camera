#!/usr/bin/env python3
"""Render a stock/scene matrix with explicit native parameters and report sanity metrics.

This checks routing, completion, numerical output and gross tonal regressions.
It is NOT a claim of real-film fidelity: that requires matched scene references.
"""
from __future__ import annotations

import argparse
import json
import re
import subprocess
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--bench", type=Path, required=True)
    ap.add_argument("--packs", type=Path, required=True)
    ap.add_argument("--dng", type=Path, action="append", required=True)
    ap.add_argument("--stock", action="append", help="Pack directory name; repeatable")
    ap.add_argument("--mode", type=int, choices=(0, 1, 2), default=0)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--long-edge", type=int, default=1000)
    args = ap.parse_args()
    packs = sorted(p for p in args.packs.iterdir()
                   if p.is_dir() and "__" not in p.name
                   and ((p / "sim_lut.f16").is_file() if args.mode == 1 else (p / "pack.bin").is_file()))
    if args.stock:
        wanted = set(args.stock)
        packs = [p for p in packs if p.name in wanted]
    if not packs:
        raise SystemExit("no packs selected")
    repo = Path(__file__).resolve().parent.parent
    sim_defaults = re.findall(
        r'"([a-z0-9_]+)" -> Defaults\(([0-9.]+)f, ([0-9.]+)f',
        (repo / "app/src/main/java/com/filmcamera/domain/DigitalSimDefaults.kt").read_text())
    sim_defaults = {pid: (float(gs), float(gz)) for pid, gs, gz in sim_defaults}
    film_source = (repo / "app/src/main/java/com/filmcamera/domain/Film.kt").read_text()
    physics_halation = {}
    for match in re.finditer(r'profileId = "([^"]+)"', film_source):
        pid = match.group(1)
        start = match.start()
        nxt = film_source.find("profileId = \"", match.end())
        block = film_source[start:nxt if nxt > 0 else len(film_source)]
        m = re.search(r"halationScaleDefault = ([0-9.]+)f", block)
        base = float(m.group(1)) if m else 1.0
        d = re.search(r"digitalHalationScaleDefault = ([0-9.]+)f", block)
        dig = float(d.group(1)) if d else (0.0 if base == 0 else 1.0)
        physics_halation[pid] = (base, dig)
    args.out.mkdir(parents=True, exist_ok=True)
    scratch = args.out / ".render.jpg"
    report = []
    for dng in args.dng:
        for pack in packs:
            name = f"{dng.stem}__{pack.name}__mode{args.mode}"
            # Mirror current app defaults resolved from the committed Kotlin tables.
            physics_h = physics_halation.get(pack.name, (1.0, 1.0))[0]
            digital_h = physics_halation.get(pack.name, (1.0, 1.0))[1]
            if args.mode == 1:
                grain, size = sim_defaults.get(pack.name, (0.5, 0.9))
            elif args.mode == 2:
                grain, size = 2.0, 2.8
            else:
                grain, size = 1.0, 1.0
            halation = digital_h if args.mode == 1 else physics_h
            bloom = 0.8 if args.mode == 2 else 0.0
            auto_print = 0 if args.mode == 1 else 1
            blur = 0 if args.mode == 1 else 6
            veil = 0.0003 if args.mode != 1 else 0.0
            cmd = [str(args.bench), str(dng), str(pack), str(scratch),
                   str(grain), str(size), str(halation), str(blur), str(auto_print),
                   "1", str(veil), str(args.mode), str(bloom)]
            proc = subprocess.run(cmd, capture_output=True, text=True, timeout=180)
            row = {"scene": dng.stem, "stock": pack.name, "mode": args.mode,
                   "returnCode": proc.returncode,
                   "params": {"grain": grain, "grainSize": size, "halation": halation,
                              "scannerBlurUm": blur, "autoPrint": bool(auto_print), "printGamma": 1,
                              "viewGlare": veil, "bloom": bloom}}
            if proc.returncode != 0 or not scratch.is_file():
                row["error"] = (proc.stdout + proc.stderr)[-2000:]
                report.append(row)
                print("FAIL", name, row["error"], flush=True)
                continue
            with Image.open(scratch) as source:
                im = source.convert("RGB")
                scale = args.long_edge / max(im.size)
                if scale < 1:
                    im = im.resize((round(im.width * scale), round(im.height * scale)), Image.Resampling.LANCZOS)
                im.save(args.out / f"{name}.jpg", quality=92)
            a = np.asarray(im, dtype=np.float32) / 255.0
            y = a.mean(axis=2)
            row.update({
                "size": [im.width, im.height],
                "finite": bool(np.isfinite(a).all()),
                "p01": round(float(np.percentile(y, 0.1)), 5),
                "p50": round(float(np.percentile(y, 50)), 5),
                "p99": round(float(np.percentile(y, 99)), 5),
                "nearBlack": round(float(np.mean(y < 0.02)), 5),
                "nearWhite": round(float(np.mean(y > 0.98)), 5),
                "std": round(float(y.std()), 5),
            })
            report.append(row)
            print(name, row["p50"], row["p99"], row["nearBlack"], flush=True)
    scratch.unlink(missing_ok=True)
    (args.out / "report.json").write_text(json.dumps(report, indent=2) + "\n")
    failures = [r for r in report if r["returnCode"] != 0 or not r.get("finite") or r.get("std", 0) <= 0.005]
    (args.out / "summary.json").write_text(json.dumps({"renders": len(report), "failures": failures}, indent=2) + "\n")
    if failures:
        raise SystemExit(f"{len(failures)} regression failures; see summary.json")


if __name__ == "__main__":
    main()
