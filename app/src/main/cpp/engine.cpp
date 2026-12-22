// Film engine chain (ADR-001 order):
//   LUT-A -> boost -> scatter/halation (linear) -> log10 -> DIR (curves_0 + spatial inhibitor)
//   -> grain -> [N: LUT-B -> xprintFactor -> paper curves -> LUT-C | P: LUT-C']
//   -> B/W Y-scalar -> unsharp -> gamut convert -> CCTF + IGN dither -> bytes.
// All scalars from pack.bin (see pack.h); physics ports in spatial.cpp/grain.cpp.
#include "engine.h"

#include "color.h"
#include "dng.h"
#include "grain.h"
#include "pack.h"
#include "spatial.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <cstdlib>
#include <mutex>
#include <vector>

namespace fc {
namespace {

// Tetrahedral sampling (same decomposition as bake/validate.py, unit-verified there).
void tetraSampleChannel(const float* table, int res, float x, float y, float z, float out3[3]) {
  float px = std::clamp(x, 0.f, 1.f) * (res - 1), py = std::clamp(y, 0.f, 1.f) * (res - 1), pz = std::clamp(z, 0.f, 1.f) * (res - 1);
  int x0 = std::clamp((int)std::floor(px), 0, res - 2);
  int y0 = std::clamp((int)std::floor(py), 0, res - 2);
  int z0 = std::clamp((int)std::floor(pz), 0, res - 2);
  float fx = px - x0, fy = py - y0, fz = pz - z0;
  float fr[3] = {fx, fy, fz};
  int perm[3] = {0, 1, 2};
  // descending order of fractions
  for (int i = 0; i < 3; ++i) for (int j = i + 1; j < 3; ++j) if (fr[perm[j]] > fr[perm[i]]) std::swap(perm[i], perm[j]);
  int a = perm[0], b = perm[1], c = perm[2];
  float fa = fr[a], fb = fr[b], fc_ = fr[c];
  int base[3] = {x0, y0, z0};
  int ca_off[3] = {0, 0, 0}; ca_off[a] = 1;
  int cb_off[3] = {0, 0, 0}; cb_off[a] = 1; cb_off[b] = 1;
  for (int ch = 0; ch < 3; ++ch) {
    auto at = [&](int i, int j, int k) { return table[(((size_t)i * res + j) * res + k) * 3 + ch]; };
    float c000 = at(base[0], base[1], base[2]);
    float c111 = at(base[0] + 1, base[1] + 1, base[2] + 1);
    float ca = at(base[0] + ca_off[0], base[1] + ca_off[1], base[2] + ca_off[2]);
    float cb = at(base[0] + cb_off[0], base[1] + cb_off[1], base[2] + cb_off[2]);
    out3[ch] = c000 + (fa - fb) * (ca - c000) + (fb - fc_) * (cb - c000) + fc_ * (c111 - c000);
  }
}

// Sample a 3D LUT in place over img. coords per channel normalized via (v-lo)/(hi-lo).
void sampleLut(Image3& img, const std::vector<float>& table, int res,
               const float lo[3], const float hi[3]) {
  auto fn = [](int y0, int y1, void* v) {
    struct C { Image3* img; const std::vector<float>* t; int res; float lo[3], hi[3]; };
    auto* ctx = (C*)v;
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < ctx->img->w; ++x) {
        size_t i = ((size_t)y * ctx->img->w + x) * 3;
        float in[3] = {ctx->img->px[i], ctx->img->px[i + 1], ctx->img->px[i + 2]};
        float co[3];
        for (int c = 0; c < 3; ++c) co[c] = (in[c] - ctx->lo[c]) / (ctx->hi[c] - ctx->lo[c]);
        float o[3];
        tetraSampleChannel(ctx->t->data(), ctx->res, co[0], co[1], co[2], o);
        ctx->img->px[i] = o[0]; ctx->img->px[i + 1] = o[1]; ctx->img->px[i + 2] = o[2];
      }
  };
  struct Ctx { Image3* img; const std::vector<float>* t; int res; float lo[3], hi[3]; };
  Ctx ctx{&img, &table, res, {lo[0], lo[1], lo[2]}, {hi[0], hi[1], hi[2]}};
  parallelRows(img.h, fn, &ctx);
}

void interpCurvesInPlace(Image3& img, const std::vector<float>& curves /*n x4*/, const float* gammaCh = nullptr) {
  int n = (int)(curves.size() / 4);
  if (n <= 0) return;
  auto fn = [](int y0, int y1, void* v) {
    struct C { Image3* img; const std::vector<float>* curves; int n; const float* gamma; };
    auto* ctx = (C*)v;
    const float* cu = ctx->curves->data();
    int nn = ctx->n;
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < ctx->img->w; ++x) {
        size_t i = ((size_t)y * ctx->img->w + x) * 3;
        for (int c = 0; c < 3; ++c) {
          // Print-gamma morph: D'(x) = D(gamma*x) per channel (sigma/mu scaling equivalence).
          float xv = ctx->img->px[i + c] * (ctx->gamma ? ctx->gamma[c] : 1.f);
          if (xv <= cu[0]) { ctx->img->px[i + c] = cu[1 + c]; continue; }
          if (xv >= cu[(size_t)(nn - 1) * 4]) { ctx->img->px[i + c] = cu[(size_t)(nn - 1) * 4 + 1 + c]; continue; }
          int lo = 0, hi = nn - 1;
          while (hi - lo > 1) { int mid = (lo + hi) / 2; if (cu[(size_t)mid * 4] <= xv) lo = mid; else hi = mid; }
          float x0 = cu[(size_t)lo * 4], x1 = cu[(size_t)hi * 4];
          float t = x1 > x0 ? (xv - x0) / (x1 - x0) : 0.f;
          float yv0 = cu[(size_t)lo * 4 + 1 + c], yv1 = cu[(size_t)hi * 4 + 1 + c];
          ctx->img->px[i + c] = yv0 + t * (yv1 - yv0);
        }
      }
  };
  struct Ctx { Image3* img; const std::vector<float>* curves; int n; const float* gamma; };
  Ctx ctx{&img, &curves, n, gammaCh};
  parallelRows(img.h, fn, &ctx);
}

void boostHighlights(Image3& img, float boostEv, float boostRange, float protectEv, float amountScale = 1.f) {
  if (boostEv <= 0.f || amountScale <= 0.f) return;
  float maxRaw = 0.f;
  for (float v : img.px) maxRaw = std::max(maxRaw, v);
  if (maxRaw == 0.f) return;
  float rawX0 = std::clamp(0.184f * std::pow(2.f, protectEv), 0.f, maxRaw);
  if (rawX0 >= maxRaw) return;
  float a = std::pow(28.f, 1.f - boostRange);
  float x0 = rawX0 / maxRaw;
  float denom = std::exp(a * (1.f - x0)) - a * (1.f - x0) - 1.f;
  if (denom <= 0.f) return;
  float k = (std::pow(2.f, boostEv) - 1.f) / denom * amountScale;
  float scale = k * maxRaw;
  float invMax = 1.f / maxRaw;
  parallelBlocks(img.h, [&](int y0, int y1) {
    const size_t rowElems = (size_t)img.w * 3;
    for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) {
      float& v = img.px[i];
      if (v > rawX0) {
        float dx = (v - rawX0) * invMax;
        v += scale * (std::exp(a * dx) - a * dx - 1.f);
      }
    }
  });
}

void applyHalation(Image3& img, float pixelSizeUm, const Pack& p, float halationScale, float scatterScale, float halationSize, float boostScale) {
  const float* F = p.f;
  if (F[27] < 0.5f) return;  // hal_active
  boostHighlights(img, F[28], F[29], F[30], boostScale);
  float sAmount = std::min(F[31] * scatterScale, 0.7f), sScale = F[32] * halationSize;
  float wS[3] = {F[39], F[40], F[41]};
  float sigmaCore[3], lambdaTail[3];
  for (int c = 0; c < 3; ++c) {
    sigmaCore[c] = F[33 + c] * sScale / pixelSizeUm;
    lambdaTail[c] = F[36 + c] * sScale / pixelSizeUm;
  }
  if (sAmount > 0.f) {
    Image3 core(img.w, img.h), tail(img.w, img.h);
    gaussianFilter(img, core, sigmaCore);
    exponentialFilter(img, tail, lambdaTail);
    parallelBlocks(img.h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < img.w; ++x)
          for (int c = 0; c < 3; ++c) {
            size_t i = ((size_t)y * img.w + x) * 3 + c;
            float scattered = (1.f - wS[c]) * core.px[i] + wS[c] * tail.px[i];
            img.px[i] = (1.f - sAmount) * img.px[i] + sAmount * scattered;
          }
    });
  }
  float hAmount = F[42], hScale = F[43];
  float aTot[3] = {F[44] * hAmount * halationScale, F[45] * hAmount * halationScale, F[46] * hAmount * halationScale};
  aTot[0] = std::min(aTot[0], 0.03f); aTot[1] = std::min(aTot[1], 0.01f); aTot[2] = std::min(aTot[2], 0.005f);
  float sigmaH[3] = {F[47] * hScale * halationSize / pixelSizeUm, F[48] * hScale * halationSize / pixelSizeUm, F[49] * hScale * halationSize / pixelSizeUm};
  // Sigma cap: 6px at a 4096px long edge (beta.24), frame-normalized.
  const float sigmaCapPx = 6.0f * (float)std::max(img.w, img.h) / 4096.0f;
  for (int c = 0; c < 3; ++c) sigmaH[c] = std::min(sigmaH[c], sigmaCapPx);
  int nB = (int)std::round(F[50]);
  float rho = F[51];
  bool anyH = (aTot[0] > 0 || aTot[1] > 0 || aTot[2] > 0);
  if (nB >= 1 && anyH) {
    float decaySum = 0.f;
    float wgt[16];
    int nn = std::min(nB, 16);
    for (int k = 0; k < nn; ++k) { wgt[k] = std::pow(rho, (float)k); decaySum += wgt[k]; }
    for (int k = 0; k < nn; ++k) wgt[k] /= decaySum;
    Image3 blurAcc(img.w, img.h), tmp(img.w, img.h);
    for (int k = 0; k < nn; ++k) {
      float sk = std::sqrt((float)(k + 1));
      float sig[3] = {sigmaH[0] * sk, sigmaH[1] * sk, sigmaH[2] * sk};
      gaussianFilter(img, tmp, sig);
      parallelBlocks(img.h, [&](int y0, int y1) {
        const size_t rowElems = (size_t)img.w * 3;
        for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) blurAcc.px[i] += wgt[k] * tmp.px[i];
      });
    }
    bool renorm = F[52] > 0.5f;
    parallelBlocks(img.h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < img.w; ++x)
          for (int c = 0; c < 3; ++c) {
            size_t i = ((size_t)y * img.w + x) * 3 + c;
            float v = img.px[i] + aTot[c] * blurAcc.px[i];
            img.px[i] = renorm ? v / (1.f + aTot[c]) : v;
          }
    });
  }
}

// Shape-preserving cubic Hermite (PCHIP) evaluation, used by the automatic
// scene HDR curve below (monotone anchors in log2 luminance).
double pchipEval(const double* x, const double* y, const double* m, int n, double t) {
  if (t <= x[0]) return t + (y[0] - x[0]);  // continuous through deepest blacks
  if (t >= x[n - 1]) return y[n - 1];
  int lo = 0, hi = n - 1;
  while (hi - lo > 1) {
    int mid = (lo + hi) / 2;
    if (x[mid] <= t) lo = mid; else hi = mid;
  }
  const double h = x[lo + 1] - x[lo];
  const double s = (t - x[lo]) / h;
  const double s2 = s * s, s3 = s2 * s;
  return (2.0 * s3 - 3.0 * s2 + 1.0) * y[lo] +
         (s3 - 2.0 * s2 + s) * h * m[lo] +
         (-2.0 * s3 + 3.0 * s2) * y[lo + 1] +
         (s3 - s2) * h * m[lo + 1];
}

void pchipSlopes(const double* x, const double* y, double* m, int n) {
  double h[10], d[10];
  for (int i = 0; i < n - 1; ++i) {
    h[i] = x[i + 1] - x[i];
    d[i] = (y[i + 1] - y[i]) / h[i];
  }
  m[0] = m[n - 1] = 0.0;
  for (int i = 1; i < n - 1; ++i) {
    if (d[i - 1] * d[i] <= 0.0) {
      m[i] = 0.0;
    } else {
      const double w1 = 2.0 * h[i] + h[i - 1], w2 = h[i] + 2.0 * h[i - 1];
      m[i] = (w1 + w2) / (w1 / d[i - 1] + w2 / d[i]);
    }
  }
  auto endSlope = [](double h0, double h1, double d0, double d1) {
    double s = ((2.0 * h0 + h1) * d0 - h0 * d1) / (h0 + h1);
    if (s * d0 <= 0.0) return 0.0;
    if (d0 * d1 <= 0.0 && std::fabs(s) > 3.0 * std::fabs(d0)) s = 3.0 * d0;
    return s;
  };
  m[0] = endSlope(h[0], h[1], d[0], d[1]);
  m[n - 1] = endSlope(h[n - 2], h[n - 3], d[n - 2], d[n - 3]);
}

// ---------------------------------------------------------------------------
// Scene-referred automatic HDR balance (normal negative develops with Auto
// print exposure ON). Deliberately placed BEFORE the film simulation: it only
// remaps scene luminance (each pixel's linear ProPhoto RGB is scaled by one
// luminance ratio, so chroma is untouched) and the film pack then supplies all
// colour/contrast character. Target look: open, lifted shadows/ground and a
// long highlight roll-off with no paper-white sky plateau, while low-key/night
// frames stay dark instead of becoming daylight. (Tone targets only - no
// reference image's colour is used anywhere; validation is on app RAW DNGs.)
//
// Calibration is per pack, not hard-coded: a neutral gray ramp is pushed
// through this pack's own film+print response (LUT-A -> film curves_0 -> LUT-B
// -> baseline print factor at EV 0 -> paper curves -> LUT-C -> B/W correction,
// at the reference develop exposure filmEv=+1) and inverted. That yields the
// pre-filmEv scene values which place the mid-tone at the lab-print target
// (median -> 0.22 linear). Highlight anchors follow THIS STOCK'S OWN paper
// white, but stay BRIGHT (filmic whites, not a dull grey ceiling) and are
// reached with a soft shoulder rather than by compressing the upper mid-tones:
//   p98  -> 1.25 stops below white, output clamped to 0.68..0.82 linear
//   p99.5 -> 0.75 stops below white, output clamped to 0.76..0.87 linear
//   glint tail -> paper white (glints keep a white-hot core)
// Different stocks keep different roll-off levels and shoulder shapes, and
// halation/bloom stays entirely pack-defined.
// The frame's own log2-luminance percentiles then place its median at S50
// (identity for an already-balanced frame) while p10..p90 KEEP slope 1.0, so
// mid-tone contrast and depth are preserved (the earlier global compression
// looked artificial/flat). Only the deep toe is opened mildly (p5 x0.85,
// p2 x0.95) and the shoulder above p90 is mapped onto the per-stock bright
// anchors below. Lift is capped at +2.6 EV and reduced up to 60% on low-key
// frames (un-HDR print's brightest 0.5% below 0.22 linear).
//
// Because this runs before filmEv, the user's re-develop rescue EV and the
// manual Print exposure trim still act afterwards exactly as before.
//
// Returns the star-filter white scale: the print luminance of the rolled-off
// glint ceiling relative to the usual 0.889 paper white, so glint detection
// still fires on rolled-off highlights instead of silently never triggering.
float printFactorAt(const Pack& p, float ev);

struct SceneHdrCalib {
  std::vector<double> x, y;  // log2 pre-filmEv neutral scene gray -> print Y
  double s50 = 0, s98 = 0, s995 = 0, stail = 0, whiteY = 0;
  bool ok = false;
  double yAt(double logScene) const {
    if (x.empty()) return 0.0;
    if (logScene <= x[0]) return y[0];
    for (size_t i = 1; i < x.size(); ++i) {
      if (x[i] >= logScene) {
        const double t = std::clamp((logScene - x[i - 1]) / (x[i] - x[i - 1] + 1e-12), 0.0, 1.0);
        return y[i - 1] + t * (y[i] - y[i - 1]);
      }
    }
    return y.back();
  }
  double sceneForY(double target) const {
    if (target <= y[0]) return x[0];
    for (size_t i = 1; i < y.size(); ++i) {
      if (y[i] >= target) {
        const double y0 = std::max(y[i - 1], 1e-9), y1 = std::max(y[i], 1e-9);
        const double t = std::clamp((std::log2(target) - std::log2(y0)) /
                                    (std::log2(y1) - std::log2(y0) + 1e-12), 0.0, 1.0);
        return x[i - 1] + t * (x[i] - x[i - 1]);
      }
    }
    return x.back();
  }
};

SceneHdrCalib buildSceneHdrCalib(const Pack& pack, float dirAmount, float calibEv) {
  SceneHdrCalib c;
  constexpr int N = 1024;
  Image3 ramp(N, 1);
  c.x.resize(N);
  c.y.resize(N);
  for (int i = 0; i < N; ++i) {
    const double ls = -14.0 + 17.0 * (double)i / (double)(N - 1);
    c.x[i] = ls;
    const float v = (float)std::exp2(ls) * std::pow(2.f, calibEv);  // calibEv frozen at baseline 0 (ADJ-1): runtime filmEv acts only via post-placement filmScale, so rescue EV moves p50
    ramp.px[3 * i] = v;
    ramp.px[3 * i + 1] = v;
    ramp.px[3 * i + 2] = v;
  }
  for (float& v : ramp.px) v = std::log10(std::max(v, 1e-10f));
  float loA[3] = {pack.f[0], pack.f[0], pack.f[0]};
  float hiA[3] = {pack.f[1], pack.f[1], pack.f[1]};
  sampleLut(ramp, pack.lutA, (int)pack.resA, loA, hiA);
  if (pack.filmingFactor != 1.0f)
    for (float& v : ramp.px) v *= pack.filmingFactor;
  for (float& v : ramp.px) v = std::log10(std::max(v, 0.f) + 1e-10f);
  // DIR couplers (pointwise form; diffusion_size == 0 on Gold 200 and the blur
  // is irrelevant for a neutral calibration ramp). Same donor->receiver matrix
  // and final-vs-DIR-precorrected curve split as the real film stage: density
  // for the correction uses filmCurves, then logE -= M*sil before filmCurves0.
  if (pack.f[23] > 0.5f && dirAmount > 0.f) {
    const std::vector<float> logF = ramp.px;
    Image3 dFinal = ramp;
    interpCurvesInPlace(dFinal, pack.filmCurves);
    const float da = std::clamp(dirAmount, 0.f, 1.f);
    for (int i = 0; i < N; ++i) {
      const size_t j = (size_t)i * 3;
      float sil[3] = {dFinal.px[j], dFinal.px[j + 1], dFinal.px[j + 2]};  // negative path
      for (int m = 0; m < 3; ++m) {
        float corr = 0.f;
        for (int k = 0; k < 3; ++k) corr += sil[k] * (pack.f[14 + k * 3 + m] * da);
        ramp.px[j + m] = logF[j + m] - corr;
      }
    }
  }
  interpCurvesInPlace(ramp, pack.filmCurves0);
  float loB[3] = {pack.f[2], pack.f[3], pack.f[4]};
  float hiB[3] = {pack.f[5], pack.f[6], pack.f[7]};
  sampleLut(ramp, pack.lutB, (int)pack.resBC, loB, hiB);
  const float mul = printFactorAt(pack, 0.f);  // baseline, wheel EV excluded
  for (float& v : ramp.px) {
    const float raw = std::pow(10.f, v) * mul;
    v = std::log10(std::max(raw, 0.f) + 1e-10f);
  }
  interpCurvesInPlace(ramp, pack.paperCurves);
  float loC[3] = {pack.f[8], pack.f[9], pack.f[10]};
  float hiC[3] = {pack.f[11], pack.f[12], pack.f[13]};
  sampleLut(ramp, pack.lutC, (int)pack.resBC, loC, hiC);
  Mat3 pp2xyz = proPhotoToXyz();
  const float wy0 = pp2xyz[1][0], wy1 = pp2xyz[1][1], wy2 = pp2xyz[1][2];
  for (int i = 0; i < N; ++i) {
    double Y = wy0 * ramp.px[3 * i] + wy1 * ramp.px[3 * i + 1] + wy2 * ramp.px[3 * i + 2];
    if (pack.f[72] > 0.5f) Y = std::clamp(pack.f[73] * (float)Y + pack.f[74], 0.f, 1.f);
    c.y[i] = Y;
  }
  c.s50 = std::exp2(c.sceneForY(0.22));
  // Per-stock shoulder anchors (stops below this pack's own paper white),
  // clamped to a usable band; see the design comment above.
  c.whiteY = c.y.back();
  const double sWhite = std::exp2(c.sceneForY(c.whiteY * 0.999));
  auto band = [&](double stops, double lo, double hi) {
    return std::clamp(c.yAt(std::log2(sWhite) - stops), lo, hi);
  };
  const double y98 = band(1.25, 0.68, 0.82);
  const double y995 = std::max(band(0.75, 0.76, 0.87), y98 + 0.02);
  c.s98 = std::exp2(c.sceneForY(y98));
  c.s995 = std::exp2(c.sceneForY(y995));
  c.stail = std::exp2(c.sceneForY(c.whiteY));  // glints keep a white-hot core
  c.ok = std::isfinite(c.s50) && std::isfinite(c.s98) && c.s50 > 0.0 && c.s98 > c.s50 && c.stail > c.s98;
  return c;
}

float applySceneHdrBalance(Image3& img, const Pack& pack, float dirAmount) {
  if (img.w < 8 || img.h < 8) return 1.0f;
  // ADJ-1: calib EV frozen at the DEFAULT_DEVELOP_EV baseline (0.0f), separate
  // from runtime filmEv (applied post-placement via filmScale in developFilm),
  // so re-develop rescue EV (+1/+2) actually moves p50 instead of being cancelled.
  const SceneHdrCalib calib = buildSceneHdrCalib(pack, dirAmount, 0.0f);
  if (!calib.ok) return 1.0f;
  const size_t npix = (size_t)img.w * img.h;
  const int step = (int)std::max(1.0, std::ceil(std::sqrt((double)npix / 262144.0)));
  std::vector<float> lum;
  lum.reserve((size_t)((img.w + step - 1) / step) * (size_t)((img.h + step - 1) / step));
  for (int y = 0; y < img.h; y += step) {
    for (int x = 0; x < img.w; x += step) {
      const size_t i = ((size_t)y * img.w + x) * 3;
      const float Y = 0.288f * img.px[i] + 0.712f * img.px[i + 1] + 0.0001f * img.px[i + 2];
      if (Y > 1e-5f) lum.push_back(Y);  // skip pure-black sensor borders
    }
  }
  if (lum.size() < 64) return 1.0f;
  std::sort(lum.begin(), lum.end());
  auto quantile = [&](double p) {
    const double pos = p * 0.01 * (double)(lum.size() - 1);
    const size_t lo = (size_t)std::floor(pos);
    const size_t hi = std::min(lo + 1, lum.size() - 1);
    const double f = pos - (double)lo;
    return (double)lum[lo] * (1.0 - f) + (double)lum[hi] * f;
  };
  static constexpr double kQ[10] = {0.5, 2.0, 5.0, 10.0, 25.0, 50.0, 75.0, 90.0, 98.0, 99.5};
  double kx[11], ky[11], km[11];
  double v50 = 0.0;
  for (int k = 0; k < 10; ++k) {
    const double v = std::max(quantile(kQ[k]), 1e-7);
    kx[k] = std::log2(v);
    if (k == 5) v50 = v;
  }
  auto sstep = [](double a, double b, double v) {
    const double t = std::clamp((v - a) / (b - a), 0.0, 1.0);
    return t * t * (3.0 - 2.0 * t);
  };
  const double liftNeed = std::log2(calib.s50 / v50);
  // Low-key is scene-relative to this pack's anchor: a frame only counts as
  // night when it needs more than 4 EV of lift to reach S50 (beta.26 fix,
  // cherry-picked onto the beta.17 base after simulation on FC_Gold200_0118:
  // the old un-HDR-print test (brightest 0.5% printing below 0.22 linear)
  // judged dim indoor Gold 200 frames as night and cut their lift by up to
  // 60% — at -4 EV equivalent it gave g=+1.04 instead of the needed +2.6,
  // rendering p50 at 0.105 encoded instead of ~0.35. That was the 'Gold 200
  // comes out dark, needs lots of light / EV crank-up' defect.)
  const double lowkey = std::clamp((std::log2(calib.s50 / 16.0) - std::log2(std::max(v50, 1e-9))) / 2.0, 0.0, 1.0);
  double g = 0.0;
  if (liftNeed > 0.0) {
    g = std::min(liftNeed, 2.6) * (1.0 - 0.6 * lowkey) * sstep(0.06, 0.35, liftNeed);
  } else if (liftNeed < -0.30) {
    g = std::max(liftNeed, -1.0) * 0.45 * sstep(0.30, 0.70, -liftNeed);
  }
  // Headroom lift cap (H=0.45): a lift must leave the p98 anchor at least H
  // stops of headroom above the shifted p98 quantile; dim frames (wide
  // p50->p98 spread, or tiny headCap beyond reach) are unaffected.
  if (g > 0.0 && (kx[8] - kx[5]) < 3.2) {
    const double headCap = std::max(0.0, std::log2(calib.s98) - kx[8] + 0.45);
    if (g > headCap) g = headCap;
  }
  const double y50t = kx[5] + g;
  const double cap98 = std::max(std::log2(calib.s98), y50t + 0.10);
  const double hiSlope = std::clamp((cap98 - y50t) / std::max(kx[8] - kx[5], 0.6), 0.22, 1.0);
  // Identity only when the mid-tones are already placed AND the highlights do
  // not overshoot the roll-off anchor. Highlight compression applies whenever
  // p98 overshoots, even for zero/negative mid-tone trim (Portra 400/160,
  // Ultramax otherwise kept a clipped 0.95-encoded plateau).
  if (std::fabs(g) < 0.02 && hiSlope > 0.995) return 1.0f;
  // Depth-preserving curve: mid-tones (p10..p90) keep slope 1.0 so the frame
  // does NOT go flat/artificial; only the deep toe is opened mildly and the
  // shoulder above p90 is mapped onto the stock's own bright roll-off anchors.
  if (g > 0.0) {
    ky[3] = kx[3] + g;
    ky[2] = ky[3] + 0.85 * (kx[2] - kx[3]);
    ky[1] = ky[3] + 0.95 * (kx[1] - kx[3]);
    ky[0] = ky[3] + 1.05 * (kx[0] - kx[3]);
  } else {
    for (int k = 0; k <= 3; ++k) ky[k] = kx[k] + g;
  }
  ky[4] = kx[4] + g;
  ky[5] = y50t;
  ky[6] = kx[6] + g;
  ky[7] = kx[7] + g;
  const double S98 = std::log2(calib.s98), S995 = std::log2(calib.s995), Stail = std::log2(calib.stail);
  // Overshoot-only anchors: move p98/p99.5 UP to the shoulder anchors only
  // when the shifted scene quantile overshoots them; never pin below anchor.
  ky[8] = std::min(kx[8] + g, S98);
  ky[9] = std::min(kx[9] + g, S995);
  ky[6] = std::min(ky[6], S98 - 0.45);
  ky[7] = std::min(ky[7], S98 - 0.30);
  for (int k = 1; k < 10; ++k) {
    if (kx[k] <= kx[k - 1] + 0.02) kx[k] = kx[k - 1] + 0.02;
  }
  for (int k = 8; k >= 0; --k) {  // safety net only; normally already monotone
    if (ky[k] > ky[k + 1] - 0.01) ky[k] = ky[k + 1] - 0.01;
  }
  kx[10] = kx[9] + 3.0;
  ky[10] = std::max(Stail, ky[9] + 0.05);
  pchipSlopes(kx, ky, km, 11);
  const float whiteScale = std::clamp((float)(calib.yAt(ky[10]) / 0.889), 0.45f, 1.0f);
  if (std::getenv("FC_DEBUG")) {
    std::fprintf(stderr, "[fc] scene HDR p50=%.5f S50=%.5f S98=%.5f g=%.2f hi=%.2f lowkey=%.2f white=%.2f\n",
                 v50, calib.s50, calib.s98, g, hiSlope, lowkey, whiteScale);
  }
  parallelBlocks(img.h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y) {
      for (int x = 0; x < img.w; ++x) {
        const size_t i = ((size_t)y * img.w + x) * 3;
        const double Y = 0.288 * img.px[i] + 0.712 * img.px[i + 1] + 0.0001 * img.px[i + 2];
        if (Y <= 1e-7) continue;
        const double t = std::log2(Y);
        const double Yt = std::exp2(pchipEval(kx, ky, km, 11, t));
        const double sc = Yt / Y;
        img.px[i] = (float)(img.px[i] * sc);
        img.px[i + 1] = (float)(img.px[i + 1] * sc);
        img.px[i + 2] = (float)(img.px[i + 2] * sc);
      }
    }
  });
  return whiteScale;
}

float printFactorAt(const Pack& p, float ev) {
  if (p.printFactors.size() != 17) return 1.f;
  float t = std::clamp((ev + 4.f) * 2.f, 0.f, 16.f);  // index in 0.5EV steps
  int i = (int)std::floor(t);
  if (i >= 16) return p.printFactors[16];
  float frac = t - i;
  return p.printFactors[i] * (1 - frac) + p.printFactors[i + 1] * frac;
}

float ignDither(int x, int y) {
  // Jimenez interleaved gradient noise (blue-noise-like ordered dither).
  float px = (float)x + 5.588238f, py = (float)y + 5.588238f;
  float v = 0.06711056f * px + 0.00583715f * py;
  v = 52.4523f * (v - std::floor(v));
  return v - std::floor(v);
}

uint8_t encodeByte(float lin, int x, int y) {
  float c = std::max(lin, 0.f);
  float enc = (c <= 0.0031308f) ? 12.92f * c : 1.055f * std::pow(c, 1.f / 2.4f) - 0.055f;
  float q = enc * 255.f + ignDither(x, y);
  int qi = (int)std::floor(q);
  return (uint8_t)std::clamp(qi, 0, 255);
}

}  // namespace

int developFilm(const std::string& dngPath, const std::string& outPath,
                const std::string& packDir, const EngineParams& prm,
                const std::function<void(float)>& progressCb) {
  auto progress = [&](float f) { if (progressCb) progressCb(f); };
  const bool dbg = std::getenv("FC_DEBUG") != nullptr;
  auto stageMean = [&](const char* name, const Image3& im) {
    if (!dbg) return;
    double s[3] = {0, 0, 0};
    for (size_t i = 0; i + 2 < im.px.size(); i += 3) for (int c = 0; c < 3; ++c) s[c] += im.px[i + c];
    size_t n = im.px.size() / 3;
    std::fprintf(stderr, "[fc] %-18s mean %.4f %.4f %.4f\n", name, s[0] / n, s[1] / n, s[2] / n);
  };
  // Neutral compare render (Viewer hold-to-compare, spec §11.4 S4): packDir
  // ends with /__neutral__ -> plain develop (DNG->linear->crop->encode), no film.
  const bool neutral = packDir.size() >= 11 && packDir.compare(packDir.size() - 11, 11, "__neutral__") == 0;
  Pack pack;
  if (!neutral && !loadPack(packDir, pack)) return -1;

  LinearImage lin = developDngToLinear(dngPath, prm.rotationDegrees);
  if (!lin.ok) {
    // Surface the DNG-level reason (unsupported compression/bits, bad tags) in logcat
    // instead of discarding it behind a bare rc=-4.
    std::fprintf(stderr, "filmcamera_engine: DNG develop failed: %s\n", lin.error.c_str());
    return -4;
  }
  if (!lin.debugJson.empty()) {
    std::ofstream dbg(outPath + ".debug.json");
    dbg << lin.debugJson;
  }
  progress(0.10f);
  Image3 img(lin.w, lin.h);
  img.px = std::move(lin.rgb);

  // Lateral chromatic aberration (lens-space, applied to scene-linear before film):
  // R/B sampled radially displaced vs G, displacement grows with r^2 from centre.
  if (prm.caScale > 0.f && img.w > 2 && img.h > 2) {
    Image3 src = img;
    const float ccx = (img.w - 1) * 0.5f, ccy = (img.h - 1) * 0.5f;
    const float kk = prm.caScale * 1.5f;  // px displacement factor at r^2 = 1
    auto sampleC = [&](float sx, float sy, int c) -> float {
      sx = std::clamp(sx, 0.f, (float)src.w - 1.f);
      sy = std::clamp(sy, 0.f, (float)src.h - 1.f);
      int x0 = (int)std::floor(sx), y0 = (int)std::floor(sy);
      int x1 = std::min(x0 + 1, src.w - 1), y1 = std::min(y0 + 1, src.h - 1);
      float fx = sx - (float)x0, fy = sy - (float)y0;
      float v00 = src.at(x0, y0, c), v10 = src.at(x1, y0, c);
      float v01 = src.at(x0, y1, c), v11 = src.at(x1, y1, c);
      return (v00 * (1.f - fx) + v10 * fx) * (1.f - fy) + (v01 * (1.f - fx) + v11 * fx) * fy;
    };
    parallelBlocks(img.h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < img.w; ++x) {
          float dx = ccx > 0.f ? ((float)x - ccx) / ccx : 0.f;
          float dy = ccy > 0.f ? ((float)y - ccy) / ccy : 0.f;
          float r2 = dx * dx + dy * dy;
          size_t i = ((size_t)y * img.w + x) * 3;
          img.px[i] = sampleC((float)x + dx * r2 * kk, (float)y + dy * r2 * kk, 0);
          img.px[i + 2] = sampleC((float)x - dx * r2 * kk, (float)y - dy * r2 * kk, 2);
        }
    });
  }

  // FULL SENSOR — no crop (owner decision 2026-12-13, overrides spec §7.11 3:2 crop):
  // developed frame = the entire sensor readout (already orientation-corrected by dng.cpp).
  const float pixelSizeUm = 36000.0f / (float)std::max(img.w, img.h);  // 36mm = sensor long edge reference

  // Exposure normalisation (§7.9) + film_ev scalar (homogeneous, see ADR-001 notes).
  // appliedAeBiasEv is SIGNED compensation (-0.7): restore is 2^(-bias) (see Exposure.kt).
  // User EV wheel = scene exposure at develop time (linear light, before the film).
  // Keep it here: applying EV at the print stage fights auto print-exposure and
  // clips whites (pink highlights). Reference film_ev stays 0 (box speed).
  // The AE/device restore is applied first, then the scene-referred HDR balance
  // (negative prints with Auto print exposure ON), then filmEv: keeping filmEv
  // after the automatic placement means the re-develop rescue EV still moves
  // brightness instead of being normalised away.
  const float aeScale = std::pow(2.f, -prm.appliedAeBiasEv) * prm.kDevice;
  parallelBlocks(img.h, [&](int y0, int y1) {
    const size_t rowElems = (size_t)img.w * 3;
    for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) img.px[i] *= aeScale;
  });
  float starWhiteScale = 1.0f;
  if (!neutral && !pack.positive && prm.autoPrintExposure) {
    starWhiteScale = applySceneHdrBalance(img, pack, prm.dirAmount);
    stageMean("scene HDR balance", img);
  }
  const float filmScale = std::pow(2.f, prm.filmEv);
  if (filmScale != 1.0f) {
    parallelBlocks(img.h, [&](int y0, int y1) {
      const size_t rowElems = (size_t)img.w * 3;
      for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) img.px[i] *= filmScale;
    });
  }

  // Camera lens blur (scene-linear, before filming): gaussian sigma from µm.
  if (prm.lensBlurUm > 0.f) {
    float sigPx = prm.lensBlurUm / pixelSizeUm;
    if (sigPx > 0.05f) {
      Image3 blurred(img.w, img.h);
      float sig[3] = {sigPx, sigPx, sigPx};
      gaussianFilter(img, blurred, sig);
      img.px.swap(blurred.px);
    }
  }
  // Camera diffusion filter (re-develop option): port of the upstream
  // energy-conserving core/halo/bloom PSF families
  // (spektrafilm.model.diffusion). Lambdas are image-plane µm on the 36 mm
  // reference frame (pixelSizeUm = 36 mm / long edge), so the halo covers the
  // same fraction of the frame as on the upstream 35 mm scans. Strength uses
  // the reference commercial-stop table (log2-interpolated deflected fraction,
  // family gain applied); the slider's 0..100% maps to 0..2 stops (the
  // reference's commercial range, 50% = 1-stop). Halo warmth
  // redistributes energy between an inner and an outer halo per channel,
  // preserving each channel's halo energy (2-scale form of
  // `_halo_channel_weights`).
  if (prm.diffusionStrength > 0.f) {
    struct DiffusionFamily {
      float coreUm, haloUm, bloomUm;
      float wCore, wHalo, wBloom;
      float gain, warmthBase;
    };
    DiffusionFamily fam{16.f, 95.f, 380.f, 0.40f, 0.47f, 0.13f, 0.75f, 0.65f};  // Black Pro-Mist
    switch (prm.diffusionFamily) {
      case 1: fam = {14.f, 150.f, 650.f, 0.28f, 0.42f, 0.30f, 1.05f, 0.40f}; break;   // Pro-Mist
      case 2: fam = {10.f, 50.f, 260.f, 0.60f, 0.30f, 0.10f, 0.65f, 0.00f}; break;    // Glimmerglass
      case 3: fam = {20.f, 200.f, 1000.f, 0.22f, 0.30f, 0.48f, 1.00f, 0.85f}; break;  // CineBloom
      default: break;
    }
    // Reference `_strength_to_scatter`: commercial stops -> deflected fraction.
    auto scatterFraction = [](float strength, float gain) {
      static const float kStops[5] = {0.125f, 0.25f, 0.5f, 1.f, 2.f};
      static const float kFrac[5] = {0.10f, 0.20f, 0.35f, 0.55f, 0.75f};
      if (strength <= 0.f) return 0.f;
      float base;
      if (strength <= kStops[0]) {
        base = kFrac[0] * (strength / kStops[0]);  // smooth 0 -> first stop
      } else if (strength >= kStops[4]) {
        base = kFrac[4];
      } else {
        float ls = std::log2(strength);
        int i = 0;
        while (i < 3 && strength > kStops[i + 1]) ++i;
        float l0 = std::log2(kStops[i]), l1 = std::log2(kStops[i + 1]);
        float t = (ls - l0) / (l1 - l0);
        base = kFrac[i] + t * (kFrac[i + 1] - kFrac[i]);
      }
      return std::clamp(base * gain, 0.f, 0.99f);
    };
    const float pS = scatterFraction(2.f * prm.diffusionStrength, fam.gain);
    const float sizeScale = std::clamp(prm.diffusionSize, 0.05f, 4.f);
    const float lamCore = fam.coreUm * sizeScale / pixelSizeUm;
    const float lamHaloIn = 0.5f * fam.haloUm * sizeScale / pixelSizeUm;
    const float lamHaloOut = 2.0f * fam.haloUm * sizeScale / pixelSizeUm;
    const float lamBloom = fam.bloomUm * sizeScale / pixelSizeUm;
    if (pS > 1e-4f) {
      Image3 scattered(img.w, img.h), tmp(img.w, img.h);
      float sigC[3] = {lamCore, lamCore, lamCore};
      exponentialFilter(img, tmp, sigC);
      parallelBlocks(img.h, [&](int y0, int y1) {
        const size_t rowElems = (size_t)img.w * 3;
        for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i)
          scattered.px[i] = fam.wCore * tmp.px[i];
      });
      float sigB[3] = {lamBloom, lamBloom, lamBloom};
      exponentialFilter(img, tmp, sigB);
      parallelBlocks(img.h, [&](int y0, int y1) {
        const size_t rowElems = (size_t)img.w * 3;
        for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i)
          scattered.px[i] += fam.wBloom * tmp.px[i];
      });
      // Halo inner/outer weights per channel (energy-preserving per channel).
      const float warmth = std::clamp(fam.warmthBase + prm.diffusionWarmth, -1.5f, 1.5f);
      static const float kWarmthAxis[3] = {1.30f, 0.15f, -1.45f};
      float wIn[3], wOut[3];
      for (int c = 0; c < 3; ++c) {
        float a = warmth * kWarmthAxis[c];
        float wi = std::max(0.5f * (1.f - a), 0.f);
        float wo = std::max(0.5f * (1.f + a), 0.f);
        float sum = wi + wo;
        if (sum <= 0.f) { wi = 0.5f; wo = 0.5f; sum = 1.f; }
        wIn[c] = wi / sum;
        wOut[c] = wo / sum;
      }
      float sigHi[3] = {lamHaloIn, lamHaloIn, lamHaloIn};
      exponentialFilter(img, tmp, sigHi);
      parallelBlocks(img.h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y)
          for (int x = 0; x < img.w; ++x) {
            size_t i = ((size_t)y * img.w + x) * 3;
            for (int c = 0; c < 3; ++c)
              scattered.px[i + c] += fam.wHalo * wIn[c] * tmp.px[i + c];
          }
      });
      float sigHo[3] = {lamHaloOut, lamHaloOut, lamHaloOut};
      exponentialFilter(img, tmp, sigHo);
      parallelBlocks(img.h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y)
          for (int x = 0; x < img.w; ++x) {
            size_t i = ((size_t)y * img.w + x) * 3;
            for (int c = 0; c < 3; ++c)
              scattered.px[i + c] += fam.wHalo * wOut[c] * tmp.px[i + c];
          }
      });
      // Energy-conserving mix: the deflected fraction pS is replaced by the
      // PSF-scattered image; the rest stays unscattered.
      parallelBlocks(img.h, [&](int y0, int y1) {
        const size_t rowElems = (size_t)img.w * 3;
        for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i)
          img.px[i] = (1.f - pS) * img.px[i] + pS * scattered.px[i];
      });
    }
  }

  if (!neutral) {
  // LUT-A: log10 axes -> linear layer raw
  float logLo[3] = {pack.f[0], pack.f[0], pack.f[0]};
  float logHi[3] = {pack.f[1], pack.f[1], pack.f[1]};
  {
    auto fn = [](int y0, int y1, void* v) {
      struct C { Image3* img; };
      auto* ctx = (C*)v;
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < ctx->img->w; ++x) {
          size_t i = ((size_t)y * ctx->img->w + x) * 3;
          for (int c = 0; c < 3; ++c)
            ctx->img->px[i + c] = std::log10(std::max(ctx->img->px[i + c], 1e-10f));
        }
    };
    struct Ctx { Image3* img; };
    Ctx ctx{&img};
    parallelRows(img.h, fn, &ctx);
  }
  sampleLut(img, pack.lutA, (int)pack.resA, logLo, logHi);
  stageMean("LUT-A", img);
  progress(0.25f);

  // Halation (linear layer raw; includes boost when configured)
  applyHalation(img, pixelSizeUm, pack, prm.halationScale, prm.scatterScale, prm.halationSize, prm.boostScale);
  // Highlight bloom (re-develop option, off by default): soft-knee bright pass,
  // strongly blurred, added back scaled — glow around highlights on top of halation.
  if (prm.bloomScale > 0.f) {
    Image3 bright(img.w, img.h);
    parallelBlocks(img.h, [&](int y0, int y1) {
      const size_t rowElems = (size_t)img.w * 3;
      for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; i += 3) {
        float lum = std::max({img.px[i], img.px[i + 1], img.px[i + 2]});
        float wgt = std::clamp((lum - 0.75f) / 0.5f, 0.f, 1.f);
        wgt = wgt * wgt * (3.f - 2.f * wgt);
        bright.px[i] = img.px[i] * wgt;
        bright.px[i + 1] = img.px[i + 1] * wgt;
        bright.px[i + 2] = img.px[i + 2] * wgt;
      }
    });
    Image3 blurred(img.w, img.h);
    float sigBloom[3] = {24.f / pixelSizeUm, 24.f / pixelSizeUm, 24.f / pixelSizeUm};
    gaussianFilter(bright, blurred, sigBloom);
    parallelBlocks(img.h, [&](int y0, int y1) {
      const size_t rowElems = (size_t)img.w * 3;
      const float add = prm.bloomScale * 0.35f;
      for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) img.px[i] += add * blurred.px[i];
    });
  }
  // B/W filming exposure correction (Path P scalar from bake; 1.0 for negatives).
  // Reference order in filming.expose: halation -> x correction -> log10.
  if (pack.filmingFactor != 1.0f)
    parallelBlocks(img.h, [&](int y0, int y1) {
      const size_t rowElems = (size_t)img.w * 3;
      for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) img.px[i] *= pack.filmingFactor;
    });
  progress(0.40f);
  stageMean("halation+filmingF", img);

  // log10 -> DIR + curves_0
  {
    auto fn = [](int y0, int y1, void* v) {
      struct C { Image3* img; };
      auto* ctx = (C*)v;
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < ctx->img->w; ++x) {
          size_t i = ((size_t)y * ctx->img->w + x) * 3;
          for (int c = 0; c < 3; ++c)
            ctx->img->px[i + c] = std::log10(std::max(ctx->img->px[i + c], 0.f) + 1e-10f);
        }
    };
    struct Ctx { Image3* img; };
    Ctx ctx{&img};
    parallelRows(img.h, fn, &ctx);
  }
  if (pack.f[23] > 0.5f) {  // DIR active
    Image3 dFinal = img;
    interpCurvesInPlace(dFinal, pack.filmCurves);
    Image3 corr(img.w, img.h);
    float dmaxF[3] = {-1e30f, -1e30f, -1e30f};
    int nf = pack.nFilm();
    for (int i = 0; i < nf; ++i)
      for (int c = 0; c < 3; ++c) dmaxF[c] = std::max(dmaxF[c], pack.filmCurves[(size_t)i * 4 + 1 + c]);
    // corr = silver @ M (donor rows -> receiver cols)
    struct DirCtx { Image3* silver; Image3* corr; float M[9]; bool positive; float dmax[3]; };
    float dirAmt = std::clamp(prm.dirAmount, 0.f, 1.f);
    DirCtx dctx{&dFinal, &corr,
                {pack.f[14] * dirAmt, pack.f[15] * dirAmt, pack.f[16] * dirAmt, pack.f[17] * dirAmt, pack.f[18] * dirAmt, pack.f[19] * dirAmt, pack.f[20] * dirAmt, pack.f[21] * dirAmt, pack.f[22] * dirAmt},
                pack.positive, {dmaxF[0], dmaxF[1], dmaxF[2]}};
    parallelRows(img.h, [](int y0, int y1, void* v) {
      auto* ctx = (DirCtx*)v;
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < ctx->silver->w; ++x) {
          size_t i = ((size_t)y * ctx->silver->w + x) * 3;
          float sil[3];
          for (int c = 0; c < 3; ++c) {
            float d = ctx->silver->px[i + c];
            sil[c] = ctx->positive ? (ctx->dmax[c] - d) : d;
          }
          for (int m = 0; m < 3; ++m) {
            float s = 0.f;
            for (int k = 0; k < 3; ++k) s += sil[k] * ctx->M[k * 3 + m];
            ctx->corr->px[i + m] = s;
          }
        }
    }, &dctx);
    // Spatial inhibitor diffusion (reference formula), skipped when diffusion_size == 0 (lut pointwise path)
    float diffPx = pack.f[24] * prm.dirSpread / pixelSizeUm;
    if (diffPx > 0.f) {
      float tailPx = pack.f[25] * prm.dirSpread / pixelSizeUm;
      float tw = pack.f[26];
      Image3 gBlur(img.w, img.h), eBlur(img.w, img.h);
      float sigG[3] = {diffPx, diffPx, diffPx};
      gaussianFilter(corr, gBlur, sigG);
      float sigE[3] = {tailPx, tailPx, tailPx};
      exponentialFilter(corr, eBlur, sigE);
      parallelBlocks(corr.h, [&](int y0, int y1) {
        const size_t rowElems = (size_t)corr.w * 3;
        for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) corr.px[i] = (1.f - tw) * gBlur.px[i] + tw * eBlur.px[i];
      });
    }
    parallelBlocks(img.h, [&](int y0, int y1) {
      const size_t rowElems = (size_t)img.w * 3;
      for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) img.px[i] -= corr.px[i];
    });
  }
  interpCurvesInPlace(img, pack.filmCurves0);
  stageMean("DIR curves0", img);
  progress(0.55f);

  // Grain (density domain, in place)
  applyGrain(img, pixelSizeUm, pack, pack.filmCurves, pack.filmLayers, pack.positive, prm.grainScale, prm.grainSize);
  stageMean("grain", img);
  progress(0.65f);

  if (!pack.positive) {
    float lo[3] = {pack.f[2], pack.f[3], pack.f[4]};
    float hi[3] = {pack.f[5], pack.f[6], pack.f[7]};
    sampleLut(img, pack.lutB, (int)pack.resBC, lo, hi);  // -> log_e_print
    // Auto print exposure (spec §8.1, reference _compute_exposure_factor_midgray with
    // normalize+compensation): the baked per-EV factor table is keyed by the equivalent
    // CAMERA exposure compensation — here the capture wheel EV (prm.sceneEv), which is
    // already baked into the RAW. Keying at 0 (previous behaviour) left wheel exposure
    // uncompensated: +2 EV blew highlights pink past the paper shoulder and -1 EV
    // stayed crushed dark — a lab printer would have held print midgrey in both cases.
    // The +1.0 develop baseline and re-develop rescue EV are intentional lifts OUTSIDE
    // this compensation (they are not part of sceneEv), so they still brighten/darken.
    float factor = prm.autoPrintExposure ? printFactorAt(pack, prm.sceneEv) : 1.f;
    float mul = factor * std::pow(2.f, prm.printExposureCompensationEv);
    // Enlarger filtration (M/Y CC shifts) + preflash, applied in LINEAR print
    // exposure exactly where the reference applies them (after the mid-grey
    // factor, raw += preflash). Filtration constants are the standard
    // ~0.006 density/CC integrated approximation (pack carries no spectral
    // sensitivity integrals); preflash reference level is mid-grey raw ≈ 1
    // in these normalised units. Both documented approximations (VERIFY).
    const float filtM = std::pow(10.f, -prm.filtrationM * 0.006f);
    const float filtY = std::pow(10.f, -prm.filtrationY * 0.006f);
    const float preTint[3] = {
        1.f,
        std::pow(10.f, -prm.preflashM * 0.006f),
        std::pow(10.f, -prm.preflashY * 0.006f),
    };
    const float preAmt = std::max(prm.preflashExposure, 0.f);
    parallelBlocks(img.h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < img.w; ++x) {
          size_t i = ((size_t)y * img.w + x) * 3;
          for (int c = 0; c < 3; ++c) {
            float raw = std::pow(10.f, img.px[i + c]) * mul;
            if (c == 1) raw *= filtM;
            else if (c == 2) raw *= filtY;
            if (preAmt > 0.f) raw += preAmt * preTint[c];
            img.px[i + c] = std::log10(std::max(raw, 0.f) + 1e-10f);
          }
        }
    });
    {
      float gam[3] = {
          std::max(prm.printGamma * prm.printGammaR, 0.05f),
          std::max(prm.printGamma * prm.printGammaG, 0.05f),
          std::max(prm.printGamma * prm.printGammaB, 0.05f),
      };
      interpCurvesInPlace(img, pack.paperCurves, (gam[0] == 1.f && gam[1] == 1.f && gam[2] == 1.f) ? nullptr : gam);
    }
    float plo[3] = {pack.f[8], pack.f[9], pack.f[10]};
    float phi[3] = {pack.f[11], pack.f[12], pack.f[13]};
    sampleLut(img, pack.lutC, (int)pack.resBC, plo, phi);  // -> linear ProPhoto
  } else {
    float lo[3] = {pack.f[2], pack.f[3], pack.f[4]};
    float hi[3] = {pack.f[5], pack.f[6], pack.f[7]};
    sampleLut(img, pack.lutC, (int)pack.resBC, lo, hi);  // LUT-C' -> linear ProPhoto
  }
  progress(0.80f);

  // B/W correction scalar (stock-constant m/q from bake; Y from linear ProPhoto)
  if (pack.f[72] > 0.5f && prm.bwCorrection) {
    Mat3 pp2xyz = proPhotoToXyz();
    float wy0 = pp2xyz[1][0], wy1 = pp2xyz[1][1], wy2 = pp2xyz[1][2];
    float m = pack.f[73], q = pack.f[74];
    parallelBlocks(img.h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
    for (int x = 0; x < img.w; ++x) {
      const size_t i = ((size_t)y * img.w + x) * 3;
      float Y = wy0 * img.px[i] + wy1 * img.px[i + 1] + wy2 * img.px[i + 2];
      float scaled = m * Y + q;
      // Reference black_white_xyz_correction: clip to [0,1] after the affine
      // map (spec §8.4). The baked m/q already maps paper white to sRGB ~0.95
      // encoded (linear ~0.89), leaving ~13 code values of highlight headroom
      // so the film/paper shoulder rolls off instead of clipping flat to 255.
      // (The old >1 "soft shoulder" returned values above 1.0, which encodeByte
      // clamped — it never prevented clipping; beta.6 highlight-blow report.)
      float Yc = std::clamp(scaled, 0.f, 1.f);
      float s = Yc / (Y + 1e-10f);
      if (Y <= 0.f) s = 0.f;
      img.px[i] *= s; img.px[i + 1] *= s; img.px[i + 2] *= s;
    }
    });
  }

  // Star filter / glints (deliberate camera-filter look; default 8-point):
  // applied to the finished linear ProPhoto image before veiling glare and the
  // scanner optics, so detection works on what the eye actually sees.
  // starWhiteScale follows the scene-HDR highlight shoulder (1.0 = the usual
  // 0.889 paper white), so glints still trigger after the HDR roll-off.
  (void)starWhiteScale;  // star filter removed (owner request, beta.31): glints no longer drawn
  stageMean("star filter", img);

  // Veiling glare (print path only; reference scanning order: after B/W
  // correction, before scanner blur/unsharp). A constant neutral veil in
  // linear ProPhoto (reference add_glare adds percent/100 * view illuminant
  // with Y=1, equal RGB in linear ProPhoto; its spatial lognormal variation
  // is disabled under lut_mode, so the deterministic mean is used here).
  // Default 0.4% lifts the black floor to sRGB ~14 like a real scan; 0 = off.
  if (!pack.positive && prm.viewGlare > 0.f) {
    const float veil = prm.viewGlare;
    parallelBlocks(img.h, [&](int y0, int y1) {
      const size_t rowElems = (size_t)img.w * 3;
      for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) img.px[i] += veil;
    });
  }

  // Shadow R-lift (negatives only, beta.33): the pack toe crossover leaves deep
  // print shadows R-deficient (delivered R-G ≈ -0.016 enc on neutral shadow
  // patches; real Gold/Portra shadows go warm). A masked additive R lift in
  // linear ProPhoto, fading in below Ypp 0.035 and full below 0.010, restores
  // neutral-to-slightly-warm shadows (sim: Gold R-G -> ~+.004, Portra ~-.003
  // at A=0.0008) without touching midtones/highlights (mask = 0 above Ypp
  // 0.035) or any other channel. Post-pack, after the veil, before scanner
  // blur/unsharp so the lift sees the same print the eye does.
  if (!pack.positive) {
    parallelBlocks(img.h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < img.w; ++x) {
          size_t i = ((size_t)y * img.w + x) * 3;
          const float Ypp = 0.288f * img.px[i] + 0.712f * img.px[i + 1] + 0.0001f * img.px[i + 2];
          const float m = std::clamp((0.035f - Ypp) / 0.025f, 0.f, 1.f);
          img.px[i] += 0.0008f * m;
        }
    });
  }

  // Scanner lens blur (post-print optics of the scanner), then unsharp.
  if (prm.scannerBlurUm > 0.f) {
    float sigPx = prm.scannerBlurUm / pixelSizeUm;
    if (sigPx > 0.05f) {
      Image3 blurred(img.w, img.h);
      float sig[3] = {sigPx, sigPx, sigPx};
      gaussianFilter(img, blurred, sig);
      img.px.swap(blurred.px);
    }
  }
  // Scanner unsharp (reference applies on RGB after conversion; linear ops commute)
  if (pack.f[76] > 0.f && pack.f[75] > 0.f && prm.unsharpScale > 0.f) {
    Image3 sharp(img.w, img.h);
    unsharpMask(img, sharp, pack.f[75], pack.f[76] * prm.unsharpScale);
    img.px.swap(sharp.px);
  }
  progress(0.90f);
  }

  // Gamut convert + CCTF + dither, write bytes
  Mat3 toGamut = (prm.gamut == 1) ? proPhotoToP3() : proPhotoToSrgb();
  const int ow = img.w;
  const int oh = img.h;
  std::ofstream out(outPath, std::ios::binary);
  if (!out) return -5;
  out.write("FCIMG1", 6);
  uint32_t wh[2] = {(uint32_t)ow, (uint32_t)oh};
  out.write((const char*)wh, sizeof(wh));
  std::vector<uint8_t> bytes((size_t)ow * oh * 3);
  parallelBlocks(oh, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < ow; ++x) {
        const size_t i = ((size_t)y * img.w + x) * 3;
        std::array<float, 3> in{img.px[i], img.px[i + 1], img.px[i + 2]};
        auto o = matVec(toGamut, in);
        const size_t o3 = ((size_t)y * ow + x) * 3;
        bytes[o3] = encodeByte(o[0], x, y);
        bytes[o3 + 1] = encodeByte(o[1], x, y);
        bytes[o3 + 2] = encodeByte(o[2], x, y);
      }
  });
  out.write((const char*)bytes.data(), (std::streamsize)bytes.size());
  if (!out) return -5;
  out.flush();
  if (!out) return -5;
  progress(1.0f);
  return 0;
}

}  // namespace fc
