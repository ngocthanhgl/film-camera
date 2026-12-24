#pragma once
#include <functional>
#include <string>

namespace fc {

/** Default veiling glare (linear ProPhoto veil, Path N prints; 0.1%). */
inline constexpr float kDefaultViewGlare = 0.0003f;  // reference glare mean (percent 0.03 /100, glare.py); Path N only

/** Star filter / glints type: 0=off, 1=4-point cross, 2=6-point star, 3=8-point star (default). */
inline constexpr int kDefaultStarFilterType = 0;

struct EngineParams {
  float filmEv = 0.f;
  float appliedAeBiasEv = -0.3f;
  float kDevice = 1.0f;
  float printExposureCompensationEv = 0.f;
  bool autoPrintExposure = true;
  int gamut = 0;  // 0=sRGB, 1=Display P3
  int rotationDegrees = -1;  // CW display rotation 0/90/180/270, -1 = use DNG tag
  float sceneEv = 0.f;  // capture wheel EV (reference camera.exposure_compensation_ev);
                        // keys auto print-exposure compensation. Baseline/rescue EV excluded.
  float halationScale = 1.f;  // runtime multiplier on baked halation amounts (1 = pack values)
  float grainScale = 1.f;     // runtime grain amount (0 = off, 1 = pack values, >1 = stronger/coarser); reference universal (beta.51 audit)
  float bloomScale = 0.f;     // highlight bloom added back after halation (0 = off, default)
  float caScale = 0.f;        // lateral chromatic aberration strength (0 = off, default)
  // Upstream-parity re-develop controls (defaults = stock behaviour):
  float scatterScale = 1.f;
  float halationSize = 1.f;
  float boostScale = 1.f;
  float grainSize = 1.f;
  float dirAmount = 1.f;
  float dirSpread = 1.f;
  float unsharpScale = 1.f;
  bool bwCorrection = true;
  float printGamma = 1.f;
  float printGammaR = 1.f, printGammaG = 1.f, printGammaB = 1.f;
  float lensBlurUm = 0.f;
  float scannerBlurUm = 6.f;  // film-scan softness default (owner beta.59: 12um too soft, 0 digital-sharp; slider available)
  /** Veiling glare added as a constant neutral veil in linear ProPhoto after
   *  B/W correction (Path N only; reference add_glare mean = percent/100,
   *  default 0.1% lifts the black floor like a real scan; 0 = off). */
  float viewGlare = kDefaultViewGlare;
  float preflashExposure = 0.f;
  float preflashM = 0.f, preflashY = 0.f;
  float filtrationM = 0.f, filtrationY = 0.f;
  float diffusionStrength = 0.f;
  int diffusionFamily = 0;  // 0 BlackProMist 1 ProMist 2 Glimmerglass 3 CineBloom
  float diffusionSize = 1.f;
  float diffusionWarmth = 0.f;
  /** Star filter / glints: 0=off, 1=4-point cross, 2=6-point star, 3=8-point star (default). */
  int starFilterType = kDefaultStarFilterType;
  /** Dual-engine mode (beta.61): 0 = Spektrafilm (default, legacy path), 1 = Digital Sim. */
  int engineMode = 0;
  /** Digital DR mode (beta.82, bastibe slots only): 0 = off (Stage-1 pack DR
   *  delta only), 100/200/400 = Fuji DR highlight compression curve, -1 = D-Range
   *  Priority auto (percentile-chosen). */
  int drMode = 0;
  /** Camera WB shift multipliers applied pre-LUT in Mode B (beta.82; R-B axis
   *  of the Fuji WB shift menu, G=1): 1 = as-shot neutral. */
  float wbShiftR = 1.f;
  float wbShiftB = 1.f;
  /** Clarity steps offset (beta.82 T7, Mode B Stage 5): stepsEff = clamp(
   *  packSteps + claritySteps, -5, 5). Decoupled from unsharpScale. */
  float claritySteps = 0.f;
  /** Capture DR gain compensation (T2): +n EV linear gain applied in the
   *  Mode B exposure loop when the frame was captured at −n EV DR
   *  underexposure (0 for imported/normal files, curve-only). */
  float drGainEv = 0.f;
  /** User-imported Fujifilm .cube dir (beta.62, app-private; "" = none). Set
   *  from filesDir by JNI. Only consulted in Digital Sim mode. */
  std::string importedLutDir;
};

// Returns 0 ok; -1 pack missing/corrupt; -2 bad args; -4 DNG develop failed; -5 IO failed.
// Writes encoded RGB file: header "FCIMG1" + u32le w,h + w*h*3 uint8 (CCTF-encoded, dithered).
// progressCb(0..1) fires at real stage completions only (§11.5).
int developFilm(const std::string& dngPath, const std::string& outPath,
                const std::string& packDir, const EngineParams& params,
                const std::function<void(float)>& progressCb);

}  // namespace fc
