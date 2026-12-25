<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="branding/github/banner-dark.png">
    <img alt="Film Camera" src="branding/github/banner-light.png" width="100%">
  </picture>
</p>

<p align="center">
  <img alt="Platform: Android" src="https://img.shields.io/badge/platform-Android-F5B93A?style=flat-square&labelColor=123C3A">
  <img alt="Built for vivo X series" src="https://img.shields.io/badge/built%20for-vivo%20X%20series-F5B93A?style=flat-square&labelColor=123C3A">
  <img alt="Triple camera" src="https://img.shields.io/badge/camera-triple%20system-F5B93A?style=flat-square&labelColor=123C3A">
  <img alt="Latest release" src="https://img.shields.io/github/v/release/ngocthanhgl/film-camera?style=flat-square&color=F5B93A&labelColor=123C3A">
  <img alt="License: GPL-3.0" src="https://img.shields.io/badge/license-GPL%203.0-F5B93A?style=flat-square&labelColor=123C3A">
</p>

<p align="center">
  <em>Point. Shoot. Develop.</em>
</p>

<p align="center">
  <a href="#why-film-camera-exists">Why</a> ·
  <a href="#before-you-shoot">Before you shoot</a> ·
  <a href="#features">Features</a> ·
  <a href="#film-stocks">Film stocks</a> ·
  <a href="#install">Install</a> ·
  <a href="#building-from-source">Build</a> ·
  <a href="#license">License</a>
</p>

**Film Camera** is a point-and-shoot film-simulation camera app for Android, built for vivo X series phones with triple-camera systems.

Pick a film stock, tap the shutter, and your frame is developed from the RAW capture by a physical, spectral film simulation. There are no look-up filters and no "vintage" overlays. Three real lenses. One roll.

> Film Camera is an independent app and is not affiliated with or endorsed by vivo.

## Why Film Camera exists

I'm tired of phone makers adding "film filters" that make photos look flat, with no depth and no shadows. The result is a compressed JPEG with a pile of AI slop and computational photography added on top. I can't stand that, and that is why this app was born.

Film Camera takes the opposite approach: it starts from the RAW sensor data and develops it with a physical film simulation.

## Device support

> [!WARNING]
> **Film Camera is built and tested on the vivo X200 Pro. It is not guaranteed to work on other phones.**
>
> The app opens each physical lens directly through Camera2 and captures `RAW_SENSOR` frames from that sensor. Whether a phone allows this depends on its camera HAL, so behavior on other devices varies.
>
> Other vivo X series phones with the same triple-camera setup *may* work, but they are untested. If you try one, test results and logs are welcome, but please treat it as experimental.

**Requirements:** Android 8.0+ (API 26), an arm64 device, and camera permission.

## Before you shoot

> [!IMPORTANT]
> **This app shoots RAW only.** Make sure that at least one of your phone's cameras is capable of RAW capture.

> [!TIP]
> **Shoot in good light.** Film Camera physically simulates how real film behaves, so it works best with proper lighting. Sunny, bright conditions give the best results.

## Features

- **Three real lenses:** 15&nbsp;mm ultra-wide, 23&nbsp;mm main, and 85&nbsp;mm tele (35&nbsp;mm equivalent). Each lens is opened as its own physical Camera2 session, and the labels come from each sensor's real focal length and size.
- **Eighteen film stocks:** negatives developed onto print paper (colour negatives onto RA-4 paper; movie negatives onto Kodak Vision 2383 print film) and positive (slide) scans, simulated from measured film curves (see the table below).
- **RAW-first pipeline:** every shot starts as a full-sensor DNG. Keep it (Settings → Keep RAW) to re-develop the same frame on another stock later.
- **Real exposure compensation:** the EV chip (±2.0 EV, ⅓-stop steps) drives the camera's own AE compensation, with haptic ticks and double-tap reset.
- **Tap to focus:** a slim square outline reticle sets focus and metering at the tap point. Pinch to zoom.
- **Phone-native interface:** an immersive full-bleed viewfinder, iOS-style glass controls, and grid overlays (thirds, golden ratio, 4×4, crosshair). The film roll has a paged viewer, pinch and double-tap zoom, hold-to-compare against the neutral RAW render, and re-develop.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="branding/logo/png/triple-lens-motif-on-dark.png">
    <img alt="Triple-lens motif — the gold lens is always the main camera" src="branding/logo/png/triple-lens-motif-on-light.png" width="340">
  </picture>
</p>

## Screenshots

The camera — three physical lenses (15&nbsp;mm ultra-wide, 23&nbsp;mm main,
85&nbsp;mm tele on the X200 Pro), EV chip, flashlight toggle (top-left) and
grid quick-switch (top-right); tap anywhere in the frame to focus there:

<p align="center">
  <img src="docs/screenshots/camera.jpg" alt="Camera viewfinder" width="300">
</p>

The roll — every frame at its true aspect ratio, VSCO-style, with a slim
film-colour bar naming the stock and the focal length it was shot at:

<p align="center">
  <img src="docs/screenshots/roll.jpg" alt="Film roll gallery" width="300">
</p>

Re-develop a kept RAW on any stock — exposure rescue, colour space, rotation
override, halation and grain amounts (the current build adds bloom and
chromatic aberration sliders below grain):

<p align="center">
  <img src="docs/screenshots/redevelop.jpg" alt="Re-develop panel" width="300">
</p>

One frame, two ways to see it — developed on Kodak Gold 200, and the plain
neutral RAW render that hold-to-compare flips to in the viewer:

<table>
  <tr>
    <td><img src="docs/screenshots/developed-gold200.jpg" alt="Photo developed on Kodak Gold 200" width="100%"></td>
    <td><img src="docs/screenshots/neutral-raw.jpg" alt="Neutral RAW render of the same frame" width="100%"></td>
  </tr>
  <tr>
    <td align="center"><em>Kodak Gold 200 — developed from RAW</em></td>
    <td align="center"><em>Neutral RAW render</em></td>
  </tr>
</table>

## Film stocks

| Stock | Film profile | Type |
|---|---|---|
| Portra 400 | Kodak Portra 400 | Negative → print |
| Gold 200 | Kodak Gold 200 | Negative → print |
| Fuji C200 | Fujifilm C200 | Negative → print |
| Ektar 100 | Kodak Ektar 100 | Negative → print |
| Portra 800 | Kodak Portra 800 | Negative → print |
| Pro 400H | Fujifilm Pro 400H | Negative → print |
| Classic Chrome | Fujifilm Provia 100F (profile) | Positive scan |
| Velvia 100 | Fujifilm Velvia 100 | Positive scan |
| Kodachrome 64 | Kodak Kodachrome 64 | Positive scan |
| Portra 160 | Kodak Portra 160 | Negative → print |
| X-Tra 400 | Fujifilm X-Tra 400 | Negative → print |
| Ultramax 400 | Kodak Ultramax 400 | Negative → print |
| Ektachrome 100 | Kodak Ektachrome 100 | Positive scan |
| Vision3 50D | Kodak Vision3 50D | Cine negative → 2383 print film |
| Vision3 250D | Kodak Vision3 250D | Cine negative → 2383 print film |
| Vision3 200T | Kodak Vision3 200T | Cine negative → 2383 print film |
| Vision3 500T | Kodak Vision3 500T | Cine negative → 2383 print film |
| Verita 200D | Kodak Verita 200D | Cine negative → 2383 print film |

Film and paper names are plain descriptive labels. Their trademarks belong to their respective owners. No logos or box art are used.

## How it works

1. **Capture:** Camera2 opens the selected physical lens and records a `RAW_SENSOR` frame as a DNG (full sensor, never cropped, with orientation taken from the motion sensor).
2. **Develop:** a native C++ engine reads the DNG (white balance, demosaic, color matrix). It then runs the film chain: layer curves and LUTs, halation, DIR effects, and grain, followed by print-paper or positive-scan rendering.
3. **Save:** the result is written as a JPEG (quality 95) with built-in EXIF data (capture time, film, lens, focal length, exposure compensation) to `DCIM/FilmCamera`. Developing runs in the background, in shot order, so the shutter is never blocked.

The film tables are baked offline from the [spektrafilm](https://github.com/andreavolpato/spektrafilm) reference, pinned at `3bb2c2d2801ff68b92019cf1dbcbb133d60832bc`. CI validates them against the reference with a ΔE gate before they are allowed into a build.

The core film and paper responses are factorized film physics, validated pointwise against the pinned reference. Runtime exposure placement, grain/scan defaults and the scanner-mode finish are additional calibrated stages and are **not** covered by that bake-time ΔE gate. Real-film scans supplied during development are look references (unknown stock/process), not matched ground truth; exact reproduction of an unknown film and scanner is not claimed.

## Install

1. Download the arm64 APK from the [latest release](https://github.com/ngocthanhgl/film-camera/releases/latest) (`FilmCamera-<version>-arm64-v8a.apk`).
2. Sideload it on your phone (allow installs from your browser or file manager).
3. Open Film Camera, read the one-time introduction, and allow camera access when asked.

Photos are saved to `DCIM/FilmCamera`. If you enable *Keep RAW* in Settings, the DNG stays on your device, so you can re-develop any photo on another stock from the viewer.

## Building from source

**Requirements:** JDK 17+, and the Android SDK with `platforms;android-37.1`, `build-tools;37.0.0`, and `cmake;3.22.1` (see `.github/workflows/ci.yml`).

The film packs are generated artifacts. CI bakes them from the pinned spektrafilm reference (`bake/bake_tables.py`, then `bake/validate.py`) before compiling. To build locally, replicate the bake step from `.github/workflows/ci.yml`, then run:

```bash
./gradlew assembleDebug
```

<details>
<summary><strong>Python packages needed for the bake step</strong></summary>

<br>

- `numpy`
- `scipy`
- `colour-science`
- `scikit-image`
- `matplotlib`
- `opt-einsum`
- `numba`
- `OpenImageIO`
- `exiv2`
- `Pillow`
- `rawpy`
- `lensfunpy`
- a checkout of spektrafilm at the pinned commit

</details>

Release builds are signed with a keystore described by `keystore.properties` at the repository root (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). CI injects it from GitHub Actions secrets. **Never commit signing material.**

Pure-Kotlin domain tests (no Android SDK needed):

```bash
bash tools/run_core_tests.sh
```

## Project layout

Kotlin sources live in `app/src/main/java/com/filmcamera/`:

| Path | Purpose |
|---|---|
| `capture/` | Camera2 per-lens controller, DNG capture |
| `domain/` | Film stocks, exposure and orientation math (pure Kotlin) |
| `ui/` | Camera, roll, viewer, settings, onboarding |
| `work/` | Background develop queue, JPEG and MediaStore saving |

Other top-level folders:

| Path | Purpose |
|---|---|
| `app/src/main/cpp/` | Native film engine and DNG develop |
| `bake/` | Offline film-table bake and ΔE validation (CI) |
| `docs/` | Spec, verification notes, ADRs |
| `branding/` | Logos, banners, colors, store graphics |

Background and design history live in `PLAN.md`, `docs/VERIFY.md`, and `docs/adr/`.

## License

The app is licensed under the **GNU GPL v3** (see `LICENSE`).

Film simulation is powered by [spektrafilm](https://github.com/andreavolpato/spektrafilm), pinned at `3bb2c2d2801ff68b92019cf1dbcbb133d60832bc` (see the upstream `CITATION.cff`). Its code is GPLv3 and its film profiles and data are CC BY-SA 4.0.

Icons in the app are from [Lucide](https://lucide.dev) (ISC License), vendored as vector drawables. Brand artwork in `branding/` is provided for this project.

> Film Camera is an independent app and is not affiliated with or endorsed by vivo or ZEISS. vivo and ZEISS are trademarks of their respective owners.
