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

// Star filter / glints (deliberate camera-filter look, enabled on normal shots):
// cross-screen diffraction on bright, isolated point glints, modelled on a real
// sunset-on-water reference: a white-warm core wrapped in a soft amber bloom
// plus thin irregular orange diffraction spikes. Runs on the finished print /
// slide image (linear ProPhoto after LUT-C / LUT-C' and B/W correction, before
// veiling glare and scanner optics), so what triggers matches what the eye sees
// and behaves the same across film stocks.
// Selectivity (why ordinary highlights do not get stars):
//  - Peak must be near the effective print white (luminance >= 0.80 linear at
//    the usual 0.889 paper white; scaled by whiteScale when the scene HDR
//    balance has rolled the highlight shoulder lower) - dim speculars and
//    mid-bright chrome reflections are ignored.
//  - Point-blob test: Hessian of the smoothed luminance must be concave in both
//    principal directions (round glint). Long chrome slats, rails and lines of
//    reflections are ridges (concave across only) and are rejected.
//  - Isolation test: the annulus 2.5-7.5 px (at 2000 px long edge) around the
//    peak must be dark (median <= 0.22 of peak, 75th percentile <= 0.45).
//  - Compactness test: the >= 50%-of-peak connected component around the peak
//    must be small and not elongated.
// Natural variation: every glint gets its own bloom radius/gain, star rotation
// (+-8 deg), ray-length scale, and per-ray deterministic length, weight,
// jitter and dropout, so neighbouring glints differ in size and reach.
// Types: 1 = 4-point cross, 2 = 6-point star, 3 = 8-point star (default).
void applyStarFilter(Image3& img, int type, float whiteScale = 1.0f) {
  if (type < 1 || type > 3 || img.w < 16 || img.h < 16) return;
  whiteScale = std::clamp(whiteScale, 0.50f, 1.0f);
  const int w = img.w, h = img.h;
  const int maxDim = std::max(w, h);
  const size_t npix = (size_t)w * h;

  const float kPeakMin = 0.88f * whiteScale;
  constexpr float kRelMedMax = 0.17f;
  constexpr float kRel75Max = 0.36f;
  constexpr float kBlobMin = 0.25f;
  constexpr float kElongMax = 2.0f;
  constexpr int kMaxSources = 48;
  constexpr int kBlockCap = 128;
  constexpr float kGlowGain = 0.85f;
  const float sPx = (float)maxDim / 2000.f;
  const float kAmberR = 1.0f, kAmberG = 0.22f, kAmberB = 0.02f;

  auto smoothstep = [](float a, float b, float v) {
    const float t = std::clamp((v - a) / (b - a), 0.f, 1.f);
    return t * t * (3.f - 2.f * t);
  };
  auto hash01 = [](uint32_t h) {
    h ^= h >> 16; h *= 0x7feb352dU; h ^= h >> 15; h *= 0x846ca68bU; h ^= h >> 16;
    return (float)(h & 0x00FFFFFFu) * (1.f / 16777216.f);
  };

  // Luminance proxy in linear ProPhoto (sums to 1 on neutral white).
  std::vector<float> lum(npix);
  parallelBlocks(h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y) {
      const size_t row = (size_t)y * w;
      for (int x = 0; x < w; ++x) {
        const size_t i = (row + x) * 3;
        lum[row + x] = 0.288f * img.px[i] + 0.712f * img.px[i + 1] + 0.0001f * img.px[i + 2];
      }
    }
  });

  // Gaussian-smoothed luminance for the blob (Hessian) test.
  const float sigmaH = std::clamp(1.6f * sPx, 1.5f, 4.0f);
  const int kr = (int)std::ceil(2.5f * sigmaH);
  std::vector<float> gk((size_t)(2 * kr + 1));
  {
    float sum = 0.f;
    for (int k = -kr; k <= kr; ++k) {
      const float v = std::exp(-0.5f * (float)(k * k) / (sigmaH * sigmaH));
      gk[(size_t)(k + kr)] = v;
      sum += v;
    }
    for (float& v : gk) v /= sum;
  }
  std::vector<float> tmpL(npix), lumS(npix);
  parallelBlocks(h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y) {
      const float* src = lum.data() + (size_t)y * w;
      float* dst = tmpL.data() + (size_t)y * w;
      for (int x = 0; x < w; ++x) {
        float acc = 0.f;
        for (int k = -kr; k <= kr; ++k) {
          int xx = x + k;
          if (xx < 0) xx = 0; else if (xx >= w) xx = w - 1;
          acc += gk[(size_t)(k + kr)] * src[xx];
        }
        dst[x] = acc;
      }
    }
  });
  parallelBlocks(h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y) {
      float* dst = lumS.data() + (size_t)y * w;
      for (int x = 0; x < w; ++x) {
        float acc = 0.f;
        for (int k = -kr; k <= kr; ++k) {
          int yy = y + k;
          if (yy < 0) yy = 0; else if (yy >= h) yy = h - 1;
          acc += gk[(size_t)(k + kr)] * tmpL[(size_t)yy * w + x];
        }
        dst[x] = acc;
      }
    }
  });
  std::vector<float>().swap(tmpL);  // release horizontal scratch before scanning

  const int R1 = std::max(2, (int)std::lround(2.5f * sPx));
  const int R2 = std::max(5, (int)std::lround(7.5f * sPx));
  const int Rc = std::max(6, (int)std::lround(8.0f * sPx));
  const int areaMax = std::max(20, (int)std::lround(80.f * sPx * sPx));

  // Annulus offsets and the 5x5 local-max offsets, precomputed once.
  std::vector<int> annDx, annDy;
  for (int dy = -R2; dy <= R2; ++dy)
    for (int dx = -R2; dx <= R2; ++dx) {
      const int d2 = dx * dx + dy * dy;
      if (d2 >= R1 * R1 && d2 <= R2 * R2) { annDx.push_back(dx); annDy.push_back(dy); }
    }

  struct Source {
    float x, y, r, g, b, amp, bright;
    uint32_t seed;
  };
  struct TopSources {
    std::vector<Source> v;
    float minAmp = -1.f;
    size_t minIdx = 0;
    int cap = 128;
    void offer(const Source& src) {
      if ((int)v.size() < cap) {
        v.push_back(src);
        if ((int)v.size() == cap) {
          minIdx = 0; minAmp = v[0].amp;
          for (size_t i = 1; i < v.size(); ++i)
            if (v[i].amp < minAmp) { minAmp = v[i].amp; minIdx = i; }
        }
        return;
      }
      if (!(src.amp > minAmp)) return;
      v[minIdx] = src;
      minIdx = 0; minAmp = v[0].amp;
      for (size_t i = 1; i < v.size(); ++i)
        if (v[i].amp < minAmp) { minAmp = v[i].amp; minIdx = i; }
    }
  };

  std::vector<Source> pool;
  std::mutex poolMx;
  const int scanY0 = R2 + 2;
  const int scanY1 = h - R2 - 2;
  const int scanX0 = R2 + 2;
  const int scanX1 = w - R2 - 2;
  if (scanY1 > scanY0 && scanX1 > scanX0) {
    parallelBlocks(h, [&](int y0, int y1) {
      const int ya = std::max(y0, scanY0);
      const int yb = std::min(y1, scanY1);
      if (yb <= ya) return;
      TopSources top;
      top.cap = kBlockCap;
      std::vector<float> annVals;
      annVals.reserve(annDx.size());
      const int winN = 2 * Rc + 1;
      std::vector<uint8_t> vis((size_t)winN * winN);
      std::vector<int> stack;
      stack.reserve((size_t)winN * winN);

      for (int y = ya; y < yb; ++y) {
        for (int x = scanX0; x < scanX1; ++x) {
          const size_t ci = (size_t)y * w + x;
          const float p = lum[ci];
          if (!std::isfinite(p) || p < kPeakMin) continue;
          // ---- point-blob test (Hessian of smoothed luminance) ----
          const float lsC = lumS[ci];
          const float lxx = lumS[ci + 1] + lumS[ci - 1] - 2.f * lsC;
          const float lyy = lumS[ci + w] + lumS[ci - w] - 2.f * lsC;
          const float lxy = 0.25f * (lumS[ci + w + 1] - lumS[ci + w - 1] -
                                     lumS[ci - w + 1] + lumS[ci - w - 1]);
          const float trh = lxx + lyy;
          const float deth = lxx * lyy - lxy * lxy;
          const float disch = std::sqrt(std::max(0.25f * trh * trh - deth, 0.f));
          const float eHi = 0.5f * trh + disch;  // less negative eigenvalue
          const float eLo = 0.5f * trh - disch;  // more negative eigenvalue
          if (!(eHi < 0.f) || !(eLo < 0.f)) continue;
          const float blobRatio = eHi / eLo;     // 1 = round, ~0 = thin line
          if (blobRatio < kBlobMin) continue;
          // ---- strict local maximum (5x5) with plateau tie-break ----
          bool isMax = true, tieSkip = false;
          float nbSum = 0.f;
          int nbCount = 0;
          for (int dy = -2; dy <= 2 && isMax; ++dy) {
            const int yy = y + dy;
            if (yy < 0 || yy >= h) continue;
            const float* row = lum.data() + (size_t)yy * w;
            for (int dx = -2; dx <= 2; ++dx) {
              if (dx == 0 && dy == 0) continue;
              const int xx = x + dx;
              if (xx < 0 || xx >= w) continue;
              const float n = row[xx];
              if (!std::isfinite(n)) continue;
              if (n > p) { isMax = false; break; }
              if (n == p && ((size_t)yy * w + xx) < ci) tieSkip = true;
              nbSum += n;
              ++nbCount;
            }
          }
          if (!isMax || tieSkip || nbCount == 0) continue;
          const float nbMean = nbSum / (float)nbCount;
          // ---- isolation test: dark annulus around the glint ----
          annVals.clear();
          for (size_t k = 0; k < annDx.size(); ++k)
            annVals.push_back(lum[(size_t)(y + annDy[k]) * w + (x + annDx[k])]);
          if (annVals.empty()) continue;
          std::sort(annVals.begin(), annVals.end());
          const float med = annVals[annVals.size() / 2];
          const float p75 = annVals[(annVals.size() * 3) / 4];
          if (med > kRelMedMax * p || p75 > kRel75Max * p) continue;
          // ---- compactness test: >= 50% component around the peak ----
          const float halfP = 0.5f * p;
          const int wx0 = std::max(0, x - Rc);
          const int wy0 = std::max(0, y - Rc);
          const int wx1 = std::min(w - 1, x + Rc);
          const int wy1 = std::min(h - 1, y + Rc);
          const int ww = wx1 - wx0 + 1;
          const int wh = wy1 - wy0 + 1;
          std::fill(vis.begin(), vis.end(), (uint8_t)0);
          stack.clear();
          // Window-local indices keep bounds simple.
          auto cell = [&](int lx, int ly) -> int { return ly * ww + lx; };
          stack.push_back(cell(x - wx0, y - wy0));
          vis[stack.back()] = 1;
          int area = 0, minx = x, maxx = x, miny = y, maxy = y;
          bool tooBig = false;
          while (!stack.empty()) {
            const int id = stack.back();
            stack.pop_back();
            const int lx = id % ww, ly = id / ww;
            const int gx = wx0 + lx, gy = wy0 + ly;
            ++area;
            if (gx < minx) minx = gx; if (gx > maxx) maxx = gx;
            if (gy < miny) miny = gy; if (gy > maxy) maxy = gy;
            if (area > areaMax) { tooBig = true; break; }
            const int nxs[4] = {lx - 1, lx + 1, lx, lx};
            const int nys[4] = {ly, ly, ly - 1, ly + 1};
            for (int dir = 0; dir < 4; ++dir) {
              const int nx = nxs[dir], ny = nys[dir];
              if (nx < 0 || ny < 0 || nx >= ww || ny >= wh) continue;
              const int nid = cell(nx, ny);
              if (vis[nid]) continue;
              vis[nid] = 1;
              if (lum[(size_t)(wy0 + ny) * w + (wx0 + nx)] >= halfP) stack.push_back(nid);
            }
          }
          if (tooBig) continue;
          if (area <= 0 || area > areaMax) continue;
          const int bw = maxx - minx + 1, bh = maxy - miny + 1;
          if ((float)std::max(bw, bh) / (float)std::max(1, std::min(bw, bh)) > kElongMax) continue;
          // ---- intensity weighting ----
          const float bright = std::clamp((p - 0.70f * whiteScale) / (0.30f * whiteScale), 0.f, 1.f);
          const float amp = 0.35f + 0.65f * std::sqrt(bright);
          if (!(amp > 0.05f)) continue;
          // Intensity-weighted centroid of the local glint above background.
          float cwx = 0.f, cwy = 0.f, cwSum = 0.f;
          for (int dy = -2; dy <= 2; ++dy) {
            const int yy = y + dy;
            if (yy < 0 || yy >= h) continue;
            for (int dx = -2; dx <= 2; ++dx) {
              const int xx = x + dx;
              if (xx < 0 || xx >= w) continue;
              const float v = lum[(size_t)yy * w + xx] - nbMean;
              if (v > 0.f && std::isfinite(v)) {
                const float wgt = v * v;
                cwx += (float)xx * wgt; cwy += (float)yy * wgt; cwSum += wgt;
              }
            }
          }
          const float sx = cwSum > 0.f ? cwx / cwSum : (float)x;
          const float sy = cwSum > 0.f ? cwy / cwSum : (float)y;
          // Warm glow colour from the highlight's chroma pushed toward amber.
          const size_t i = ci * 3;
          const float cmax = std::max({img.px[i], img.px[i + 1], img.px[i + 2], 1e-6f});
          float cr = std::pow(std::max(img.px[i] / cmax, 0.f), 1.8f);
          float cg = std::pow(std::max(img.px[i + 1] / cmax, 0.f), 1.8f);
          float cb = std::pow(std::max(img.px[i + 2] / cmax, 0.f), 1.8f);
          const float csmax = std::max({cr, cg, cb, 1e-6f});
          cr /= csmax; cg /= csmax; cb /= csmax;
          float orr = 0.10f * cr + 0.90f * kAmberR;
          float og = 0.10f * cg + 0.90f * kAmberG;
          float ob = 0.10f * cb + 0.90f * kAmberB;
          const float omax = std::max({orr, og, ob, 1e-6f});
          top.offer(Source{
              sx, sy, orr / omax, og / omax, ob / omax,
              amp, amp,
              (uint32_t)(ci * 2654435761u + 0x9e3779b9u)});
        }
      }
      if (!top.v.empty()) {
        std::lock_guard<std::mutex> lk(poolMx);
        pool.insert(pool.end(), top.v.begin(), top.v.end());
      }
    });
  }
  if (pool.empty()) return;
  std::sort(pool.begin(), pool.end(), [](const Source& a, const Source& b) {
    return a.amp > b.amp;
  });
  std::vector<Source> chosen;
  chosen.reserve(kMaxSources);
  const float supp = std::max(4.0f, 0.006f * (float)maxDim);
  const float supp2 = supp * supp;
  for (const Source& src : pool) {
    bool near = false;
    for (const Source& c : chosen) {
      const float dx = src.x - c.x, dy = src.y - c.y;
      if (dx * dx + dy * dy < supp2) { near = true; break; }
    }
    if (near) continue;
    chosen.push_back(src);
    if ((int)chosen.size() >= kMaxSources) break;
  }

  // ---- Bloom: two-scale additive halo, smooth taper, per-source radius/gain ----
  const float sig1 = 0.0012f * (float)maxDim;
  const float sig2 = 0.0025f * (float)maxDim;
  for (const Source& src : chosen) {
    const float hSize = hash01(src.seed ^ 0x27d4eb2fu);
    const float hGain = hash01(src.seed ^ 0x165667b1u);
    const float bs = 0.78f + 0.50f * hSize;                // 0.78..1.28 radius
    const float gs = kGlowGain * src.amp * (0.82f + 0.36f * hGain);
    if (!(gs > 0.f)) continue;
    const float inv1 = 1.f / (sig1 * bs), inv2 = 1.f / (sig2 * bs);
    const float rmaxS = 2.7f * sig2 * bs;
    const int radS = (int)std::ceil(rmaxS);
    const float gr = gs * src.r, gg = gs * src.g, gb = gs * src.b;
    const int x0 = std::max(0, (int)std::floor(src.x) - radS);
    const int x1 = std::min(w - 1, (int)std::ceil(src.x) + radS);
    const int y0 = std::max(0, (int)std::floor(src.y) - radS);
    const int y1 = std::min(h - 1, (int)std::ceil(src.y) + radS);
    for (int y = y0; y <= y1; ++y) {
      const float dy = (float)y - src.y;
      for (int x = x0; x <= x1; ++x) {
        const float dx = (float)x - src.x;
        const float rr = std::sqrt(dx * dx + dy * dy);
        if (rr >= rmaxS) continue;
        const float taper = 1.f - smoothstep(0.65f * rmaxS, rmaxS, rr);
        const float k = (0.55f * std::exp(-rr * inv1) + 0.45f * std::exp(-rr * inv2)) * taper;
        if (k <= 1e-5f) continue;
        const size_t i = ((size_t)y * w + x) * 3;
        img.px[i] += gr * k;
        img.px[i + 1] += gg * k;
        img.px[i + 2] += gb * k;
      }
    }
  }

  // ---- Thin diffraction spikes: short-to-long, thin, tapered, orange ----
  const float L = std::clamp(0.018f * (float)maxDim, 18.f, 44.f);
  const float widthScale = std::clamp((float)maxDim / 2000.f, 0.7f, 2.2f);
  const float tapOff = 0.58f * widthScale;
  static const float kTapW[3] = {0.20f, 0.60f, 0.20f};
  constexpr float kStep = 0.5f;
  const float c0 = 0.0045f * (float)maxDim;
  constexpr float kDropout = 0.08f;
  constexpr float kPi = 3.14159265358979323846f;
  constexpr float kDegToRad = kPi / 180.f;
  float baseAng[8];
  int nRays = 0;
  if (type == 1) {
    nRays = 4;
    for (int k = 0; k < nRays; ++k) baseAng[k] = (float)k * (kPi * 0.5f);
  } else if (type == 2) {
    nRays = 6;
    for (int k = 0; k < nRays; ++k) baseAng[k] = (kPi * 0.5f) + (float)k * (kPi / 3.f);
  } else {
    nRays = 8;
    for (int k = 0; k < nRays; ++k) baseAng[k] = (float)k * (kPi * 0.25f);
  }

  auto deposit = [&](float sx, float sy, float val, const Source& src) {
    if (sx < 0.f || sy < 0.f || sx > (float)(w - 1) || sy > (float)(h - 1)) return;
    const int x0 = (int)std::floor(sx), y0 = (int)std::floor(sy);
    const int x1 = std::min(x0 + 1, w - 1), y1 = std::min(y0 + 1, h - 1);
    const float fx = sx - (float)x0, fy = sy - (float)y0;
    const float w00 = (1.f - fx) * (1.f - fy), w10 = fx * (1.f - fy);
    const float w01 = (1.f - fx) * fy, w11 = fx * fy;
    const float rr = src.r, rg = src.g * 0.86f, rb = src.b * 0.78f;
    auto add = [&](int x, int y, float wgt) {
      const float v = val * wgt;
      const size_t i = ((size_t)y * w + x) * 3;
      img.px[i] += v * rr;
      img.px[i + 1] += v * rg;
      img.px[i + 2] += v * rb;
    };
    if (w00 > 0.f) add(x0, y0, w00);
    if (w10 > 0.f) add(x1, y0, w10);
    if (w01 > 0.f) add(x0, y1, w01);
    if (w11 > 0.f) add(x1, y1, w11);
  };

  for (const Source& src : chosen) {
    const float rot = (hash01(src.seed ^ 0x85ebca6bu) - 0.5f) * 16.f * kDegToRad;
    const float rayScale = 0.72f + 0.58f * hash01(src.seed ^ 0xd3a2646cu);
    for (int k = 0; k < nRays; ++k) {
      const uint32_t hb = src.seed + (uint32_t)k * 0x9e3779b9u;
      const float hLen = hash01(hb ^ 0x1b873593u);
      const float hAmp = hash01(hb ^ 0xcc9e2d51u);
      const float hDrop = hash01(hb ^ 0x7feb352du);
      const float hJit = hash01(hb ^ 0x846ca68bu);
      if (hDrop < kDropout) continue;
      const float ang = baseAng[k] + rot + (-3.5f + 7.0f * hJit) * kDegToRad;
      const float dx = std::cos(ang), dy = std::sin(ang);
      const float px = -dy, py = dx;
      const float rayLen = std::max(6.f, L * rayScale *
          (0.10f + 0.90f * std::pow(hLen, 1.6f)) * (0.62f + 0.50f * src.bright));
      const float rayAmp = src.amp * (0.30f + 0.70f * hAmp);
      for (float t = 1.5f; t < rayLen; t += kStep) {
        const float u = t / rayLen;
        const float f = rayAmp * (0.90f * std::pow(1.f - u, 1.5f) + 0.80f * std::exp(-t / c0));
        if (f <= 1e-6f) continue;
        const float bx = src.x + dx * t, by = src.y + dy * t;
        for (int tap = 0; tap < 3; ++tap) {
          const float off = ((float)tap - 1.f) * tapOff;
          deposit(bx + px * off, by + py * off, f * kTapW[tap], src);
        }
      }
    }
  }
  // Clamp so additive bloom/spikes cannot blow past paper white into a flat
  // white plateau.
  parallelBlocks(img.h, [&](int y0, int y1) {
    const size_t rowElems = (size_t)img.w * 3;
    for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i)
      img.px[i] = std::clamp(img.px[i], 0.f, 1.f);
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
  for (int c = 0; c < 3; ++c) sigmaH[c] = std::min(sigmaH[c], 6.0f);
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
// (median -> 0.18 linear; the earlier 0.22 target lifted shadows too hard and
// amplified chroma noise on small sensors). Highlight anchors follow THIS STOCK'S OWN paper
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
// looked artificial/flat). Only the deep toe is opened mildly (p5 x0.95,
// p2 x1.00) and the shoulder above p90 is mapped onto the per-stock bright
// anchors below. Lift is capped at +1.5 EV and reduced up to 60% on low-key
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

SceneHdrCalib buildSceneHdrCalib(const Pack& pack, float dirAmount, float filmEv, float sceneEv) {
  SceneHdrCalib c;
  constexpr int N = 1024;
  Image3 ramp(N, 1);
  c.x.resize(N);
  c.y.resize(N);
  for (int i = 0; i < N; ++i) {
    const double ls = -14.0 + 17.0 * (double)i / (double)(N - 1);
    c.x[i] = ls;
    const float v = (float)std::exp2(ls) * std::pow(2.f, filmEv);  // actual runtime filmEv (calib must match develop)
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
    float dmaxF[3] = {-1e30f, -1e30f, -1e30f};
    if (pack.positive) {
      const int nf = pack.nFilm();
      for (int i = 0; i < nf; ++i)
        for (int c = 0; c < 3; ++c) dmaxF[c] = std::max(dmaxF[c], pack.filmCurves[(size_t)i * 4 + 1 + c]);
    }
    for (int i = 0; i < N; ++i) {
      const size_t j = (size_t)i * 3;
      float sil[3];
      for (int c = 0; c < 3; ++c) {
        const float d = dFinal.px[j + c];
        sil[c] = pack.positive ? (dmaxF[c] - d) : d;  // runtime positive DIR sign (engine.cpp DIR ctx)
      }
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
  if (pack.positive) {
    // Path P ramp mirrors runtime: filmCurves0 -> LUT-C' (loadF16 puts lut_cp
    // in lutC for positives; lutB/paperCurves are absent and must not be read).
    // Runtime Path P axes are f[2..7] (LUT-C' density range), NOT f[8..13].
    float loCp[3] = {pack.f[2], pack.f[3], pack.f[4]};
    float hiCp[3] = {pack.f[5], pack.f[6], pack.f[7]};
    sampleLut(ramp, pack.lutC, (int)pack.resBC, loCp, hiCp);
  } else {
  sampleLut(ramp, pack.lutB, (int)pack.resBC, loB, hiB);
  const float mul = printFactorAt(pack, sceneEv);  // same wheel-EV key as runtime print stage
  for (float& v : ramp.px) {
    const float raw = std::pow(10.f, v) * mul;
    v = std::log10(std::max(raw, 0.f) + 1e-10f);
  }
  interpCurvesInPlace(ramp, pack.paperCurves);
  float loC[3] = {pack.f[8], pack.f[9], pack.f[10]};
  float hiC[3] = {pack.f[11], pack.f[12], pack.f[13]};
  sampleLut(ramp, pack.lutC, (int)pack.resBC, loC, hiC);
  }
  Mat3 pp2xyz = proPhotoToXyz();
  const float wy0 = pp2xyz[1][0], wy1 = pp2xyz[1][1], wy2 = pp2xyz[1][2];
  for (int i = 0; i < N; ++i) {
    double Y = wy0 * ramp.px[3 * i] + wy1 * ramp.px[3 * i + 1] + wy2 * ramp.px[3 * i + 2];
    if (pack.f[72] > 0.5f) Y = std::clamp(pack.f[73] * (float)Y + pack.f[74], 0.f, 1.f);
    c.y[i] = Y;
  }
  c.s50 = std::exp2(c.sceneForY(0.18));
  // Per-stock shoulder anchors (stops below this pack's own paper white),
  // clamped to a usable band. Real Kodak print scans sit at 0.93-1.0 encoded
  // on p98 and 0.74-0.91 on p95, so the p98 anchor stays 0.75 stops below
  // this stock's own paper white (not half a stop, which pinned p98 at paper
  // white and flattened everything above p90 into a white plateau) and p99.5
  // 0.35 stops below it, leaving the top ~1% as a white-hot glint tail.
  c.whiteY = c.y.back();
  const double sWhite = std::exp2(c.sceneForY(c.whiteY * 0.999));
  auto band = [&](double stops, double lo, double hi) {
    return std::clamp(c.yAt(std::log2(sWhite) - stops), lo, hi);
  };
  const double y98 = band(0.75, std::min(0.76, c.whiteY * 0.85), std::min(0.86, c.whiteY * 0.97));
  const double y995 = std::min(std::max(band(0.35, std::min(0.83, c.whiteY * 0.92), std::min(0.90, c.whiteY * 0.99)), y98 + 0.01), c.whiteY * 0.999);
  c.s98 = std::exp2(c.sceneForY(y98));
  c.s995 = std::exp2(c.sceneForY(y995));
  c.stail = std::exp2(c.sceneForY(c.whiteY));  // glints keep a white-hot core
  c.ok = std::isfinite(c.s50) && std::isfinite(c.s98) && c.s50 > 0.0 && c.s98 > c.s50 && c.stail > c.s98;
  return c;
}

float applySceneHdrBalance(Image3& img, const Pack& pack, float dirAmount, float filmEv, float sceneEv, bool slideMode = false) {
  if (img.w < 8 || img.h < 8) return 1.0f;
  const SceneHdrCalib calib = buildSceneHdrCalib(pack, dirAmount, filmEv, sceneEv);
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
  // Shadow chroma denoise (user feedback: lifted asphalt showed colour noise /
  // hot pixels). Runs on EVERY auto negative develop, before the tone curve,
  // so shadow noise is not amplified. It blurs ONLY the chroma channels in
  // deep shadow (w -> 1 below 0.20*median, -> 0 above 0.75*median); luminance
  // is reconstructed exactly, so depth, texture and the pack's grain are
  // untouched. Tone placement is unchanged by this (statistics are taken on
  // the original scene).
  {
    const int maxDim = std::max(img.w, img.h);
    const float sig = std::max(0.6f, 1.4f * (float)maxDim / 2000.f);
    Image3 blurred(img.w, img.h);
    float sig3[3] = {sig, sig, sig};
    gaussianFilter(img, blurred, sig3);
    const float lo = (float)(v50 * 0.20), hi = (float)(v50 * 0.75);
    parallelBlocks(img.h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y) {
        for (int x = 0; x < img.w; ++x) {
          const size_t i = ((size_t)y * img.w + x) * 3;
          const float Y = 0.288f * img.px[i] + 0.712f * img.px[i + 1] + 0.0001f * img.px[i + 2];
          const float bY = 0.288f * blurred.px[i] + 0.712f * blurred.px[i + 1] + 0.0001f * blurred.px[i + 2];
          const float t = std::clamp((Y - lo) / std::max(hi - lo, 1e-9f), 0.f, 1.f);
          const float w = 1.f - t * t * (3.f - 2.f * t);
          for (int c = 0; c < 3; ++c) {
            const float origC = img.px[i + c] - Y;
            const float blurC = blurred.px[i + c] - bY;
            img.px[i + c] = Y + origC * (1.f - w) + blurC * w;
          }
        }
      }
    });
  }
  // Low-key is judged in SCENE terms relative to this pack's own anchor:
  // needing more than ~4 EV of lift to reach S50 means a genuinely dark
  // frame (night), whatever the pack. (The old un-HDR-print test misjudged
  // slow/dark-printing stocks — C200, X-Tra, Vision3 — as night in daylight
  // and cut their lift by up to 60%.)
  const double lowkey = std::clamp((std::log2(calib.s50 / 16.0) - std::log2(std::max(v50, 1e-9))) / 2.0, 0.0, 1.0);
  double g = 0.0;
  if (liftNeed > 0.0) {
    g = std::min(liftNeed, 2.6) * (1.0 - 0.6 * lowkey) * sstep(0.0, 0.15, liftNeed);
  } else if (liftNeed < -0.30) {
    g = std::max(liftNeed, -1.0) * 0.45 * sstep(0.30, 0.70, -liftNeed);
  }
  const double y50t = kx[5] + g;
  const double cap98 = std::max(std::log2(calib.s98), y50t + 0.10);
  const double hiSlope = std::clamp((cap98 - y50t) / std::max(kx[8] - kx[5], 0.6), 0.22, 1.0);
  // Identity only when the mid-tones are already placed AND the highlights do
  // not overshoot the roll-off anchor. Highlight compression applies whenever
  // p98 overshoots, even for zero/negative mid-tone trim (Portra 400/160,
  // Ultramax otherwise kept a clipped 0.95-encoded plateau).
  if (std::fabs(g) < 0.02 && hiSlope > 0.995) return 1.0f;
  // Depth-first curve: keep mid-tones at slope 1.0 (depth preserved) and only
  // open the deep toe when lifting; steepening the toe on every frame (the
  // beta.19 regression) brightened shadows and lower mid-tones.
  if (slideMode) {
    // Slides: uniform placement shift only (median -> S50). Highlights keep
    // slope 1.0 into the LUT-C' top and clip honestly — no shoulder anchors.
    for (int k = 0; k < 10; ++k) ky[k] = kx[k] + g;
  } else if (g > 0.0) {
    ky[3] = kx[3] + g;
    ky[2] = ky[3] + 0.95 * (kx[2] - kx[3]);
    ky[1] = ky[3] + 1.00 * (kx[1] - kx[3]);
    ky[0] = ky[3] + 1.05 * (kx[0] - kx[3]);
  } else {
    for (int k = 0; k <= 3; ++k) ky[k] = kx[k] + g;
  }
  ky[4] = kx[4] + g;
  ky[5] = y50t;
  ky[6] = kx[6] + g;
  ky[7] = kx[7] + g;
  const double S98 = std::log2(calib.s98), S995 = std::log2(calib.s995), Stail = std::log2(calib.stail);
  if (!slideMode) {
    // Overshoot-only anchors (beta.27 P0-1): move p98/p99.5 UP to the shoulder
    // anchors only when the shifted scene quantile overshoots them. The old
    // unconditional pin (ky=S98/S995) stretched the p90->p98 run whenever the
    // scene was already below the anchor, manufacturing the 0.93-encoded
    // plateau; per-anchor min keeps the scene's own spacing below the anchors.
    ky[8] = std::min(kx[8] + g, S98);
    ky[9] = std::min(kx[9] + g, S995);
    ky[6] = std::min(ky[6], S98 - 0.45);
    ky[7] = std::min(ky[7], S98 - 0.30);
  }
  for (int k = 1; k < 10; ++k) {
    if (kx[k] <= kx[k - 1] + 0.02) kx[k] = kx[k - 1] + 0.02;
  }
  for (int k = 8; k >= 0; --k) {  // safety net only; normally already monotone
    if (ky[k] > ky[k + 1] - 0.01) ky[k] = ky[k + 1] - 0.01;
  }
  kx[10] = kx[9] + 3.0;
  ky[10] = slideMode ? ky[9] + 3.0 : std::max(Stail, ky[9] + 0.05);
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

// Bounded local exposure (scene-linear, luminance only): a heavily smoothed
// coarse log-luminance grid pulls each neighbourhood part-way toward the
// frame median (max ±0.15 EV effective since beta.28 — halved from ±0.3 EV
// after A/B attribution of the beta.27 edge halo on 0117/0118: sim bright-side
// overshoot +0.123 enc at full strength vs +0.098 halved / +0.074 off, while
// OFF breaks tone placement; the ±0.5 EV clamp is unchanged), so a bright
// sky and a dark interior
// can both sit near film mid-gray without a global compromise. Chroma is
// untouched (one scale per pixel); the coarse smoothed grid keeps halos
// below visible levels on hard edges.
void applyLocalExposure(Image3& img) {
  if (img.w < 256 || img.h < 256) return;
  const int sw = std::max(8, img.w / 16), sh = std::max(8, img.h / 16);
  // Area-average per cell over valid pixels (beta.27 P0-3). The old
  // single-pixel sampling let one black/texture pixel poison a whole cell
  // (log2(1e-6) = -19.9 written into the grid even though such samples were
  // excluded from the median list); cells are now the mean log-luminance of
  // their valid pixels (Y > 1e-5), with the frame median as fallback for
  // cells containing no valid pixel. Median is over valid cells (equal-area
  // partition, so it tracks the pixel median; sim delta vs full-pixel median
  // was 0.0035 EV). Smoothing/clamp/strength below are unchanged.
  std::vector<float> grid((size_t)sw * sh, 0.f);
  std::vector<char> cellValid((size_t)sw * sh, 0);
  std::vector<float> samples;
  samples.reserve((size_t)sw * sh);
  for (int sy = 0; sy < sh; ++sy) {
    const int y0 = (int)((double)sy * img.h / sh);
    const int y1 = std::min(img.h, std::max(y0 + 1, (int)((double)(sy + 1) * img.h / sh)));
    for (int sx = 0; sx < sw; ++sx) {
      const int x0 = (int)((double)sx * img.w / sw);
      const int x1 = std::min(img.w, std::max(x0 + 1, (int)((double)(sx + 1) * img.w / sw)));
      double sum = 0.0;
      int cnt = 0;
      for (int y = y0; y < y1; ++y) {
        const size_t row = (size_t)y * img.w;
        for (int x = x0; x < x1; ++x) {
          const size_t i = (row + x) * 3;
          const float Y = 0.288f * img.px[i] + 0.712f * img.px[i + 1] + 0.0001f * img.px[i + 2];
          if (Y > 1e-5f) { sum += std::log2(std::max(Y, 1e-6f)); ++cnt; }
        }
      }
      if (cnt > 0) {
        const float v = (float)(sum / cnt);
        grid[(size_t)sy * sw + sx] = v;
        cellValid[(size_t)sy * sw + sx] = 1;
        samples.push_back(v);
      }
    }
  }
  if (samples.size() < 64) return;
  std::sort(samples.begin(), samples.end());
  const double medianLog = samples[samples.size() / 2];
  for (size_t i = 0; i < grid.size(); ++i)
    if (!cellValid[i]) grid[i] = (float)medianLog;
  for (int pass = 0; pass < 2; ++pass) {
    std::vector<float> next = grid;
    for (int y = 0; y < sh; ++y)
      for (int x = 0; x < sw; ++x) {
        float s = 0.f; int n = 0;
        for (int dy = -1; dy <= 1; ++dy)
          for (int dx = -1; dx <= 1; ++dx) {
            const int nx = std::clamp(x + dx, 0, sw - 1), ny = std::clamp(y + dy, 0, sh - 1);
            s += grid[(size_t)ny * sw + nx]; ++n;
          }
        next[(size_t)y * sw + x] = s / (float)n;
      }
    grid.swap(next);
  }
  auto gridAt = [&](double fx, double fy) {
    const double gx = std::clamp(fx, 0.0, sw - 1.0), gy = std::clamp(fy, 0.0, sh - 1.0);
    const int x0 = std::min((int)gx, sw - 2), y0 = std::min((int)gy, sh - 2);
    const double tx = gx - x0, ty = gy - y0;
    const float v00 = grid[(size_t)y0 * sw + x0], v10 = grid[(size_t)y0 * sw + x0 + 1];
    const float v01 = grid[(size_t)(y0 + 1) * sw + x0], v11 = grid[(size_t)(y0 + 1) * sw + x0 + 1];
    return (v00 * (1 - tx) + v10 * tx) * (1 - ty) + (v01 * (1 - tx) + v11 * tx) * ty;
  };
  parallelBlocks(img.h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y) {
      const double fy = (y + 0.5) * (double)sh / img.h - 0.5;
      for (int x = 0; x < img.w; ++x) {
        const double fx = (x + 0.5) * (double)sw / img.w - 0.5;
        const double corr = std::clamp(medianLog - (double)gridAt(fx, fy), -0.5, 0.5) * 0.3;
        if (std::fabs(corr) < 0.01) continue;
        const float sc = (float)std::exp2(corr);
        const size_t i = ((size_t)y * img.w + x) * 3;
        img.px[i] *= sc; img.px[i + 1] *= sc; img.px[i + 2] *= sc;
      }
    }
  });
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

uint8_t encodeByte(float lin, int x, int y, int ch = 0) {
  float c = std::max(lin, 0.f);
  float enc = (c <= 0.0031308f) ? 12.92f * c : 1.055f * std::pow(c, 1.f / 2.4f) - 0.055f;
  float q = enc * 255.f + ignDither(x + ch * 173, y + ch * 977);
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

  // DefaultCrop applied in dng.cpp (beta.27 P0-4, coordinator reversal of the
  // 2026-12-13 full-sensor decision): developed frame = ActiveArea ∩ DefaultCrop,
  // already orientation-corrected by dng.cpp. Files without crop tags keep the
  // full ActiveArea readout.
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
  if (!neutral && prm.autoPrintExposure) {
    if (!pack.positive) {
      starWhiteScale = applySceneHdrBalance(img, pack, prm.dirAmount, prm.filmEv, prm.sceneEv);
    } else {
      // Slides: median placement shift only (uniform lift to S50, honest
      // highlight clipping kept) — no shoulder compression.
      starWhiteScale = applySceneHdrBalance(img, pack, prm.dirAmount, prm.filmEv, prm.sceneEv, true);
    }
    applyLocalExposure(img);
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
  if (prm.starFilterType > 0) applyStarFilter(img, prm.starFilterType, starWhiteScale);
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
        // Hue-preserving soft gamut fit: blend toward luminance just enough
        // to bring every channel into [0,1] instead of clipping channels
        // independently (which rotates hue on saturated highlights).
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
        bytes[o3] = encodeByte(o[0], x, y, 0);
        bytes[o3 + 1] = encodeByte(o[1], x, y, 1);
        bytes[o3 + 2] = encodeByte(o[2], x, y, 2);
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
