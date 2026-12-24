#!/usr/bin/env python3
"""Pack-completeness assertion (run unconditionally after cache restore, before Gradle).

The bake step is skipped on a packs-cache hit; without this check a stale or
partial cache (or a forgotten cache-key bump) would ship an APK whose new film
packs are missing entirely. Profile ids are read from Film.kt so a newly added
stock is covered automatically."""
from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
UNIVERSAL = [
    "pack.bin", "pack.sha256", "lut_a.f16", "film_curves.f32",
    "film_curves0.f32", "film_layers.f32", "scalars.json", "wires.json",
]


def main() -> int:
    filmKt = (ROOT / "app/src/main/java/com/filmcamera/domain/Film.kt").read_text(encoding="utf-8")
    # Digital-only sim entries (beta.82: bastibe_* simOnly) have packs_sim
    # packs only - never expect a physics pack for them.
    _matches = list(re.finditer(r'profileId = "([^"]+)"', filmKt))
    profile_ids = []
    for i, m in enumerate(_matches):
        end = _matches[i + 1].start() if i + 1 < len(_matches) else len(filmKt)
        if "simOnly = true" in filmKt[m.start():end]:
            continue
        profile_ids.append(m.group(1))
    if not profile_ids:
        print("check_packs: no profile ids parsed from Film.kt", file=sys.stderr)
        return 1
    # Alt-paper packs ("<film>__<paper>") for cine stocks with altPaperProfileId:
    alt_packs = []
    prof_starts = [(m.start(), m.group(1)) for m in re.finditer(r'profileId = "([^"]+)"', filmKt)]
    for m in re.finditer(r'altPaperProfileId = "([^"]+)"', filmKt):
        owner = None
        for start, pid in prof_starts:
            if start <= m.start():
                owner = pid
            else:
                break
        if owner:
            alt_packs.append(f"{owner}__{m.group(1)}")
    expected = profile_ids + alt_packs
    packs = ROOT / "app/src/main/assets/packs"
    missing = []
    for pid in expected:
        d = packs / pid
        for name in UNIVERSAL:
            f = d / name
            if not f.exists() or f.stat().st_size == 0:
                missing.append(f"{pid}/{name}")
        pos = (d / "lut_cp.f16").exists()
        neg = (d / "lut_b.f16").exists() and (d / "lut_c.f16").exists() and (d / "paper_curves.f32").exists()
        if not (pos or neg):
            missing.append(f"{pid}/(lut_cp.f16 or lut_b.f16+lut_c.f16+paper_curves.f32)")
    if missing:
        print("check_packs: MISSING pack files:", file=sys.stderr)
        for m in missing:
            print(f"  {m}", file=sys.stderr)
        return 1
    print(f"check_packs: all {len(expected)} film packs complete ({len(profile_ids)} films + {len(alt_packs)} alt-paper)")
    # Digital-sim packs (beta.61): same 18 profile ids, sim file set + exact LUT size.
    SIM_UNIVERSAL = ["sim_lut.f16", "sim.bin", "scalars.json", "PROVENANCE.txt", "pack.sha256"]
    sim_missing = []
    for pid in profile_ids:
        d = ROOT / "app/src/main/assets/packs_sim" / pid
        for name in SIM_UNIVERSAL:
            f = d / name
            if not f.exists() or f.stat().st_size == 0:
                sim_missing.append(f"packs_sim/{pid}/{name}")
        lut = d / "sim_lut.f16"
        # beta.74: per-slot LUT res (header-driven, engine accepts 16..64;
        # gold warp10 slot bakes 64^3). Read res from sim.bin header.
        want_res = 33
        sb_hdr = d / "sim.bin"
        if sb_hdr.exists() and sb_hdr.stat().st_size >= 20:
            import struct as _st
            want_res = _st.unpack_from("<8sIII", sb_hdr.read_bytes()[:20])[2]
        if lut.exists() and lut.stat().st_size != want_res ** 3 * 3 * 2:
            sim_missing.append(f"packs_sim/{pid}/sim_lut.f16 (bad size {lut.stat().st_size}, want {want_res**3*6} for res={want_res})")
        sb = d / "sim.bin"
        if sb.exists() and sb.stat().st_size != 20 + 96 * 4:
            sim_missing.append(f"packs_sim/{pid}/sim.bin (bad size {sb.stat().st_size})")
    if sim_missing:
        print("check_packs: MISSING sim pack files:", file=sys.stderr)
        for m in sim_missing:
            print(f"  {m}", file=sys.stderr)
        return 1
    print(f"check_packs: all {len(profile_ids)} digital-sim packs complete")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
