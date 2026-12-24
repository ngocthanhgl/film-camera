#!/usr/bin/env python3
"""Offline bake v2: pinned spektrafilm reference -> mobile factorization tables (spec §8.2, ADR-001).

Desktop/CI-only tool. NEVER bake on device. Physics comes exclusively from the
reference runtime via pipeline TAPS under lut_mode bake conditions
(spatial/stochastic off, auto-exposure off, print-comp off, halation boost off,
scanner B/W corrections off, unsharp off). Runtime scalars ship in scalars.json.

Working space is LINEAR ProPhoto RGB end-to-end (LUT-A input and LUT-C/C' output):
one pack serves both sRGB and Display P3 encodes (runtime converts at save).
B/W-point scalars (m/q) map the BAKED scan-path endpoints onto linear
white/black targets as a per-pixel Y scalar at runtime (scaling XYZ == scaling
linear RGB):
  Path N: paper curve d_min (white) / d_max (black) -> cmy_print -> rgb_out
          targets sRGB-encoded 0.95 white / 0.01 black (linear 0.8900 / 0.000774;
          spec §8.4 diffuse white 235-245, leaves 255 highlight headroom)
  Path P: film density 0 (white) / film curve d_max (black) -> cmy_film -> rgb_out
          targets linear 1.0 / 0.0 (slides clip honestly)
(The reference service's non-lut y_white/y_black include print-exposure
compensation that lut_mode disables, so they only reached ~0.84 linear / ~236
sRGB on the baked path — see docs/VERIFY.md.) Filming exposure factor for
Path P still comes from the reference service.

Outputs per pack dir:
  lut_a.f16       log10(linear ProPhoto) grid -> LINEAR film layer raw (pre-halation)
  lut_b.f16       cmy_film density -> log_e_print            (Path N)
  lut_c.f16       cmy_print density -> linear ProPhoto RGB   (Path N)
  lut_cp.f16      cmy_film density -> linear ProPhoto RGB    (Path P)
  film_curves.f32     log_exposure + FINAL normalized D-logH (DIR input density)
  film_curves0.f32    log_exposure + DIR-precorrected curves (runtime output interp)
  film_layers.f32     density_curves_layers (256 x 3ch x 3sublayer) for grain
  paper_curves.f32    log_exposure + paper curves sweep      (Path N)
  wires.json / scalars.json / pack.sha256

CI usage (see .github/workflows): clone reference @ REF_COMMIT, PYTHONPATH=<ref>/src,
pip install runtime deps only, then run per film (see workflows for exact commands).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path

REF_COMMIT = "3bb2c2d2801ff68b92019cf1dbcbb133d60832bc"  # ADR-001 pin

LOG_MIN, LOG_MAX = -4.0, 2.1      # lut_a input axes: log10(linear ProPhoto); ceiling ~126x for +2EV develop EV
RES_A = 65                        # spec §8.2 ~65^3
RES_BC = 41                       # spec §8.2 33-49^3
WORKING_GAMUT = "ProPhoto RGB"    # internal linear working space (D50)


def require_reference():
    try:
        from spektrafilm.runtime.api import digest_params, init_params  # noqa: F401
        from spektrafilm.runtime.pipeline import SimulationPipeline  # noqa: F401
        return True
    except Exception as e:  # pragma: no cover - env guard
        print(f"ERROR: spektrafilm reference not importable ({e}).\n"
              f"Install pinned commit {REF_COMMIT} (see docstring / CI workflow).", file=sys.stderr)
        sys.exit(2)


def make_pipeline(film_id: str, print_id: str | None, positive: bool, *, lut_mode: bool = True):
    from spektrafilm.runtime.params_builder import digest_params, init_params
    from spektrafilm.runtime.pipeline import SimulationPipeline

    params = init_params(film_profile=film_id, print_profile=print_id or film_id)
    params.io.scan_film = positive
    params.io.output_color_space = WORKING_GAMUT
    params.io.output_cctf_encoding = False  # linear out; runtime encodes at save
    params.io.crop = False                  # identity resize (ADR-001)
    params.io.upscale_factor = 1.0
    params.debug.lut_mode = lut_mode        # bake conditions (ADR-001)
    params = digest_params(params)
    return SimulationPipeline(params), params


def run_tap(pipeline, points, inject: str, collect: str, chunk: int = 200_000):
    import numpy as np
    outs = []
    for i in range(0, len(points), chunk):
        img = points[i:i + chunk].reshape(-1, 1, 3).astype(np.float64)
        out = pipeline.process(img, inject=inject, collect=collect)
        outs.append(np.asarray(out, dtype=np.float64).reshape(-1, 3))
    return np.concatenate(outs, axis=0)


def prophoto_y_row() -> tuple[float, float, float]:
    """Y row of linear ProPhoto RGB -> XYZ (D50), derived from the published
    primaries/whitepoint exactly as cpp/color.h rgbToXyz(kProPhotoPrim, kD50)."""
    import numpy as np
    primaries = [(0.7347, 0.2653), (0.1596, 0.8404), (0.0366, 0.0001)]
    white = (0.3457, 0.3585)

    def xy_to_xyz(x, y):
        return np.array([x / y, 1.0, (1.0 - x - y) / y])

    P = np.stack([xy_to_xyz(*p) for p in primaries], axis=1)  # columns = primaries
    W = xy_to_xyz(*white)
    S = np.linalg.solve(P, W)
    M = P * S[None, :]
    return tuple(float(v) for v in M[1])


def compute_bw_scalars(film_id: str, print_id: str | None, positive: bool):
    """m/q for black_white_xyz_correction calibrated against the BAKED scan path.

    The reference service's own y_white/y_black (non-lut, print exposure
    compensation active) do not match the tables we bake under lut_mode: paper
    white in LUT-C has linear ProPhoto Y ~0.69-0.71, so its m/q left white at
    ~0.84 linear (~236 sRGB) with a flat clipped highlight top. Measure white
    and black through the same lut_mode taps that produce LUT-C / LUT-C':
      Path N: cmy_print = paper curve d_min (paper white) / d_max (max black)
      Path P: cmy_film  = 0 (clear film white) / film curve d_max (max density)
    Y is linear ProPhoto luminance. Targets:
      Path N: paper white -> sRGB 0.95 encoded (linear 0.8900, ~242 8-bit),
              paper black -> sRGB 0.01 encoded (linear 0.000774, ~2 8-bit).
              This is the spec §8.4 diffuse-white range (235-245) and leaves
              highlight headroom below 255 so the baked film/paper shoulder
              is not crushed into the top code values (mapping paper white to
              1.0 clips all bright skies/walls flat to 255; beta.4 report).
              The 0.4% runtime veiling glare then lifts the black floor to
              ~15 and adds ~1-2 code values to highlights.
      Path P: clear film white -> 1.0 / max density -> 0.0 (slides clip
              honestly by design; unchanged).
    The filming exposure correction (Path P) still comes from the reference
    ColorReferenceService."""
    import numpy as np

    def srgb_decode_encoded(v: float) -> float:
        """Linear-light value of an sRGB-encoded level (IEC 61966-2-1 EOTF)."""
        return v / 12.92 if v <= 0.04045 else ((v + 0.055) / 1.055) ** 2.4

    pipeline, params = make_pipeline(film_id, print_id, positive, lut_mode=True)
    if positive:
        white_pt = np.zeros(3)
        black_pt = np.nanmax(np.asarray(params.film.data.density_curves, dtype=np.float64), axis=0)
        inject = "cmy_film"
    else:
        paper_curves = np.asarray(params.print.data.density_curves, dtype=np.float64)
        white_pt = np.nanmin(paper_curves, axis=0)
        black_pt = np.nanmax(paper_curves, axis=0)
        inject = "cmy_print"
    rgb = run_tap(pipeline, np.stack([white_pt, black_pt]), inject, "rgb_out")
    y_row = prophoto_y_row()
    y_white = float(np.dot(y_row, rgb[0]))
    y_black = float(np.dot(y_row, rgb[1]))
    if positive:
        white_level, black_level = 1.0, 0.0
        target_desc = "linear white/black 1.0/0.0 (Path P clear film / max density)"
    else:
        white_level, black_level = srgb_decode_encoded(0.95), srgb_decode_encoded(0.01)
        target_desc = "linear white/black 0.8900/0.000774 (sRGB-encoded 0.95/0.01; Path N paper white/black)"
    m = (white_level - black_level) / (y_white - y_black + 1e-10)
    q = black_level - m * y_black

    filming_factor = 1.0
    if positive:
        from spektrafilm.runtime.params_builder import digest_params, init_params
        from spektrafilm.runtime.pipeline import SimulationPipeline

        params = init_params(film_profile=film_id, print_profile=print_id or film_id)
        params.io.scan_film = True
        params.io.output_color_space = WORKING_GAMUT
        params.io.output_cctf_encoding = False
        params.scanner.white_correction = True
        params.scanner.black_correction = True
        params = digest_params(params)
        pipeline = SimulationPipeline(params)
        # 1px neutral run triggers the filming correction reference update.
        pipeline.process(np.full((1, 1, 3), 0.18), inject="rgb_in", collect="rgb_out")
        filming_factor = float(np.asarray(
            pipeline._color_reference_service.black_white_filming_exposure_correction(),
            dtype=np.float64).reshape(-1)[0])

    return {"enabled": True, "white_level": white_level, "black_level": black_level,
            "y_black": y_black, "y_white": y_white, "m": m, "q": q,
            "filming_exposure_factor": filming_factor,
            "calibration": f"baked scan-path endpoints (lut_mode taps) vs {target_desc}",
            "note": "Runtime: Ycorr=clamp(m*Y+q,0,1) (reference clip); scale=Ycorr/max(Y,1e-10) applied to linear RGB (== XYZ scaling). Filming factor multiplies linear layer raw before log10 (Path P)."}


def compute_print_factors(film_id: str, print_id: str) -> list[float]:
    """Auto print-exposure factors (normalize+compensate semantics) for EV -4..4 step .5,
    via reference PrintingStage._compute_exposure_factor_midgray per EV. Path N only."""
    import numpy as np
    from spektrafilm.model.illuminants import standard_illuminant
    from spektrafilm.runtime.params_builder import digest_params, init_params
    from spektrafilm.runtime.pipeline import SimulationPipeline

    factors = []
    for ev_i in range(-8, 9):
        ev = ev_i * 0.5
        params = init_params(film_profile=film_id, print_profile=print_id)
        params.io.scan_film = False
        params.camera.exposure_compensation_ev = float(ev)
        params.enlarger.print_exposure_compensation = True
        params.enlarger.normalize_print_exposure = True
        params = digest_params(params)
        pipeline = SimulationPipeline(params)
        stage = pipeline._printing_stage
        sensitivity = np.nan_to_num(10 ** np.asarray(stage._print.data.log_sensitivity, dtype=np.float64))
        illum = stage._enlarger_service.enlarger_filtered_illuminant(
            standard_illuminant(params.enlarger.illuminant))
        factors.append(float(np.asarray(stage._compute_exposure_factor_midgray(sensitivity, illum)).reshape(-1)[0]))
    return factors


def write_pack_bin(outdir: Path, args, wires: dict, scalars: dict) -> None:
    """Binary runtime manifest (layout MUST match cpp/pack.h). All LE.

    Header: magic[8]='FCPAK1\\0\\0', u32 version=1, u32 resA, u32 resBC,
    u32 pathPositive, u32 nFilmPts, u32 nPaperPts, u32 nLayersPts.
    Then 78 f32 in the exact order documented in cpp/pack.h (indices 0..77).
    """
    import struct
    h = scalars["halation"]; g = scalars["grain"]; d = scalars["dir_couplers"]; bw = scalars["bw_correction"]
    cmy_min = wires["cmy_film"]["d_min"]; cmy_max = wires["cmy_film"]["d_max"]
    if args.positive:
        p_min = p_max = [0.0, 0.0, 0.0]; n_paper = 0
    else:
        p_min = wires["lut_c"]["d_min"]; p_max = wires["lut_c"]["d_max"]; n_paper = wires["paper_curves"]["n"]
    f: list[float] = []
    f += [LOG_MIN, LOG_MAX]                                                     # 0,1
    f += list(cmy_min) + list(cmy_max) + list(p_min) + list(p_max)              # 2..13
    f += [float(x) for row in d["matrix"] for x in row]                         # 14..22
    f += [1.0 if d["active"] else 0.0, d["diffusion_size_um"], d["diffusion_tail_um"], d["diffusion_tail_weight"]]  # 23..26
    f += [1.0 if h["active"] else 0.0, h["boost_ev"], h["boost_range"], h["protect_ev"]]  # 27..30
    f += [h["scatter_amount"], h["scatter_spatial_scale"]]                      # 31,32
    f += list(h["scatter_core_um"]) + list(h["scatter_tail_um"]) + list(h["scatter_tail_weight"])  # 33..41
    f += [h["halation_amount"], h["halation_spatial_scale"]]                    # 42,43
    f += list(h["halation_strength"]) + list(h["halation_first_sigma_um"])      # 44..49
    f += [float(h["halation_n_bounces"]), h["halation_bounce_decay"], 1.0 if h["halation_renormalize"] else 0.0]  # 50..52
    f += [1.0 if g["active"] else 0.0, 1.0 if g["sublayers_active"] else 0.0, g["particle_area_um2"]]  # 53..55
    f += list(g["particle_scale"]) + list(g["particle_scale_layers"])           # 56..61
    f += list(g["density_min"]) + list(g["uniformity"])                         # 62..67
    f += [g["blur"], g["blur_dye_clouds_um"], g["micro_structure"][0], g["micro_structure"][1]]  # 68..71
    f += [1.0 if bw["enabled"] else 0.0, bw["m"], bw["q"]]                      # 72..74
    f += [scalars["scanner"]["unsharp_mask"][0], scalars["scanner"]["unsharp_mask"][1]]  # 75,76
    f += [scalars["density_curve_gamma"]]                                       # 77
    # Extras (index >=78, optional for older packs): 78 filming_bw_factor, 79..95 print factors EV -4..4 (.5)
    f += [float(bw.get("filming_exposure_factor", 1.0))]
    if args.positive:
        f += [0.0] * 17
    else:
        pf = compute_print_factors(args.film, args.print_id)
        assert len(pf) == 17
        f += pf
    assert len(f) == 96, len(f)
    header = struct.pack("<8s7I", b"FCPAK1\x00\x00", 1, args.res_a, args.res_bc,
                         1 if args.positive else 0, wires["film_curves"]["n"], n_paper,
                         wires["film_layers"]["shape"][0])
    (outdir / "pack.bin").write_bytes(header + struct.pack(f"<{len(f)}f", *f))


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--film", required=True, help="spektrafilm film profile id, e.g. kodak_portra_400")
    ap.add_argument("--print", dest="print_id", default="kodak_portra_endura")
    ap.add_argument("--positive", action="store_true", help="Path P: scan_film (Classic Chrome candidate)")
    ap.add_argument("--res-a", type=int, default=RES_A)
    ap.add_argument("--res-bc", type=int, default=RES_BC)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    require_reference()
    import numpy as np
    outdir = Path(args.out)
    outdir.mkdir(parents=True, exist_ok=True)
    pipeline, params = make_pipeline(args.film, args.print_id, args.positive, lut_mode=True)

    profile = params.film
    paper = params.print
    film_curves = np.asarray(profile.data.density_curves, dtype=np.float64)
    log_exp = np.asarray(profile.data.log_exposure, dtype=np.float64)
    norm_curves = film_curves - np.nanmin(film_curves, axis=0)

    # --- LUT-A: log10(linear ProPhoto) grid -> linear layer raw ---
    axes_a = np.linspace(LOG_MIN, LOG_MAX, args.res_a)
    grid = np.stack(np.meshgrid(axes_a, axes_a, axes_a, indexing="ij"), axis=-1).reshape(-1, 3)
    log_e = run_tap(pipeline, 10 ** grid, "rgb_in", "log_e_film")
    (10 ** log_e).reshape(args.res_a, args.res_a, args.res_a, 3).astype("<f2").tofile(outdir / "lut_a.f16")

    wires = {
        "reference_commit": REF_COMMIT,
        "film": args.film, "print": (None if args.positive else args.print_id),
        "path": "P" if args.positive else "N", "working_gamut": WORKING_GAMUT,
        "lut_a": {"res": args.res_a, "input": "log10(linear ProPhoto RGB)", "log_min": LOG_MIN, "log_max": LOG_MAX,
                  "output": "linear film layer raw (pre-halation)"},
    }
    dmin_film = -np.asarray(params.film_render.grain.density_min, dtype=np.float64)
    dmax_film = np.nanmax(film_curves, axis=0)
    wires["cmy_film"] = {"d_min": dmin_film.tolist(), "d_max": dmax_film.tolist()}

    if not args.positive:
        axes_b = [np.linspace(dmin_film[c], dmax_film[c], args.res_bc) for c in range(3)]
        gridb = np.stack(np.meshgrid(*axes_b, indexing="ij"), axis=-1).reshape(-1, 3)
        log_ep = run_tap(pipeline, gridb, "cmy_film", "log_e_print")
        log_ep.reshape(args.res_bc, args.res_bc, args.res_bc, 3).astype("<f2").tofile(outdir / "lut_b.f16")
        wires["lut_b"] = {"res": args.res_bc, "input": "cmy_film density", "output": "log_e_print"}

        pcurves = np.asarray(paper.data.density_curves, dtype=np.float64)
        dmin_p, dmax_p = np.nanmin(pcurves, axis=0), np.nanmax(pcurves, axis=0)
        axes_c = [np.linspace(dmin_p[c], dmax_p[c], args.res_bc) for c in range(3)]
        gridc = np.stack(np.meshgrid(*axes_c, indexing="ij"), axis=-1).reshape(-1, 3)
        rgb = run_tap(pipeline, gridc, "cmy_print", "rgb_out")
        rgb.reshape(args.res_bc, args.res_bc, args.res_bc, 3).astype("<f2").tofile(outdir / "lut_c.f16")
        wires["lut_c"] = {"res": args.res_bc, "input": "cmy_print density", "output": f"linear {WORKING_GAMUT}",
                          "d_min": dmin_p.tolist(), "d_max": dmax_p.tolist()}
        lo = float(np.nanmin(np.asarray(paper.data.log_exposure))); hi = float(np.nanmax(np.asarray(paper.data.log_exposure)))
        sweep_axis = np.linspace(lo, hi, 4096)
        mid = float(np.mean(sweep_axis))
        sweeps = []
        for c in range(3):
            pts = np.full((len(sweep_axis), 3), mid); pts[:, c] = sweep_axis
            sweeps.append(run_tap(pipeline, pts, "log_e_print", "cmy_print")[:, c])
        np.stack([sweep_axis] + sweeps, axis=1).astype("<f4").tofile(outdir / "paper_curves.f32")
        wires["paper_curves"] = {"log_exposure_min": lo, "log_exposure_max": hi, "n": 4096}
    else:
        axes_c = [np.linspace(dmin_film[c], dmax_film[c], args.res_bc) for c in range(3)]
        gridc = np.stack(np.meshgrid(*axes_c, indexing="ij"), axis=-1).reshape(-1, 3)
        rgb = run_tap(pipeline, gridc, "cmy_film", "rgb_out")
        rgb.reshape(args.res_bc, args.res_bc, args.res_bc, 3).astype("<f2").tofile(outdir / "lut_cp.f16")
        wires["lut_cp"] = {"res": args.res_bc, "input": "cmy_film density", "output": f"linear {WORKING_GAMUT}"}

    # --- Film curves: final (normalized) + DIR-precorrected (curves_0) + grain layers ---
    np.stack([log_exp] + [norm_curves[:, c] for c in range(3)], axis=1).astype("<f4").tofile(outdir / "film_curves.f32")
    wires["film_curves"] = {"n": int(len(log_exp))}

    from spektrafilm.model.couplers import (compute_density_curves_before_dir_couplers,
                                            compute_dir_couplers_matrix)
    dc = params.film_render.dir_couplers
    matrix = compute_dir_couplers_matrix(dc) * float(dc.amount)
    curves_0 = compute_density_curves_before_dir_couplers(
        norm_curves, log_exp, matrix, positive=(profile.info.type == "positive"))
    np.stack([log_exp] + [curves_0[:, c] for c in range(3)], axis=1).astype("<f4").tofile(outdir / "film_curves0.f32")
    wires["film_curves0"] = {"n": int(len(log_exp))}

    layers = np.asarray(profile.data.density_curves_layers, dtype=np.float64)  # (256,3,3)
    layers.astype("<f4").tofile(outdir / "film_layers.f32")
    wires["film_layers"] = {"shape": list(layers.shape), "order": "log_point x sublayer x channel (profile JSON layout; verified vs interp_density_cmy_layers)"}

    # --- Scalars from NON-lut digest (stock specifics applied; lut_mode zeroes spatial params) ---
    from spektrafilm.runtime.params_builder import digest_params as _digest, init_params as _init
    _p = _init(film_profile=args.film, print_profile=args.print_id)
    _p.io.scan_film = args.positive
    _p = _digest(_p)
    h, g = _p.film_render.halation, _p.film_render.grain
    # post-beta.83 local (owner directive): Kodak Gold 200 halation strengths
    # overridden to the v2 triangulated coefficients -- ENS 500T measured
    # coeff_R 0.139 x filmlabpro Gold/500T published intensity ratio
    # (0.10/0.08) = 0.174, gains (1, 0.20, 0.05) from the filmlabpro Gold
    # tint -- so Mode A and Mode B Gold defaults (halationScale 1.0) carry
    # the same halation amount. Deviates from the pinned spektrafilm
    # weak-AH preset (0.08/0.02/0.0) by owner instruction; every other
    # stock unchanged. Sigma/bounces stay preset. See docs/VERIFY.md.
    if args.film == "kodak_gold_200":
        h.halation_strength = (0.174, 0.0348, 0.0087)
    scalars = {
        "note": "Runtime-applied scalars (NOT baked). B/W corrections ON (our DECISION, spec §8.4/§8.1-P); boost uses frame max.",
        "density_curve_gamma": float(_p.film_render.density_curve_gamma),
        "halation": {
            "active": bool(h.active), "boost_ev": float(h.boost_ev), "boost_range": float(h.boost_range),
            "protect_ev": float(h.protect_ev),
            "scatter_amount": float(h.scatter_amount), "scatter_spatial_scale": float(h.scatter_spatial_scale),
            "scatter_core_um": [float(x) for x in h.scatter_core_um],
            "scatter_tail_um": [float(x) for x in h.scatter_tail_um],
            "scatter_tail_weight": [float(x) for x in h.scatter_tail_weight],
            "halation_amount": float(h.halation_amount), "halation_spatial_scale": float(h.halation_spatial_scale),
            "halation_strength": [float(x) for x in h.halation_strength],
            "halation_first_sigma_um": [float(x) for x in h.halation_first_sigma_um],
            "halation_n_bounces": int(h.halation_n_bounces), "halation_bounce_decay": float(h.halation_bounce_decay),
            "halation_renormalize": bool(h.halation_renormalize),
        },
        "dir_couplers": {
            # Diffusion scalars from the NON-lut digest (_p): lut_mode zeroes
            # diffusion_size_um (params_builder deactivate-spatial), which
            # previously baked F24=0 and silently disabled runtime DIR spatial
            # blur in every pack (beta.47 fix; matrix itself was unaffected).
            "active": bool(_p.film_render.dir_couplers.active), "amount": float(_p.film_render.dir_couplers.amount),
            "matrix": [[float(x) for x in row] for row in matrix],
            "diffusion_size_um": float(_p.film_render.dir_couplers.diffusion_size_um),
            "diffusion_tail_um": float(_p.film_render.dir_couplers.diffusion_tail_um),
            "diffusion_tail_weight": float(_p.film_render.dir_couplers.diffusion_tail_weight),
        },
        "grain": {
            "active": bool(g.active), "sublayers_active": bool(g.sublayers_active),
            "particle_area_um2": float(g.particle_area_um2),
            "particle_scale": [float(x) for x in g.particle_scale],
            "particle_scale_layers": [float(x) for x in g.particle_scale_layers],
            "density_min": [float(x) for x in g.density_min],
            "uniformity": [float(x) for x in g.uniformity],
            "blur": float(g.blur), "blur_dye_clouds_um": float(g.blur_dye_clouds_um),
            "micro_structure": [float(x) for x in g.micro_structure],
            "n_sub_layers": int(g.n_sub_layers),
        },
        "scanner": {"unsharp_mask": [float(x) for x in _p.scanner.unsharp_mask],
                    "lens_blur": float(_p.scanner.lens_blur)},
        "bw_correction": compute_bw_scalars(args.film, args.print_id, args.positive),
        "profile_type": profile.info.type,
    }
    (outdir / "wires.json").write_text(json.dumps(wires, indent=2))
    (outdir / "scalars.json").write_text(json.dumps(scalars, indent=2))
    write_pack_bin(outdir, args, wires, scalars)

    hh = hashlib.sha256()
    for name in sorted(p.name for p in outdir.iterdir() if p.name != "pack.sha256"):
        hh.update((outdir / name).read_bytes())
    (outdir / "pack.sha256").write_text(hh.hexdigest() + "\n")
    print(f"baked {args.film} ({'P' if args.positive else 'N'}) -> {outdir}  pack={hh.hexdigest()[:16]}...")
    print("NEXT (mandatory): bake/validate.py ΔE gate — tables untrusted until it passes (spec §8.2/§13).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
