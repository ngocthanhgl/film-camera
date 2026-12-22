// Port of model/grain.py (see grain.h). Sampling: PCG32 + Knuth/normal-approx
// Poisson and Bernoulli-sum/normal-approx Binomial — same distributions the
// reference draws (scipy poisson/binomial), statistically equivalent.
#include "grain.h"

#include <algorithm>
#include <cmath>
#include <cstdint>

namespace fc {
namespace {

struct Pcg32 {
  uint64_t state;
  explicit Pcg32(uint64_t seed) : state(seed * 6364136223846793005ULL + 1442695040888963407ULL) {}
  uint32_t next() {
    uint64_t old = state;
    state = old * 6364136223846793005ULL + 1442695040888963407ULL;
    uint32_t xorshifted = (uint32_t)(((old >> 18u) ^ old) >> 27u);
    uint32_t rot = (uint32_t)(old >> 59u);
    return (xorshifted >> rot) | (xorshifted << ((-rot) & 31));
  }
  float uniform() { return (next() >> 8) * (1.0f / 16777216.0f); }  // [0,1)
  float normal() {  // Box-Muller
    float u1 = std::max(uniform(), 1e-12f), u2 = uniform();
    return std::sqrt(-2.f * std::log(u1)) * std::cos(6.283185307f * u2);
  }
};

int poisson(Pcg32& rng, float lambda) {
  if (lambda <= 0.f) return 0;
  if (lambda < 30.f) {  // Knuth
    float L = std::exp(-lambda), p = 1.f;
    int k = 0;
    do { ++k; p *= rng.uniform(); } while (p > L);
    return k - 1;
  }
  float v = std::round(lambda + std::sqrt(lambda) * rng.normal());  // normal approx (large lambda)
  return v < 0.f ? 0 : (int)v;
}

int binomial(Pcg32& rng, int n, float p) {
  if (n <= 0 || p <= 0.f) return 0;
  if (p >= 1.f) return n;
  if (n <= 60) {  // direct Bernoulli sum
    int s = 0;
    for (int i = 0; i < n; ++i) if (rng.uniform() < p) ++s;
    return s;
  }
  float mean = n * p, sd = std::sqrt(std::max(mean * (1.f - p), 1e-6f));
  float v = std::round(mean + sd * rng.normal());  // normal approx (large n)
  return std::clamp((int)v, 0, n);
}

// layer_particle_model for one plane (single channel), into out[0..npix).
void layerParticleModel(const float* density, float* out, size_t npix,
                        float densityMax, float nParticlesPerPixel, float uniformity,
                        uint64_t seed, float blurParticleUm) {
  Pcg32 rng(seed);
  float odParticle = densityMax / std::max(nParticlesPerPixel, 1e-6f);
  for (size_t i = 0; i < npix; ++i) {
    float d = density[i];
    float p = std::clamp(d / densityMax, 1e-6f, 1.f - 1e-6f);
    float saturation = 1.f - p * uniformity * (1.f - 1e-6f);
    int seeds = poisson(rng, nParticlesPerPixel / saturation);
    int developed = binomial(rng, seeds, p);
    out[i] = (float)developed * odParticle * saturation;
  }
  (void)blurParticleUm;  // dye-cloud blur applied by caller (applyGrain) via Image3 gaussian, as in reference flow
}

// 1-D linear interp with clamp (np.interp / fast_interp semantics), x strictly increasing assumed.
float interpClamp(float x, const float* xs, const float* ys, int n) {
  if (n <= 0) return 0.f;
  if (x <= xs[0]) return ys[0];
  if (x >= xs[n - 1]) return ys[n - 1];
  int lo = 0, hi = n - 1;
  while (hi - lo > 1) { int mid = (lo + hi) / 2; if (xs[mid] <= x) lo = mid; else hi = mid; }
  float t = (x - xs[lo]) / (xs[hi] - xs[lo]);
  return ys[lo] + t * (ys[hi] - ys[lo]);
}

void blurPlaneInPlace(std::vector<float>& plane, int w, int h, float sigma) {
  if (sigma <= 0.f || w <= 0 || h <= 0) return;
  Image3 img(w, h);
  parallelBlocks(h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < w; ++x) {
        const size_t p = (size_t)y * w + x;
        for (int c = 0; c < 3; ++c) img.px[p * 3 + c] = plane[p];  // replicate: blur is per-channel identical
      }
  });
  Image3 out(w, h);
  float sig[3] = {sigma, sigma, sigma};
  gaussianFilter(img, out, sig);
  parallelBlocks(h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < w; ++x) {
        const size_t p = (size_t)y * w + x;
        plane[p] = out.px[p * 3];
      }
  });
}

}  // namespace

void applyGrain(Image3& cmy, float pixelSizeUm, const Pack& pack,
                const std::vector<float>& densityCurves,
                const std::vector<float>& layers, bool positive, float grainScale, float grainSize) {
  const float* F = pack.f;
  if (F[53] < 0.5f) return;  // grain.active
  if (!(grainScale > 0.f)) return;  // amount slider at zero (or NaN): no grain
  if (!(grainSize > 0.f)) grainSize = 1.f;
  const float grainAreaScale = grainSize * grainSize;
  const int w = cmy.w, h = cmy.h;
  const size_t npix = (size_t)w * h;
  const float densityMin[3] = {F[62], F[63], F[64]};
  const float uniformity[3] = {F[65], F[66], F[67]};

  if (F[54] < 0.5f) {  // sublayers inactive: apply_grain_to_density
    // Reference GrainParams.n_sub_layers default is 1 and stock digests never
    // override it (verified in params_builder), so the /n_sub_layers division
    // in the reference inactive path is a no-op for all v1 stocks.
    float densityMaxCurve[3] = {0, 0, 0};
    int n = (int)(densityCurves.size() / 4);
    for (int c = 0; c < 3; ++c) {
      float mx = -1e30f;
      for (int i = 0; i < n; ++i) mx = std::max(mx, densityCurves[(size_t)i * 4 + 1 + c]);
      densityMaxCurve[c] = mx;
    }
    float pixelArea = pixelSizeUm * pixelSizeUm;
    Image3 out(w, h);
    for (int c = 0; c < 3; ++c) {
      float dmax = densityMaxCurve[c] + densityMin[c];
      float nPpp = pixelArea / (F[55] * F[56 + c] * grainAreaScale) / grainScale;
      std::vector<float> dens(npix), grainPlane(npix);
      parallelBlocks(h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y)
          for (int x = 0; x < w; ++x) {
            const size_t p = (size_t)y * w + x;
            dens[p] = cmy.px[p * 3 + c] + densityMin[c];
          }
      });
      layerParticleModel(dens.data(), grainPlane.data(), npix, dmax, nPpp, uniformity[c],
                         (uint64_t)(c), 0.f);
      parallelBlocks(h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y)
          for (int x = 0; x < w; ++x) {
            const size_t p = (size_t)y * w + x;
            out.px[p * 3 + c] = grainPlane[p] - densityMin[c];
          }
      });
    }
    if (F[68] > 0.4f) {  // grain.blur (reference: applies if sigma_blur_pixel > 0.4)
      float sig[3] = {F[68], F[68], F[68]};
      Image3 blurred(w, h);
      gaussianFilter(out, blurred, sig);
      out.px.swap(blurred.px);
    }
    cmy.px.swap(out.px);
    return;
  }

  // Sublayer path: apply_grain_to_density_layers
  const int nPts = pack.nLayersPts;
  if (nPts <= 0 || layers.size() < (size_t)nPts * 9) return;  // corrupt/short pack: no grain, never OOB
  float maxLayers[3][3] = {};  // [sublayer][channel]
  for (int c = 0; c < 3; ++c)
    for (int sl = 0; sl < 3; ++sl) {
      float mx = -1e30f;
      for (int i = 0; i < nPts; ++i) mx = std::max(mx, layers[((size_t)i * 3 + sl) * 3 + c]);  // layout [log][sublayer][channel]
      maxLayers[sl][c] = mx;
    }
  float maxTotal[3] = {0, 0, 0};
  for (int c = 0; c < 3; ++c) for (int sl = 0; sl < 3; ++sl) maxTotal[c] += maxLayers[sl][c];

  // Final-curve x-axes per channel for layer interp (density values, monotonic).
  int n = (int)(densityCurves.size() / 4);
  std::vector<float> curveX[3], curveYlayer[3][3];
  for (int c = 0; c < 3; ++c) {
    curveX[c].resize(n);
    for (int i = 0; i < n; ++i) curveX[c][i] = densityCurves[(size_t)i * 4 + 1 + c];
    for (int sl = 0; sl < 3; ++sl) {
      curveYlayer[c][sl].resize(pack.nLayersPts);
      for (int i = 0; i < pack.nLayersPts; ++i)
        curveYlayer[c][sl][i] = layers[((size_t)i * 3 + sl) * 3 + c];  // [log][sublayer][channel]
    }
  }

  float pixelArea = pixelSizeUm * pixelSizeUm;
  Image3 out(w, h);
  std::vector<float> dens(npix), grainPlane(npix);
  for (int c = 0; c < 3; ++c) {
    for (int sl = 0; sl < 3; ++sl) {
      float frac = maxTotal[c] > 0 ? maxLayers[sl][c] / maxTotal[c] : 0.f;
      float dminLayer = frac * densityMin[c];
      float dmaxLayer = maxLayers[sl][c] + dminLayer;
      float areaLayer = F[55] * F[56 + c] * F[59 + sl] * grainAreaScale;
      float nPpp = areaLayer > 0 ? pixelArea * frac / areaLayer / grainScale : 0.f;
      if (nPpp <= 0.f || dmaxLayer <= 0.f) continue;
      // layer density plane = interp(density_cmy + dminLayer mapped through curves)
      // Reference: interp_density_cmy_layers FIRST (on density without dmin),
      // then density_cmy_layers += density_min_layers. Order matters; replicate:
      parallelBlocks(h, [&](int y0, int y1) {
      for (int yy = y0; yy < y1; ++yy)
      for (int xx = 0; xx < w; ++xx) {
        const size_t i = (size_t)yy * w + xx;
        float d = cmy.px[i * 3 + c];
        float mapped;
        if (!positive) {
          mapped = interpClamp(d, curveX[c].data(), curveYlayer[c][sl].data(), std::min(n, (int)pack.nLayersPts));
        } else {
          // fast_interp(-d, -curves, layers): emulate with negated axes.
          float nd = -d;
          // binary search on negated (decreasing) axis -> use reversed manual:
          // Equivalent: interp on reversed arrays with negated comparisons.
          // Implement by searching curveX descending:
          // Axes are negated so they ascend: aX[i] = -xs[i] with xs descending for a
          // positive profile. Query is nd = -d. Clamp at the LOW end of the ascending
          // axis (very dense pixel -> nd == aX[0]) to ys[0] (max layer density), and at
          // the HIGH end (clear pixel -> nd == aX[nn-1]) to ys[nn-1] (zero layer
          // density). These two bounds were previously swapped, which returned the
          // MAXIMUM layer density for every pixel below dmax and blacked out every
          // positive (slide/reversal) stock at the grain stage.
          const float* xs = curveX[c].data(); const float* ys = curveYlayer[c][sl].data();
          int nn = std::min(n, (int)pack.nLayersPts);
          if (nd <= -xs[0]) mapped = ys[0];
          else if (nd >= -xs[nn - 1]) mapped = ys[nn - 1];
          else {
            int lo = 0, hi = nn - 1;  // negated axis ascending (positive curves descend in index)
            while (hi - lo > 1) { int mid = (lo + hi) / 2; if (-xs[mid] <= nd) lo = mid; else hi = mid; }
            float t = (nd - (-xs[lo])) / ((-xs[hi]) - (-xs[lo]));
            mapped = ys[lo] + t * (ys[hi] - ys[lo]);
          }
        }
        dens[i] = mapped + dminLayer;
      }
      });
      layerParticleModel(dens.data(), grainPlane.data(), npix, dmaxLayer, nPpp, uniformity[c],
                         (uint64_t)(c + sl * 10), 0.f);
      // blur_particle (dye clouds): sigma = blurDyeCloudsUm * sqrt(odParticle), applied in reference inside model.
      float odP = dmaxLayer / std::max(nPpp, 1e-6f);
      float sigBlur = F[69] * std::sqrt(std::max(odP, 0.f));
      if (sigBlur > 0.f) blurPlaneInPlace(grainPlane, w, h, sigBlur);
      parallelBlocks(h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y)
          for (int x = 0; x < w; ++x) {
            const size_t pp = (size_t)y * w + x;
            out.px[pp * 3 + c] += grainPlane[pp];
          }
      });
    }
  }

  // Post-channel density remap (beta.33, sublayer path only): the summed
  // sublayer grain is near-flat vs total density (fast-layer saturation hands
  // over to medium/slow layers), so shape the TOTAL deviation with a bell in
  // total-density fraction p_tot before micro-structure/-densityMin/final
  // blur. Mean-preserving (deviation scaling only); m(0.5)=1 keeps midtone
  // grain at the grainScale=0.5 deck default, extremes fade to the 0.20
  // floor (clamp lower bound 0.04 on 4p(1-p)). Specialist sim: sigma@p95/mid
  // 0.53 -> 0.23-0.28, i.e. grain falls off in the deepest negative densities
  // (print highlights) instead of staying plateau-high. Inactive path above
  // is intentionally untouched (dead for shipped packs).
  parallelBlocks(h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < w; ++x) {
        const size_t pp = (size_t)y * w + x;
        for (int c = 0; c < 3; ++c) {
          const float dmaxCh = maxTotal[c] + densityMin[c];
          if (!(dmaxCh > 0.f)) continue;
          const float dTot = cmy.px[pp * 3 + c] + densityMin[c];
          const float pTot = std::clamp(dTot / dmaxCh, 0.f, 1.f);
          const float mPost = std::sqrt(std::clamp(4.f * pTot * (1.f - pTot), 0.04f, 1.f));
          float& v = out.px[pp * 3 + c];
          v = dTot + (v - dTot) * mPost;
        }
      }
  });

  // Micro-structure (reference: only if sigma > 0.05; at phone pixel sizes this is a no-op)
  float microSigma = F[71] * 0.001f / pixelSizeUm;
  if (microSigma > 0.05f) {
    Pcg32 rng(12345);
    float blurPx = F[70] / pixelSizeUm;
    std::vector<float> clump(npix * 3);
    for (size_t i = 0; i < clump.size(); ++i) {
      float z = rng.normal();
      clump[i] = std::exp(microSigma * z - 0.5f * microSigma * microSigma);  // lognormal mean=1
    }
    if (blurPx > 0.4f) {
      Image3 img(w, h); img.px = clump;
      Image3 bl(w, h); float sig[3] = {blurPx, blurPx, blurPx};
      gaussianFilter(img, bl, sig);
      clump.swap(bl.px);
    }
    parallelBlocks(out.h, [&](int y0, int y1) {
      const size_t rowElems = (size_t)out.w * 3;
      for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) out.px[i] *= clump[i];
    });
  }

  parallelBlocks(h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < w; ++x) {
        const size_t pp = (size_t)y * w + x;
        for (int c = 0; c < 3; ++c) out.px[pp * 3 + c] -= densityMin[c];
      }
  });
  if (F[68] > 0.f) {  // reference layers path: grain_blur applied if > 0 (no 0.4 gate here)
    float sig[3] = {F[68], F[68], F[68]};
    Image3 blurred(w, h);
    gaussianFilter(out, blurred, sig);
    out.px.swap(blurred.px);
  }
  cmy.px.swap(out.px);
}

}  // namespace fc
