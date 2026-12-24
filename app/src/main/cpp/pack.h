#pragma once
// Baked pack manifest (pack.bin) — layout MUST match bake/bake_tables.py:write_pack_bin.
// Header (LE): magic[8]="FCPAK1\0\0", u32 version=1, u32 resA, u32 resBC,
//              u32 pathPositive, u32 nFilmPts, u32 nPaperPts, u32 nLayersPts.
// Then 78 f32:
//  0 logMin, 1 logMax,
//  2..4 cmyDmin, 5..7 cmyDmax, 8..10 paperDmin, 11..13 paperDmax,
//  14..22 dirMatrix[9] (row-major, donor x receiver),
//  23 dirActive, 24 diffusionSizeUm, 25 diffusionTailUm, 26 diffusionTailWeight,
//  27 halActive, 28 boostEv, 29 boostRange, 30 protectEv,
//  31 scatterAmount, 32 scatterScale, 33..35 scatterCoreUm, 36..38 scatterTailUm, 39..41 scatterTailWeight,
//  42 halationAmount, 43 halationScale, 44..46 halationStrength, 47..49 halationSigmaUm,
//  50 nBounces, 51 bounceDecay, 52 renormalize,
//  53 grainActive, 54 grainSublayersActive, 55 particleAreaUm2,
//  56..58 particleScale, 59..61 particleScaleLayers, 62..64 densityMin, 65..67 uniformity,
//  68 blur, 69 blurDyeCloudsUm, 70 micro0, 71 micro1(nm),
//  72 bwEnabled, 73 bwM, 74 bwQ,
//  75 unsharpSigma, 76 unsharpAmount, 77 densityGamma.
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace fc {

// Uniform-node linear-interpolation table over one curve set (beta.34 perf):
// nodes are uniform in x; eval() clamps outside [x0, xEnd] exactly like the
// binary-search curve interp it replaces. Built at pack load by evaluating
// the original interp at the nodes and self-checked densely (load fails over
// to binary search unless max error < 0.002 density units), so a table is
// only ever used when it provably matches the original interp closely.
struct UniTab {
  bool valid = false;
  float x0 = 0.f;
  float step = 0.f;
  int nodes = 0;
  int ch = 3;
  std::vector<float> y;  // nodes * ch, row-major per node
  float eval(float x, int c) const {
    if (x <= x0) return y[c];
    float t = (x - x0) / step;
    int i = (int)t;
    if (i >= nodes - 1) return y[(size_t)(nodes - 1) * ch + c];
    float f = t - (float)i;
    float a = y[(size_t)i * ch + c];
    float b = y[(size_t)(i + 1) * ch + c];
    return a + (b - a) * f;
  }
};

struct Pack {
  uint32_t resA = 0, resBC = 0;
  bool positive = false;
  uint32_t nFilmPts = 0, nPaperPts = 0, nLayersPts = 0;
  float f[78]{};
  // Tables (float, host order): lutA [resA^3 x3 linear raw], lutB/lutC/lutCP [resBC^3 x3]
  std::vector<float> lutA, lutB, lutC;              // lutC reused for CP when positive
  std::vector<float> filmCurves;                    // n x 4 (logE, d0,d1,d2) final, NaN-filtered
  std::vector<float> filmCurves0;                   // n x 4 DIR-precorrected
  std::vector<float> filmLayers;                    // n x 3 x 3
  std::vector<float> paperCurves;                   // n x 4 (Path N; empty for P)
  float filmingFactor = 1.0f;                       // pack.bin f[78] if present (Path P B/W filming correction)
  std::vector<float> printFactors;                  // pack.bin f[79..95]: auto print exposure per EV -4..4 step .5; may be empty
  std::string hash;
  // Uniform curve tables (beta.34), built + self-checked at pack load.
  UniTab filmTab, film0Tab, paperTab;
  // Grain layer tables [channel][sublayer], built lazily on first applyGrain
  // (mutable: Pack is const& there; developFilm is single-threaded per pack).
  mutable UniTab grainTab[3][3];
  mutable bool grainTabsBuilt = false;
  int nFilm() const { return (int)(filmCurves.size() / 4); }
  int nPaper() const { return (int)(paperCurves.size() / 4); }
};

// dir indices
inline float dirActive(const Pack& p) { return p.f[23]; }
inline float halActive(const Pack& p) { return p.f[27]; }

// Load pack dir (pack.bin + tables). Returns false on any missing/corrupt file.
bool loadPack(const std::string& dir, Pack& out);

// Cached pack load (beta.34): packs are immutable after load, so the parsed
// Pack (incl. uniform curve tables) is shared across develops, keyed by dir.
// Returns nullptr on failure. The returned Pack must outlive its uses; the
// cache holds it for the process lifetime.
std::shared_ptr<const Pack> loadPackCached(const std::string& dir);

// Digital Sim pack (beta.61, design section 2): sim_lut.f16 (log-domain tetra
// LUT, output linear ProPhoto) + sim.bin FCSIM1 sidecar. Layout of the
// float32[96] sidecar (must match bake/bake_sim.py exactly):
//  0 logMin, 1 logMax, 2 refLum, 3 anchorEv, 4 glowBase, 5 glowSigmaUm,
//  6 glowKnee, 7 glowTailW, 8 grainAmount, 9 grainSizePx, 10 grainChromaRatio,
//  11 fadeAmount, 12..14 fadeColor, 15..17 splitLo, 18..20 splitHi,
//  21 splitAmount, 22 unsharpSigmaPx, 23 unsharpAmount, 24 bwM, 25 bwQ,
//  26 bwEnabled, 27 defaultScannerBlurUm, 28 defaultVeil, 29 shoulderStart,
//  beta.64 Stage 0a inventory (runtime applies target-baked deltas ONLY):
//  30 bakedH, 31 bakedS, 32 bakedDR (EV), 33 bakedClarity, 34 fxDepth,
//  35 chromeDepth, 36 colorStep, 37 bloomAmt, 38 whiteEv (probe; 9 = unavailable),
//  39 targetH, 40 targetS, 41 targetDREv, 42 packClaritySteps,
//  43 coreType (beta.82: 0 = peva/t3mujinpack core, 1 = bastibe measured LUT
//  core - drives Fuji-camera placement/DR behaviour in Mode B), 44..95 spare (0).
// Sidecar version stays 1: f[30..95] were reserved-zero in beta.61/62 packs and
// the loader already required the full 96-float block.
struct SimPack {
  uint32_t lutRes = 0;
  std::vector<float> lut;  // lutRes^3 x3 linear ProPhoto (tetra-indexed like Pack LUTs)
  float logMin = -7.f, logMax = 7.f, refLum = 0.18f, anchorEv = 0.f;
  float glowBase = 0.f, glowSigmaUm = 25.f, glowKnee = 0.85f, glowTailW = 0.3f;
  float grainAmount = 0.f, grainSizePx = 0.65f, grainChromaRatio = 0.7f;
  float fadeAmount = 0.f;
  float fadeColor[3] = {0.f, 0.f, 0.f};
  float splitLo[3] = {1.f, 1.f, 1.f}, splitHi[3] = {1.f, 1.f, 1.f};
  float splitAmount = 0.f;
  float unsharpSigmaPx = 1.f, unsharpAmount = 0.f;
  float bwM = 1.f, bwQ = 0.f;
  bool bwEnabled = false;
  float defaultScannerBlurUm = 0.f, defaultVeil = 0.f, shoulderStart = 0.92f;
  // beta.64 Stage 0a inventory (see layout comment). Defaults are the
  // delta-0-safe values for any pack baked before beta.64.
  float bakedH = 0.f, bakedS = 0.f, bakedDR = 0.f, bakedClarity = 0.f;
  float fxDepth = 0.f, chromeDepth = 0.f, colorStep = 0.f, bloomAmt = 0.f;
  float whiteEv = 9.f;  // 9 = probe unavailable
  float targetH = 0.f, targetS = 0.f, targetDREv = 0.f, packClaritySteps = 0.f;
  int coreType = 0;  // beta.82: 1 = bastibe measured LUT core (Fuji placement/DR), 0 = peva/t3mujinpack
  std::string hash;
};

bool loadSimPack(const std::string& dir, SimPack& out);
std::shared_ptr<const SimPack> loadSimPackCached(const std::string& dir);

// User-imported official Fujifilm F-Log2 .cube (beta.62): validated at import
// time in Kotlin (33 grid, finite values, neutral diagonal monotonic), parsed
// strictly here too (fail -> caller falls back to the baked pack, never a
// silent wrong render). File order is .cube standard: R fastest, then G, B.
// Stored in app-private files/imported_fuji/<TOKEN>.cube -- NEVER in the APK.
struct ImportedLut {
  int res = 0;
  std::vector<float> data;  // res^3 x3, index ((b*res)+g)*res+r
};

bool loadImportedCube(const std::string& path, ImportedLut& out);
std::shared_ptr<const ImportedLut> loadImportedCubeCached(const std::string& path);

}  // namespace fc
