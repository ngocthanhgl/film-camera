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
#include "turbojpeg.h"  // libjpeg-turbo (vendored): guaranteed 4:4:4 JPEG encode

#include <algorithm>
#include <chrono>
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

// Trilinear sampling of an imported .cube grid (beta.62): file order
// R fastest, then G, then B -> index ((b*res)+g)*res+r. Coords are the
// F-Log2 codes (0..1). Official Fuji cubes are sampled trilinearly, like
// every reference player (Grain/DaVinci default trilinear for .cube).
void trilinearCubeSample(const float* table, int res, const float co[3], float out3[3]) {
  float p[3];
  int base[3];
  float fr[3];
  for (int c = 0; c < 3; ++c) {
    p[c] = std::clamp(co[c], 0.f, 1.f) * (res - 1);
    base[c] = std::clamp((int)std::floor(p[c]), 0, res - 2);
    fr[c] = p[c] - base[c];
  }
  for (int ch = 0; ch < 3; ++ch) {
    float acc = 0.f;
    for (int db = 0; db <= 1; ++db) {
      float wb = db ? fr[2] : 1.f - fr[2];
      for (int dg = 0; dg <= 1; ++dg) {
        float wg = dg ? fr[1] : 1.f - fr[1];
        for (int dr = 0; dr <= 1; ++dr) {
          float wr = dr ? fr[0] : 1.f - fr[0];
          int r = base[0] + dr, g = base[1] + dg, b = base[2] + db;
          acc += wr * wg * wb * table[(((size_t)b * res + g) * res + r) * 3 + ch];
        }
      }
    }
    out3[ch] = acc;
  }
}

// Fujifilm F-Log2 encode (F-Log2 Data Sheet Ver.1.1 constants, via Grain
// FLog2.java): 0 -> 95/1023, 0.18 -> 400/1023. Linear segment below CUT1,
// log10 segment above; monotone on the whole real line.
inline float flog2Encode(float x) {
  constexpr float kA = 5.555556f, kB = 0.064829f, kC = 0.245281f, kD = 0.384316f;
  constexpr float kE = 8.799461f, kF = 0.092864f, kCut1 = 0.000889f;
  return (x >= kCut1) ? (kC * std::log10(kA * x + kB) + kD) : (kE * x + kF);
}

// sRGB OETF decode (display-encoded -> linear), for imported-cube output.
inline float srgbDecode(float enc) {
  float c = std::max(enc, 0.f);
  return (c <= 0.04045f) ? c / 12.92f : std::pow((c + 0.055f) / 1.055f, 2.4f);
}

// sRGB OETF encode (linear -> display code), beta.64 display-code stages.
inline float srgbEncodeLin(float lin) {
  float c = std::max(lin, 0.f);
  return (c <= 0.0031308f) ? 12.92f * c : 1.055f * std::pow(c, 1.f / 2.4f) - 0.055f;
}

// Separable box blur (radius r, edge-clamped window mean via prefix sums) for
// the beta.64 clarity quarter-res band. Three passes ~ Gaussian (3-box rule).
std::vector<float> boxBlurQ(const std::vector<float>& in, int w, int h, int r) {
  std::vector<float> tmp(in.size()), out(in.size());
  if (r <= 0 || w <= 0 || h <= 0) return in;
  auto pass = [&](const std::vector<float>& src, std::vector<float>& dst, bool horiz) {
    const int outer = horiz ? h : w, inner = horiz ? w : h;
    parallelBlocks(outer, [&](int o0, int o1) {
      std::vector<float> pre((size_t)inner + 1);
      for (int o = o0; o < o1; ++o) {
        pre[0] = 0.f;
        for (int i = 0; i < inner; ++i) pre[i + 1] = pre[i] + (horiz ? src[(size_t)o * w + i] : src[(size_t)i * w + o]);
        for (int i = 0; i < inner; ++i) {
          const int lo = std::max(i - r, 0), hi = std::min(i + r, inner - 1);
          const float v = (pre[hi + 1] - pre[lo]) / (float)(hi - lo + 1);
          if (horiz) dst[(size_t)o * w + i] = v; else dst[(size_t)i * w + o] = v;
        }
      }
    });
  };
  pass(in, tmp, true);
  pass(tmp, out, false);
  return out;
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

void interpCurvesInPlace(Image3& img, const std::vector<float>& curves /*n x4*/, const float* gammaCh = nullptr,
                         const UniTab* tab = nullptr) {
  int n = (int)(curves.size() / 4);
  if (n <= 0) return;
  // Uniform table path (beta.34) only for the plain gamma=1 interp the table
  // was built from; gamma-morphed calls keep the binary-search path.
  const bool useTab = tab && tab->valid && !gammaCh;
  auto fn = [](int y0, int y1, void* v) {
    struct C { Image3* img; const std::vector<float>* curves; int n; const float* gamma; const UniTab* tab; bool useTab; };
    auto* ctx = (C*)v;
    const float* cu = ctx->curves->data();
    int nn = ctx->n;
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < ctx->img->w; ++x) {
        size_t i = ((size_t)y * ctx->img->w + x) * 3;
        for (int c = 0; c < 3; ++c) {
          // Print-gamma morph: D'(x) = D(gamma*x) per channel (sigma/mu scaling equivalence).
          float xv = ctx->img->px[i + c] * (ctx->gamma ? ctx->gamma[c] : 1.f);
          if (ctx->useTab) { ctx->img->px[i + c] = ctx->tab->eval(xv, c); continue; }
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
  struct Ctx { Image3* img; const std::vector<float>* curves; int n; const float* gamma; const UniTab* tab; bool useTab; };
  Ctx ctx{&img, &curves, n, gammaCh, tab, useTab};
  parallelRows(img.h, fn, &ctx);
}

// Single-value curve interp matching interpCurvesInPlace's element logic
// (uniform table when valid, else the same clamp+binary-search). Used by the
// fused SegB/SegC pointwise loops.
float curveInterp1(const std::vector<float>& curves, const UniTab* tab, float xv, int c) {
  if (tab && tab->valid) return tab->eval(xv, c);
  int nn = (int)(curves.size() / 4);
  const float* cu = curves.data();
  if (xv <= cu[0]) return cu[1 + c];
  if (xv >= cu[(size_t)(nn - 1) * 4]) return cu[(size_t)(nn - 1) * 4 + 1 + c];
  int lo = 0, hi = nn - 1;
  while (hi - lo > 1) { int mid = (lo + hi) / 2; if (cu[(size_t)mid * 4] <= xv) lo = mid; else hi = mid; }
  float x0 = cu[(size_t)lo * 4], x1 = cu[(size_t)hi * 4];
  float t = x1 > x0 ? (xv - x0) / (x1 - x0) : 0.f;
  float yv0 = cu[(size_t)lo * 4 + 1 + c], yv1 = cu[(size_t)hi * 4 + 1 + c];
  return yv0 + t * (yv1 - yv0);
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
  float sAmount = std::min(F[31] * scatterScale, 1.0f), sScale = F[32] * halationSize;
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
  // No aTot caps (beta.51 audit): reference halation is uncapped (weak preset
  // 0.08/0.02); caps created a slider dead zone (0.5 and 1.0 rendered identical
  // on weak-AH stocks). Per-film scale defaults carry the derate instead.
  float sigmaH[3] = {F[47] * hScale * halationSize / pixelSizeUm, F[48] * hScale * halationSize / pixelSizeUm, F[49] * hScale * halationSize / pixelSizeUm};
  // No sigma cap (beta.47): reference halation sigma is uncapped (still 65um
  // ~= 7.4px @4096); the old 6px cap silently shrank still-film halos ~19%.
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
    // Quarter-res bounce blur (beta.34): bounce components with sigma_eff
    // >= 5px on every channel are low-frequency halos (Gold sigmaH capped
    // 5.86px@4000, bounces x1/x1.41/x1.73) — blur a shared 4x4 area-averaged
    // downsample at sigma/4 and bilinear-upsample, combining in the existing
    // full-res weighted sum. Gate (offline LUT-A crop, 5120-style check):
    // p99 contribution x aTotCap(0.03) = 0.0005 linear (< 0.002 gate), border
    // band similar. Scatter core/tail and the exponential tail (all shipped
    // packs: core <=0.25px, tail lambda <=1.1px @4000) stay full-res.
    Image3 smallQ, smallBlurQ;
    bool smallBuilt = false;
    for (int k = 0; k < nn; ++k) {
      float sk = std::sqrt((float)(k + 1));
      float sig[3] = {sigmaH[0] * sk, sigmaH[1] * sk, sigmaH[2] * sk};
      if (sig[0] >= 5.f && sig[1] >= 5.f && sig[2] >= 5.f && img.w >= 64 && img.h >= 64) {
        if (!smallBuilt) {
          const int sw = (img.w + 3) / 4, sh = (img.h + 3) / 4;
          smallQ = Image3(sw, sh);
          parallelBlocks(sh, [&](int y0, int y1) {
            for (int sy = y0; sy < y1; ++sy) {
              int by0 = sy * 4, by1 = std::min(img.h, by0 + 4);
              for (int sx = 0; sx < sw; ++sx) {
                int bx0 = sx * 4, bx1 = std::min(img.w, bx0 + 4);
                float acc[3] = {0.f, 0.f, 0.f};
                for (int yy = by0; yy < by1; ++yy)
                  for (int xx = bx0; xx < bx1; ++xx) {
                    size_t ii = ((size_t)yy * img.w + xx) * 3;
                    acc[0] += img.px[ii]; acc[1] += img.px[ii + 1]; acc[2] += img.px[ii + 2];
                  }
                float inv = 1.f / (float)((by1 - by0) * (bx1 - bx0));
                size_t oo = ((size_t)sy * sw + sx) * 3;
                smallQ.px[oo] = acc[0] * inv; smallQ.px[oo + 1] = acc[1] * inv; smallQ.px[oo + 2] = acc[2] * inv;
              }
            }
          });
          smallBlurQ = Image3(sw, sh);
          smallBuilt = true;
        }
        float sigS[3] = {sig[0] * 0.25f, sig[1] * 0.25f, sig[2] * 0.25f};
        gaussianFilter(smallQ, smallBlurQ, sigS);
        const int sw = smallQ.w, sh = smallQ.h;
        parallelBlocks(img.h, [&](int y0, int y1) {
          for (int y = y0; y < y1; ++y) {
            float gy = std::clamp((y + 0.5f) * 0.25f - 0.5f, 0.f, (float)(sh - 1));
            int iy0 = (int)std::floor(gy);
            int iy1 = std::min(iy0 + 1, sh - 1);
            float fy = gy - (float)iy0;
            for (int x = 0; x < img.w; ++x) {
              float gx = std::clamp((x + 0.5f) * 0.25f - 0.5f, 0.f, (float)(sw - 1));
              int ix0 = (int)std::floor(gx);
              int ix1 = std::min(ix0 + 1, sw - 1);
              float fx = gx - (float)ix0;
              size_t i00 = ((size_t)iy0 * sw + ix0) * 3, i10 = ((size_t)iy0 * sw + ix1) * 3;
              size_t i01 = ((size_t)iy1 * sw + ix0) * 3, i11 = ((size_t)iy1 * sw + ix1) * 3;
              size_t oo = ((size_t)y * img.w + x) * 3;
              for (int c = 0; c < 3; ++c) {
                float top = smallBlurQ.px[i00 + c] + (smallBlurQ.px[i10 + c] - smallBlurQ.px[i00 + c]) * fx;
                float bot = smallBlurQ.px[i01 + c] + (smallBlurQ.px[i11 + c] - smallBlurQ.px[i01 + c]) * fx;
                tmp.px[oo + c] = top + (bot - top) * fy;
              }
            }
          }
        });
      } else {
        gaussianFilter(img, tmp, sig);
      }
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

// --- Scene-HDR placement (restored beta.58 S1 from beta.41, adapted) ---
// Adaptations vs beta.41: calib print mul is the RUNTIME RELATIVE mul
// (pf(sceneEv)/pf(0)*2^printComp, never absolute pf(0)); comp-free
// quantiles (beta.46 logic in applySceneHdrBalance below); S1 shoulder
// pins/caps/slope-cap. filmEv stays frozen at 0 in the ramp (ADJ-1).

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

SceneHdrCalib buildSceneHdrCalib(const Pack& pack, float dirAmount, float calibEv, float calibMul) {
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
    interpCurvesInPlace(dFinal, pack.filmCurves, nullptr, &pack.filmTab);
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
  interpCurvesInPlace(ramp, pack.filmCurves0, nullptr, &pack.film0Tab);
  float loB[3] = {pack.f[2], pack.f[3], pack.f[4]};
  float hiB[3] = {pack.f[5], pack.f[6], pack.f[7]};
  sampleLut(ramp, pack.lutB, (int)pack.resBC, loB, hiB);
  const float mul = calibMul;  // beta.58 S1: runtime RELATIVE print mul (pf(sceneEv)/pf(0)*2^printComp), never absolute pf(0)
  for (float& v : ramp.px) {
    const float raw = std::pow(10.f, v) * mul;
    v = std::log10(std::max(raw, 0.f) + 1e-10f);
  }
  interpCurvesInPlace(ramp, pack.paperCurves, nullptr, &pack.paperTab);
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

// Positive-path calibration for Scene-HDR placement: neutral ramp through the
// pack's real positive chain (LUT-A -> film curves -> LUT-C -> B/W). Path P has
// no paper/print factor, so this response replaces the negative print chain.
// Anchors use the same target shapes as the negative calibrator (mid-tone 0.22
// linear, highlight stops below the pack's own white), preventing both the
// crushed shadows (47-71% near-black on 0093/0096) and extra highlight clipping.
SceneHdrCalib buildPositiveSceneHdrCalib(const Pack& pack, float dirAmount) {
  SceneHdrCalib c;
  constexpr int N = 1024;
  Image3 ramp(N, 1);
  c.x.resize(N);
  c.y.resize(N);
  for (int i = 0; i < N; ++i) {
    const double ls = -14.0 + 17.0 * (double)i / (double)(N - 1);
    c.x[i] = ls;
    const float v = (float)std::exp2(ls);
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
  if (pack.f[23] > 0.5f && dirAmount > 0.f) {
    int nf = pack.nFilm();
    float dmax[3] = {-1e30f, -1e30f, -1e30f};
    for (int i = 0; i < nf; ++i)
      for (int ch = 0; ch < 3; ++ch)
        dmax[ch] = std::max(dmax[ch], pack.filmCurves[(size_t)i * 4 + 1 + ch]);
    const std::vector<float> logF = ramp.px;
    Image3 dFinal = ramp;
    interpCurvesInPlace(dFinal, pack.filmCurves, nullptr, &pack.filmTab);
    const float da = std::clamp(dirAmount, 0.f, 1.f);
    for (int i = 0; i < N; ++i) {
      const size_t j = (size_t)i * 3;
      float sil[3] = {dmax[0] - dFinal.px[j], dmax[1] - dFinal.px[j + 1], dmax[2] - dFinal.px[j + 2]};
      for (int m = 0; m < 3; ++m) {
        float corr = 0.f;
        for (int k = 0; k < 3; ++k) corr += sil[k] * (pack.f[14 + k * 3 + m] * da);
        ramp.px[j + m] = logF[j + m] - corr;
      }
    }
  }
  interpCurvesInPlace(ramp, pack.filmCurves0, nullptr, &pack.film0Tab);
  float loC[3] = {pack.f[2], pack.f[3], pack.f[4]};
  float hiC[3] = {pack.f[5], pack.f[6], pack.f[7]};
  sampleLut(ramp, pack.lutC, (int)pack.resBC, loC, hiC);
  Mat3 pp2xyz = proPhotoToXyz();
  const float wy0 = pp2xyz[1][0], wy1 = pp2xyz[1][1], wy2 = pp2xyz[1][2];
  for (int i = 0; i < N; ++i) {
    double Y = wy0 * ramp.px[3 * i] + wy1 * ramp.px[3 * i + 1] + wy2 * ramp.px[3 * i + 2];
    if (pack.f[72] > 0.5f) Y = std::clamp(pack.f[73] * (float)Y + pack.f[74], 0.f, 1.f);
    c.y[i] = Y;
  }
  c.s50 = std::exp2(c.sceneForY(0.22));
  c.whiteY = c.y.back();
  const double sWhite = std::exp2(c.sceneForY(c.whiteY * 0.999));
  auto band = [&](double stops, double lo, double hi) {
    return std::clamp(c.yAt(std::log2(sWhite) - stops), lo, hi);
  };
  const double y98 = band(1.25, 0.68, 0.82);
  const double y995 = std::max(band(0.75, 0.76, 0.87), y98 + 0.02);
  c.s98 = std::exp2(c.sceneForY(y98));
  c.s995 = std::exp2(c.sceneForY(y995));
  c.stail = std::exp2(c.sceneForY(c.whiteY));
  c.ok = std::isfinite(c.s50) && std::isfinite(c.s98) && c.s50 > 0.0 && c.s98 > c.s50 && c.stail > c.s98;
  return c;
}

// postScale (beta.34 fusion): the caller's filmScale (2^filmEv) is folded into
// the placement apply loop with identical float rounding (intermediate float
// store per channel, then float multiply), saving one full-image pass.
// *appliedPost reports whether postScale was consumed here (false on the
// early-return paths, where the caller applies filmScale itself as before).
float applySceneHdrBalance(Image3& img, const Pack& pack, float dirAmount, float postScale = 1.f, bool* appliedPost = nullptr, float sceneEv = 0.f, float calibMul = 1.f) {
  if (appliedPost) *appliedPost = false;
  // Retained provisionally after the five-DNG beta.90 regression: disabling
  // placement left the indoor/backlit scenes unusably dark (0093/0096). Its
  // calibration must include the complete runtime print chain; do not relax
  // caps/pins again without a cross-scene regression. Path P slides use their
  // own film->LUT-C calibration below; the negative path is unchanged.
  if (img.w < 8 || img.h < 8) return 1.0f;
  // ADJ-1: calib EV frozen at the DEFAULT_DEVELOP_EV baseline (0.0f), separate
  // from runtime filmEv (applied post-placement via filmScale in developFilm),
  // so re-develop rescue EV (+1/+2) actually moves p50 instead of being cancelled.
  const SceneHdrCalib calib = pack.positive
      ? buildPositiveSceneHdrCalib(pack, dirAmount)
      : buildSceneHdrCalib(pack, dirAmount, 0.0f, calibMul);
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
  // Comp-free quantiles (beta.46 logic ported in beta.58): the wheel comp is
  // already baked into the RAW exposure; placement measures the comp-free
  // scene (kx shifted by -sceneEv, lift/lowkey on v50cf) and the apply loop
  // re-scales by 2^compFree, so the wheel still reaches the film unchanged
  // and acts only via the relative print factor. No-op at wheel 0.
  const double compFree = (double)sceneEv;
  const double v50cf = v50 * std::exp2(-compFree);
  if (compFree != 0.0) for (int k = 0; k < 10; ++k) kx[k] -= compFree;
  auto sstep = [](double a, double b, double v) {
    const double t = std::clamp((v - a) / (b - a), 0.0, 1.0);
    return t * t * (3.0 - 2.0 * t);
  };
  const double liftNeed = std::log2(calib.s50 / v50cf);
  // Low-key is scene-relative to this pack's anchor: a frame only counts as
  // night when it needs more than 4 EV of lift to reach S50 (beta.26 fix,
  // cherry-picked onto the beta.17 base after simulation on FC_Gold200_0118:
  // the old un-HDR-print test (brightest 0.5% printing below 0.22 linear)
  // judged dim indoor Gold 200 frames as night and cut their lift by up to
  // 60% — at -4 EV equivalent it gave g=+1.04 instead of the needed +2.6,
  // rendering p50 at 0.105 encoded instead of ~0.35. That was the 'Gold 200
  // comes out dark, needs lots of light / EV crank-up' defect.)
  const double lowkey = std::clamp((std::log2(calib.s50 / 16.0) - std::log2(std::max(v50cf, 1e-9))) / 2.0, 0.0, 1.0);
  double g = 0.0;
  if (liftNeed > 0.0) {
    g = std::min(liftNeed, 2.6) * (1.0 - 0.6 * lowkey) * sstep(0.06, 0.35, liftNeed);  // cap restored +0.5 -> +2.6 EV (post-beta.87 ablation: cap raise lifts dark scenes to calibrated p50 with slope cap still bounding noise amplification; well-exposed frames identical -- cap not binding there). Trim side unchanged.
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
  if (std::fabs(g) < 0.02 && hiSlope > 0.995) {
    if (postScale != 1.f) {  // identity placement: still consume the fused filmScale
      parallelBlocks(img.h, [&](int y0, int y1) {
        const size_t rowElems = (size_t)img.w * 3;
        for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) img.px[i] *= postScale;
      });
      if (appliedPost) *appliedPost = true;
    }
    return 1.0f;
  }
  // Toe-anchored lift (beta.63 T1, sim-validated on 0120/0005): only the toe
  // construction (k=0..4, quantiles p0.5/p2/p5/p10/p25) changes vs beta.58 S1.
  // ky[k] = kx[k] + frac[k]*g with frac = [0, .10, .25, .60, .90]: the deepest
  // shadows keep their placed depth (first-release mood) while the indoor
  // lift progressively engages toward p25/mid-tones. ky[5..7] still take the
  // full g; g<=0 branch unchanged (all shift by g). Fractions ascend with kx,
  // so order is preserved (monotone fixups below remain a safety net only).
  if (g > 0.0) {
    static constexpr double kToeFrac[5] = {0.0, 0.10, 0.25, 0.60, 0.90};
    for (int k = 0; k <= 4; ++k) ky[k] = kx[k] + kToeFrac[k] * g;
  } else {
    for (int k = 0; k <= 4; ++k) ky[k] = kx[k] + g;
  }
  ky[5] = y50t;
  ky[6] = kx[6] + g;
  ky[7] = kx[7] + g;
  const double S98 = std::log2(calib.s98), S995 = std::log2(calib.s995), Stail = std::log2(calib.stail);
  // S1 shoulder (beta.58, sim-validated): pin p98/p99.5 to 0.45 stops BELOW
  // the calib anchors (never up to them), slope-cap ky9 <= ky8+0.15 (the
  // sky-blob fix: p99.5 cannot run away from p98), caps ky75/ky90 at
  // S98-0.90/-0.75. Order before monotone fixups: ky90 cap (S98-0.75) sits
  // 0.30 below pin98 (S98-0.45), so no inversion is introduced.
  const double pin98 = S98 - 0.45, pin995 = S995 - 0.45;
  ky[8] = std::min(kx[8] + g, pin98);
  ky[9] = std::min(kx[9] + g, pin995);
  ky[9] = std::min(ky[9], ky[8] + 0.15);
  ky[6] = std::min(ky[6], S98 - 0.90);
  ky[7] = std::min(ky[7], S98 - 0.75);
  for (int k = 1; k < 10; ++k) {
    if (kx[k] <= kx[k - 1] + 0.02) kx[k] = kx[k - 1] + 0.02;
  }
  for (int k = 8; k >= 0; --k) {  // safety net only; normally already monotone
    if (ky[k] > ky[k + 1] - 0.01) ky[k] = ky[k + 1] - 0.01;
  }
  // Slope cap (shadow-noise fix): shadow quantiles cluster tight in real
  // frames (0088: p5->p10 spans 0.25 EV) while the toe fractions jump
  // 0.25->0.60 of g across one segment - measured secant slope 4.2x,
  // PCHIP derivative up to 4.9x, amplifying sensor/demosaic micro-noise in
  // that band ~5x (owner report: clean RAW, noisy shadows with auto print
  // on; clean-but-dark with it off). Cap every secant at 1.0x anchored on
  // ky[5] (placement target untouched): the placement curve must never
  // amplify noise beyond a uniform lift (1.25x still added +25% in the
  // band where the film straight-line sits; total-chain replica: film+
  // paper gamma itself peaks ~2.5-3.0 log-log in the lower mids - that
  // part is reference physics, Tier-1 verified, not ours to flatten).
  // Below the anchor tight clusters collapse to uniform lift (frac->1);
  // wide-spread frames keep their toe (segments naturally <1). Above the
  // anchor ky lowers toward more highlight compression. No-op whenever
  // quantiles are spread (daylight frames measured <=1.37x uncapped).
  {
    constexpr double kMaxSlope = 1.0;
    for (int k = 4; k >= 0; --k) {
      const double bound = ky[k + 1] - kMaxSlope * (kx[k + 1] - kx[k]);
      if (ky[k] < bound) ky[k] = bound;
    }
    for (int k = 6; k < 10; ++k) {
      const double bound = ky[k - 1] + kMaxSlope * (kx[k] - kx[k - 1]);
      if (ky[k] > bound) ky[k] = bound;
    }
  }
  kx[10] = kx[9] + 3.0;
  ky[10] = std::max(Stail, ky[9] + 0.05);
  {  // tail segment (p99.5 -> white anchor) obeys the same cap
    const double bound = ky[9] + 1.0 * (kx[10] - kx[9]);
    if (ky[10] > bound) ky[10] = std::max(bound, ky[9] + 0.05);
  }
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
        if (Y <= 1e-7) {  // fused filmScale still applies (old separate pass did)
          img.px[i] *= postScale;
          img.px[i + 1] *= postScale;
          img.px[i + 2] *= postScale;
          continue;
        }
        const double t = std::log2(Y) - compFree;
        const double Yt = std::exp2(pchipEval(kx, ky, km, 11, t)) * std::exp2(compFree);
        const double sc = Yt / Y;
        // Intermediate float store per channel preserves the old two-pass
        // rounding exactly (placement float, then filmScale float multiply).
        float v0 = (float)(img.px[i] * sc);
        float v1 = (float)(img.px[i + 1] * sc);
        float v2 = (float)(img.px[i + 2] * sc);
        img.px[i] = v0 * postScale;
        img.px[i + 1] = v1 * postScale;
        img.px[i + 2] = v2 * postScale;
      }
    }
  });
  if (appliedPost) *appliedPost = true;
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


// Shared ISO grain factor (beta.61 hoist of the beta.37 inline formula):
// f = clamp(1/sqrt(1+(sigD/0.0151)^2), 0.30, 1), sigD from ISO72-calibrated
// G noise (a=1.14, b=0.0381), R=iso/72, varx scaled by the profile-denoise
// residual (beta.51 C3). Returns f^2. iso<=0 => 1 (legacy behaviour).
float isoGrainFactorSq(int iso, float noiseVarResidual) {
  if (iso <= 0) return 1.f;
  const double R = (double)iso / 72.0;
  double varx = (1.14 / (959.0 * 959.0)) * R * R + (0.0381 / 959.0) * 0.18 * R;
  varx *= (double)noiseVarResidual;
  const double sigD = 0.219 * std::sqrt(varx) / 0.18;
  const double ratio = sigD / 0.0151;
  double fIso = 1.0 / std::sqrt(1.0 + ratio * ratio);
  fIso = std::clamp(fIso, 0.30, 1.0);
  return (float)(fIso * fIso);
}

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
  // Per-stage timing (beta.34, diagnostics only — no behaviour change): stage
  // milliseconds are appended to the .debug.json sidecar at the end of a
  // successful develop and mirrored to one logcat line, so device tests can
  // quantify where develop time actually goes.
  const auto tDev0 = std::chrono::steady_clock::now();
  double msPack = 0.0, msDecode = 0.0, msHdr = 0.0, msHalation = 0.0, msGrain = 0.0, msEncode = 0.0;
  double msModeB = 0.0;  // beta.64: NR lite + clarity band build (Mode B only; 0 in Mode A)
  auto msSince = [](std::chrono::steady_clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
  };
  const bool digitalSim = (prm.engineMode == 1);
  std::shared_ptr<const Pack> packPtr;
  std::shared_ptr<const SimPack> simPtr;
  if (!neutral) {
    if (digitalSim) {
      simPtr = loadSimPackCached(packDir);
      if (!simPtr) return -1;
    } else {
      packPtr = loadPackCached(packDir);
      if (!packPtr) return -1;
    }
  }
  static const Pack kEmptyPack;  // neutral path never reads pack fields
  static const SimPack kEmptySim;
  const Pack& pack = packPtr ? *packPtr : kEmptyPack;
  const SimPack& simPackRef = simPtr ? *simPtr : kEmptySim;
  msPack = msSince(tDev0);

  const auto tDecode0 = std::chrono::steady_clock::now();
  // beta.64: Mode B requests the Stage 6a noise measurement in decode (and
  // skips the C3 wavelet there); Mode A/neutral call is byte-identical.
  LinearImage lin = developDngToLinear(dngPath, prm.rotationDegrees, digitalSim);
  msDecode = msSince(tDecode0);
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
  const float pixelSizeUm = 35000.0f / (float)std::max(img.w, img.h);  // 35mm reference frame (resize.py:18 parity; was 36000, +2.8% skew)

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
  const float filmScale = std::pow(2.f, prm.filmEv);
  float starWhiteScale = 1.0f;
  bool filmScaleApplied = false;
  // Scene-HDR placement (beta.58 S1, adapted from beta.41):
  // negatives AND positive slides with Auto print exposure ON; manual/neutral
  // untouched. Runs after aeScale restore, before filmScale (fused). For Path N
  // calibMul is the relative print factor; positive Path P uses filmCurves0/
  // LUT-C calibration with no print factor (calibMul=1).
  if (!neutral && !digitalSim && prm.autoPrintExposure) {
    const float pf0Cal = printFactorAt(pack, 0.f);
    const float calibMul = pack.positive
        ? 1.f
        : (printFactorAt(pack, prm.sceneEv) / (pf0Cal > 0.f ? pf0Cal : 1.f)) *
          std::pow(2.f, prm.printExposureCompensationEv);
    const auto tHdr0 = std::chrono::steady_clock::now();
    starWhiteScale = applySceneHdrBalance(img, pack, prm.dirAmount, filmScale, &filmScaleApplied, prm.sceneEv, calibMul);
    msHdr = msSince(tHdr0);
    stageMean("scene HDR balance", img);
  }
  if (!digitalSim && !filmScaleApplied && filmScale != 1.0f) {  // Mode B applies filmEv once in its exposure scale below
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
  // Camera diffusion filter: REMOVED (beta.51 audit) - the single-exponential
  // approximation deviated from the reference multi-component PSF families
  // (geometric core/halo/bloom expansion, truncated FFT). Diffusion params
  // remain plumbed but inert until a faithful port returns. Default was off.

  if (!neutral && digitalSim) {
    // ---- Digital Sim (Mode B, beta.61) ----
    // Shared front above is common (decode/WB/locus/shading/aeScale/lens blur).
    // Placement + the separate filmScale loop are skipped for B (guards above);
    // B exposure below applies filmEv exactly once. The LUT output is
    // display-linear ProPhoto, so the shared encode tail applies verbatim.
    const SimPack& sim = simPackRef;
    // User-imported official Fujifilm .cube override (beta.62): if a mapped
    // cube exists in app-private storage for THIS slot, Mode B uses the real
    // Fuji LUT in its native F-Log2/F-Gamut domain instead of the baked
    // log-domain LUT. No import (the common case) -> baked path bit-exact.
    // Mapping (documented in bake/sim_sources.json _beta62_sources):
    //   Classic Chrome slot (fujifilm_provia_100f) <- CLASSIC-CHROME
    //   Velvia 100 <- VELVIA;  Ektachrome 100 <- PROVIA
    //   Portra 160/800 + Pro 400H <- PRO-NEG.HI else PRO-NEG.STD
    //   (beta.73: kodak_portra_400 removed -- its slot is now the verified
    //   density pack; an imported Fuji cube must never override it.)
    // All other slots keep their baked pack. Malformed cube -> baked.
    std::shared_ptr<const ImportedLut> impPtr;
    Mat3 proTo2020, srgbLinToPro;
    bool haveImpMats = false;
    if (!prm.importedLutDir.empty()) {
      std::string profileId = packDir;
      const size_t slash = profileId.find_last_of('/');
      if (slash != std::string::npos) profileId = profileId.substr(slash + 1);
      const char* tokens[2] = {nullptr, nullptr};
      if (profileId == "fujifilm_provia_100f") tokens[0] = "CLASSIC-CHROME";
      else if (profileId == "fujifilm_velvia_100") tokens[0] = "VELVIA";
      else if (profileId == "kodak_ektachrome_100") tokens[0] = "PROVIA";
      else if (profileId == "kodak_portra_160" ||
               profileId == "kodak_portra_800" || profileId == "fujifilm_pro_400h") {
        tokens[0] = "PRO-NEG.HI";
        tokens[1] = "PRO-NEG.STD";
      }
      for (int t = 0; t < 2 && !impPtr; ++t) {
        if (!tokens[t]) continue;
        impPtr = loadImportedCubeCached(prm.importedLutDir + "/" + tokens[t] + ".cube");
        if (impPtr) {
          std::fprintf(stderr, "filmcamera_engine: imported Fuji LUT %s for %s\n",
                       tokens[t], profileId.c_str());
        }
      }
      if (impPtr) {
        // ProPhoto(D50) linear -> Rec.2020/F-Gamut(D65) linear (F-Log2 input),
        // and linear sRGB (cube output, decoded) -> ProPhoto(D50) for the
        // shared post steps + encode tail.
        proTo2020 = mul(inverse(rgbToXyz(kRec2020Prim, kD65)),
                        mul(bradfordAdapt(kD50, kD65), proPhotoToXyz()));
        srgbLinToPro = inverse(proPhotoToSrgb());
        haveImpMats = true;
      }
    }
    // Stage 6b lite NR (beta.64, Mode B only): measured (S,O) from decode;
    // ISO72-floor gated inside. noiseOutSigma feeds the grain top-up below.
    float noiseOutSigma = 0.f;
    {
      const auto tNr0 = std::chrono::steady_clock::now();
      noiseOutSigma = denoiseLiteModeB(img, lin.noiseS, lin.noiseO);
      msModeB += msSince(tNr0);
    }
    // Placement-lite opt-in (autoPrint in B; default OFF via plumbing):
    // comp-free median lift toward refLum, clamped [-0.3, +0.7] EV.
    // beta.82 T4: placement-lite respects the toggle for ALL cores (default
    // OFF = fixed anchorEv exposure offset, grey-card calibrated at bake).
    // Clamp [-0.3,+0.7] EV for every core (was bastibe always-on [-1,+2],
    // which brightened low-key scenes toward the median).
    if (prm.autoPrintExposure) {
      const size_t npixB = (size_t)img.w * (size_t)img.h;
      const int stepB = (int)std::max(1.0, std::ceil(std::sqrt((double)npixB / 262144.0)));
      std::vector<float> lumB;
      lumB.reserve((size_t)((img.w + stepB - 1) / stepB) * (size_t)((img.h + stepB - 1) / stepB));
      for (int y = 0; y < img.h; y += stepB)
        for (int x = 0; x < img.w; x += stepB) {
          const size_t i = ((size_t)y * img.w + x) * 3;
          const float Y = 0.288f * img.px[i] + 0.712f * img.px[i + 1] + 0.0001f * img.px[i + 2];
          if (Y > 1e-5f) lumB.push_back(Y);
        }
      if (lumB.size() >= 64) {
        std::sort(lumB.begin(), lumB.end());
        const double pos = 0.5 * (double)(lumB.size() - 1);
        const size_t lo = (size_t)std::floor(pos);
        const size_t hi = std::min(lo + 1, lumB.size() - 1);
        const double fr = pos - (double)lo;
        const double v50 = (double)lumB[lo] * (1.0 - fr) + (double)lumB[hi] * fr;
        const double v50cf = v50 * std::exp2(-(double)prm.sceneEv) * std::exp2((double)prm.drGainEv);
        // beta.82 sky-clipping audit (Raw4 factory): median-keyed lift hit the
        // +2.0 clamp and dragged sky from ev+0.72 to +2.80 (98% clipped).
        // Bastibe cores key lift on min(median-need, p75-need) - the beta.50
        // grey-card lesson: lab printers key on midtones, not frame median.
        double needLite = std::log2((double)sim.refLum / std::max(v50cf, 1e-9));
        if (sim.coreType == 1) {
          const double v75 = (double)lumB[(size_t)(0.75 * (double)(lumB.size() - 1))] * std::exp2(-(double)prm.sceneEv) * std::exp2((double)prm.drGainEv);
          needLite = std::min(needLite, std::log2((double)sim.refLum / std::max(v75, 1e-9)));
        }
        const double liteLo = -0.3;
        const double liteHi = 0.7;
        const double gLite = std::clamp(needLite, liteLo, liteHi);
        if (std::fabs(gLite) > 1e-4) {
          const float sLite = (float)std::exp2(gLite);
          parallelBlocks(img.h, [&](int y0, int y1) {
            const size_t rowElems = (size_t)img.w * 3;
            for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) img.px[i] *= sLite;
          });
        }
      }
    }
    // Exposure (2^(filmEv+printExpEv+anchorEv), once) + filtration/preflash
    // trims (SegC CC math), one fused loop. sceneEv is NOT compensated here
    // (already baked into the RAW exposure; placement-lite above is comp-free).
    // Imported cubes use absolute F-Log2 placement (18% grey -> code
    // 400/1023), so the baked peva3 anchorEv is NOT applied on that path.
    const float bScale = std::pow(2.f, prm.filmEv + prm.printExposureCompensationEv +
                                       (impPtr ? 0.f : sim.anchorEv)) * std::exp2(prm.drGainEv);  // T2: +n capture gain (0 for normal files)
    const float filtM = std::pow(10.f, -prm.filtrationM * 0.006f);
    const float filtY = std::pow(10.f, -prm.filtrationY * 0.006f);
    // beta.82 WB shift (Fuji R-B axis, G=1 reference): pre-LUT gains.
    const float wbR = std::isfinite(prm.wbShiftR) ? std::clamp(prm.wbShiftR, 0.25f, 4.f) : 1.f;
    const float wbB = std::isfinite(prm.wbShiftB) ? std::clamp(prm.wbShiftB, 0.25f, 4.f) : 1.f;
    const float preTint[3] = {1.f, std::pow(10.f, -prm.preflashM * 0.006f), std::pow(10.f, -prm.preflashY * 0.006f)};
    const float preAmt = std::max(prm.preflashExposure, 0.f);
    parallelBlocks(img.h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < img.w; ++x) {
          size_t i = ((size_t)y * img.w + x) * 3;
          img.px[i] *= bScale * wbR;
          img.px[i + 1] *= bScale * filtM;
          img.px[i + 2] *= bScale * filtY * wbB;
          if (preAmt > 0.f) {
            img.px[i] += preAmt * preTint[0];
            img.px[i + 1] += preAmt * preTint[1];
            img.px[i + 2] += preAmt * preTint[2];
          }
        }
    });
    {  // T0 audit dump (env-gated, inert unless FC_STAGE_DUMP set): post-exposure linear
      if (const char* dd = std::getenv("FC_STAGE_DUMP")) {
        std::ofstream o(std::string(dd) + "/postexp.raw", std::ios::binary);
        o.write((const char*)img.px.data(), img.px.size() * sizeof(float));
      }
    }
    // beta.82 T2 Fuji DR curve (bastibe cores only; peva slots keep Stage-1
    // DR delta). Claude T2 formula on luminance EV x=log2(Y/refLum), k=0:
    //   x<=k: y=x;  x>k: u=min(x-k,B), B=W-k+n, y=k+u-(n/B^2)u^2
    // n=0/1/2 for DR100/200/400; W = pack evWhite98 (LUT neutral diagonal,
    // measured at load: EV where output enc LUM reaches 0.98). Shadows and
    // midtones (x<=0) are identity by construction; highlight clip point
    // moves out by ~n EV. drMode -1 = DR Auto (percentile-chosen n).
    // Capture-side -n EV underexposure (when recorded) is compensated by the
    // drGainEv gain in the exposure loop above; imported/normal files run
    // curve-only (cannot recover sensor-clipped data - documented limit).
    if (sim.coreType == 1 && prm.drMode != 0) {
      int drEff = prm.drMode;
      if (drEff < 0) {
        const size_t npixD = (size_t)img.w * (size_t)img.h;
        const int stepD = (int)std::max(1.0, std::ceil(std::sqrt((double)npixD / 262144.0)));
        std::vector<float> lumD;
        lumD.reserve((size_t)((img.w + stepD - 1) / stepD) * (size_t)((img.h + stepD - 1) / stepD));
        for (int y = 0; y < img.h; y += stepD)
          for (int x = 0; x < img.w; x += stepD) {
            const size_t i = ((size_t)y * img.w + x) * 3;
            const float Y = 0.288f * img.px[i] + 0.712f * img.px[i + 1] + 0.0001f * img.px[i + 2];
            if (Y > 1e-5f) lumD.push_back(Y);
          }
        drEff = 100;
        if (lumD.size() >= 64) {
          std::sort(lumD.begin(), lumD.end());
          const double v50 = (double)lumD[lumD.size() / 2] * std::exp2(-(double)prm.sceneEv) * std::exp2((double)prm.drGainEv);
          const double need = std::log2((double)sim.refLum / std::max(v50, 1e-9));
          drEff = need > 1.2 ? 400 : (need > 0.5 ? 200 : 100);
        }
      }
      const float nDr = drEff == 400 ? 2.f : drEff == 200 ? 1.f : 0.f;
      if (nDr > 0.f) {
        // W from LUT neutral diagonal (output linear -> enc lum 0.98 crossing)
        float W = sim.logMax;
        {
          const int res = (int)sim.lutRes;
          float prevEv = sim.logMin, prevEnc = 0.f;
          for (int k = 0; k < res; ++k) {
            const size_t base = ((size_t)k * res + k) * res;
            const float Y = 0.288f * sim.lut[(base + k) * 3] + 0.712f * sim.lut[(base + k) * 3 + 1]
                          + 0.0001f * sim.lut[(base + k) * 3 + 2];
            const float enc = srgbEncodeLin(std::max(Y, 0.f));
            const float ev = sim.logMin + (sim.logMax - sim.logMin) * (float)k / (float)(res - 1);
            if (enc >= 0.98f) {
              const float t = (enc > prevEnc) ? (0.98f - prevEnc) / (enc - prevEnc) : 0.f;
              W = prevEv + t * (ev - prevEv);
              break;
            }
            prevEv = ev; prevEnc = enc;
          }
        }
        const float B = W + nDr;  // k=0
        if (B > nDr) {
          const float coef = nDr / (B * B);
          parallelBlocks(img.h, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y)
              for (int x = 0; x < img.w; ++x) {
                const size_t i = ((size_t)y * img.w + x) * 3;
                const float Y = 0.288f * img.px[i] + 0.712f * img.px[i + 1] + 0.0001f * img.px[i + 2];
                if (Y <= sim.refLum) continue;  // x<=0: identity
                const float xev = std::log2(Y / sim.refLum);
                const float u = std::min(xev, B);
                const float yv = u - coef * u * u;
                const float sc = std::exp2(yv - xev);
                img.px[i] *= sc; img.px[i + 1] *= sc; img.px[i + 2] *= sc;
              }
          });
        }
      }
    }
    {  // T0 audit dump (env-gated): post-DR linear
      if (const char* dd = std::getenv("FC_STAGE_DUMP")) {
        std::ofstream o(std::string(dd) + "/postdr.raw", std::ios::binary);
        o.write((const char*)img.px.data(), img.px.size() * sizeof(float));
      }
    }
    progress(0.25f);
    // Red halation (post-beta.83 local v6: per-channel renormalized,
    // saturated tint, narrow sigma) + neutral bloom/diffusion below.
    // Form: out_c = (src_c + I_c * blur(src_c)) / (1 + I_c) per channel
    // (ENS synthesis / spektrafilm form -- fringe at EVERY edge, uniform
    // areas unchanged); I = (0.174, 0.0348, 0.0087) * halationScale
    // (filmlabpro Gold tint normalized -- saturated red), sigma =
    // 0.0008*longEdge*halationSize --
    // v2 post-beta.83 (local), triangulated from two online sources:
    // (a) ENS Louis-Lumiere 2023 measured coefficients (Montmea thesis,
    // Kodak 500T edge-spread: filter-corrected R~0.139 G~0.077 B~0.046,
    // sigma ~36um on 24mm = 0.15% of frame, additive, no threshold in
    // measured range); (b) filmlabpro.com published per-stock halation
    // dossiers (datasheet-derived): Gold 200 intensity 0.10 /
    // radius_norm 0.004 / tint [0.82,0.16,0.04] vs Vision3 500T
    // 0.08 / 0.003. Gold coeff_R = 0.139 * (0.10/0.08) = 0.174 (ENS
    // absolute anchor for the strong-AH cine stock, scaled by the
    // published Gold/500T relative intensity). Form history (owner
    // render judgments): v3 renorm at sigma 0.0020/scale 3 dreamy-bloomy;
    // v4 threshold 0.40 pink-sky wash (rejected pre-commit); v5 threshold
    // 0.70 (v2 restore) too weak on overcast Raw3 (sky lum < 0.70 -> no
    // scatter). v6 = renorm form with owner-directed narrowing (sigma
    // 0.0020 -> 0.0008, tighter fringe, less flooding of thin objects)
    // and saturated tint gains, at Gold Digital default scale 2.0
    // (Film.digitalHalationScaleDefault; Mode A untouched at 3.0).
    // Sigma fraction 0.0008 is narrower than the triangulated
    // 0.0020 (ENS 0.15% * filmlabpro radius ratio, concordant with
    // spektrafilm stills 65um/36mm = 0.18%) -- product deviation for
    // fringe tightness, documented. v1 ENS-only
    // (I=0.45, gains 1/0.55/0.33, sigma 0.0018) rendered weak (owner):
    // 500T is strong-AH, Gold weak-AH -- the filmlabpro relative scale
    // is the Gold-specific step. The earlier I=0.27/0.010-radius version derived intensity
    // from spektrafilm's category preset (weak-AH midpoint, not a
    // per-stock measurement) and film-lab's authored JPEG radius (1% of
    // frame, ~5x the measured fraction): measured on Raw1 it gave a wide
    // low red wash (max +86 codes at a blown sky edge spread over ~40px);
    // the Gold uplift over ENS-500T comes from filmlabpro's published
    // relative intensities, not spektrafilm range midpoints (not
    // transferable across measurement domains). This
    // replaces the beta.67 energy-conserving blend (aR=0.015 @120um): a
    // blend toward blur is veiling glare, not halation -- it cannot add
    // exposure around a highlight and measured ~10x weaker at hard edges
    // (owner: Gold renders showed no red halation signature). Blur via
    // the quarter-res machinery: 4x area-averaged downsample of the
    // source image -> gaussian at sigma/4 -> bilinear upsample; small
    // images/small sigma fall back to full-res gaussianFilter. Bastibe
    // cores keep halationScaleDefault=0 (no-op unless slider raised).
    // Neutral bloom+diffusion keeps the previous knee-masked core+tail term
    // SEPARATE (amt = bloom*0.35 + diffusionStrength*0.35, 25um sigma,
    // halationScale no longer folded in; diffusionSize/warmth/family as
    // before), added after halation. Sidecar glowBase is now UNUSED by
    // halation (retained in format); glowKnee/glowSigmaUm/glowTailW still
    // drive the neutral term.
    {
      const auto tGlow0 = std::chrono::steady_clock::now();
      const float haI[3] = {0.174f * prm.halationScale, 0.0348f * prm.halationScale,
                            0.0087f * prm.halationScale};
      const float sigmaHpx = 0.0008f * (float)std::max(img.w, img.h) * prm.halationSize;
      if ((haI[0] > 0.f || haI[1] > 0.f || haI[2] > 0.f) && sigmaHpx > 0.05f) {
        Image3 blurred(img.w, img.h);
        if (sigmaHpx >= 5.f && img.w >= 64 && img.h >= 64) {
          const int sw = (img.w + 3) / 4, sh = (img.h + 3) / 4;
          Image3 smallQ(sw, sh), smallBlurQ(sw, sh);
          parallelBlocks(sh, [&](int y0, int y1) {
            for (int sy = y0; sy < y1; ++sy) {
              const int by0 = sy * 4, by1 = std::min(img.h, by0 + 4);
              for (int sx = 0; sx < sw; ++sx) {
                const int bx0 = sx * 4, bx1 = std::min(img.w, bx0 + 4);
                float acc[3] = {0.f, 0.f, 0.f};
                for (int yy = by0; yy < by1; ++yy)
                  for (int xx = bx0; xx < bx1; ++xx) {
                    const size_t ii = ((size_t)yy * img.w + xx) * 3;
                    acc[0] += img.px[ii]; acc[1] += img.px[ii + 1]; acc[2] += img.px[ii + 2];
                  }
                const float inv = 1.f / (float)((by1 - by0) * (bx1 - bx0));
                const size_t oo = ((size_t)sy * sw + sx) * 3;
                smallQ.px[oo] = acc[0] * inv; smallQ.px[oo + 1] = acc[1] * inv; smallQ.px[oo + 2] = acc[2] * inv;
              }
            }
          });
          float sigS[3] = {sigmaHpx * 0.25f, sigmaHpx * 0.25f, sigmaHpx * 0.25f};
          gaussianFilter(smallQ, smallBlurQ, sigS);
          parallelBlocks(img.h, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) {
              const float gy = std::clamp((y + 0.5f) * 0.25f - 0.5f, 0.f, (float)(sh - 1));
              const int iy0 = (int)std::floor(gy);
              const int iy1 = std::min(iy0 + 1, sh - 1);
              const float fy = gy - (float)iy0;
              for (int x = 0; x < img.w; ++x) {
                const float gx = std::clamp((x + 0.5f) * 0.25f - 0.5f, 0.f, (float)(sw - 1));
                const int ix0 = (int)std::floor(gx);
                const int ix1 = std::min(ix0 + 1, sw - 1);
                const float fx = gx - (float)ix0;
                const size_t i00 = ((size_t)iy0 * sw + ix0) * 3, i10 = ((size_t)iy0 * sw + ix1) * 3;
                const size_t i01 = ((size_t)iy1 * sw + ix0) * 3, i11 = ((size_t)iy1 * sw + ix1) * 3;
                const size_t i = ((size_t)y * img.w + x) * 3;
                for (int c = 0; c < 3; ++c) {
                  blurred.px[i + c] = (smallBlurQ.px[i00 + c] * (1 - fx) + smallBlurQ.px[i10 + c] * fx) * (1 - fy) +
                                      (smallBlurQ.px[i01 + c] * (1 - fx) + smallBlurQ.px[i11 + c] * fx) * fy;
                }
              }
            }
          });
        } else {
          float sig[3] = {sigmaHpx, sigmaHpx, sigmaHpx};
          gaussianFilter(img, blurred, sig);
        }
        parallelBlocks(img.h, [&](int y0, int y1) {
          for (int y = y0; y < y1; ++y)
            for (int x = 0; x < img.w; ++x) {
              const size_t i = ((size_t)y * img.w + x) * 3;
              for (int c = 0; c < 3; ++c) {
                img.px[i + c] = (img.px[i + c] + haI[c] * blurred.px[i + c]) / (1.f + haI[c]);
              }
            }
        });
      }
      // Neutral bloom + diffusion (knee-masked core+tail, as before minus the
      // halation term; sigma no longer scaled by halationSize).
      const float amtGlow = prm.bloomScale * 0.35f + prm.diffusionStrength * 0.35f;
      if (amtGlow > 0.f) {
        static const float kKneeMul[4] = {1.0f, 1.15f, 0.85f, 1.3f};
        const float kneeY = sim.glowKnee * kKneeMul[std::clamp(prm.diffusionFamily, 0, 3)];
        const float sigmaGlow = sim.glowSigmaUm * prm.diffusionSize / pixelSizeUm;
        if (sigmaGlow > 0.05f) {
          Image3 masked(img.w, img.h), coreB(img.w, img.h), tailB(img.w, img.h);
          parallelBlocks(img.h, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y)
              for (int x = 0; x < img.w; ++x) {
                size_t i = ((size_t)y * img.w + x) * 3;
                float Y = 0.288f * img.px[i] + 0.712f * img.px[i + 1] + 0.0001f * img.px[i + 2];
                float tt = std::clamp((Y - kneeY) / 0.35f, 0.f, 1.f);
                float m = tt * tt * (3.f - 2.f * tt);
                masked.px[i] = img.px[i] * m;
                masked.px[i + 1] = img.px[i + 1] * m;
                masked.px[i + 2] = img.px[i + 2] * m;
              }
          });
          float sigC[3] = {sigmaGlow, sigmaGlow, sigmaGlow};
          gaussianFilter(masked, coreB, sigC);
          float sigT[3] = {sigmaGlow * 3.f, sigmaGlow * 3.f, sigmaGlow * 3.f};
          gaussianFilter(masked, tailB, sigT);
          const float wTail = std::clamp(prm.scatterScale * sim.glowTailW, 0.f, 1.f);
          const float tintR = std::max(0.f, 1.f + 0.3f * prm.diffusionWarmth);
          const float tintB = std::max(0.f, 1.f - 0.3f * prm.diffusionWarmth);
          parallelBlocks(img.h, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y)
              for (int x = 0; x < img.w; ++x) {
                size_t i = ((size_t)y * img.w + x) * 3;
                img.px[i] += amtGlow * ((1.f - wTail) * coreB.px[i] + wTail * tailB.px[i]) * tintR;
                img.px[i + 1] += amtGlow * ((1.f - wTail) * coreB.px[i + 1] + wTail * tailB.px[i + 1]);
                img.px[i + 2] += amtGlow * ((1.f - wTail) * coreB.px[i + 2] + wTail * tailB.px[i + 2]) * tintB;
              }
          });
        }
      }
      msHalation = msSince(tGlow0);
    }
    progress(0.40f);
    // Log2 encode (soft shoulder above u=0.9) + sim LUT + DIR blend +
    // pivot gamma + beta.64 stages 2-4 (display codes) + clarity + fade/split
    // + veil + BW, one fused loop. Post-LUT boost-shoulder blend DISABLED in B
    // (boost slider repurposed as Highlight-tone steps, kH=2.0).
    {
      const float logRange = sim.logMax - sim.logMin;
      const float gamC[3] = {std::max(prm.printGamma * prm.printGammaR, 0.05f),
                             std::max(prm.printGamma * prm.printGammaG, 0.05f),
                             std::max(prm.printGamma * prm.printGammaB, 0.05f)};
      const float fadeAmt = std::clamp(sim.fadeAmount + prm.preflashExposure * 0.05f, 0.f, 1.f);
      const bool doBWB = sim.bwEnabled && prm.bwCorrection;
      Mat3 pp2xyzB = proPhotoToXyz();
      const float bwy0 = pp2xyzB[1][0], bwy1 = pp2xyzB[1][1], bwy2 = pp2xyzB[1][2];
      const float dirMix = std::clamp(prm.dirAmount, 0.f, 1.f);
      // ---- beta.64 Stage 0a/1: deltas (target-baked ONLY; never absolutes) ----
      // Imported-cube defaults: baked inventory = 0 (official cube carries no
      // H/S/DR/FX/Chrome offsets), so deltas = targets there.
      const bool useImp = impPtr && haveImpMats;
      const float bakedHe = useImp ? 0.f : sim.bakedH;
      const float bakedSe = useImp ? 0.f : sim.bakedS;
      const float bakedDRe = useImp ? 0.f : sim.bakedDR;
      const float bakedCle = useImp ? 0.f : sim.bakedClarity;
      const float boostSteps = std::clamp((prm.boostScale - 1.f) * 2.f, -2.f, 2.f);  // kH=2.0
      const float hDelta = std::clamp((sim.targetH + boostSteps) - bakedHe, -2.f, 2.f);
      const float sDelta = std::clamp(sim.targetS - bakedSe, -2.f, 2.f);
      const float drDelta = std::clamp(sim.targetDREv - bakedDRe, -2.f, 2.f);
      const float monoB = sim.bwEnabled ? 1.f : 0.f;  // stages 2-3 forced 0 in mono
      const float fxDepth = (1.f - monoB) * sim.fxDepth;
      const float chromeDepth = (1.f - monoB) * std::clamp(sim.chromeDepth * prm.dirSpread, 0.f, 0.09f);
      const float colorStepB = (1.f - monoB) * sim.colorStep;
      const float colorGain = 1.f + 0.01057f * colorStepB;
      const bool dispActive = (fxDepth > 0.f || chromeDepth > 0.f || colorStepB != 0.f);
      // Stage 5 clarity: pack steps (target-bakedClarity, capped +2) + slider.
      const float packStepsC = std::clamp(sim.packClaritySteps - bakedCle, -5.f, 2.f);
      const float stepsEff = std::clamp(packStepsC + prm.claritySteps, -5.f, 5.f);  // beta.82 T7: decoupled from unsharpScale
      const float clarityK = 0.12f * stepsEff;
      auto sstepB = [](float a, float b, float v) {
        float t = std::clamp((v - a) / (b - a), 0.f, 1.f);
        return t * t * (3.f - 2.f * t);
      };
      // Stage 1 shoulder remap (Grain rule): only where clipEv < wanted.
      float shoulderScale = 1.f;
      // beta.82 T3: bastibe cores skip the remap (sigmoid baked into the grid
      // provides the rolloff; remap was inert there anyway: clipEv 2.77 >
      // whiteEv -> target==whiteEv -> scale 1). Peva cores unchanged.
      if (sim.coreType == 0 && sim.whiteEv > 1.05f && sim.whiteEv < 8.9f) {
        // Grain clipEv semantics: EV of the sensor saturation point given the
        // gain actually applied to normalized raw. Engine scene-linear values
        // are rawNorm * WB * aeScale, and raw saturation is 1.0 in rawNorm
        // units (green WB gain 1), so clipEv = log2(aeScale * 1.0 / 0.18).
        // (A scene percentile would fire the remap on merely bright scenes;
        // Grain's clipFactor is the saturation point, not content.)
        const float clipEv = std::log2(std::max(aeScale, 1e-3f) / 0.18f);
        const float wanted = sim.whiteEv;
        const float target = (clipEv < wanted) ? std::max(1.75f, clipEv) : wanted;
        if (target != wanted) {
          shoulderScale = std::clamp((wanted - 1.f) / std::max(target - 1.f, 0.05f), 0.2f, 3.f);
        }
      }
      // Stage 1 dev-fold offset d(ev) in log-table (u / F-Log2 code) units:
      // d = H*(-0.01446)*ss(0,2.5,ev) - S*(0.00823)*ss(0,3,-ev) - DR*(-0.02247)*ss(.5,4,ev)
      // with ev shoulder-scaled above KNEE_EV=1 first (Grain ToneModel order).
      auto devFoldD = [&](float evIn, float& evOut) {
        float ev = evIn;
        if (shoulderScale != 1.f && ev > 1.f) ev = 1.f + (ev - 1.f) * shoulderScale;
        evOut = ev;
        return hDelta * (-0.01446f) * sstepB(0.f, 2.5f, ev) -
               sDelta * (0.00823f) * sstepB(0.f, 3.f, -ev) -
               drDelta * (-0.02247f) * sstepB(0.5f, 4.f, ev);
      };
      // Stage 5 quarter-res clarity band (log-luma band, 4x downsample).
      std::vector<float> clarityBand;
      int carbW = 0, carbH = 0;
      if (clarityK != 0.f) {
        const auto tCl0 = std::chrono::steady_clock::now();
        carbW = std::max(1, (img.w + 3) / 4);
        carbH = std::max(1, (img.h + 3) / 4);
        std::vector<float> qY((size_t)carbW * carbH, 0.f);
        parallelBlocks(carbH, [&](int y0, int y1) {
          for (int qy = y0; qy < y1; ++qy) {
            for (int qx = 0; qx < carbW; ++qx) {
              float s = 0.f;
              int cnt = 0;
              for (int dy = 0; dy < 4; ++dy) {
                const int y = qy * 4 + dy;
                if (y >= img.h) break;
                for (int dx = 0; dx < 4; ++dx) {
                  const int x = qx * 4 + dx;
                  if (x >= img.w) break;
                  const size_t i = ((size_t)y * img.w + x) * 3;
                  const float Yv = 0.288f * img.px[i] + 0.712f * img.px[i + 1] + 0.0001f * img.px[i + 2];
                  s += std::log2(std::max(Yv / sim.refLum, 1e-10f));
                  ++cnt;
                }
              }
              qY[(size_t)qy * carbW + qx] = s / (float)std::max(cnt, 1);
            }
          }
        });
        const int sigQ = std::max(1, (int)std::lround(0.008 * (double)std::max(carbW, carbH)));
        std::vector<float> blur = qY;
        for (int p = 0; p < 3; ++p) blur = boxBlurQ(blur, carbW, carbH, sigQ);
        clarityBand.assign(qY.size(), 0.f);
        for (size_t i = 0; i < qY.size(); ++i) clarityBand[i] = qY[i] - blur[i];
        msModeB += msSince(tCl0);
      }
      const Mat3 ppToSrgbB = proPhotoToSrgb();
      const Mat3 srgbToProB = inverse(ppToSrgbB);
      progress(0.55f);
      parallelBlocks(img.h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y)
          for (int x = 0; x < img.w; ++x) {
            size_t i = ((size_t)y * img.w + x) * 3;
            float lutOut[3];
            float identArr[3];
            if (impPtr && haveImpMats) {
              // Imported official Fuji cube: ProPhoto -> Rec2020/F-Gamut ->
              // exact F-Log2 encode -> trilinear cube -> sRGB-decode ->
              // linear sRGB -> ProPhoto. Post steps below are shared.
              const float inPP[3] = {img.px[i], img.px[i + 1], img.px[i + 2]};
              const auto in2020 = matVec(proTo2020, {inPP[0], inPP[1], inPP[2]});
              float codes[3];
              for (int c = 0; c < 3; ++c) {
                // Stage 1 dev fold in native F-Log2 code domain (Grain order).
                const float evIn = std::log2(std::max(in2020[c] / 0.18f, 1e-10f));
                float evSh = evIn;
                const float dCode = devFoldD(evIn, evSh);
                codes[c] = std::clamp(flog2Encode(in2020[c]) + dCode, 0.f, 1.f);
              }
              float encOut[3];
              trilinearCubeSample(impPtr->data.data(), impPtr->res, codes, encOut);
              const float linSrgb[3] = {srgbDecode(encOut[0]), srgbDecode(encOut[1]), srgbDecode(encOut[2])};
              const auto outConv = matVec(srgbLinToPro, {linSrgb[0], linSrgb[1], linSrgb[2]});
              for (int c = 0; c < 3; ++c) {
                lutOut[c] = outConv[c];
                identArr[c] = std::clamp(inPP[c], 0.f, 1.f);
              }
            } else {
              float uRaw[3], uSoft[3];
              for (int c = 0; c < 3; ++c) {
                const float lr = std::log2(std::max(img.px[i + c] / sim.refLum, 1e-10f));
                float evSh = lr;
                const float dU = devFoldD(lr, evSh);  // Stage 1 fold (u units)
                float u = (evSh - sim.logMin) / logRange + dU;
                uRaw[c] = (lr - sim.logMin) / logRange;  // identity from unmodified lr
                float us = (sim.coreType != 1 && u > 0.9f) ? 0.9f + 0.1f * (1.f - std::exp(-(u - 0.9f) / 0.1f)) : u;  // beta.82 T3: bastibe skips exp shoulder (sigmoid grid owns rolloff; knee at ev+5.6 was unreachable)
                uSoft[c] = std::clamp(us, 0.f, 1.f);
              }
              tetraSampleChannel(sim.lut.data(), (int)sim.lutRes, uSoft[0], uSoft[1], uSoft[2], lutOut);
              for (int c = 0; c < 3; ++c) {
                identArr[c] = std::clamp(sim.refLum * std::exp2(sim.logMin + uRaw[c] * logRange), 0.f, 1.f);
              }
            }
            float outPP[3];
            for (int c = 0; c < 3; ++c) {
              const float ident = identArr[c];
              float v = ident + (lutOut[c] - ident) * dirMix;
              if (gamC[c] != 1.f) {
                float vv = std::max(v, 0.f);
                v = vv <= 0.f ? 0.f : 0.18f * std::pow(vv / 0.18f, gamC[c]);
              }
              // beta.64: post-LUT boost-shoulder blend disabled in B (the boost
              // slider now drives Stage 1 H-delta steps, computed above).
              outPP[c] = v;
            }
            // ---- beta.64 Stages 2-4: display-code FX Blue -> Chrome -> Color ----
            // (skin guard computed in OKLab from these codes; mono depths are 0.)
            if (dispActive) {
              const auto linS = matVec(ppToSrgbB, {outPP[0], outPP[1], outPP[2]});
              float dc[3] = {srgbEncodeLin(linS[0]), srgbEncodeLin(linS[1]), srgbEncodeLin(linS[2])};
              float Yd = 0.2126f * dc[0] + 0.7152f * dc[1] + 0.0722f * dc[2];
              float cu = dc[2] - Yd, cv = dc[0] - Yd;
              float C = std::sqrt(cu * cu + cv * cv);
              // Stage 4 skin guard (OKLab hue cos^6, Grain centre .6428/.7660).
              float wSkin = 0.f;
              if (chromeDepth > 0.f || colorStepB != 0.f) {
                const float lr0 = srgbDecode(dc[0]), lg0 = srgbDecode(dc[1]), lb0 = srgbDecode(dc[2]);
                const float l3 = std::cbrt(std::max(0.41222146f * lr0 + 0.53633255f * lg0 + 0.05144599f * lb0, 0.f));
                const float m3 = std::cbrt(std::max(0.21190350f * lr0 + 0.68069953f * lg0 + 0.10739697f * lb0, 0.f));
                const float s3 = std::cbrt(std::max(0.08830246f * lr0 + 0.28171885f * lg0 + 0.62997869f * lb0, 0.f));
                const float Aok = 1.97799850f * l3 - 2.42859221f * m3 + 0.45059371f * s3;
                const float Bok = 0.02590404f * l3 + 0.78277177f * m3 - 0.80867580f * s3;
                const float Cok = std::sqrt(Aok * Aok + Bok * Bok);
                if (Cok > 1e-5f) {
                  const float cSkin = (Aok / Cok) * 0.6428f + (Bok / Cok) * 0.7660f;
                  const float cs2 = cSkin > 0.f ? cSkin * cSkin : 0.f;
                  wSkin = (cs2 * cs2 * cs2) * sstepB(0.015f, 0.045f, Cok) * (1.f - sstepB(0.095f, 0.145f, Cok));
                }
              }
              // Stage 2 FX Blue (exact Grain formula, equal RGB subtraction).
              if (fxDepth > 0.f && Yd > 0.f && C > 0.08f) {
                const float hb = (0.949f * cu - 0.314f * cv) / C;
                if (hb > 0.f) {
                  const float hb2 = hb * hb;
                  const float dFx = fxDepth * sstepB(0.08f, 0.45f, C) * hb2 * hb2 * Yd;
                  dc[0] = std::max(dc[0] - dFx, 0.f);
                  dc[1] = std::max(dc[1] - dFx, 0.f);
                  dc[2] = std::max(dc[2] - dFx, 0.f);
                  Yd = 0.2126f * dc[0] + 0.7152f * dc[1] + 0.0722f * dc[2];
                  cu = dc[2] - Yd;
                  cv = dc[0] - Yd;
                  C = std::sqrt(cu * cu + cv * cv);
                }
              }
              // Stage 3 Color Chrome (generic opponent form) + Color gain.
              if (chromeDepth > 0.f) {
                const float wC = sstepB(0.18f, 0.50f, C);
                Yd -= chromeDepth * wC * (1.f - 0.55f * wSkin) * Yd;
              }
              if (colorStepB != 0.f) {
                const float gainEff = 1.f + (colorGain - 1.f) * (1.f - wSkin);
                cu *= gainEff;
                cv *= gainEff;
              }
              dc[0] = Yd + cv;
              dc[2] = Yd + cu;
              dc[1] = (Yd - 0.2126f * dc[0] - 0.0722f * dc[2]) / 0.7152f;
              const float lin2[3] = {srgbDecode(dc[0]), srgbDecode(dc[1]), srgbDecode(dc[2])};
              const auto backPP = matVec(srgbToProB, {lin2[0], lin2[1], lin2[2]});
              outPP[0] = backPP[0]; outPP[1] = backPP[1]; outPP[2] = backPP[2];
            }
            // ---- beta.64 Stage 5 clarity (quarter band, yo-domain) ----
            if (clarityK != 0.f && carbW > 0) {
              const float sx = std::clamp((x + 0.5f) * 0.25f - 0.5f, 0.f, (float)carbW - 1.f);
              const float sy = std::clamp((y + 0.5f) * 0.25f - 0.5f, 0.f, (float)carbH - 1.f);
              const int x0q = carbW > 1 ? std::min((int)std::floor(sx), carbW - 2) : 0;
              const int y0q = carbH > 1 ? std::min((int)std::floor(sy), carbH - 2) : 0;
              const float fxq = sx - (float)x0q, fyq = sy - (float)y0q;
              auto qv = [&](int qx, int qy) {
                return clarityBand[(size_t)std::clamp(qy, 0, carbH - 1) * (size_t)carbW + (size_t)std::clamp(qx, 0, carbW - 1)];
              };
              const float bandRaw = (qv(x0q, y0q) * (1 - fxq) + qv(x0q + 1, y0q) * fxq) * (1 - fyq) +
                                 (qv(x0q, y0q + 1) * (1 - fxq) + qv(x0q + 1, y0q + 1) * fxq) * fyq;
              // beta.66 safety clamp: quarter-band magnitudes reach >2 EV at
              // hard edges/night noise (p95 ~1.1 EV measured); unclamped, the
              // k*4yo(1-yo) term ghosts/smears at block scale (Gold -2 sim).
              const float band = std::clamp(bandRaw, -0.35f, 0.35f);
              const float yo = 0.288f * outPP[0] + 0.712f * outPP[1] + 0.0001f * outPP[2];
              if (yo > 1e-6f) {
                const float yo01 = std::clamp(yo, 0.f, 1.f);
                const float yoN = std::max(yo + clarityK * 4.f * yo01 * (1.f - yo01) * band, 0.f);
                const float sc = yoN / yo;
                outPP[0] *= sc; outPP[1] *= sc; outPP[2] *= sc;
              }
            }
            if (fadeAmt > 0.f) {
              for (int c = 0; c < 3; ++c) outPP[c] += (sim.fadeColor[c] - outPP[c]) * fadeAmt;
            }
            if (sim.splitAmount > 0.f) {
              float lum = std::clamp(0.288f * outPP[0] + 0.712f * outPP[1] + 0.0001f * outPP[2], 0.f, 1.f);
              float tt = std::clamp((lum - 0.03f) / 0.52f, 0.f, 1.f);
              tt = tt * tt * (3.f - 2.f * tt);
              for (int c = 0; c < 3; ++c) {
                float tint = sim.splitLo[c] + (sim.splitHi[c] - sim.splitLo[c]) * tt;
                outPP[c] *= 1.f + sim.splitAmount * (tint - 1.f);
              }
            }
            if (prm.viewGlare > 0.f) {
              outPP[0] += prm.viewGlare; outPP[1] += prm.viewGlare; outPP[2] += prm.viewGlare;
            }
            if (doBWB) {
              float Y = bwy0 * outPP[0] + bwy1 * outPP[1] + bwy2 * outPP[2];
              float scaled = sim.bwM * Y + sim.bwQ;
              float Yc = std::clamp(scaled, 0.f, 1.f);
              float sc = Yc / (Y + 1e-10f);
              if (Y <= 0.f) sc = 0.f;
              outPP[0] *= sc; outPP[1] *= sc; outPP[2] *= sc;
            }
            img.px[i] = outPP[0]; img.px[i + 1] = outPP[1]; img.px[i + 2] = outPP[2];
          }
      });
      progress(0.65f);
    }
    // beta.64: the beta.61 DIR-spread chroma-bleed block is REMOVED in B --
    // dirSpread now maps to Color Chrome depth in the fused loop above
    // (depth_eff = packDepth * dirSpread, clamped <= 0.09).
    progress(0.80f);
    // Shared tail: scanner blur + sim unsharp (encode tail below is common).
    if (prm.scannerBlurUm > 0.f) {
      float sigPx = prm.scannerBlurUm / pixelSizeUm;
      if (sigPx > 0.05f) {
        Image3 blurred(img.w, img.h);
        float sig[3] = {sigPx, sigPx, sigPx};
        gaussianFilter(img, blurred, sig);
        img.px.swap(blurred.px);
      }
    }
    // beta.82 T7: luminance-only unsharp (delta-Y distributed to RGB), amount
    // = pack * 0.5 (beta.82 halved) * unsharpScale slider (now direct, no
    // longer coupled to Clarity steps). Scale<=0 skips via unsharpMask guard.
    if (sim.unsharpAmount > 0.f && sim.unsharpSigmaPx > 0.f && prm.unsharpScale > 0.f) {
      Image3 gray(img.w, img.h), sharpG(img.w, img.h);
      parallelBlocks(img.h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y)
          for (int x = 0; x < img.w; ++x) {
            const size_t i = ((size_t)y * img.w + x) * 3;
            const float Y = 0.288f * img.px[i] + 0.712f * img.px[i + 1] + 0.0001f * img.px[i + 2];
            gray.px[i] = Y; gray.px[i + 1] = Y; gray.px[i + 2] = Y;
          }
      });
      unsharpMask(gray, sharpG, sim.unsharpSigmaPx, sim.unsharpAmount * 0.5f * prm.unsharpScale);
      parallelBlocks(img.h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y)
          for (int x = 0; x < img.w; ++x) {
            const size_t i = ((size_t)y * img.w + x) * 3;
            const float d = sharpG.px[i] - gray.px[i];
            img.px[i] += d; img.px[i + 1] += d; img.px[i + 2] += d;
          }
      });
    }
    // Digital grain (post-tone, POST-unsharp (beta.82: Fuji grain overlays after sharpening, never sharpened itself)) with Stage 6c top-up (beta.64):
    // sensor noise surviving NR already contributes noiseOutSigma, so the
    // added grain is topped up to the target amplitude only:
    // ampEff = sqrt(max((0.5a)^2, a^2 - noiseOut^2)), a = sim.grainAmount *
    // grainScale * isoSq. Replaces the legacy residual-0.20 behaviour in B
    // (Mode A paths untouched). No measurement -> noiseOut=0 -> ampEff=a.
    {
      const auto tGr0 = std::chrono::steady_clock::now();
      const float isoSq = isoGrainFactorSq(lin.iso, lin.noiseVarResidual);
      const float aAmp = sim.grainAmount * prm.grainScale * isoSq;
      float gScaleEff = prm.grainScale;
      if (aAmp > 0.f && noiseOutSigma > 0.f) {
        const float ampEff = std::sqrt(std::max(0.25f * aAmp * aAmp, aAmp * aAmp - noiseOutSigma * noiseOutSigma));
        gScaleEff = prm.grainScale * (ampEff / aAmp);
      }
      applyDigitalGrain(img, sim, gScaleEff, prm.grainSize, isoSq);
      msGrain = msSince(tGr0);
    }
    (void)starWhiteScale;
    stageMean("digital sim", img);
    progress(0.90f);
  } else if (!neutral) {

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
  {
    const auto tHal0 = std::chrono::steady_clock::now();
    applyHalation(img, pixelSizeUm, pack, prm.halationScale, prm.scatterScale, prm.halationSize, prm.boostScale);
    msHalation = msSince(tHal0);
  }
  // Highlight bloom (re-develop option): soft-knee bright pass, blurred and
  // added back scaled - light from bright sources spreads into nearby dark
  // areas on top of pack halation. beta.70 rework (owner on 0019/0020:
  // autoshot had no bloom at all - default was 0; with Auto print OFF the
  // fixed 0.75 knee in placed-raw units was rarely crossed either):
  //  - knee is percentile-relative (sampled p99.5 of max-lum -> band
  //    0.30..0.75 x p99.5) so the frame's own highlights trigger it at any
  //    placement (absolute 0.75..1.25 fallback for degenerate samples);
  //  - two scales: 24um core full-res + 160um halo quarter-res (reach
  //    ~55px on a 4000px frame), weights 0.6/0.4, total add unchanged at
  //    bloomScale*0.35.
  if (prm.bloomScale > 0.f) {
    float p995 = 0.f;
    {
      const size_t npixB = (size_t)img.w * (size_t)img.h;
      const int stepB = (int)std::max(1.0, std::ceil(std::sqrt((double)npixB / 262144.0)));
      std::vector<float> samp;
      samp.reserve((size_t)((img.w + stepB - 1) / stepB) * (size_t)((img.h + stepB - 1) / stepB));
      for (int y = 0; y < img.h; y += stepB)
        for (int x = 0; x < img.w; x += stepB) {
          const size_t i = ((size_t)y * img.w + x) * 3;
          samp.push_back(std::max({img.px[i], img.px[i + 1], img.px[i + 2]}));
        }
      if (samp.size() >= 64) {
        std::sort(samp.begin(), samp.end());
        p995 = samp[(size_t)(0.995 * (double)(samp.size() - 1))];
      }
    }
    const float kneeLo = p995 > 1e-4f ? 0.30f * p995 : 0.75f;
    const float kneeHi = p995 > 1e-4f ? std::max(0.75f * p995, kneeLo + 1e-4f) : 1.25f;
    Image3 bright(img.w, img.h);
    parallelBlocks(img.h, [&](int y0, int y1) {
      const size_t rowElems = (size_t)img.w * 3;
      for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; i += 3) {
        float lum = std::max({img.px[i], img.px[i + 1], img.px[i + 2]});
        float wgt = std::clamp((lum - kneeLo) / (kneeHi - kneeLo), 0.f, 1.f);
        wgt = wgt * wgt * (3.f - 2.f * wgt);
        bright.px[i] = img.px[i] * wgt;
        bright.px[i + 1] = img.px[i + 1] * wgt;
        bright.px[i + 2] = img.px[i + 2] * wgt;
      }
    });
    const float addCore = prm.bloomScale * 0.35f * 0.6f;
    const float addHalo = prm.bloomScale * 0.35f * 0.4f;
    {  // core 24um full-res
      Image3 blurred(img.w, img.h);
      float sigBloom[3] = {24.f / pixelSizeUm, 24.f / pixelSizeUm, 24.f / pixelSizeUm};
      gaussianFilter(bright, blurred, sigBloom);
      parallelBlocks(img.h, [&](int y0, int y1) {
        const size_t rowElems = (size_t)img.w * 3;
        for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) img.px[i] += addCore * blurred.px[i];
      });
    }
    const float sigmaHaloPx = 160.f / pixelSizeUm;
    if (sigmaHaloPx >= 5.f && img.w >= 64 && img.h >= 64) {  // halo 160um quarter-res
      const int sw = (img.w + 3) / 4, sh = (img.h + 3) / 4;
      Image3 smallQ(sw, sh), smallBlurQ(sw, sh);
      parallelBlocks(sh, [&](int y0, int y1) {
        for (int sy = y0; sy < y1; ++sy) {
          const int by0 = sy * 4, by1 = std::min(img.h, by0 + 4);
          for (int sx = 0; sx < sw; ++sx) {
            const int bx0 = sx * 4, bx1 = std::min(img.w, bx0 + 4);
            float acc[3] = {0.f, 0.f, 0.f};
            for (int yy = by0; yy < by1; ++yy)
              for (int xx = bx0; xx < bx1; ++xx) {
                const size_t ii = ((size_t)yy * img.w + xx) * 3;
                acc[0] += bright.px[ii]; acc[1] += bright.px[ii + 1]; acc[2] += bright.px[ii + 2];
              }
            const float inv = 1.f / (float)((by1 - by0) * (bx1 - bx0));
            const size_t oo = ((size_t)sy * sw + sx) * 3;
            smallQ.px[oo] = acc[0] * inv; smallQ.px[oo + 1] = acc[1] * inv; smallQ.px[oo + 2] = acc[2] * inv;
          }
        }
      });
      float sigS[3] = {sigmaHaloPx * 0.25f, sigmaHaloPx * 0.25f, sigmaHaloPx * 0.25f};
      gaussianFilter(smallQ, smallBlurQ, sigS);
      parallelBlocks(img.h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
          const float gy = std::clamp((y + 0.5f) * 0.25f - 0.5f, 0.f, (float)(sh - 1));
          const int iy0 = (int)std::floor(gy);
          const int iy1 = std::min(iy0 + 1, sh - 1);
          const float fy = gy - (float)iy0;
          for (int x = 0; x < img.w; x++) {
            const float gx = std::clamp((x + 0.5f) * 0.25f - 0.5f, 0.f, (float)(sw - 1));
            const int ix0 = (int)std::floor(gx);
            const int ix1 = std::min(ix0 + 1, sw - 1);
            const float fx = gx - (float)ix0;
            const size_t i00 = ((size_t)iy0 * sw + ix0) * 3, i10 = ((size_t)iy0 * sw + ix1) * 3;
            const size_t i01 = ((size_t)iy1 * sw + ix0) * 3, i11 = ((size_t)iy1 * sw + ix1) * 3;
            const size_t i = ((size_t)y * img.w + x) * 3;
            for (int c = 0; c < 3; ++c) {
              const float v = (smallBlurQ.px[i00 + c] * (1 - fx) + smallBlurQ.px[i10 + c] * fx) * (1 - fy) +
                              (smallBlurQ.px[i01 + c] * (1 - fx) + smallBlurQ.px[i11 + c] * fx) * fy;
              img.px[i + c] += addHalo * v;
            }
          }
        }
      });
    } else {  // small image/sigma: full-res halo fallback
      Image3 blurred(img.w, img.h);
      float sigHalo[3] = {sigmaHaloPx, sigmaHaloPx, sigmaHaloPx};
      gaussianFilter(bright, blurred, sigHalo);
      parallelBlocks(img.h, [&](int y0, int y1) {
        const size_t rowElems = (size_t)img.w * 3;
        for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) img.px[i] += addHalo * blurred.px[i];
      });
    }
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

  // log10 -> DIR + curves_0 (fused pointwise SegB, beta.34). When DIR is
  // inactive or has no spatial inhibitor diffusion (diffPx == 0, e.g. Gold
  // 200), log10 + DIR + curves_0 are one per-pixel loop instead of four
  // full-image passes; every intermediate stays the same float it was when
  // stored to memory between passes, so results are identical. Packs with
  // spatial DIR diffusion keep the original multi-pass code below verbatim.
  {
    const bool dirActiveB = pack.f[23] > 0.5f;
    const float diffPxPre = dirActiveB ? pack.f[24] * prm.dirSpread / pixelSizeUm : 0.f;
    if (!dirActiveB || diffPxPre <= 0.f) {
      float dmaxFB[3] = {-1e30f, -1e30f, -1e30f};
      float MB[9] = {};
      if (dirActiveB) {
        int nfB = pack.nFilm();
        for (int i = 0; i < nfB; ++i)
          for (int c = 0; c < 3; ++c) dmaxFB[c] = std::max(dmaxFB[c], pack.filmCurves[(size_t)i * 4 + 1 + c]);
        const float dirAmtB = std::clamp(prm.dirAmount, 0.f, 1.f);
        for (int i = 0; i < 9; ++i) MB[i] = pack.f[14 + i] * dirAmtB;
      }
      const bool posB = pack.positive;
      parallelBlocks(img.h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y)
          for (int x = 0; x < img.w; ++x) {
            size_t i = ((size_t)y * img.w + x) * 3;
            float logF[3];
            for (int c = 0; c < 3; ++c) logF[c] = std::log10(std::max(img.px[i + c], 0.f) + 1e-10f);
            if (dirActiveB) {
              float sil[3];
              for (int c = 0; c < 3; ++c) {
                float dfin = curveInterp1(pack.filmCurves, &pack.filmTab, logF[c], c);
                sil[c] = posB ? (dmaxFB[c] - dfin) : dfin;
              }
              for (int m = 0; m < 3; ++m) {
                float s = 0.f;
                for (int k = 0; k < 3; ++k) s += sil[k] * MB[k * 3 + m];
                logF[m] -= s;
              }
            }
            for (int c = 0; c < 3; ++c) img.px[i + c] = curveInterp1(pack.filmCurves0, &pack.film0Tab, logF[c], c);
          }
      });
      stageMean("DIR curves0", img);
      progress(0.55f);
    } else {
  // log10 -> DIR + curves_0 (spatial-DIR path, original multi-pass)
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
    interpCurvesInPlace(dFinal, pack.filmCurves, nullptr, &pack.filmTab);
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
  interpCurvesInPlace(img, pack.filmCurves0, nullptr, &pack.film0Tab);
  stageMean("DIR curves0", img);
  progress(0.55f);
    }  // end spatial-DIR path
  }

  // Grain (density domain, in place)
  {
    // ISO grain factor (beta.37, grain specialist design): sensor noise is
    // already in the signal, so pack grain is scaled DOWN at high ISO instead
    // of stacked on top. f = clamp(1/sqrt(1+(σD/0.0151)^2), 0.30, 1) with
    // σD = 0.219·sqrt(varx)/0.18 from main-lens ISO72-calibrated G noise
    // (a=1.14, b=0.0381; varx=(a/959²)R²+(b/959)·0.18·R, R=iso/72), applied as
    // grainScale·f² (σ ∝ sqrt(grainScale)). ASSUMPTION (documented): shot var
    // ∝ ISO, read var ∝ ISO² — unvalidated above ISO 72, needs ISO bracket
    // captures. iso missing/0 => f=1 (today's behaviour everywhere).
    float grainScaleEff = prm.grainScale * isoGrainFactorSq(lin.iso, lin.noiseVarResidual);
    const auto tGr0 = std::chrono::steady_clock::now();
    applyGrain(img, pixelSizeUm, pack, pack.filmCurves, pack.filmLayers, pack.positive, grainScaleEff, prm.grainSize);
    msGrain = msSince(tGr0);
  }
  stageMean("grain", img);
  progress(0.65f);

  if (!pack.positive) {
    // Fused SegC (beta.34): LUT-B -> print exposure/filtration/preflash ->
    // paper curves -> LUT-C -> B/W correction -> veil in ONE per-pixel loop
    // (was 6 full-image passes). Every stage keeps its exact float ops in the
    // original order (pow/log10, tetra sampling, B/W clip math, veil add), so
    // results match the multi-pass version bit-for-bit modulo the paper table
    // (≤1 level class, self-checked at pack load). Halation/scanner spatial
    // stages remain outside, as before. (The beta.33 post-pack shadow mask
    // was stripped in beta.57's fidelity pass and is gone for good,
    // beta.63: our layer is RAW-domain only -- no post-pack colour touches
    // beyond reference stages: B/W correction (pack scalars), scanner veil,
    // scanner optics, gamut/CCTF output transform.)
    float loB[3] = {pack.f[2], pack.f[3], pack.f[4]};
    float hiB[3] = {pack.f[5], pack.f[6], pack.f[7]};
    float loC[3] = {pack.f[8], pack.f[9], pack.f[10]};
    float hiC[3] = {pack.f[11], pack.f[12], pack.f[13]};
    // Auto print exposure (spec §8.1, reference _compute_exposure_factor_midgray with
    // normalize+compensation): the baked per-EV factor table is keyed by the equivalent
    // CAMERA exposure compensation — here the capture wheel EV (prm.sceneEv), which is
    // already baked into the RAW. Keying at 0 (previous behaviour) left wheel exposure
    // uncompensated: +2 EV blew highlights pink past the paper shoulder and -1 EV
    // stayed crushed dark — a lab printer would have held print midgrey in both cases.
    // The +1.0 develop baseline and re-develop rescue EV are intentional lifts OUTSIDE
    // this compensation (they are not part of sceneEv), so they still brighten/darken.
    // Relative factor: LUT-B was baked WITH normalize factor_midgray(0) already
    // applied (lut_mode leaves normalize on), so the absolute pf would square
    // f0 (+0.09 EV constant error, audit beta.51). Relative pf(sceneEv)/pf(0)
    // restores reference semantics with existing packs (no rebake needed).
    const float pf0 = printFactorAt(pack, 0.f);
    float factor = prm.autoPrintExposure ? printFactorAt(pack, prm.sceneEv) / (pf0 > 0.f ? pf0 : 1.f) : 1.f;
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
    float gam[3] = {
        std::max(prm.printGamma * prm.printGammaR, 0.05f),
        std::max(prm.printGamma * prm.printGammaG, 0.05f),
        std::max(prm.printGamma * prm.printGammaB, 0.05f),
    };
    const bool gamIsOne = (gam[0] == 1.f && gam[1] == 1.f && gam[2] == 1.f);
    // B/W correction scalar (stock-constant m/q from bake; Y from linear ProPhoto):
    // reference black_white_xyz_correction clips clamp(m*Y+q,0,1) (spec §8.4); the
    // baked m/q maps paper white to ~0.89 linear leaving highlight headroom.
    const bool doBW = pack.f[72] > 0.5f && prm.bwCorrection;
    Mat3 pp2xyzBW = proPhotoToXyz();
    const float bwy0 = pp2xyzBW[1][0], bwy1 = pp2xyzBW[1][1], bwy2 = pp2xyzBW[1][2];
    const float bwM = pack.f[73], bwQ = pack.f[74];
    const float veil = prm.viewGlare;
    const bool doVeil = veil > 0.f;
    const int resBC = (int)pack.resBC;
    parallelBlocks(img.h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < img.w; ++x) {
          size_t i = ((size_t)y * img.w + x) * 3;
          float inB[3] = {img.px[i], img.px[i + 1], img.px[i + 2]};
          float coB[3];
          tetraSampleChannel(pack.lutB.data(), resBC,
                             (inB[0] - loB[0]) / (hiB[0] - loB[0]),
                             (inB[1] - loB[1]) / (hiB[1] - loB[1]),
                             (inB[2] - loB[2]) / (hiB[2] - loB[2]), coB);
          float densP[3];
          for (int c = 0; c < 3; ++c) {
            float raw = std::pow(10.f, coB[c]) * mul;
            if (c == 1) raw *= filtM;
            else if (c == 2) raw *= filtY;
            if (preAmt > 0.f) raw += preAmt * preTint[c];
            float lx = std::log10(std::max(raw, 0.f) + 1e-10f);
            densP[c] = curveInterp1(pack.paperCurves, gamIsOne ? &pack.paperTab : nullptr,
                                    gamIsOne ? lx : lx * gam[c], c);
          }
          float outPP[3];
          tetraSampleChannel(pack.lutC.data(), resBC,
                             (densP[0] - loC[0]) / (hiC[0] - loC[0]),
                             (densP[1] - loC[1]) / (hiC[1] - loC[1]),
                             (densP[2] - loC[2]) / (hiC[2] - loC[2]), outPP);
          if (doBW) {
            float Y = bwy0 * outPP[0] + bwy1 * outPP[1] + bwy2 * outPP[2];
            float scaled = bwM * Y + bwQ;
            float Yc = std::clamp(scaled, 0.f, 1.f);
            float sc = Yc / (Y + 1e-10f);
            if (Y <= 0.f) sc = 0.f;
            outPP[0] *= sc; outPP[1] *= sc; outPP[2] *= sc;
          }
          if (doVeil) { outPP[0] += veil; outPP[1] += veil; outPP[2] += veil; }
          img.px[i] = outPP[0]; img.px[i + 1] = outPP[1]; img.px[i + 2] = outPP[2];
        }
    });
  } else {
    float lo[3] = {pack.f[2], pack.f[3], pack.f[4]};
    float hi[3] = {pack.f[5], pack.f[6], pack.f[7]};
    sampleLut(img, pack.lutC, (int)pack.resBC, lo, hi);  // LUT-C' -> linear ProPhoto
    // Path-P B/W correction (audit defect 1): baked m/q (targets 1.0/0.0) were
    // never applied - slide whites sat at clear-film Y (~0.7) instead of the
    // baked anchor. Same Y-scalar mechanism as Path N.
    if (pack.f[72] > 0.5f && prm.bwCorrection) {
      Mat3 pp2xyzP = proPhotoToXyz();
      const float wy0 = pp2xyzP[1][0], wy1 = pp2xyzP[1][1], wy2 = pp2xyzP[1][2];
      const float m = pack.f[73], q = pack.f[74];
      parallelBlocks(img.h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y)
          for (int x = 0; x < img.w; ++x) {
            const size_t i = ((size_t)y * img.w + x) * 3;
            float Y = wy0 * img.px[i] + wy1 * img.px[i + 1] + wy2 * img.px[i + 2];
            float Yc = std::clamp(m * Y + q, 0.f, 1.f);
            float sc = Y <= 0.f ? 0.f : Yc / (Y + 1e-10f);
            img.px[i] *= sc; img.px[i + 1] *= sc; img.px[i + 2] *= sc;
          }
      });
    }
  }
  if (prm.engineMode == 2) {
    // Mode C scanner stage (test-newscan v2): LOCAL veiling flare like a
    // film scanner -- refl_c = refl_c*(1-f) + f*localMean_c, localMean =
    // gaussian(quarter-res) blur of the print at sigma 0.8% of long edge.
    // v1 global frame-mean flare faded all shadows to grey (owner
    // feedback; Raw1 p1 0.131 vs reference sample range max 0.081); local flare
    // lifts only shadows near brights -- deep shadows far from light keep
    // depth. f=0.04. Print reflectance domain, before scanner blur below.
    const float flare = 0.04f;
    const float flareSigPx = 0.008f * (float)std::max(img.w, img.h);
    if (img.w >= 64 && img.h >= 64 && flareSigPx > 0.2f) {
      const int sw = (img.w + 3) / 4, sh = (img.h + 3) / 4;
      Image3 smallF(sw, sh), blurF(sw, sh);
      parallelBlocks(sh, [&](int y0, int y1) {
        for (int sy = y0; sy < y1; ++sy) {
          const int by0 = sy * 4, by1 = std::min(img.h, by0 + 4);
          for (int sx = 0; sx < sw; ++sx) {
            const int bx0 = sx * 4, bx1 = std::min(img.w, bx0 + 4);
            float acc[3] = {0.f, 0.f, 0.f};
            for (int yy = by0; yy < by1; ++yy)
              for (int xx = bx0; xx < bx1; ++xx) {
                const size_t ii = ((size_t)yy * img.w + xx) * 3;
                acc[0] += img.px[ii]; acc[1] += img.px[ii + 1]; acc[2] += img.px[ii + 2];
              }
            const float inv = 1.f / (float)((by1 - by0) * (bx1 - bx0));
            const size_t oo = ((size_t)sy * sw + sx) * 3;
            smallF.px[oo] = acc[0] * inv; smallF.px[oo + 1] = acc[1] * inv; smallF.px[oo + 2] = acc[2] * inv;
          }
        }
      });
      float sigS[3] = {flareSigPx * 0.25f, flareSigPx * 0.25f, flareSigPx * 0.25f};
      gaussianFilter(smallF, blurF, sigS);
      parallelBlocks(img.h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
          const float gy = std::clamp((y + 0.5f) * 0.25f - 0.5f, 0.f, (float)(sh - 1));
          const int iy0 = (int)std::floor(gy);
          const int iy1 = std::min(iy0 + 1, sh - 1);
          const float fy = gy - (float)iy0;
          for (int x = 0; x < img.w; ++x) {
            const float gx = std::clamp((x + 0.5f) * 0.25f - 0.5f, 0.f, (float)(sw - 1));
            const int ix0 = (int)std::floor(gx);
            const int ix1 = std::min(ix0 + 1, sw - 1);
            const float fx = gx - (float)ix0;
            const size_t i00 = ((size_t)iy0 * sw + ix0) * 3, i10 = ((size_t)iy0 * sw + ix1) * 3;
            const size_t i01 = ((size_t)iy1 * sw + ix0) * 3, i11 = ((size_t)iy1 * sw + ix1) * 3;
            const size_t i = ((size_t)y * img.w + x) * 3;
            for (int c = 0; c < 3; ++c) {
              const float lm = (blurF.px[i00 + c] * (1 - fx) + blurF.px[i10 + c] * fx) * (1 - fy) +
                               (blurF.px[i01 + c] * (1 - fx) + blurF.px[i11 + c] * fx) * fy;
              img.px[i + c] = img.px[i + c] * (1.f - flare) + flare * lm;
            }
          }
        }
      });
    }
  }
  progress(0.80f);

  // Star filter / glints (deliberate camera-filter look; default 8-point):
  // applied to the finished linear ProPhoto image before veiling glare and the
  // scanner optics, so detection works on what the eye actually sees.
  // starWhiteScale follows the scene-HDR highlight shoulder (1.0 = the usual
  // 0.889 paper white), so glints still trigger after the HDR roll-off.
  (void)starWhiteScale;  // star filter removed (owner request, beta.31): glints no longer drawn
  stageMean("star filter", img);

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
  const auto tEnc0 = std::chrono::steady_clock::now();
  Mat3 toGamut = (prm.gamut == 1) ? proPhotoToP3() : proPhotoToSrgb();
  const int ow = img.w;
  const int oh = img.h;
  // Output written after the encode loop below: neutral compare keeps the
  // FCIMG1/RGB8 contract (Viewer decodes it directly); film develops are
  // final JPEG (libjpeg-turbo, q95) written straight to outPath.
  std::vector<uint8_t> bytes((size_t)ow * oh * 3);
  parallelBlocks(oh, [&](int y0, int y1) {
    // Per-channel decorrelated dither (beta.51 C4a): R keeps ign(x,y)
    // bit-exact; G transposed, B sheared (measured |r|<0.002 pairwise).
    auto encFloat = [](float lin) -> float {
      float c = std::max(lin, 0.f);
      return (c <= 0.0031308f) ? 12.92f * c : 1.055f * std::pow(c, 1.f / 2.4f) - 0.055f;
    };
    auto encCh = [&](float lin, float ign) -> uint8_t {
      float q = encFloat(lin) * 255.f + ign;
      int qi = (int)std::floor(q);
      return (uint8_t)std::clamp(qi, 0, 255);
    };
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < ow; ++x) {
        const size_t i = ((size_t)y * img.w + x) * 3;
        std::array<float, 3> in{img.px[i], img.px[i + 1], img.px[i + 2]};
        auto o = matVec(toGamut, in);
        // Hue-preserving soft gamut fit (restored beta.25 fix): blend toward
        // luminance just enough to fit [0,1] instead of clipping channels
        // independently (which rotates hue, typically to magenta).
        {
          const float mx = std::max({o[0], o[1], o[2]});
          const float mn = std::min({o[0], o[1], o[2]});
          if (mx > 1.f || mn < 0.f) {
            const float yy = 0.2126f * o[0] + 0.7152f * o[1] + 0.0722f * o[2];
            float t = 1.f;
            if (mx > 1.f) t = std::min(t, (1.f - yy) / std::max(mx - yy, 1e-6f));
            if (mn < 0.f) t = std::min(t, yy / std::max(yy - mn, 1e-6f));
            t = std::clamp(t, 0.f, 1.f);
            if (t < 1.f) for (float& v : o) v = yy + (v - yy) * t;
          }
        }
        const size_t o3 = ((size_t)y * ow + x) * 3;
        const float ignR = ignDither(x, y);
        const float ignG = ignDither(y, x);            // transposed: decorrelated vs R (|r|~0.001 measured)
        const float ignB = ignDither(2 * x + y, x + 2 * y);  // sheared: decorrelated vs R and G
        bytes[o3] = encCh(o[0], ignR);
        bytes[o3 + 1] = encCh(o[1], ignG);
        bytes[o3 + 2] = encCh(o[2], ignB);
      }
  });
  if (!neutral) {
    tjhandle tjh = tjInitCompress();
    if (!tjh) return -5;
    unsigned char* jpgBuf = nullptr;
    unsigned long jpgSize = 0;
    const int tjRc = tjCompress2(tjh, bytes.data(), ow, ow * 3, oh, TJPF_RGB,
                                 &jpgBuf, &jpgSize, TJSAMP_444, 95, 0);
    tjDestroy(tjh);
    if (tjRc != 0 || !jpgBuf) { if (jpgBuf) tjFree(jpgBuf); return -5; }
    std::ofstream out(outPath, std::ios::binary);
    if (!out) { tjFree(jpgBuf); return -5; }
    out.write((const char*)jpgBuf, (std::streamsize)jpgSize);
    tjFree(jpgBuf);
    if (!out) return -5;
    out.flush();
    if (!out) return -5;
  } else {
    std::ofstream out(outPath, std::ios::binary);
    if (!out) return -5;
    out.write("FCIMG1", 6);
    uint32_t wh[2] = {(uint32_t)ow, (uint32_t)oh};
    out.write((const char*)wh, sizeof(wh));
    out.write((const char*)bytes.data(), (std::streamsize)bytes.size());
    if (!out) return -5;
    out.flush();
    if (!out) return -5;
  }
  msEncode = msSince(tEnc0);
  {
    const double msTotal = msSince(tDev0);
    char tbuf[320];
    std::snprintf(tbuf, sizeof(tbuf),
                  "\"total\":%.1f,\"pack\":%.1f,\"decode\":%.1f,\"hdr\":%.1f,\"halation\":%.1f,\"grain\":%.1f,\"encode\":%.1f,\"modeB\":%.1f",
                  msTotal, msPack, msDecode, msHdr, msHalation, msGrain, msEncode, msModeB);
    std::fprintf(stderr, "[fc] develop_ms {%s}\n", tbuf);
    if (!lin.debugJson.empty()) {
      std::string dj = lin.debugJson;
      if (!dj.empty() && dj.back() == '}') dj.pop_back();
      dj += ",\"developMs\":{";
      dj += tbuf;
      dj += "}}";
      std::ofstream dbg2(outPath + ".debug.json");
      dbg2 << dj;
    }
  }
  progress(1.0f);
  return 0;
}

}  // namespace fc
