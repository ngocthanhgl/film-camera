# Film-Look Camera for Android: Build Specification (for an AI coding agent)

- Version: 1.1
- Written: 2026-12-13
- Status: research-backed design. Items tagged **[VERIFY]** were not confirmed from a primary source and must be checked before you rely on them.

### Changes in 1.1

- Engine base is fixed to **spektrafilm** (owner decision).
- **Classic Negative replaced by Classic Chrome.** Classic Chrome is a *positive/slide-style* look with no print stage, so the engine now needs two paths (section 8).
- CameraX target raised to **1.7**, with the Compose viewfinder.
- New **section 11: UI/UX design** (visual language, screens, wireframes, interaction, state model, acceptance checklist).

## 0. Conventions

| Tag | Meaning |
|---|---|
| **[SRC]** | Established by a source listed in section 16. |
| **[DECISION]** | A design choice made in this document. Change it only with a stated reason. |
| **[VERIFY]** | Unconfirmed. Check it first. |

"Scene-linear" means linear-light, white-balanced, wide-gamut RGB whose values may exceed 1.0.

### Agent operating rules

1. Do **not** invent film physics. Read the spektrafilm reference implementation and port its math exactly.
2. Do **not** ship a "look" LUT as the final image path. Baked tables are allowed only as a mathematically exact factorization of pointwise physics (section 8.2), validated against the reference. The single documented exception is the small, fitted scan-stage correction allowed for Classic Chrome (section 9).
3. Every engine stage needs a golden test against the reference (section 13).
4. Pin versions of the reference code and of the film data pack. The upstream project says it is in rapid development and will change.
5. UI work follows section 11. Do not improvise new screens or controls without updating that section.

---

## 1. Product goal

A point-and-shoot Android camera. The user picks a film stock **before** shooting. Shutter press captures RAW. A background job develops it and writes a final JPEG (optionally 16-bit PNG) that looks like a real print or scan of that film, with no further editing.

**Stocks in v1:** Kodak Portra 400, Kodak Gold 200, Fujicolor C200, Fujifilm Classic Chrome.

### Hard requirements

- **R1.** The final image comes from a physical film simulation: spectral sensitivities, density curves, couplers, halation, grain, enlarger/paper stage (negatives) or direct film scan (Classic Chrome). It does not come from a "look" LUT.
- **R2.** RAW in. No dependence on the OEM's JPEG pipeline.
- **R3.** No user editing needed. No film sliders in the normal UI.
- **R4.** Behaviour changes with exposure the way film does. Underexposure gives crushed shadows, colour shifts and more visible grain. Overexposure gives graceful highlight shoulder roll-off (and, for the slide-style stock, honest highlight clipping).
- **R5.** Processing runs off the shutter path, in the background, and survives the app being backgrounded.

### Non-goals for v1

Video, B&W film, front camera, manual "pro" UI, user-tweakable film sliders (a hidden dev menu is fine).

---

## 2. Decision: engine = spektrafilm

**The engine is spektrafilm: its physical model and measured stock data, re-implemented for Android as a factorized GPU/NEON pipeline.** [DECISION, confirmed by owner]

Why:

- spektrafilm starts from laboratory measurements of film and paper (layer spectral sensitivities, dye amounts) and simulates the process step by step: film exposure, development with layer-to-layer interference, enlarger print onto paper, paper development, scan. Grain, halation and diffusion are simulated as physical effects along the way. [SRC: darktable manual]
- Most "film emulations" (LUT packs, camera recipes) are colour recipes: someone photographed a scene, measured how colours moved, and saved a curve or LUT. They cannot reproduce exposure-dependent behaviour, grain or halation. [SRC: darktable manual]
- The same film and paper render differently under different lighting (tungsten vs midday sun is not just a white-balance difference). That is the "real behaviour" the owner asked for. [SRC: darktable manual]

Rejected options:

| Option | Verdict |
|---|---|
| 3D LUT packs (t3mujin, VSCO-style, Fuji "recipes") | No. Static colour mapping. No exposure-dependent physics, grain or halation. May be used for the live viewfinder preview only. |
| Fujifilm in-camera simulations | Not available on a phone. Classic Chrome is only a reference target (section 9). |
| Commercial engines (Dehancer, FilmConvert) | Closed. Not embeddable. |
| Python on device | Too slow. Upstream reports about 10 s for 6 MP on a laptop. [SRC: spektrafilm README] |

---

## 3. Landscape (researched 2026-12-12/13)

| Project | What it is | Code license | Data license | Notes |
|---|---|---|---|---|
| **spektrafilm** (andreavolpato) | Python **reference implementation**. Desktop GUI, LUT baker, runtime API. | GPLv3 | JSON profiles CC BY-SA 4.0. LUTs have a custom "commercial use, free share, no resale" license. | **Chosen base.** Slow at full resolution. Author calls it the reference for other ports. Fuji data is less self-consistent than Kodak. [SRC] |
| **darktable spektrafilm module** | C port inside darktable (docs list it for 5.6 and master). Uses downloadable "data packs". | darktable license **[VERIFY]** | Packs identified by hash. | Best parameter documentation. Supports negative+print and positive "scan the film" paths. [SRC] |
| **vkdt `filmsim`** (hanatos) | GLSL/Vulkan port. Described as "blazing fast". | **[VERIFY]** | n/a | Best proof that the pipeline maps to GPU shaders. [SRC] |
| **spektrafilm-rs** (turbasvin) | Rust port, in development. | **[VERIFY]** | n/a | Portable core candidate. [SRC: README] |
| **Fotufilm** (DhaliwalX) | Swift + Halide + C++ engine, 40 stocks. | Apache-2.0 | Profiles CC BY-SA 4.0 | Fallback only if licensing changes (section 4). Young (Sept 2026); accuracy unproven vs real film. [SRC] |

Practical consequences:

- The community already builds LUT bridges and GPU ports of spektrafilm. The reference's own LUT creator emits 1-, 2-, 3- and 4-LUT "topologies" (`spektrafilm-lut build --topology ...`). **Agent: read what each topology splits before designing section 8.2. It may already match.** [SRC]
- No existing project runs this pipeline on Android. Expect to write the port.

---

## 4. Licensing (decided: spektrafilm base)

Consequences of using spektrafilm [SRC: README]:

- The code is **GPLv3**. The author states that any software incorporating spektrafilm code, or directly inspired by its methods, is a derivative and must also be open source under GPLv3.
- Profiles (JSON) are **CC BY-SA 4.0**: keep attribution and share-alike for the data. LUTs have a custom license ("commercial use, free share, no resale"): read `SPEKTRAFILM_LICENSE.txt` before shipping any LUT derived from them.
- The author asks for credit, for example "film modeling powered by spektrafilm", and offers alternative licensing to people for whom GPLv3 does not fit.

What the agent must do:

1. Put the app under **GPLv3**, with the source public if the APK is distributed to anyone.
2. Add an **About → Open-source licenses** screen crediting spektrafilm (and every dependency), plus a `CITATION`/credit line in the README.
3. Keep the engine behind a `FilmEngine` interface anyway, so a different base can be swapped in if the owner later wants a closed-source or commercial build. In that case, stop and ask the owner: the options are Fotufilm (Apache-2.0) with CC BY-SA data, a licensing deal with the spektrafilm author, or a clean-room rebuild.

This is not legal advice. Trademarks: Kodak, Portra, Gold and Fujifilm are trademarks. Use film names only as plain descriptive labels, never logos or box artwork, and consider "Portra-style 400" wording in public builds.

---

## 5. Architecture

```
[CameraX 1.7] --RAW (+burst) + CaptureResult--> [DNG file, kept in app-private storage]
                                                        |
                                     WorkManager job (foreground-capable)
                                                        v
 DEVELOP (RAW -> scene-linear)
   black/white level -> lens shading -> hot pixels -> (multi-frame merge, later)
   -> white balance -> demosaic -> light noise-aware denoise
   -> camera->XYZ(D50) -> linear ProPhoto RGB -> exposure normalisation
   -> crop 3:2 (35 mm frame)
                                                        v
 FILM ENGINE (film, paper?, params)           [engine IS the tone mapper]
   S1  scene RGB -> spectral upsampling -> per-layer film exposures
   S2  (optional) camera diffusion filter           [off by default]
   S3  scatter + halation (spatial, linear light)
   S4  development: per-layer D-logH + DIR couplers (spatial inhibitor diffusion) -> dye densities
   S5  grain (stochastic, density-dependent, scaled to the physical frame)

   PATH N (negatives: Portra 400, Gold 200, C200)
   S6  enlarger: negative densities -> print-layer exposures (+filtration, preflash, auto print exposure)
   S7  paper development -> print densities
   S8  scan/view the PRINT: print dyes -> viewing illuminant -> output RGB (+glare, black/white point)

   PATH P (positive: Classic Chrome)
   S8' scan the FILM directly: film dyes -> scan light -> output RGB (black/white point correction ON)
                                                        v
 ENCODE: sRGB or Display P3, 8-bit JPEG (q>=95, 4:4:4 if possible) / optional 16-bit PNG
         -> EXIF + XMP -> MediaStore
```

- The S1 to S8 order follows the darktable manual and the spektrafilm README. **The agent must confirm the exact order and math in the reference source (`src/spektrafilm/runtime`) before porting.** [SRC]
- **Do not add any other tone curve or gamma before the engine.** The engine is a tone mapper. [SRC: darktable manual]
- For slide and reversal stocks the reference switches the paper to "none (scan the film)" by itself and the whole print tab has no effect. [SRC: darktable manual]

**DNG is the contract between capture and develop.** [DECISION] The develop stage reads a DNG file, not live camera buffers. That lets you test the whole pipeline on a desktop with the same files and gives you free golden-test material. Keep the DNG so images can be re-developed (or re-developed on another film, section 11.7) when the engine improves.

---

## 6. Capture (Android)

### 6.1 API choice [DECISION]

- **v1: CameraX ≥ 1.7** for speed of development. DNG capture arrived in CameraX 1.5 via `ImageCapture` with `OUTPUT_FORMAT_RAW` and `OUTPUT_FORMAT_RAW_JPEG`. The CameraX team lists many recent premium phones as supported, for example Pixel 9/10 and Galaxy S24/S25. [SRC] Current docs use CameraX 1.7.0. [SRC]
- **Preview:** `CameraXViewfinder` from `androidx.camera:camera-compose`. It is the recommended way to show CameraX preview in Compose and, from 1.7.0, has built-in tap-to-focus, pinch-to-zoom, stream-state and screen-flash support. [SRC]
- **v2: Camera2** (or CameraX with Camera2 interop) for exposure-controlled RAW bursts and full `CaptureResult` access.

```kotlin
// Sketch only. Confirm exact names against current CameraX docs. [VERIFY]
val caps = ImageCapture.getImageCaptureCapabilities(cameraInfo)
require(OUTPUT_FORMAT_RAW in caps.supportedOutputFormats) { "RAW not supported on this camera" }
val imageCapture = ImageCapture.Builder().setOutputFormat(OUTPUT_FORMAT_RAW).build()
```

- Gate the app on RAW support per camera. Many phones expose RAW only on the main camera. If it is missing, show the "RAW not available" screen (section 11.4, S6). **Do not silently fall back to an OEM JPEG.**
- Default to the **main camera, binned RAW (about 12 MP)**. [DECISION] Quad-Bayer sensors only reach full resolution via the maximum-resolution sensor pixel mode and need remosaicing. That is out of scope for v1. Binned RAW has better SNR and is faster.

### 6.2 Metadata the develop stage needs

If you write DNG with `DngCreator`, the standard tags are filled from `CameraCharacteristics` and `CaptureResult`. Android recommends enabling the lens shading map for best DNG quality. [SRC] Request `STATISTICS_LENS_SHADING_MAP_MODE_ON` together with a supported non-OFF `SHADING_MODE` (the map is identity when shading is OFF); the Camera2 controller saves the returned `STATISTICS_LENS_SHADING_CORRECTION_MAP` as a `.lsm` sidecar next to the DNG for the native develop stage.

If you handle raw buffers yourself, you need:

- Characteristics: `SENSOR_INFO_COLOR_FILTER_ARRANGEMENT`, `SENSOR_INFO_WHITE_LEVEL`, `SENSOR_BLACK_LEVEL_PATTERN`, `SENSOR_COLOR_TRANSFORM1/2`, `SENSOR_FORWARD_MATRIX1/2`, `SENSOR_CALIBRATION_TRANSFORM1/2`, `SENSOR_REFERENCE_ILLUMINANT1/2`, `SENSOR_INFO_ACTIVE_ARRAY_SIZE`, `SENSOR_ORIENTATION`, `SENSOR_INFO_LENS_SHADING_APPLIED`.
- Results: `SENSOR_DYNAMIC_BLACK_LEVEL` and `SENSOR_DYNAMIC_WHITE_LEVEL` (prefer these over static values), `SENSOR_NEUTRAL_COLOR_POINT`, `SENSOR_NOISE_PROFILE`, `STATISTICS_LENS_SHADING_CORRECTION_MAP`, ISO, exposure time, aperture.

### 6.3 Exposure strategy [DECISION]

Film has far more highlight latitude than a phone sensor, and the film shoulder only works if highlight values exist.

- Meter with the phone's AE but apply a **highlight-protecting negative bias** (start at −0.7 EV). Record the applied bias. The develop stage multiplies by 2^(+bias) afterwards, which creates headroom above 1.0. The bias is film-independent: it only protects the sensor, and the film curve decides what happens to the highlights afterwards.
- v1: single frame. v2: burst of N same-exposure RAW frames, aligned and merged in the Bayer or linear domain to cut noise. v3: exposure-bracketed RAW merge to extend dynamic range toward film's latitude.
- Cap shutter time to avoid handshake. Use the usual 1/(focal length in 35 mm equivalent) rule as a starting point and raise ISO beyond that.

---

## 7. Develop: RAW to scene-linear

Run these steps in order, in float16 or float32:

1. **Levels:** `lin = (raw - black[ch]) / (white - black[ch])` per CFA channel, using dynamic levels when present.
2. **Lens shading:** apply the captured shading map (bilinearly upsampled over the active pixel array, per CFA channel [R, Geven, Godd, B]) to the raw mosaic after levels. Apply the reported map regardless of `SENSOR_INFO_LENS_SHADING_APPLIED`: it is the complete map when false and the residual map when true (Camera2 docs). [SRC]
3. **Hot/defective pixels:** use the hot-pixel map or median correction.
4. **Multi-frame merge** (v2+).
5. **White balance:** default **as-shot** (AWB neutral point) [DECISION]. Make it a setting. A "film-honest" mode (fixed daylight WB, letting the film and print stage respond) is a later experiment. spektrafilm's own RAW importer offers as-shot, daylight, tungsten and custom white balance. [SRC]
6. **Demosaic:** v1 use LibRaw's DHT or AAHD (or equivalent). v2 consider a GPU RCD. Watch each algorithm's license.
7. **Denoise:** light, **noise-profile-aware** (`SENSOR_NOISE_PROFILE`). Remove chroma noise hard and keep luma gentle. Film grain is added later by the engine. Sensor noise must not stack on top of it as coloured speckle. Do **not** sharpen here.
8. **Colour:** camera RGB → XYZ D50 using the DNG ForwardMatrix interpolated between illuminants per the DNG spec → **linear ProPhoto RGB**. The upstream author's own workflow is 32-bit float linear ProPhoto input, and the README suggests linear Rec.2020 or ProPhoto. [SRC]
9. **Exposure normalisation:** multiply by 2^(+applied AE bias), then by a per-device constant `K_device` so an 18% grey card lands at 0.18. Calibrate `K_device` per phone model with a grey card (section 13). [DECISION] This is the digital equivalent of a film camera's meter: the metered mid-tone is the film's reference exposure. **It matters most for Classic Chrome**, which has no printer stage to compensate for exposure.
10. **Highlights:** v1 leaves clipped values at their normalised maximum and relies on the engine's *highlight boost* parameter (section 8.4). v2 adds channel-ratio highlight reconstruction. v3 adds bracketing.
11. **Frame:** crop to **3:2** and treat it as a 35 mm frame (36 mm long edge). Grain, halation and diffusion are defined in film-frame millimetres, so they scale correctly regardless of pixel count. [SRC: darktable manual, "frame long edge"]

---

## 8. Film engine (the core)

### 8.1 Stages and parameters

All stages and their meaning are documented in the darktable spektrafilm manual (section 16). Parameter groups to carry over:

- **Film:** film exposure (EV), push/pull, development gamma, per-sublayer gamma, developer exhaustion, DIR couplers (strength, same-layer inhibition, interlayer inhibition, inhibitor spread, spread tail, tail weight), diffusion filter (off by default), spectral upsampling method (`hanatos2025`), gamut compression.
- **Print (path N only):** print exposure compensation, **auto print exposure**, print gamma (overall and per R/G/B), enlarger filtration M/Y, preflash.
- **Grain:** granularity, strength, uniformity, sublayer particle scale, density floor, grain blur (reference radius 0.89 px), dye-cloud size, recovery radius and strength.
- **Halation:** scatter amount/size, halation strength/size, highlight boost (boost, range, protect).
- **Scanner:** pre-compression boost, post-compression scale, scanner blur/sharpen, viewing glare (path N only), black/white point.

For a point-and-shoot app, **ship each film's own defaults.** The manual states that choosing a film stock is enough: every other control carries a sensible value from that film's measurements, and the paper follows the film automatically. [SRC]

**Path N (negatives).** Keep auto print exposure ON. It mimics a lab printer holding print density constant, so film exposure changes colour, contrast and grain rather than overall brightness. [SRC]

**Path P (positive / Classic Chrome).** Differences the engine and tests must respect [SRC: darktable manual]:

- No print stage: print paper is "none (scan the film)". Print exposure, print gamma, filtration, preflash, print diffusion and *viewing glare* do nothing.
- *Auto print exposure* does nothing, so **brightness is set directly by film exposure.** Exposure normalisation (section 7, step 9) is critical.
- Black-point and white-point corrections switch on by themselves for slide stocks, because the scan otherwise looks washed out (film base density, never reaches full maximum).
- Grain strength reads much weaker on a slide because a negative's grain is amplified a second time by the print stage. **To strengthen grain on Path P, raise *granularity*, not *grain strength*.**

### 8.2 Mobile factorization [DECISION, validate before trusting]

Running 31 to 40 wavelength samples per pixel on a phone GPU is too heavy. Much of the pipeline is a **pointwise function of one pixel's colour**, so it can be factored into exact precomputed tables. This is an engineering proposal, not the upstream method. It only counts as valid if it passes the error budget below.

| Table | Maps | Domain |
|---|---|---|
| **LUT-A** | scene-linear RGB → 3 film-layer log-exposures (spectral upsampling × film spectral sensitivities) | 3D, **log-encoded axes**, about 65³, tetrahedral interpolation, RGBA16F |
| **1D curves** | per-layer density vs log-exposure (D-logH), after couplers | 1D |
| **LUT-B** (path N only) | negative dye densities → 3 print-layer exposures (enlarger illuminant × dye spectra × paper sensitivities, fixed filtration) | 3D, about 33–49³ |
| **1D curves** (path N only) | paper characteristic curves | 1D |
| **LUT-C** (path N) | print dye densities → output RGB (viewing illuminant, observer, output gamut) | 3D, about 33–49³ |
| **LUT-C′** (path P) | film dye densities → output RGB (scan light, observer, output gamut) | 3D, about 33–49³ |

Between the tables, the spatial stages run as real shader/NEON passes (section 8.3).

Rules:

- Bake all tables **offline** from the reference (or your engine), per film × paper pair and per output gamut, and ship them as app assets. Do not bake on device.
- Keep **exposure and print-offset scalars out of the tables.** Apply them as log-domain adds so one table serves all exposures.
- Table size is about 1.6 MB for a 65³ RGBA16F cube. Memory is not the issue.
- **Error budget vs the per-pixel reference** (grain, halation and spatial couplers off, ±4 EV, 10⁵ random in-gamut colours): mean ΔE00 ≤ 1.0, 95th percentile ≤ 2.5. If you miss it, increase cube size, add a log-axis tweak, or fall back to **Plan B**: direct per-pixel spectral evaluation on the GPU, as vkdt does (heavier; vkdt's experimental spectral branch carries a 40-channel payload). [SRC]

### 8.3 Spatial stages

**Do not re-derive these formulas. Port the reference math exactly.** Notes for the port:

- **Scatter and halation** act on layer exposure in linear light, before the density curve. Per the README they are per-channel Gaussian blurs with strength as a fraction of light. Convert sigma from film millimetres to pixels: `sigma_px = sigma_mm × (image_width_px / 36)`. For large sigmas use a downsampled pyramid or a separable blur. Halation differs a lot between stocks (section 9).
- **DIR couplers** inhibit development locally. They need a spatial inhibitor field with a short spread and a long, low-weight tail. The tail gives large bright areas a broad, gentle falloff. [SRC] They are also responsible for much of the colour saturation and edge definition. Do not skip them to save time.
- **Grain** is stochastic, density-dependent, built from sublayers per channel, then blurred and followed by a "recovery" sharpen tuned as a pair. [SRC] Port the reference algorithm. If a port is blocked, the fallback is the published boolean-model grain renderer (Newson et al., "Realistic Film Grain Rendering"). Grain must be defined in **film-frame units** so it looks the same at any output resolution.
- **Tiling:** process in tiles (for example 1024²) with overlap ≥ 3 × the largest blur sigma, or use a pyramid for the long kernels.

### 8.4 Exposure model [DECISION]

- Film exposure compensation `film_ev` defaults to **0** (box speed), with an optional per-film default offset found during calibration.
- The engine's highlights sit on the film and paper shoulders and do not hit 100% white or black by default. [SRC] For a finished JPEG, tune the scanner's **post-compression scale** and white/black points per film so diffuse white lands at a print-like level (start by targeting about 235–245 in 8-bit for a white reflector) and blacks are not crushed. Use *highlight boost* so clipped sensor highlights still glow into halation. These numbers are starting points. **[VERIFY visually per film.]** The runtime calibration follows this for Path N: paper white maps to sRGB 0.95 encoded (linear 0.890, ~242–243 8-bit) and paper black to sRGB 0.01 encoded, leaving highlight headroom below 255; Path P maps clear film to linear 1.0 so slide highlights clip honestly.
- For Classic Chrome the white and black points are corrected automatically by the reference, so tune `film_ev` first, then the *pre-compression boost* and *post-compression scale*. [SRC]

---

## 9. Film presets (v1)

Profile ids below follow the reference's naming style. **Run `spektrafilm-lut list film` and `spektrafilm-lut list print` and use the real ids. [VERIFY]**

| UI name | Film profile | Paper | Known facts | Risks |
|---|---|---|---|---|
| **Portra 400** | `kodak_portra_400` (built from Kodak datasheet E-4050) [SRC] | Kodak Portra Endura (the reference's automatic pairing) [SRC] | Lowest-contrast and lowest-saturation of the Kodak set after Portra 160 (community ranking: Portra 160 < 400 < 800 < Gold/UltraMax < Ektar). Weak halation: Portra, Ektar and Vision3 halate about **5× less** than Gold 200 or UltraMax. [SRC] | Lowest risk. Best data. |
| **Gold 200** | `kodak_gold_200` (datasheet E-7022) [SRC] | Kodak Endura Premier (pairing the author uses in his own default example) [SRC] | Warm, saturated consumer stock. **Strong halation** (about 5× Portra), a signature of the look. [SRC] | Low risk. |
| **Fuji C200** | Fujicolor C200 profile. **[VERIFY id]** Fujifilm publishes a C200 datasheet. [SRC] | Fujifilm Crystal Archive Type II (community presets pair C200 with it) [SRC] | Fuji negative stocks read cooler than Kodak equivalents in photographers' reports. Old C200 has no 4th colour layer, so a 3-layer model fits it. [SRC] | **Fuji data is less self-consistent than Kodak.** The Crystal Archive datasheet lacks density curves, so donor data was used. [SRC] Expect extra calibration. The 2021+ "Fujifilm 200" is a newer emulsion (a retailer calls it warmer). [VERIFY] Confirm that "C200" in your app means the older stock. |
| **Classic Chrome** | **No such film exists.** See below. Base: a positive stock, **Provia 100F** to start (alternative: **Kodachrome 64**). **[VERIFY ids and presence in the current main branch]** | none (scan the film), path P | Treat as **"inspired by"**, not a measured stock. | **Highest risk.** Fitted look inside a physical model. |

### Classic Chrome: what it is and how to build it

Facts from Fujifilm [SRC]:

- Unlike earlier simulations, it is **not modelled on any existing film.** Fuji calls it an imaginary film that reproduces the look of 20th-century photojournalism magazines.
- Characteristics: low colour saturation, full-bodied tones, sky colours made by **removing the magenta component**, and controlled saturation and hue of reds and greens.
- Compared with Provia and Pro Neg., it is more subdued, with suppressed magenta and cool shadows.
- Fuji designs its simulations relative to Provia as a baseline.

Recipe [DECISION]:

1. **Pick the base by measurement.** Fit both Provia 100F and Kodachrome 64 (if both exist) and keep whichever gives the lower ΔE00 against Fuji's own output (step 3). Start from Provia 100F because Fuji uses Provia as its design baseline.
2. **Use physical knobs first** to lower saturation and set contrast: DIR **interlayer inhibition** (this is what produces colour-negative-style saturation; reducing it lowers saturation [SRC]), development gamma, push/pull, `film_ev`, *pre-compression boost*, *post-compression scale*, black/white level.
3. **Fit to ground truth.** Shoot Fuji X-camera **RAW + Classic Chrome JPEG** pairs: a colour chart (ColorChecker or IT8), sky, foliage, skin, neutral ramp. Set every in-camera adjustment to neutral (DR100, highlight/shadow/colour/sharpness/clarity 0, grain off, fixed WB). Minimize ΔE00 over a **training set**, with at most about 8 free parameters, and report the result on a **held-out set**. Fuji's JPEG engine is proprietary, so this reproduces the look, not Fuji's math.
4. **Only if the physical knobs cannot reach the target** (for example the removal of magenta from skies, which cannot be done by any film-layer parameter), allow **one small, fitted scan-stage correction**: a 3×3 matrix plus a gentle hue-selective adjustment applied in LUT-C′, the analogue of a lab scanner's colour profile. It must be documented, versioned, kept subtle, and reported separately in the validation (section 13). Do not use it to hide errors elsewhere.
5. Because this stock is slide-like, **highlights clip honestly** and latitude is narrow. That is authentic, so do not "fix" it. Test it (section 13).

---

## 10. Output

- Default **sRGB**. Option: **Display P3** with the ICC profile embedded. LUT-C and LUT-C′ are baked for each output gamut.
- **JPEG:** quality ≥ 95, chroma subsampling 4:4:4 where the encoder allows it (otherwise use libjpeg-turbo via NDK). **Dither** (blue-noise) before the 8-bit quantization to avoid banding in smooth gradients. Optional **16-bit PNG**.
- **Metadata:** copy capture EXIF, set orientation, and write XMP with film stock, paper, engine version and data-pack hash.
- Save via **MediaStore** (scoped storage). Setting: keep or delete the source DNG. Default is keep, so photos can be re-developed later.

---

## 11. UI/UX design

### 11.1 Design principles [DECISION]

1. **The picture comes first.** The viewfinder is edge-to-edge in feel, the UI is dark and neutral, and chrome stays out of the way.
2. **Choosing the film is the main act.** It is the one decision the user makes before shooting, so it gets the best real estate and the nicest interaction, reachable by thumb.
3. **What you frame is what you get.** The viewfinder shows the exact 3:2 film frame that will be developed, not a larger crop.
4. **Honest about time.** Development takes seconds. Show real stages, never a fake percentage, and never block the shutter.
5. **Calm and tactile.** Few controls, spring motion, precise haptics. Nothing flashy near the image.

### 11.2 Stack and platform

- **Jetpack Compose** with Compose BOM **2026.11.01** (Compose 1.13) and **Material 3 1.5.0** (stable, with the expressive components such as `ToggleButtons` and `WavyProgressIndicator`). The BOM requires Kotlin 2.2+ and compileSdk 37.1. [SRC] **Check the exact versions in the project when you start.**
- **Preview:** `CameraXViewfinder` (section 6.1). Use its built-in tap-to-focus and pinch-to-zoom instead of custom gesture code. [SRC]
- **Camera screen is dark-only and does not use dynamic colour.** Coloured UI next to the viewfinder skews how the photographer judges colour. Settings, library and sheets may follow the system light/dark theme, using Material 3 tonal surfaces and M3 Expressive spring motion.
- Edge-to-edge window with proper insets. Support predictive back. Compose progressive blur (new in Compose 1.13) may be used for control scrims. [SRC] [VERIFY API before use]
- Icons: Material Symbols (check license). Fonts: system sans plus one open-licence monospace for data labels (for example Roboto Mono or JetBrains Mono, both open-licence; confirm).

### 11.3 Visual language

**Colour (camera screen, dark only):**

| Token | Value | Use |
|---|---|---|
| `bg` | `#000000` | Letterbox around the frame (OLED black) |
| `surface` | `#0B0B0C` | Control area |
| `surfaceHigh` | `#1E1E21` | Chips, cards |
| `onSurface` | `#F0F0F2` | Primary text and icons |
| `onSurfaceMuted` | `#A4A4AB` | Secondary text |
| `outline` | `#3B3B41` | Hairlines, frame guides |
| `shutter` | `#FFFFFF` | Shutter ring and core |
| `alert` | `#FFB547` | Warnings (thermal, storage) |
| `error` | `#FF6B5E` | Failures |

**Per-film accent** (small marks only: selected ring, name underline, info-sheet header; keep it under about 5% of the screen). These are UI colours, not brand colours, and must not imitate packaging:

| Film | Accent |
|---|---|
| Portra 400 | `#E8A87C` (apricot) |
| Gold 200 | `#F2B134` (golden) |
| Fuji C200 | `#4FAE7B` (green) |
| Classic Chrome | `#8AA3AD` (slate) |

**Type:**

| Style | Font | Size/line | Use |
|---|---|---|---|
| Title | system sans, semibold | 28/34 | Film name in info sheet |
| Body | system sans | 16/24 | Text |
| Label | system sans, medium | 14/20 | Chips, buttons |
| Data | open-licence mono, tabular numerals, uppercase, +0.08em tracking | 12/16 | EV, frame counter, edge-print label |

The **edge-print label** echoes film rebate markings, for example `PORTRA 400 ▸ 14 ▸ 14A`. It appears on the viewfinder frame's lower edge for about 2 seconds after a film change or a shot.

**Shape and spacing:** 8 dp grid. Shutter 80 dp outer ring and 64 dp core. Cards 20 dp radius. Bottom sheets 28 dp top radius. Frame guides use a 2 dp radius, like a real film frame. Tonal layers instead of shadows. Minimum touch target 48 dp.

**Motion:** spring-based (M3 Expressive). Film switch cross-fade 150 ms. Shutter press scales to 0.92 and springs back. Capture "blink" of the viewfinder 60 ms. With **Reduce motion** on (system setting), replace springs and scale animations with 100 ms fades.

**Haptics** (use the platform haptic types; **[VERIFY exact constant names]**): a soft tick on every film detent, a confirm on shutter, a distinct "complete" on a finished image, a reject on a failed shot. Setting: haptics on/off.

### 11.4 Screen inventory

| ID | Screen | Purpose |
|---|---|---|
| **S1** | Camera | Frame, choose film, shoot |
| **S2** | Film info sheet | What this film is, in plain words |
| **S3** | Roll (library) | Contact-sheet view of shots, grouped by film |
| **S4** | Viewer | One photo, 1:1 inspection, compare, re-develop |
| **S5** | Settings | Output, behaviour, licenses |
| **S6** | System states | Permissions, RAW unsupported, storage, thermal |

#### S1: Camera (portrait wireframe)

```
┌──────────────────────────────────┐
│ ⚡ off        EV 0.0          ⚙   │  top bar (overlays frame if space is short)
│ ┌──────────────────────────────┐ │
│ │                              │ │
│ │   3:2 frame-true viewfinder  │ │  preview approximates the selected film
│ │                              │ │
│ │          ⌖  tap = focus      │ │
│ │          ☀  drag = EV        │ │
│ │                              │ │
│ │  PORTRA 400 ▸ 14             │ │  edge-print label (fades after ~2 s)
│ └──────────────────────────────┘ │
│  ‹ ┌─────┐ ┌─────┐ ┌─────┐ ┌─────┐ ›│  film carousel, snaps, detent haptics
│    │ P400│ │G200 │ │ C200│ │CHROM│  │  selected card is larger, shows name + ISO
│    └─────┘ └─────┘ └─────┘ └─────┘  │
│  [ last ]      (   ◯   )      [ ⓘ ] │  roll thumb · SHUTTER · film info
└──────────────────────────────────┘
```

**Layout rules**

- The frame is **3:2 (landscape orientation of a 35 mm frame, so 2:3 in portrait)** and always shows the full area that will be developed.
- Let `bottomArea` = film carousel (72 dp) + shutter row (104 dp) + padding (24 dp) = about **200 dp**. This area is always **outside** the frame.
- Fit the frame in the remaining space: `frameHeight = min(screenWidth × 1.5, availableHeight − bottomArea)`, and `frameWidth = frameHeight / 1.5`, centred. On tall phones the frame fills the width. On shorter phones it becomes slightly narrower, with black bars at the sides.
- The **top bar overlays** the frame's top edge over a progressive-blur scrim when there is not enough room above the frame; otherwise it sits above the frame.
- **Landscape:** controls move to the right edge. Shutter at right-centre, film selector becomes a vertical pager next to it. Icons rotate with the device and the layout stays fixed. **Left-hand mode** (setting) mirrors the layout.
- **Foldables and tablets:** use window size classes. On expanded widths, dock the controls in a side rail. In tabletop posture, put the viewfinder in the top half and controls in the bottom half.

**Controls and gestures**

| Control | Behaviour |
|---|---|
| **Film carousel** | Horizontal snapping pager of 4 cards. Swiping the bottom area **or horizontally on the viewfinder** changes film. A tick on every detent. The preview cross-fades to the new film in 150 ms. The last used film is remembered. |
| **Shutter** | Always enabled while the preview runs, even while earlier shots are developing. Press scale 0.92, 60 ms viewfinder blink, confirm haptic. Volume keys also fire it. |
| **Tap to focus / EV** | Tap sets focus and exposure point (built-in). After a tap, a small sun handle appears; dragging it up or down sets exposure compensation from −2 to +2 EV. Double-tap the sun to reset. |
| **Pinch zoom** | Optional crop of the RAW frame (range 1× to 2×). Show "crop reduces quality" once. Default 1×. |
| **Flash** | Off by default. Tap cycles off / auto / on. |
| **Last-shot thumbnail** (bottom left) | Opens the Roll (S3). While a shot develops it shows the proof with a ring. |
| **ⓘ** (bottom right) | Opens the film info sheet (S2). Long-pressing a film card does the same. |
| **⚙** | Opens settings (S5). |

**Preview fidelity [DECISION]:** the live preview is a fast approximation (the table chain without spatial effects, plus light grain). The first time the app is used show a one-line tip: *"Preview is approximate. Grain and glow appear when the photo is developed."* Never claim the preview equals the final.

#### S2: Film info sheet

```
┌──────────────────────────────────┐
│  ━━━                              │  drag handle
│  PORTRA 400                       │  title, accent underline
│  ISO 400 · colour negative        │
│                                   │
│  Natural skin, soft contrast,     │  3 short lines, written by us
│  gentle colour, very little glow. │
│                                   │
│  Best in    daylight, shade, ...  │
│  Glow       ▮▯▯▯▯  low            │  halation indicator (from engine data)
│  Grain      ▮▮▯▯▯  fine           │  indicator
│                                   │
│  Simulated from the maker's film  │
│  data, not a filter.   About data │
└──────────────────────────────────┘
```

- Copy per film is written by the product owner and stored in strings. Glow and grain indicators come from the engine's per-film values (for example Gold 200's halation is about 5× Portra's [SRC]).
- Classic Chrome's sheet must say plainly: *"An imagined film. Muted colour, deep tones, cool shadows. Inspired by documentary magazine photography."*

#### S3: Roll (library, contact sheet)

```
┌──────────────────────────────────┐
│ ‹  Roll                    ⋮      │
│                                   │
│ PORTRA 400 · 12 DEC 2026 · 14     │  roll header (mono data style)
│ ┌────┐ ┌────┐ ┌────┐             │
│ │ 1  │ │ 2  │ │ 3  │             │  3-column grid, 3:2 tiles, frame numbers
│ └────┘ └────┘ └────┘             │
│ ┌────┐ ┌────┐ ┌────┐             │
│ │ 4  │ │ ⟳ 5│ │ 6  │             │  ⟳ = still developing
│ └────┘ └────┘ └────┘             │
│ GOLD 200 · 12 DEC 2026 · 8        │
│ ...                               │
└──────────────────────────────────┘
```

- A **roll** is a group of shots with the same film in the same session (new roll after 6 hours idle or a film change). Frames are numbered per roll.
- Tiles show the final image once ready and the preview proof with a small ring while developing.
- Multi-select for share and delete. Empty state: a short line and a button back to the camera.

#### S4: Viewer

```
┌──────────────────────────────────┐
│ ‹                          ⓘ  ⋮   │
│ ┌──────────────────────────────┐ │
│ │                              │ │
│ │        full image            │ │  pinch to zoom; double-tap = 1:1 to inspect grain
│ │                              │ │
│ └──────────────────────────────┘ │
│  PORTRA 400 ▸ 14 ▸ 14A           │
│  [Share]  [Compare]  [Re-develop] │  Compare = hold to see the plain RAW render
└──────────────────────────────────┘
```

- **Compare** (press and hold) shows the neutral develop of the same DNG without film. It proves the simulation is doing something.
- **Re-develop as…** opens the film/paper selector and renders the kept DNG over the current photo in place (same MediaStore URI, no duplicate photo in Roll) and remembers every applied slider/value per photo so re-opening the sheet shows what produced the current image. This needs the DNG to be kept (section 10).
- **ⓘ** shows capture data (ISO, shutter, lens), film and paper, engine version and data-pack hash.

#### S5: Settings

Sections: **Output** (JPEG or PNG, sRGB or Display P3, keep DNG) · **Camera** (grid, level indicator, location tag, left-hand mode, haptics, film-advance sound off by default) · **Preview** (grain in preview) · **About** (version, film-data credits, open-source licenses, spektrafilm credit). A hidden **Developer** menu (tap the version 7 times) holds the engine parameters, the golden-test runner and the per-device calibration. Respect the platform's own shutter-sound rules where they apply.

#### S6: System states

| State | Screen |
|---|---|
| First launch | **Onboarding, max 3 steps:** (1) pick a film, (2) shoot, (3) find it in the Roll. Skippable. Then the camera permission rationale, then the system prompt. |
| Permission denied | Explain once, with a button to open system settings. |
| **RAW not available** | Plain message: this camera cannot shoot RAW, so the app cannot develop film on this device. Offer nothing misleading. No fallback JPEG. |
| Low storage | Amber banner on the camera screen; shutter still works until a hard limit, then a clear message. |
| Thermal | Amber chip "Phone is warm. Developing may take longer." Queue continues. |

### 11.5 Develop feedback

A shot goes through a job state machine. Stage names are fixed and truthful:

| Stage | Label (negative path) | Label (Classic Chrome) |
|---|---|---|
| Raw | Developing raw | Developing raw |
| Film | Developing film | Developing film |
| Print / scan | Printing | Scanning |
| Encode | Saving | Saving |

- After the shutter, the **proof** (preview-quality render) appears immediately in the bottom-left thumbnail with a determinate ring showing the stage, driven by real work units.
- When the final image is ready, **cross-dissolve** from proof to final (grain and glow appear), play the "complete" haptic, and update the Roll. If the camera screen is open, the thumbnail briefly pulses once.
- Several shots may queue. The ring shows the count, for example "3 developing". Jobs run one at a time.
- **Backgrounded:** the job continues. A low-importance notification "Developing 2 photos" updates, then goes away. Tapping it opens the Roll.
- **Failure:** the thumbnail shows an error mark. Tapping it offers **Retry** (the DNG is still there) and **Details**. Never lose the DNG.

Microcopy: "Developing raw" · "Developing film" · "Printing" · "Scanning" · "Saving" · "Saved to Roll" · "Couldn't develop this photo. Retry" · "Phone is warm. Developing may take longer." · "Preview is approximate. Grain and glow appear when the photo is developed."

### 11.6 UI state model (skeleton for the agent)

```kotlin
enum class Film(val id: String, val label: String, val iso: Int, val accent: Color, val path: FilmPath)
enum class FilmPath { NEGATIVE_PRINT, POSITIVE_SCAN }

data class CameraUiState(
    val film: Film,
    val evComp: Float = 0f,                 // -2f..+2f
    val flash: FlashMode = FlashMode.Off,
    val zoom: Float = 1f,                   // 1f..2f (RAW crop)
    val capture: CaptureState = CaptureState.Idle,
    val queue: List<DevelopJob> = emptyList(),
    val rawSupported: Boolean = true,
    val thermalWarning: Boolean = false,
    val storageLow: Boolean = false,
)

sealed interface DevelopJobState {
    data object Queued : DevelopJobState
    data class Running(val stage: Stage, val progress: Float) : DevelopJobState   // progress from real work units
    data class Done(val uri: Uri) : DevelopJobState
    data class Failed(val reason: String, val retryable: Boolean = true) : DevelopJobState
}
enum class Stage { RAW, FILM, PRINT_OR_SCAN, ENCODE }
```

Layout skeleton (Compose): `Box { CameraXViewfinder(...) ; FrameGuides ; TopBar ; BottomDock { FilmCarousel ; ShutterRow } }`, with the frame-fit rule from section 11.4 (S1). Keep UI state in a ViewModel, expose it as `StateFlow`, and keep the develop queue in a `WorkManager`-backed repository that the UI observes.

### 11.7 Accessibility and localisation

- **TalkBack:** every control has a content description. The film carousel is announced as "Film, Portra 400, ISO 400, 1 of 4" and supports swipe actions. The shutter says "Take photo".
- **Contrast:** at least WCAG AA for all text and icons on dark surfaces.
- **Touch targets:** at least 48 dp. **Font scaling** up to 200% for everything except the viewfinder overlays (clamp those, but keep them legible).
- **Reduce motion** and **haptics off** respected. Never rely on colour alone: film accents are decoration, names are always shown.
- Externalise all strings. Right-to-left layouts must mirror, except the viewfinder and the shutter position, which follow the left/right-hand setting.

### 11.8 UI performance budget [DECISION targets]

| Interaction | Target |
|---|---|
| Cold start to live preview | ≤ 1.2 s on a flagship |
| Shutter press to haptic and blink | ≤ 100 ms |
| Film change (preview updated) | ≤ 150 ms |
| Preview frame rate | 30 fps, no dropped frames during film switching |
| Roll scroll | 60 fps with thumbnails loaded from small cached proofs |

### 11.9 UI acceptance checklist

- [ ] The frame on screen equals the developed crop, on three different screen aspect ratios.
- [ ] The film can be changed one-handed with the thumb, with a tick on each detent.
- [ ] A second shot can be taken while the first is still developing.
- [ ] The proof appears instantly and is replaced by the final without layout jumps.
- [ ] No fake progress: the ring advances only on real stage completion.
- [ ] Backgrounding the app mid-development still produces the image.
- [ ] Landscape, left-hand mode, a foldable posture and a tablet layout all work.
- [ ] TalkBack can complete the full flow: choose film, shoot, find the image.
- [ ] RAW-unsupported phones get the plain message and no fallback.
- [ ] Reduce motion and haptics off behave as expected.
- [ ] Targets in section 11.8 met on at least two flagship devices.

---

## 12. Background processing and performance

- Run the develop and film jobs in **WorkManager** with foreground information, so the job survives the app going to the background. Check the foreground-service type rules for your target SDK. **[VERIFY]**
- Reference speed: about 10 s for 6 MP on a laptop in Python. [SRC] Mobile targets [DECISION]: ≤ 8 s median and ≤ 20 s at the 95th percentile for 12 MP on flagship phones (Pixel 9/10, Galaxy S24/S25 class), in the background.
- Memory target: peak ≤ 1.5 GB. Use float16 buffers and tiling.
- Backends [DECISION]: v1 = Halide AOT or C++/NEON with threads. v2 = **Vulkan compute** for blur, grain and LUT passes. Do not use RenderScript (deprecated). Do not assume OpenCL exists on the device. **[VERIFY]** on target phones.
- Watch thermal throttling in back-to-back shots. Queue jobs and process one at a time.

---

## 13. Validation and calibration

### Phase 0: do this before writing Android code

1. Shoot DNGs with the target phone.
2. Run them through darktable's spektrafilm module (or the spektrafilm GUI) for all four stocks.
3. Confirm the look is acceptable. Record per-film defaults. Save the outputs as the **golden references**.

### Automated tests

| Test | Pass criterion |
|---|---|
| **Pointwise colour, path N and path P** (grain and spatial off) | Android engine vs reference: mean ΔE00 ≤ 1.0, p95 ≤ 2.5 over random colours and ±4 EV |
| **Neutral ramp** (21 steps, −5 to +5 EV) | Density curves match the film's datasheet curves within the reference's own tolerance |
| **Colour chart** | No hue flips; ordering of saturation across stocks matches the community ranking |
| **Exposure series** (−3 to +3 EV) | Negatives: grain rises when underexposed, highlight shoulder rolls off smoothly. Classic Chrome: highlights clip honestly and shadows block up, with no washed-out blacks |
| **Grain statistics** | RMS granularity vs density per channel within 10% of reference; resolution-independent in film-frame units. Path P strengthened via *granularity*, not *grain strength* |
| **Halation** | Gold 200 shows about 5× the halation strength of Portra 400 at equal highlight input [SRC] |
| **Classic Chrome fit** | Report ΔE00 on the **held-out** set vs Fuji camera JPEGs, **with and without** the scan-stage correction, so its contribution is visible |
| **Performance** | Meets section 12 targets on 2 or more flagship devices |

### Device calibration

- `K_device` (grey card → 0.18), per phone model.
- Check the DNG colour matrices on a colour chart under daylight and tungsten.

### Real-film validation (optional but recommended)

Shoot a chart and a few scenes on real Portra 400 and Gold 200, scan neutrally, and compare with the app output. Both Fotufilm's author and the spektrafilm community note that accuracy claims need controlled comparison with real film. [SRC]

---

## 14. Milestones for the agent

| # | Deliverable | Exit criterion |
|---|---|---|
| M0 | Desktop reference lab (section 13, Phase 0) and engine port plan | Golden images saved; reference ids confirmed |
| M1 | Camera app skeleton (S1 layout, frame-fit rule, film carousel with haptics), RAW capture, DNG saved | DNG opens in darktable on desktop |
| M2 | Develop stage (CPU) | Linear ProPhoto output matches a darktable/LibRaw linear export within tolerance |
| M3 | Engine v0: LUT-A/B/C (path N) and LUT-A/C′ (path P), curves, no spatial effects | Pointwise colour test passes for all four stocks |
| M4 | Halation/scatter, DIR couplers, grain | Spatial and grain tests pass |
| M5 | Four presets end to end, preview approximation, develop queue and feedback (11.5), JPEG/PNG output | All four stocks end to end |
| M6 | Roll, Viewer (compare, re-develop), Settings, system states, onboarding, accessibility pass | UI checklist (11.9) passes |
| M7 | Multi-frame merge, then bracketing | Visible noise and highlight gains; no ghosting |
| M8 | Device calibration, Classic Chrome fit | Per-device report; Classic Chrome ΔE target agreed with owner |

---

## 15. Risks and honest limits

- **Not identical to real film.** The model is built from published datasheets. The upstream author says datasheet curves alone are not enough and that couplers matter. Accuracy against real scans is not independently proven. [SRC]
- **Classic Chrome is not a film.** It is an imaginary look, so it can only be approximated inside a physical model, and a small fitted correction may be needed (section 9).
- **Phone limits:** small-sensor depth of field, limited dynamic range, noise at high ISO, and lens rendering differ from film lenses. Multi-frame merge helps but does not change optics.
- **Phone RAW is not always pure.** Some OEMs process their RAW. Test per device. **[VERIFY]**
- **Fuji data quality** is the weakest link (C200, and the Provia/Kodachrome base for Classic Chrome).
- **Moving target:** spektrafilm is changing quickly. Pin versions and data-pack hashes. [SRC]
- **GPLv3:** the app must be open source if distributed (section 4).
- **Preview ≠ final.** Say so in the UI (section 11.3).

---

## 16. References

**Film simulation**

- spektrafilm (reference, GPLv3): https://github.com/andreavolpato/spektrafilm
- darktable spektrafilm manual (stage and parameter definitions, positive-film behaviour): https://docs.darktable.org/usermanual/development/en/module-reference/processing-modules/spektrafilm/
- Project write-up and discussion: https://discuss.pixls.us/t/spectral-film-simulations-from-scratch/48209
- Datasheet digitization thread (stocks, licensing remarks, profile notes): https://discuss.pixls.us/t/film-and-paper-datasheet-digitization/58032
- vkdt (Vulkan, contains `filmsim`): https://github.com/hanatos/vkdt
- spektrafilm Rust port: https://github.com/turbasvin/spektrafilm-rs
- Fotufilm (fallback base): https://discuss.pixls.us/t/fotufilm-an-open-source-film-simulation-engine/60539 and https://github.com/DhaliwalX/fotufilm-engine

**Film data**

- Kodak Portra 400 datasheet E-4050: https://web.archive.org/web/20260423141234/https://kodakprofessional.com/sites/default/files/2025-07/e4050.pdf
- Kodak Gold 200 datasheet E-7022: https://web.archive.org/web/20260423141334/https://kodakprofessional.com/sites/default/files/wysiwyg/E7022-1.pdf
- Fujifilm film datasheets (includes C200): https://www.fujifilm.com/ua/en/consumer/support/films/negative-and-reversal
- Fujicolor C200 background: https://dehancer.com/profiles/film/fujicolor-c200

**Fuji Classic Chrome**

- Product page: https://www.fujifilm-x.com/products/film-simulation/classic-chrome/
- Development story (no reference film, magenta removed from skies): https://www.fujifilm-x.com/en-gb/stories/film-simulation-classic-chrome/
- "The Look That Wins Your Heart" (Provia as the design baseline): https://fujifilm-x.com/el-gr/?p=140064

**Android**

- CameraX 1.5 (DNG/RAW capture): https://developer.android.com/blog/posts/introducing-camera-x-1-5-powerful-video-recording-and-pro-level-image-capture
- CameraX with Jetpack Compose (`CameraXViewfinder`): https://developer.android.com/media/camera/camerax/compose
- Camera viewfinder release notes: https://developer.android.com/jetpack/androidx/releases/camera-viewfinder
- `DngCreator`: https://developer.android.com/reference/android/hardware/camera2/DngCreator
- Jetpack Compose November '26 release (BOM 2026.11.01, Material 3 1.5.0, progressive blur): https://developer.android.com/blog/posts/jetpack-compose-november-2026-release
