# VERIFY ledger — spec [VERIFY] items

Resolved at M0 (2026-12-13) unless marked OPEN. "Resolved" = checked against
primary source (pinned reference tree / official Android docs), not assumed.

## Resolved
| Item | Resolution | Source |
|---|---|---|
| Film/paper profile IDs (§9) | `kodak_portra_400`, `kodak_gold_200`, `fujifilm_c200`, `fujifilm_provia_100f`, `kodak_kodachrome_64`; papers `kodak_portra_endura`, `kodak_endura_premier`, `fujifilm_crystal_archive_typeii` | pinned `data/profiles/*.json` |
| Classic Chrome bases exist (§9) | Both Provia 100F + Kodachrome 64 present ⇒ fit both, keep lower ΔE | pinned tree |
| Lut topology splits (§3, §8.2) | 3lut = L1→log_e_film, L2→cmy_film, L3→rgb_out; halation@L1, grain@cmy_film w/ d_min=−0.2. See ADR-001 | `builders.py`, `bundle_text.py` |
| Stage order/math (§5) | Confirmed in `pipeline.py`+stages; halation pre-log10 on linear raw; DIR+grain inside develop | pinned tree |
| CameraX 1.7 API (§6.1) | 1.7.0; `SessionConfig`+`Preview.setSurfaceProvider`+`awaitInstance`; viewfinder built-in gestures (1.7.0+) | developer.android.com/media/camera/camerax/compose |
| Compose/M3 versions (§11.2) | compose 1.13.1, material3 1.5.0 stable; camera 1.7.0; work 2.12.0; lifecycle 2.11.1; room 2.8.5 | androidx releases table 2026-12-03 |
| Halation 5× claim (§9, §13) | Portra preset R-strength 0.015 vs Gold/C200 0.08 ≈ 5.3× | `params_builder._HALATION_PRESETS` |
| B/W correction factorizability (§8.4) | Stock-constant scalars (m,q from stock curves), not image-adaptive ⇒ keep out of tables | `color_reference.py` |
| LUT licence (§3/§4) | CC BY-SA 4.0 for profiles/LUTs at this pin (spec text stale) | `SPEKTRAFILM_LICENSE.txt` |

## OPEN — need hardware / desktop build / owner
| Item | Needed | Blocks |
|---|---|---|
| M0 goldens: target-phone DNGs → reference outputs, look sign-off, per-film defaults (§13 Phase 0) | Physical Pixel/Galaxy + charts | M2/M3 exit sign-off |
| K_device per model; DNG matrix daylight/tungsten (§13) | Grey card + chart on each target model | M8 |
| OEM RAW purity per device (§15) | Test DNGs per model | M1/M2 |
| Vulkan/OpenCL availability; foreground-service type for targetSdk (§12) | Target devices + final targetSdk | M5 |
| AGP/Kotlin exact pins compatible with BOM 2026.11.01 + compileSdk 37.1 (§11.2) | First desktop/Android Studio build (this env: no SDK, aarch64 host — aapt2 is x86_64) | APK build |
| Scanner white target 235–245/255 per film (§8.4) | Visual tuning vs M0 goldens | M5 |
| Fuji X RAW+Chrome JPEG pairs for M8 fit (§9) | Fuji X camera, neutral settings | M8 (start collection at M0) |
| C200 = old emulsion vs 2021+ "Fujifilm 200" (§9) | Owner confirmation | M3 bake choice |
| Haptic constant names, icon/mono-font licences (§11.3) | SDK docs at build; pick fonts (Roboto Mono/JetBrains Mono) | M6 |
| darktable module licence (§3) | Only if redistributing darktable outputs/code — goldens for testing only | — |
| minSdk/targetSdk final (scaffold: 26/36) | Revisit vs CameraX 1.7 + FGS rules at build | M1/M5 |

## Smoke evidence (2026-12-13, Termux aarch64 host)
- Pure-Kotlin core: 35 JVM tests pass (`tools/run_core_tests.sh`, JDK21 + kotlinc 2.5.0).
- Gradle wrapper generated (8.13); `./gradlew help` resolves all plugin pins and fails only at
  "SDK location not found" (expected here). Version existence checked live: AGP 8.13.1, Kotlin 2.2.21,
  CameraX 1.7.0, Compose BOM 2026.11.01, Work 2.12.0 all resolve.
- Bake/validate plumbing smoke-tested against the pinned reference using import stubs for
  GUI/IO-only deps (exiv2/OpenImageIO/lensfunpy/rawpy/skimage/numba — NOT usable for goldens,
  desktop env required): tap-based bake produces correct wires/scalars (Portra halation σ=65µm,
  strength 0.015). Tetrahedral sampler unit-verified exact on linear fields (err ~1e-15).
  Tap-by-tap diagnosis at 5³/17³ shows pure interpolation-error scaling (stage-A MAE 0.27→0.029 dex
  for 4× finer grid) — no chain bug found. Full-res (65³) ΔE gate (spec §13) remains a desktop M3 step.
- Reference Python deps unavailable natively here (numba/scikit-image: no cp314/aarch64 wheels);
  colour-science/scipy/numpy import fine. Goldens + full bake = desktop.

## CI evidence (2026-12-13, tag v0.2.0-alpha.1 @ c7b6d36)
- Bake (CI, pinned reference, real deps): all 4 packs baked; **ΔE gate passed** (mean ≤1.0, p95 ≤2.5, n=100000, both paths).
- Core JVM tests pass; debug APK builds; signed release APK/AAB published (25.3MB/24.3MB, packs + native lib inside, v2 signature).
- Host verification before CI: colour matrices vs colour-science (exact to ~0.5% Bradford variant diff);
  DNG synthetic-neutral test (grey→ProPhoto grey 0.530); engine neutral render (154 grey, exact);
  tetra sampler exact on linear fields; grain layer-layout bug ([log][sublayer][channel]) found via stage means and fixed.

## Known v1 deviations (documented, deliberate)
- Tone range + veiling glare (v1.0.11-beta.4): the runtime B/W correction m/q was calibrated against the reference service's non-lut `y_white`/`y_black` (0.786–0.827 linear ProPhoto Y, because they include print-exposure compensation that `lut_mode` disables), while the baked LUT-C paper white is only Y ≈ 0.693–0.712. Paper white therefore mapped to ~0.84 linear (~236 sRGB) and highlights plateaued at ~222–235 with no true whites. `bake_tables.compute_bw_scalars` now measures white/black through the same `lut_mode` taps that bake LUT-C / LUT-C′ (Path N: `cmy_print` at paper curve d_min/d_max; Path P: `cmy_film` at 0/d_max), uses the linear ProPhoto Y row from `rgbToXyz(kProPhotoPrim, kD50)`, and maps white→1.0 / black→0.0 linear (sRGB 255 / 0); the Path-P filming exposure factor still comes from the reference service. Veiling glare (reference `add_glare` is disabled under `lut_mode`) is now a constant neutral linear-ProPhoto veil applied after the B/W correction on Path N only, default 0.4% (`DEFAULT_VIEW_GLARE = 0.004`, identical defaults in engine.h/JNI, `EngineParams`, `DevelopWorker`, `Prefs.FailedJob` and the Viewer sheet), lifting the black floor to sRGB ~14 and letting highlights roll to 255. The reference glare's spatial lognormal variation stays off (deterministic per-pixel contract). Re-develop exposes it as "Veiling glare" 0–2.0% in 0.1% steps.
- Denoise: gentle chroma-only blur instead of SENSOR_NOISE_PROFILE-aware denoise (§7.7); luma untouched.
- Lens shading (v1.0.11-beta.6): raw capture requests `STATISTICS_LENS_SHADING_MAP_MODE_ON` plus the best supported non-OFF `SHADING_MODE` (`HIGH_QUALITY`, else `FAST`; Camera2 returns an identity map when shading is OFF, which left real corner vignetting uncorrected). The returned `STATISTICS_LENS_SHADING_CORRECTION_MAP` (`cols×rows`, channel order `[R, Geven, Godd, B]`, gains ≥1) is saved next to the DNG as `frame_####.lsm` (`FLSM` v1: magic + big-endian int32 version/cols/rows + big-endian float32 gains row-major), exported with Keep RAW, deleted with the DNG when Keep RAW is off/capture fails, and applied in `dng.cpp` after black/white levels and before WB/demosaic by bilinear interpolation over the active-area plane per CFA channel (green even/odd by active row parity), regardless of `SENSOR_INFO_LENS_SHADING_APPLIED` (complete map when false, residual map when true). Missing/corrupt sidecars are non-fatal; `debug.json` records `lsm/lsmCols/lsmRows/lsmMin/lsmMax/lsmCenterR/lsmCornerR`; if the HAL rejects the shading request keys capture retries once without them.
- Dither: interleaved gradient noise instead of blue-noise texture (§10).
- PNG16: not yet (JPEG path only; worker fails honestly if requested).
- XMP: EXIF ImageDescription carries film/engine/pack provenance; full XMP deferred (§10).
- Proof thumbnail: last finished photo (no instant proof frame from RAW capture in v1).
- Classic Chrome base = Provia 100F candidate; M8 ΔE fit vs Fuji X pairs still pending (no Fuji camera yet).
- K_device = 1.0 pending per-model grey-card calibration (M8); on-device DNG goldens pending hardware.
- Auto print exposure is keyed to the capture wheel EV (reference `camera.exposure_compensation_ev` equivalent, threaded through worker→JNI as `sceneEv`); the +1.0 develop baseline and re-develop rescue EV are intentional lifts outside that compensation. (Keying at 0 previously left wheel exposure uncompensated: +2 EV blew highlights pink, −1 EV stayed crushed.)
- Positive-film grain mapping (runtime `grain.cpp`, v0.5.3): `interp_density_cmy_layers` negates both the density axis and the query for `profile_type == positive`; the two clamp bounds were swapped, returning the maximum layer density for every pixel below Dmax. Result: every Path-P stock (Kodachrome 64, Velvia 100, Provia 100F) rendered as a near-black frame with bright edge strips where density exceeded Dmax. Fixed to match the reference formula; verified that the summed sublayer densities now reconstruct the input pixel density exactly (0→0, 2.0→2.0 on all three positive packs). Note the CI ΔE gate only validates baked tables, not this runtime stage — hence it passed.
- JPEG EXIF (v0.5.3): metadata was written through a ContentResolver `"rw"` file descriptor inside `runCatching`, so on providers that return a read-only fd every photo shipped with **no EXIF at all** (Roll grouping, viewer metadata and external tooling all empty). `MediaSaver.saveJpeg` now encodes and tags a temp JPEG with file-based `ExifInterface`, then streams it into MediaStore; provenance string format unchanged.
- Physical lens switching (v0.5.4/v0.5.5) was **replaced in v0.5.6** by zoom on one logical session: binding the real physical camera (Camera2 ID from the logical multi-camera's `physicalCameraInfos`) is accepted by this device's HAL in 8-17 ms (`boundId=4/3`, `selectorPhysical=4/3`) but never delivers a capture result, so every UW/TELE tap waited out the settle window and fell back; any logical rebind with a RAW output re-emits a `SurfaceRequest` and stalls 3-9 s before `streamState=1`. v0.5.7 keeps that single session but **always binds at 1.0** and applies the selected lens only after the first streaming frame: a session created at tele × restored pinch (3.47 × 1.994 = 6.92) stayed `activePhysical=2` and then refused every later UW tap (14:48:09 log), while a session bound at 1.0/0.74 handed off correctly in the same build (14:47:57 log). Lens ratios are now the 35 mm-equivalent (angle) ratios, `15/23 = 0.652` UW and `85/23 = 3.696` tele, because CameraX's focal-length `intrinsicZoomRatio` reports 0.74/3.47 and 3.47 is **below** the periscope's native 3.7x, which keeps this HAL on the main sensor. Nothing is unbound/rebound; `activePhysical=...` from `ANDROID_LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID` still proves optical vs digital.
- Device evidence (v0.5.6/v0.5.7 logs): topology `logical=0` with physical children `2` (main 6.54 mm), `3` (tele 22.48 mm), `4` (UW 2.32 mm), zoom range 0.67-10x. A UW shot taken through the logical session at zoom 0.652 is a real UW DNG (focal length tag 2.32 mm) and the probe reported `activePhysical=4`, i.e. logical zoom is genuinely optical for UW here. At tele 3.695 the active sensor stayed `2` in a dim indoor sample (ISO 339, 1/33 s), which may be HAL low-light policy; the 14:55 test frames were bright (ISO 72, 1/385 s) but all three were captured on main at 1.0 (DNG focal 6.54 mm, full 4080×3056 crop) and no lens-tap line appears after 14:48:20, so v0.5.7 logs every tap, the bind/deferred zoom, each capture's lens/pinch/zoom/activePhysical, and the actual frame number. The old RAW check also accepted `BACKWARD_COMPATIBLE` as RAW; it now requires `REQUEST_AVAILABLE_CAPABILITIES_RAW` and logs each physical camera's capability list.
- Main-sensor CFA check (v0.5.7): the new main DNG declares `BGGR` (`2,1,1,0`) with `cfaCostDeclared=0.0002` and `cfaUsed=----`, so the v0.5.6 phase detector correctly leaves a well-tagged sensor alone; offline render is neutral (mean sRGB 0.267/0.266/0.264).
- Added stocks (v1.0.05 round): the remaining filming profiles in the pinned spektrafilm tree (28 profiles total at the pin and at upstream HEAD — no pin bump needed). Each stock uses its profile's own `info.target_print` as the bake `--print` (and `--positive` iff `info.type == positive`): Portra 160 / Ultramax 400 → `kodak_portra_endura`, X-Tra 400 → `fujifilm_crystal_archive_typeii`, Ektachrome 100 → Path P scan, Vision3 50D/250D/200T/500T + Verita 200D → `kodak_2383` print film. Portra 800 push variants were offered and declined. CI/release bake + ΔE-validate lines mirror the app mapping (packs cache key bumped v3→v4 so the new packs actually bake).
- Re-develop upstream-parity controls (Wave 1–3, v1.0.08-rc.2): print exposure EV + auto-print toggle (JNI was already wired), scatter split from halation, halation/scatter size, highlight-boost amount, DIR amount + spread, grain size, unsharp amount, scanner B/W correction toggle, print gamma (global + per-channel via paper-curve x-scaling; fast/slow split and developer exhaustion are NOT possible from sampled curves), lens/scanner blur (µm gaussian stages), viewing glare (Path N constant linear-ProPhoto veil after the B/W correction, default 0.4%; reference `add_glare` mean without its lut_mode-disabled spatial variation), preflash exposure + M/Y tint and enlarger filtration M/Y (per-channel exposure at the LUT-B→paper stage; filtration uses the standard ~0.006 density/CC integrated approximation and preflash a mid-grey≈1 reference, since packs carry no spectral sensitivity integrals), camera diffusion filter (energy-conserving gaussian halo with family presets/warmth — an approximation of the upstream spectral PSF families, not a port), and alternate RA-4 paper packs for the five cine stocks (Vision3 ×4 + Verita on Portra Endura via `<film>__kodak_portra_endura` pack dirs). Output gamut compression deliberately NOT implemented (owner decision).
- Edge-case audit round (v1.0.08-rc.1, branch `fix/edge-case-audit`): six read-only audits (~100 raw findings) fixed across worker (independent jobs + in-process serial gate instead of the failure-cascading unique-work chain, persisted failed jobs with Roll Retry, redevelop never deletes its source RAW, Export-RAW failures fail the job before any deletion, idempotent MediaStore publish, typed FGS promotion + POST_NOTIFICATIONS), camera (single capture slot, controller open-generation tokens, dead-camera state reset + reopen-on-resume, pause releases the camera, parallel capture waits + IO DNG write, stills copy preview AF/AE regions, pinch-zoom dead code removed), domain/prefs (saved zoom sanitised to the 1–2 invariant and NaN-safe EV clamp — previously a crash-loop class — type-corrupt-safe getters, atomic pack copy), UI (EV/re-develop slider stale-baseline fixes, scrollable re-develop sheet, Viewer/Roll loading-vs-failed states, compare token guards, semantics states, saveable navigation), native (JNI exception boundary, allocation caps, zlib no-progress guard, exact pack-size/row validation, no `-ffinite-math-only`, ActiveArea-anchored CFA/BlackLevel patterns, padded edge-tile stride, offset/count bounds, honest rejection of packed/signed/multi-sample DNGs, per-plane levels, CFAPlaneColor, neutral recompute after phase rotation, halation boost respects its scale), and CI/release (unconditional `bake/check_packs.py` completeness gate, cache key now hashes workflows + Film.kt + pinned `bake/requirements-bake.txt`, signing-secret fail-fast, tag↔versionName check, core tests in the release workflow, apksigner verify, keystore cleanup, `-rc` tags publish as GitHub pre-releases). Still-open by design: packed 10/12/14-bit DNG support (rejected honestly), LinearizationTable/BlackLevelDelta application, grain RNG cost cap.
- Wrong Bayer phase in OEM DNGs (v0.5.6): the ultra-wide DNG from the vivo V2405A declares `CFAPattern` "BGGR" (`2,1,1,0`) while the readout is really GRBG. Demosaicing with the declared phase puts the bright sites into red/blue and the dimmer pair into green, so green is the darkest channel and every film stock renders a uniform magenta veil (reproduced offline from the exported DNG: mean sRGB (0.32, 0.14, 0.35); GRBG gives neutral (0.25, 0.24, 0.23) with the correct wooden desk and black keyboard). `dng.cpp` now scores all four phase rotations from the pixels and `AsShotNeutral` (green must be the brightest CFA planes; R/B must match the shot neutral) and rotates the pattern only when the declared tag fails decisively (green pair >8 % darker than both other planes and a >2x better fit). Correct DNGs are untouched; the decision is recorded in the exported sidecar as `cfaDeclared`/`cfaUsed`/`cfaCost*`/`cfaGreenRatio`. Existing purple UW DNGs develop correctly on re-develop, since the fix is in the decoder.
# VERIFY ledger — spec [VERIFY] items

Resolved at M0 (2026-12-13) unless marked OPEN. "Resolved" = checked against
primary source (pinned reference tree / official Android docs), not assumed.

## Resolved
| Item | Resolution | Source |
|---|---|---|
| Film/paper profile IDs (§9) | `kodak_portra_400`, `kodak_gold_200`, `fujifilm_c200`, `fujifilm_provia_100f`, `kodak_kodachrome_64`; papers `kodak_portra_endura`, `kodak_endura_premier`, `fujifilm_crystal_archive_typeii` | pinned `data/profiles/*.json` |
| Classic Chrome bases exist (§9) | Both Provia 100F + Kodachrome 64 present ⇒ fit both, keep lower ΔE | pinned tree |
| Lut topology splits (§3, §8.2) | 3lut = L1→log_e_film, L2→cmy_film, L3→rgb_out; halation@L1, grain@cmy_film w/ d_min=−0.2. See ADR-001 | `builders.py`, `bundle_text.py` |
| Stage order/math (§5) | Confirmed in `pipeline.py`+stages; halation pre-log10 on linear raw; DIR+grain inside develop | pinned tree |
| CameraX 1.7 API (§6.1) | 1.7.0; `SessionConfig`+`Preview.setSurfaceProvider`+`awaitInstance`; viewfinder built-in gestures (1.7.0+) | developer.android.com/media/camera/camerax/compose |
| Compose/M3 versions (§11.2) | compose 1.13.1, material3 1.5.0 stable; camera 1.7.0; work 2.12.0; lifecycle 2.11.1; room 2.8.5 | androidx releases table 2026-12-03 |
| Halation 5× claim (§9, §13) | Portra preset R-strength 0.015 vs Gold/C200 0.08 ≈ 5.3× | `params_builder._HALATION_PRESETS` |
| B/W correction factorizability (§8.4) | Stock-constant scalars (m,q from stock curves), not image-adaptive ⇒ keep out of tables | `color_reference.py` |
| LUT licence (§3/§4) | CC BY-SA 4.0 for profiles/LUTs at this pin (spec text stale) | `SPEKTRAFILM_LICENSE.txt` |

## OPEN — need hardware / desktop build / owner
| Item | Needed | Blocks |
|---|---|---|
| M0 goldens: target-phone DNGs → reference outputs, look sign-off, per-film defaults (§13 Phase 0) | Physical Pixel/Galaxy + charts | M2/M3 exit sign-off |
| K_device per model; DNG matrix daylight/tungsten (§13) | Grey card + chart on each target model | M8 |
| OEM RAW purity per device (§15) | Test DNGs per model | M1/M2 |
| Vulkan/OpenCL availability; foreground-service type for targetSdk (§12) | Target devices + final targetSdk | M5 |
| AGP/Kotlin exact pins compatible with BOM 2026.11.01 + compileSdk 37.1 (§11.2) | First desktop/Android Studio build (this env: no SDK, aarch64 host — aapt2 is x86_64) | APK build |
| Scanner white target 235–245/255 per film (§8.4) | Visual tuning vs M0 goldens | M5 |
| Fuji X RAW+Chrome JPEG pairs for M8 fit (§9) | Fuji X camera, neutral settings | M8 (start collection at M0) |
| C200 = old emulsion vs 2021+ "Fujifilm 200" (§9) | Owner confirmation | M3 bake choice |
| Haptic constant names, icon/mono-font licences (§11.3) | SDK docs at build; pick fonts (Roboto Mono/JetBrains Mono) | M6 |
| darktable module licence (§3) | Only if redistributing darktable outputs/code — goldens for testing only | — |
| minSdk/targetSdk final (scaffold: 26/36) | Revisit vs CameraX 1.7 + FGS rules at build | M1/M5 |

## Smoke evidence (2026-12-13, Termux aarch64 host)
- Pure-Kotlin core: 35 JVM tests pass (`tools/run_core_tests.sh`, JDK21 + kotlinc 2.5.0).
- Gradle wrapper generated (8.13); `./gradlew help` resolves all plugin pins and fails only at
  "SDK location not found" (expected here). Version existence checked live: AGP 8.13.1, Kotlin 2.2.21,
  CameraX 1.7.0, Compose BOM 2026.11.01, Work 2.12.0 all resolve.
- Bake/validate plumbing smoke-tested against the pinned reference using import stubs for
  GUI/IO-only deps (exiv2/OpenImageIO/lensfunpy/rawpy/skimage/numba — NOT usable for goldens,
  desktop env required): tap-based bake produces correct wires/scalars (Portra halation σ=65µm,
  strength 0.015). Tetrahedral sampler unit-verified exact on linear fields (err ~1e-15).
  Tap-by-tap diagnosis at 5³/17³ shows pure interpolation-error scaling (stage-A MAE 0.27→0.029 dex
  for 4× finer grid) — no chain bug found. Full-res (65³) ΔE gate (spec §13) remains a desktop M3 step.
- Reference Python deps unavailable natively here (numba/scikit-image: no cp314/aarch64 wheels);
  colour-science/scipy/numpy import fine. Goldens + full bake = desktop.

## CI evidence (2026-12-13, tag v0.2.0-alpha.1 @ c7b6d36)
- Bake (CI, pinned reference, real deps): all 4 packs baked; **ΔE gate passed** (mean ≤1.0, p95 ≤2.5, n=100000, both paths).
- Core JVM tests pass; debug APK builds; signed release APK/AAB published (25.3MB/24.3MB, packs + native lib inside, v2 signature).
- Host verification before CI: colour matrices vs colour-science (exact to ~0.5% Bradford variant diff);
  DNG synthetic-neutral test (grey→ProPhoto grey 0.530); engine neutral render (154 grey, exact);
  tetra sampler exact on linear fields; grain layer-layout bug ([log][sublayer][channel]) found via stage means and fixed.

## Known v1 deviations (documented, deliberate)
- Tone range + veiling glare (v1.0.11-beta.4): the runtime B/W correction m/q was calibrated against the reference service's non-lut `y_white`/`y_black` (0.786–0.827 linear ProPhoto Y, because they include print-exposure compensation that `lut_mode` disables), while the baked LUT-C paper white is only Y ≈ 0.693–0.712. Paper white therefore mapped to ~0.84 linear (~236 sRGB) and highlights plateaued at ~222–235 with no true whites. `bake_tables.compute_bw_scalars` now measures white/black through the same `lut_mode` taps that bake LUT-C / LUT-C′ (Path N: `cmy_print` at paper curve d_min/d_max; Path P: `cmy_film` at 0/d_max), uses the linear ProPhoto Y row from `rgbToXyz(kProPhotoPrim, kD50)`, and maps white→1.0 / black→0.0 linear (sRGB 255 / 0); the Path-P filming exposure factor still comes from the reference service. Veiling glare (reference `add_glare` is disabled under `lut_mode`) is now a constant neutral linear-ProPhoto veil applied after the B/W correction on Path N only, default 0.4% (`DEFAULT_VIEW_GLARE = 0.004`, identical defaults in engine.h/JNI, `EngineParams`, `DevelopWorker`, `Prefs.FailedJob` and the Viewer sheet), lifting the black floor to sRGB ~14 and letting highlights roll to 255. The reference glare's spatial lognormal variation stays off (deterministic per-pixel contract). Re-develop exposes it as "Veiling glare" 0–2.0% in 0.1% steps.
- Denoise: gentle chroma-only blur instead of SENSOR_NOISE_PROFILE-aware denoise (§7.7); luma untouched.
- Lens shading (v1.0.11-beta.6): raw capture requests `STATISTICS_LENS_SHADING_MAP_MODE_ON` plus the best supported non-OFF `SHADING_MODE` (`HIGH_QUALITY`, else `FAST`; Camera2 returns an identity map when shading is OFF, which left real corner vignetting uncorrected). The returned `STATISTICS_LENS_SHADING_CORRECTION_MAP` (`cols×rows`, channel order `[R, Geven, Godd, B]`, gains ≥1) is saved next to the DNG as `frame_####.lsm` (`FLSM` v1: magic + big-endian int32 version/cols/rows + big-endian float32 gains row-major), exported with Keep RAW, deleted with the DNG when Keep RAW is off/capture fails, and applied in `dng.cpp` after black/white levels and before WB/demosaic by bilinear interpolation over the active-area plane per CFA channel (green even/odd by active row parity), regardless of `SENSOR_INFO_LENS_SHADING_APPLIED` (complete map when false, residual map when true). Missing/corrupt sidecars are non-fatal; `debug.json` records `lsm/lsmCols/lsmRows/lsmMin/lsmMax/lsmCenterR/lsmCornerR`; if the HAL rejects the shading request keys capture retries once without them.
- Dither: interleaved gradient noise instead of blue-noise texture (§10).
- PNG16: not yet (JPEG path only; worker fails honestly if requested).
- XMP: EXIF ImageDescription carries film/engine/pack provenance; full XMP deferred (§10).
- Proof thumbnail: last finished photo (no instant proof frame from RAW capture in v1).
- Classic Chrome base = Provia 100F candidate; M8 ΔE fit vs Fuji X pairs still pending (no Fuji camera yet).
- K_device = 1.0 pending per-model grey-card calibration (M8); on-device DNG goldens pending hardware.
- Auto print exposure is keyed to the capture wheel EV (reference `camera.exposure_compensation_ev` equivalent, threaded through worker→JNI as `sceneEv`); the +1.0 develop baseline and re-develop rescue EV are intentional lifts outside that compensation. (Keying at 0 previously left wheel exposure uncompensated: +2 EV blew highlights pink, −1 EV stayed crushed.)
- Positive-film grain mapping (runtime `grain.cpp`, v0.5.3): `interp_density_cmy_layers` negates both the density axis and the query for `profile_type == positive`; the two clamp bounds were swapped, returning the maximum layer density for every pixel below Dmax. Result: every Path-P stock (Kodachrome 64, Velvia 100, Provia 100F) rendered as a near-black frame with bright edge strips where density exceeded Dmax. Fixed to match the reference formula; verified that the summed sublayer densities now reconstruct the input pixel density exactly (0→0, 2.0→2.0 on all three positive packs). Note the CI ΔE gate only validates baked tables, not this runtime stage — hence it passed.
- JPEG EXIF (v0.5.3): metadata was written through a ContentResolver `"rw"` file descriptor inside `runCatching`, so on providers that return a read-only fd every photo shipped with **no EXIF at all** (Roll grouping, viewer metadata and external tooling all empty). `MediaSaver.saveJpeg` now encodes and tags a temp JPEG with file-based `ExifInterface`, then streams it into MediaStore; provenance string format unchanged.

- Re-develop sheet + stable 1.0.9 (branch `fix/edge-case-audit`): sheet scrim is now a sibling behind a fixed non-scrolling card (blocking clickable outside the scroll) so taps on the wave controls or Develop never dismiss the sheet. New in-app `CrashReporter` (uncaught stack traces + `diag.log` breadcrumbs shown on next launch with Share, since the device has no adb). All re-develop sliders unified on `AppleSlider` (4dp track, accent fill, 28dp white thumb with shadow, drag spring, step haptics, TalkBack progress semantics; bipolar EV fills from the centre notch). First-run camera coach marks animate the swipe on the film carousel and EV chip (persisted `camera_hint_seen`, honours reduce-motion). Volume shutter: default key is Volume up (explicit Off persists), the chosen key consumes ACTION_DOWN + ACTION_UP so the system volume panel never appears, handled in `dispatchKeyEvent`/`onKeyDown`/`onKeyUp`, and every capture path (screen shutter, volume key, hardware camera key) now shares one `shutterPulse` for the viewfinder blink.

- Keep RAW + re-develop gating (v1.0.10): the URI→DNG index moved out of SharedPreferences (whose per-process in-memory cache could hide a newly developed photo's mapping from the Viewer until the app restarted) into an atomically replaced `dng_index.json` read fresh on every lookup, with the legacy `dng_map` entry still read as fallback; `resolveKeptDng` additionally falls back to the DNG store by frame number (`FC_<film>_<frame>.jpg` → `files/dng/<film>/frame_<frame>.dng`) and heals the index, and the Viewer rechecks on resume. Keep RAW is `commit()`ed and snapshotted at capture time (diag logs `capture: ... keepRaw=`, `worker: start ... keepRaw=`, `settings: keepRaw=`). Re-develop stays pressable on JPEG-only photos: pressing it now shows the toast "Enable Keep RAW (DNG) in Settings first to re-develop photos." instead of being silently disabled.

- In-place re-develop + remembered sheet state (v1.0.11-beta.5): Develop in the re-develop sheet no longer allocates a new frame or inserts a duplicate photo. The worker overwrites the current photo's existing MediaStore row through its URI (`MediaSaver.saveJpeg(replaceUri=...)`, same URI/DATE_ADDED, updates current-second DATE_MODIFIED + WIDTH/HEIGHT so thumbnails/aspect refresh, never falls back to a second row) and keeps the photo's original frame number; the Viewer stays on the current photo, shows a progress pill for the active target URI, and re-decodes the image/EXIF when the job succeeds. Roll hides pending tiles for in-place re-develops and refreshes the existing tile on finish; retries from `FailedJob` carry `targetUri` so they still overwrite in place. Every applied re-develop value (film, EV, gamut, rotation, paper, and all 30+ tweaks) is saved per photo URI in `Prefs.RedevelopState` when Develop is pressed, so re-opening the sheet shows exactly what produced the current image; state is removed when the photo is deleted.

## Build-environment note
This Termux host (aarch64) has Python3/git/clang but initially no JDK/Android SDK.
Pure-Kotlin `domain/`+`engine/` code is compiled and tested on JVM here
(`tools/run_core_tests.sh`). APK assembly requires a desktop or CI x86_64/arm64-linux
host with Android SDK — scaffold is standard Gradle so it builds unchanged there.
