# Film Camera — Digital Sim (Mode B) Pipeline Audit Request

## 0. Context

Android app (vivo X200 Pro, Bayer 2×2 CFA, 4000×3000 DNG). Two engines: **Mode A** = physical film simulation (spektrafilm factorization, verified). **Mode B** (this audit) = Fuji-style *digital camera* film simulations applied to phone RAW. Working space throughout: **linear ProPhoto RGB (D50), float32**, encoded pixels 0–255 sRGB at the end.

Goal: process a vivo DNG to look like a Fujifilm X-series in-camera JPEG (Classic Chrome, Velvia, Provia, Astia, Pro Neg Hi/Std). Known constraints: no Fuji body/RAF/JPEG pairs available for ΔE validation; no lens distortion profile for vivo lenses.

Repo: github.com/ngocthanhgl/film-camera, local HEAD = beta.82 stack (`583044e`), GPL-3.0, not pushed yet.

## 1. Shared RAW decode (dng.cpp, both modes)

1. **Levels:** per-plane black/white from DNG tags (BlackLevel/WhiteLevel, repeat-dim aware), CFA repeat pattern from tag 50713, ActiveArea crop handling, zero-padding border trim.
2. **CFA phase correction:** detector corrects OEM-declared CFA phase lies (decisive on vivo).
3. **Noise measurement (Mode B only):** green-subgrid 8×8 blocks, horizontal diffs, saturation reject (≥0.98), half-stop bins (≥24 blocks/bin: p25 var/0.88 vs median μ), WLS fit `var = S·x + O`, clamped vs tag baseline (S∈[0.5,1.6]×, O∈[0.5,12]×, base = DNG NoiseProfile tag × 0.133 measured factor). Output: measured (S,O) for lite NR. **Mode B skips the wavelet denoise in decode** (uses lite NR later instead); residual factor = 1.0.
4. **Lens shading:** per-frame `.lsm` sidecar (bilinear, after levels, before WB/demosaic) or DNG GainMap opcode fallback (only if no sidecar; skipped on odd ActiveArea offsets).
5. **White balance:** AsShotNeutral-based gains (synthetic-neutral interpolation), plus C1 locus projection on main lens only: correction `clamp(gains_matrix/gains_AWB, 0.98, 1.02)` per channel. Gate: FocalLength ∈ [6.3, 6.8] mm.
6. **Demosaic:** Malvar–He–Cutler (2×2), correction damped by ISO: `isoDamp = clamp(sqrt(100/ISO), 0.30, 1.0)` for ISO>100 else 1.0. (Sensor is Bayer — X-Trans demosaic N/A.)
7. **Highlight reconstruction:** sensor-clipped sites (plane ≥0.999) in partially clipped areas re-estimated from unclipped neighbours (G from same-channel, R/B from orthogonal-G × median local ratio over 7×7, cap 4× white, never below original).
8. **Clip desaturation:** if `max(R,G,B) > 0.90` (post-WB linear): blend toward luma Y (weights 0.288/0.712/0.0001), `k = clamp((m−0.90)/0.10)·0.85`.
9. **Chroma blur (Y-preserving):** gaussian σ=1.1px in Mode B (0.9px when wavelet ran in Mode A), fused as `rgb += Y − Y_blurred` into the matrix pass.
10. **Color matrix:** ForwardMatrix1/2 interpolated by CalibrationIlluminant vs AsShotNeutral illuminant → XYZ(D50) → ProPhoto. Negative/out-of-gamut values preserved (no clamp except documented half-clip at encode).
11. **Exposure restore:** `aeScale = 2^(−appliedAeBiasEv) · kDevice`, appliedAeBiasEv = −0.3 default (×1.231), kDevice = 1.0.

## 2. Mode B pack format (bake_sim.py → packs_sim/<slot>/)

- `sim_lut.f16`: log-domain LUT, res³×3 float16, **output linear ProPhoto**. Bake grid: `REF=0.18`, `log2` axis −7..+7 (step 14/(res−1)), res=33 default. Node value = `0.18·2^logv` per channel.
- `sim.bin` FCSIM1 v1: header 20B + float32[96] sidecar f[0..95]:
  - f0 logMin=−7, f1 logMax=+7, f2 refLum=0.18, f3 anchorEv (0 for Hald slots)
  - f4 glowBase, f5 glowSigmaUm, f6 glowKnee, f7 glowTailW
  - f8 grainAmount, f9 grainSizePx, f10 grainChromaRatio
  - f11 fadeAmount, f12–14 fadeColor, f15–17 splitLo, f18–20 splitHi, f21 splitAmount
  - f22 unsharpSigmaPx, f23 unsharpAmount, f24 bwM, f25 bwQ, f26 bwEnabled
  - f27 defaultScannerBlurUm, f28 defaultVeil, f29 shoulderStart=0.92
  - f30 bakedH, f31 bakedS, f32 bakedDR, f33 bakedClarity, f34 fxDepth, f35 chromeDepth, f36 colorStep, f37 bloomAmt, f38 whiteEv (probe, 9=unavailable), f39 targetH, f40 targetS, f41 targetDREv, f42 packClaritySteps, **f43 coreType (1=bastibe measured LUT, 0=peva/t3mujinpack)**, f44–95 spare=0.
- **Bastibe LUT bake (beta.65 domain-correct chain):** per grid node (linear ProPhoto): matrix → linear sRGB → hard clip ≥0 → sRGB encode → trilinear Hald (16³ PNG, fetched pinned sha256, never shipped) → sRGB decode → linear sRGB → matrix → linear ProPhoto node. Runtime inverts this grid via log2 encode (below).

## 3. Mode B runtime stages in order (engine.cpp `digitalSim` branch)

**3.1 Lite NR (grain.cpp `denoiseLiteModeB`, measured S,O)** — operates in sRGB-encoded codes with exposure E putting median luma at 0.18 (`E=clamp(0.18/Ymed,1,40)`), variance propagated through sRGB derivative chain. Gate: skip entirely if median σ ≤ 1.25× ISO72 floor (S=4.59e-5, O=5e-7). Quarter-res (4× box down): guided luma `eps = 2.1213²·1.9/16 · var`, r=2, keep 0.18; guided chroma (U=B−Y, V=R−Y) `eps = 4·1.9/16·0.5 · var`, r=3, keep 0.30; pixel guided luma `eps = 1.5556² · var`, r=2, keep 0.40. Returns residual σ ≈ 0.55·σ_in for grain top-up.

**3.2 Placement-lite** — sampled luminance percentiles (stride ~262k samples), comp-free (`v50cf = v50·2^(−sceneEv)`), lift toward refLum=0.18. **Bastibe cores (coreType=1): always ON** (toggle ignored), clamp **[−1.0, +2.0] EV**, lift keyed on `min(median-need, p75-need)`. Peva slots: opt-in via autoPrintExposure, clamp [−0.3, +0.7], median only. Applied as uniform scale.

**3.3 Exposure + WB shift + filtration (one loop):**
`R·=2^(filmEv+printComp+anchorEv)·wbShiftR`, `G·=same·10^(−filtrationM·0.006)`, `B·=same·10^(−filtrationY·0.006)·wbShiftB`; preflash adds `preAmt·tint[c]` (tint G/B attenuated by filtration CC). anchorEv=0 for Hald slots. wbShift defaults 1.0, clamped [0.25, 4].

**3.4 DR100/200/400 curve (bastibe cores only, drMode param; 0=off, −1=D-Range Priority auto):**
Quarter-res (4×4 block-mean log2 EV vs refLum) lift map, box-blurred (r=2 ×3), bilinear up. Lift anchors (bastibe-measured, DR200): EV(−8..−4)=+1.0, −3→+0.75, −2→+0.5, −1→+0.25, ≥0→0; DR400 doubles. Capture-cut protection term: `−cut·sstep(0,2,EV)`, cut=1 (DR200) / 2 (DR400) added to lift (smoothstep interp between anchors). DPR auto: median-need >1.2 EV→400, >0.5→200, else 100. Curve-only emulation (no capture-side underexposure change possible post-RAW).

**3.5 Red halation:** blend `(1−a)·src + a·blur(src)`, `a=(0.015, 0.0045, 0)·halationScale` (default ×1), σ=120µm·halationSize/pixelSizeUm (8.75µm @4000px → 13.7px), quarter-res when σ≥5px else full-res gaussian. B channel untouched.

**3.6 Neutral bloom/diffusion:** `amt = bloomScale·0.35 + diffusionStrength·0.35` (defaults 0), knee = `glowKnee·{1.0,1.15,0.85,1.3}[family]`, mask `smoothstep((Y−knee)/0.35)`, core σ=`glowSigmaUm·diffusionSize/px`, tail 3σ, `wTail=clamp(scatterScale·glowTailW,0,1)`, warmth tint R×(1+0.3w), B×(1−0.3w).

**3.7 Log encode + Stage-1 dev fold (per pixel, per channel):**
`lr = log2(x/refLum)`; shoulder remap if whiteEv∈(1.05,8.9): `clipEv=log2(aeScale/0.18)`, `target = clipEv<whiteEv ? max(1.75,clipEv) : whiteEv`, `shoulderScale=clamp((whiteEv−1)/max(target−1,0.05),0.2,3)` applied to EV>1. Dev-fold `d(ev) = hDelta·(−0.01446)·sstep(0,2.5,ev) − sDelta·(0.00823)·sstep(0,3,−ev) − drDelta·(−0.02247)·sstep(0.5,4,ev)`; `hDelta=clamp(targetH+clamp((boostScale−1)·2,±2)−bakedH,±2)`, sDelta/drDelta likewise ±2 (all zero for bastibe slots). `u=(evSh+7)/14 + d`; soft shoulder `us = u>0.9 ? 0.9+0.1(1−exp(−(u−0.9)/0.1)) : u`, clamp [0,1]. Tetrahedral LUT sample → `lutOut`. Blend `v = ident + (lutOut−ident)·dirAmount` (default 1). Pivot gamma (default 1 = skip): `v=0.18·(v/0.18)^γc`.

**3.8 Stages 2–4 in display codes** (ProPhoto→sRGB lin→sRGB enc; Yd=Rec709 luma of codes, cu=B−Yd, cv=R−Yd, C=hypot): skin guard wSkin from OKLab hue (centre a=0.6428, b=0.7660; `cos⁶·sstep(0.015,0.045,Cok)·(1−sstep(0.095,0.145,Cok))`); **FX Blue:** if hb=(0.949cu−0.314cv)/C>0 and C>0.08: subtract `fxDepth·sstep(0.08,0.45,C)·hb⁴·Yd` equally from RGB; **Color Chrome:** `Yd −= chromeDepth·sstep(0.18,0.50,C)·(1−0.55·wSkin)·Yd`; **Color:** chroma gain `1+0.01057·colorStep` attenuated by (1−wSkin). All depths 0 for bastibe slots (inert). Monochrome packs (bwEnabled) force depths 0.

**3.9 Clarity (Stage 5):** quarter-res log-luma band (block-mean log2(Y/refLum) minus 3× box-blurred, σq=round(0.008·max(qw,qh))), band clamped ±0.35 EV, gain `yo += 0.12·stepsEff·4·yo01(1−yo01)·band` (luminance-proportional scale), stepsEff from pack clarity steps + (unsharpScale−1)·5, clamped [−5,5].

**3.10 Fade/split:** `out += (fadeColor−out)·clamp(fadeAmount+preflash·0.05)`; split tint interpolates splitLo→splitHi by smoothstep(lum, 0.03..0.55), `out *= 1+splitAmount·(tint−1)`. Pack-driven (peva attrs).

**3.11 Veil/BW:** `out += viewGlare` (Mode B default 0); BW correction if enabled: `Yc=clamp(m·Y+q,0,1)`, scale RGB.

**3.12 Scanner blur** (default 0 in Mode B; gaussian σ=scannerBlurUm/pixelSizeUm) **then unsharp** (pack σ/amount ×0.5 as of beta.82).

**3.13 Digital grain LAST:** `amt = grainAmount·grainScale·isoSq`; isoSq: R=ISO/72, `var=(1.14/959²)R²+(0.0381/959)·0.18R` (×residual; Mode B residual=1.0, lite-NR top-up separate), `σD=0.219√var/0.18`, `f=clamp(1/sqrt(1+(σD/0.0151)²),0.30,1)`, isoSq=f². Top-up: `ampEff=sqrt(max(0.25a², a²−noiseOut²))`. Per channel: PCG normal × amt × chromaRatio[c] × envelope `clamp(4L(1−L))` (L=post-LUT linear luma clamped 0..1), gaussian blur σ=`grainSizePx·grainSize`, add.

**3.14 Encode tail (shared):** ProPhoto→sRGB (CAT02 D50→D65) or Display-P3; hue-preserving soft gamut fit (blend toward luma just enough to fit [0,1]); sRGB OETF; per-channel decorrelated IGN dither (R:(x,y), G:(y,x), B:(2x+y,x+2y)); libjpeg-turbo q95, 4:4:4.

## 4. Digital lineup (6 slots) + baked sidecar values

| Slot (profileId) | Core | Grain scale/size defaults | whiteEv | anchorEv |
|---|---|---|---|---|
| Classic Chrome (`fujifilm_provia_100f`) | bastibe classic_chrome | 0.35 / 0.8 | 2.375 | 0 |
| Velvia 100 (`fujifilm_velvia_100`) | bastibe velvia | 0.35 / 0.8 | 2.344 | 0 |
| Provia (`bastibe_provia`) | bastibe provia | 0.496 / 0.8 | 2.375 | 0 |
| Astia (`bastibe_astia`) | bastibe astia | 0.415 / 0.8 | 2.375 | 0 |
| Pro Neg Hi (`bastibe_proneg_hi`) | bastibe pro_neg_high | 0.532 / 0.8 | 2.344 | 0 |
| Pro Neg Std (`bastibe_proneg_std`) | bastibe pro_neg_std | 0.480 / 0.8 | 2.375 | 0 |

All bastibe slots: inventory f30–42 zeroed (delta-0), coreType=1. Grain/glow/split sidecars copied from analog peva attrs (documented hybrid). Bastibe LUTs pinned @ commit 79a458c, sha256-verified at bake, GPL-3.0 (repo LICENSE already GPL-3.0; NOTICE file credits bastibe).

Sheet/plumbing defaults (Kotlin): grain per slot above; scannerBlur 0; veil 0; autoPrint off (engine overrides ON for bastibe; peva clamp [−0.3,+0.7]); halationScale 1; boostScale 1 (→H steps); unsharpScale 1 (→clarity steps); dirSpread 1 (→chrome depth); dirAmount 1; printGamma 1; bloom 0; diffusion 0; bwCorrection true; filmEv 0; appliedAeBiasEv −0.3; engine drMode/wbShift not yet plumbed to sheet (engine params exist, defaults 0 / 1.0).

## 5. Measured baselines (factory frame Raw4, ISO 72, overcast)

- RAW sky linear: lum p50 0.297 (ev +0.72 vs refLum), max ev +0.99 — no sensor clipping.
- Post-placement+DR400 sky ev p99: +0.94. JPEG sky ≥0.98 fraction: DR100 0.0000 (p50 sky enc 0.777), DR200 0.0000 (0.573), DR400 0.0000 (0.415).
- Black point: lum p0.1 DR100 0.0115 vs DR400 0.0105 (stable); p1 0.087→0.143 (shadow lift).
- Indoor ISO2104 frame (0038): post-denoise sensor hf 4.4% (from 20.9% raw), final chroma RG 9.8% pre-grain-reduction.

## 6. Open questions / suspected weaknesses for the reviewer

1. **LUT training domain mismatch:** bastibe LUTs were fit source=darktable sigmoid renders (display sRGB, auto exposure) → target=Fuji JPEGs. Our input to bastibe cores is log2-encoded linear with placement-lite median/p75→refLum and soft shoulder u>0.9. Is a sigmoid (darktable/Blender filmic-style) pre-curve needed before the LUT to match training domain? Midtone diagonal of bastibe LUTs is near-identity (input 0.533→out ~0.51), suggesting LUT expects already-tonemapped input.
2. **Placement vs Fuji metering:** median/p75→refLum ≠ Fuji matrix metering (scene-dependent, highlight-weighted). Clamp [−1,+2] is a guess.
3. **DR emulation:** curve-only (no capture underexposure headroom gain in RAW; highlights in RAW may already be clipped by sensor on other frames). DR400 sky ends darker (enc 0.42) than Fuji DR400 would (their tone curve re-lifts mids selectively via luminance masking). Our lift map is quarter-res blurred luminance — halo risk at hard edges.
4. **No lens distortion correction** (no vivo profile); vignetting via .lsm and lateral CA slider exist. High-frequency patterned scenes (mosquito net) show demosaic/moiré artifacts — Malvar limits?
5. **Sharpening:** pack unsharp ×0.5 measured ~15% dark-side edge overshoot on the hardest edge (inconclusive: textured roof). Fuji in-camera sharpening default is strong; ours is pack-attrs-derived.
6. **Validation:** no RAF+JPEG pairs available. Proposed synthetic validation: render a colour checker through this pipeline vs bastibe LUT applied directly in darktable-equivalent chain; or obtain one RAF+JPEG pair.
7. **Stage-1 dev-fold on peva slots** uses Grain-recipe constants (−0.01446 etc.) — are H/S/DR folds double-counting with LUT tone curves on peva cores (bastibe cores zeroed, peva not)?
8. **WhiteEv shoulder remap** (clipEv from aeScale only) may misfire when placement-lite already re-anchored exposure.
