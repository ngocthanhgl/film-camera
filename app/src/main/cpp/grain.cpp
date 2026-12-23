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
// Beta.34: per-pixel-seeded PCG (splitmix64 hash of seedBase+pixel index) so
// planes run row-parallel. Each pixel draws independent Poisson/Binomial
// variables from its own stream — same distributions, same mean/variance per
// density as the old single serial stream (verified RMS-vs-density in sim);
// only the particular noise realization changes. Dye-cloud blur is applied
// by the caller (applyGrain), as in the reference flow.
void layerParticleModel(const float* density, float* out, int w, int h,
                        float densityMax, float nParticlesPerPixel, float uniformity,
                        uint64_t seedBase) {
  float odParticle = densityMax / std::max(nParticlesPerPixel, 1e-6f);
  parallelBlocks(h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < w; ++x) {
        const size_t i = (size_t)y * (size_t)w + (size_t)x;
        uint64_t z = seedBase + 0x9E3779B97F4A7C15ULL * (uint64_t)(i + 1);
        z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ULL;
        z = (z ^ (z >> 27)) * 0x94D049BB133111EBULL;
        z ^= z >> 31;
        Pcg32 rng(z);
        float d = density[i];
        float p = std::clamp(d / densityMax, 1e-6f, 1.f - 1e-6f);
        float saturation = 1.f - p * uniformity * (1.f - 1e-6f);
        int seeds = poisson(rng, nParticlesPerPixel / saturation);
        int developed = binomial(rng, seeds, p);
        out[i] = (float)developed * odParticle * saturation;
      }
  });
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

// Per-sublayer density mapping for one pixel value `d` (negative: direct
// interp; positive: negated-axis interp exactly as the original inline code
// in applyGrain). Used for uniform-table build/self-check and as fallback.
float layerMapScalar(const float* xs, const float* ys, int nn, bool positive, float d) {
  if (!positive) return interpClamp(d, xs, ys, nn);
  float nd = -d;
  if (nd <= -xs[0]) return ys[0];
  if (nd >= -xs[nn - 1]) return ys[nn - 1];
  int lo = 0, hi = nn - 1;
  while (hi - lo > 1) {
    int mid = (lo + hi) / 2;
    if (-xs[mid] <= nd) lo = mid; else hi = mid;
  }
  float t = (nd - (-xs[lo])) / ((-xs[hi]) - (-xs[lo]));
  return ys[lo] + t * (ys[hi] - ys[lo]);
}

// Single-channel Gaussian blur helpers mirroring spatial.cpp's FIR (sigma<3,
// truncate=3, reflect edges) and YVV IIR (sigma>=3) exactly, applied directly
// to a plane instead of replicating it into an RGB Image3 (beta.34).
int reflectIdxP(int i, int n) {
  if (0 <= i && i < n) return i;
  if (-n <= i && i < 0) return -i - 1;
  if (n <= i && i < 2 * n) return 2 * n - 1 - i;
  int period = 2 * n;
  i %= period;
  if (i < 0) i += period;
  if (i >= n) i = period - 1 - i;
  return i;
}

void blurPlaneInPlace(std::vector<float>& plane, int w, int h, float sigma) {
  if (!(sigma >= 0.2f) || w <= 0 || h <= 0) return;  // <0.2px: kernel radius<=1, side lobes <1e-6 — identity (beta.34 skip)
  if (sigma < 3.f) {
    const int r = (int)(3.0f * sigma + 0.5f);
    const int ksz = 2 * r + 1;
    std::vector<float> ker((size_t)ksz);
    float tot = 0.f;
    for (int i = 0; i < ksz; ++i) {
      float x = (float)(i - r);
      float v = std::exp(-0.5f * (x / sigma) * (x / sigma));
      ker[(size_t)i] = v;
      tot += v;
    }
    for (float& v : ker) v /= tot;
    std::vector<float> tmp(plane.size());
    parallelBlocks(h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < w; ++x) {
          float s = 0.f;
          for (int k = -r; k <= r; ++k) s += plane[(size_t)reflectIdxP(y + k, h) * w + x] * ker[(size_t)k + r];
          tmp[(size_t)y * w + x] = s;
        }
    });
    parallelBlocks(h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < w; ++x) {
          float s = 0.f;
          for (int k = -r; k <= r; ++k) s += tmp[(size_t)y * w + reflectIdxP(x + k, w)] * ker[(size_t)k + r];
          plane[(size_t)y * w + x] = s;
        }
    });
    return;
  }
  // YVV IIR (mirrors spatial.cpp yvvCoeffs/iir passes; horizontal row-parallel,
  // vertical serial columns — huge dye sigmas are a rare coarse-grain path).
  float q;
  if (sigma >= 2.5f) q = 0.98711f * sigma - 0.96330f;
  else q = 3.97156f - 4.14554f * std::sqrt(1.0f - 0.26891f * sigma);
  float q2 = q * q, q3 = q2 * q;
  float b0 = 1.57825f + 2.44413f * q + 1.4281f * q2 + 0.422205f * q3;
  float b1 = 2.44413f * q + 2.85619f * q2 + 1.26661f * q3;
  float b2 = -(1.4281f * q2 + 1.26661f * q3);
  float b3 = 0.422205f * q3;
  float B = 1.0f - (b1 + b2 + b3) / b0;
  float B1 = b1 / b0, B2 = b2 / b0, B3 = b3 / b0;
  parallelBlocks(h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y) {
      float* row = &plane[(size_t)y * w];
      float x0 = row[0], w1 = x0, w2 = x0, w3 = x0;
      for (int x = 0; x < w; ++x) {
        float wv = B * row[x] + B1 * w1 + B2 * w2 + B3 * w3;
        row[x] = wv; w3 = w2; w2 = w1; w1 = wv;
      }
      float xn = row[w - 1], y1v = xn, y2v = xn, y3v = xn;
      for (int x = w - 1; x >= 0; --x) {
        float yv = B * row[x] + B1 * y1v + B2 * y2v + B3 * y3v;
        row[x] = yv; y3v = y2v; y2v = y1v; y1v = yv;
      }
    }
  });
  for (int x = 0; x < w; ++x) {
    float s1 = plane[x], s2 = s1, s3 = s1;
    for (int y = 0; y < h; ++y) {
      float& v = plane[(size_t)y * w + x];
      float wv = B * v + B1 * s1 + B2 * s2 + B3 * s3;
      v = wv; s3 = s2; s2 = s1; s1 = wv;
    }
    float xn = plane[(size_t)(h - 1) * w + x], t1 = xn, t2 = xn, t3 = xn;
    for (int y = h - 1; y >= 0; --y) {
      float& v = plane[(size_t)y * w + x];
      float yv = B * v + B1 * t1 + B2 * t2 + B3 * t3;
      v = yv; t3 = t2; t2 = t1; t1 = yv;
    }
  }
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
      layerParticleModel(dens.data(), grainPlane.data(), w, h, dmax, nPpp, uniformity[c],
                         (uint64_t)(c));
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

  // Uniform layer tables (beta.34), built once per cached pack and
  // self-checked against layerMapScalar (midpoints + dense probes, tol
  // 0.002 density); invalid tables fall back to the per-pixel interp below.
  if (!pack.grainTabsBuilt) {
    for (int c = 0; c < 3; ++c) {
      const int nnT = std::min(n, (int)pack.nLayersPts);
      float lo = 0.f, hi = 0.f;
      if (nnT >= 2) {
        lo = hi = curveX[c][0];
        for (int i = 0; i < nnT; ++i) {
          lo = std::min(lo, curveX[c][(size_t)i]);
          hi = std::max(hi, curveX[c][(size_t)i]);
        }
      }
      for (int sl = 0; sl < 3; ++sl) {
        UniTab& tab = pack.grainTab[c][sl];
        tab.valid = false;
        if (nnT < 2 || !(hi > lo)) continue;
        const float* xs = curveX[c].data();
        const float* ys = curveYlayer[c][sl].data();
        const int nodes = 8193;
        tab.ch = 1;
        tab.nodes = nodes;
        tab.x0 = lo;
        tab.step = (hi - lo) / (float)(nodes - 1);
        tab.y.resize((size_t)nodes);
        for (int i = 0; i < nodes; ++i) {
          float x = lo + tab.step * (float)i;
          tab.y[(size_t)i] = layerMapScalar(xs, ys, nnT, positive, x);
        }
        float maxErr = 0.f;
        auto probe = [&](float x) {
          float e = std::fabs(tab.eval(x, 0) - layerMapScalar(xs, ys, nnT, positive, x));
          if (e > maxErr) maxErr = e;
        };
        for (int i = 0; i < nodes; ++i) probe(lo + ((float)i + 0.5f) * tab.step);
        for (int i = 0; i <= 8192; ++i) probe(lo + (hi - lo) * ((float)i / 8192.f));
        if (maxErr < 0.002f) tab.valid = true;
        else tab.y.clear();
      }
    }
    pack.grainTabsBuilt = true;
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
        // Uniform table when built+self-checked (beta.34); otherwise the
        // original per-pixel interp (layerMapScalar replicates it exactly,
        // incl. the positive negated-axis bounds fixed in v0.5.3).
        const UniTab& tab = pack.grainTab[c][sl];
        float mapped = tab.valid
            ? tab.eval(d, 0)
            : layerMapScalar(curveX[c].data(), curveYlayer[c][sl].data(),
                             std::min(n, (int)pack.nLayersPts), positive, d);
        dens[i] = mapped + dminLayer;
      }
      });
      layerParticleModel(dens.data(), grainPlane.data(), w, h, dmaxLayer, nPpp, uniformity[c],
                         (uint64_t)(c + sl * 10));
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

// Digital-sim grain (beta.61 Mode B): additive per-pixel Gaussian noise with a
// midtone-weighted envelope (peak at L=0.5 linear, taper to 0 at black/white),
// blurred per channel at the sim grain size. Deterministic per-pixel seeding
// (same scheme as the particle model; identical pattern every frame, like
// Mode A). Envelope is computed from the pre-grain image once.
void applyDigitalGrain(Image3& img, const SimPack& sim, float grainScale, float grainSize, float isoSq) {
  if (!(sim.grainAmount > 0.f) || !(grainScale > 0.f) || !(isoSq > 0.f)) return;
  const float amt = sim.grainAmount * grainScale * isoSq;
  if (!(amt > 0.f)) return;
  const float sizePx = sim.grainSizePx * (grainSize > 0.f ? grainSize : 1.f);
  const int w = img.w, h = img.h;
  const size_t npix = (size_t)w * (size_t)h;
  std::vector<float> env(npix), plane(npix);
  parallelBlocks(h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < w; ++x) {
        const size_t i = ((size_t)y * w + x) * 3;
        float L = std::clamp(0.288f * img.px[i] + 0.712f * img.px[i + 1] + 0.0001f * img.px[i + 2], 0.f, 1.f);
        env[(size_t)y * w + x] = std::clamp(4.f * L * (1.f - L), 0.f, 1.f);
      }
  });
  const float chromaMul[3] = {sim.grainChromaRatio, 1.f, sim.grainChromaRatio};
  for (int c = 0; c < 3; ++c) {
    const uint64_t seedBase = 0xD1617A11ULL + (uint64_t)(c + 1) * 0x9E3779B97F4A7C15ULL;
    parallelBlocks(h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < w; ++x) {
          const size_t idx = (size_t)y * (size_t)w + (size_t)x;
          uint64_t z = seedBase + 0x9E3779B97F4A7C15ULL * (uint64_t)(idx + 1);
          z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ULL;
          z = (z ^ (z >> 27)) * 0x94D049BB133111EBULL;
          z ^= z >> 31;
          Pcg32 rng(z);
          plane[idx] = rng.normal() * amt * chromaMul[c] * env[idx];
        }
    });
    blurPlaneInPlace(plane, w, h, sizePx);
    parallelBlocks(h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < w; ++x) {
          const size_t idx = (size_t)y * (size_t)w + (size_t)x;
          img.px[idx * 3 + c] += plane[idx];
        }
    });
  }
}

// --- Mode B lite NR (beta.64 Stage 6b; sim-prototyped in fuji_gaps/proto.py) ---
// Operates on encoded codes built from the scene-linear image (exposure E puts
// median luma at 0.18, proto parity), quarter-res guided chroma + pixel guided
// luma with Grain NR-4 keeps, then converts back to linear. Strength is gated
// by the measured sigma vs the ISO72-equivalent floor (sigma_ref from the
// sim-measured vivo baseline S=4.59e-5, O=5e-7 @ ISO72): at/below 1.25x the
// floor the image passes through untouched (texture retention 100% at floor).
namespace {

float srgbEnc169(float lin) {
  float c = std::clamp(lin, 0.f, 1.f);
  return (c <= 0.0031308f) ? 12.92f * c : 1.055f * std::pow(c, 1.f / 2.4f) - 0.055f;
}
float srgbDec169(float enc) {
  float c = std::clamp(enc, 0.f, 1.f);
  return (c <= 0.04045f) ? c / 12.92f : std::pow((c + 0.055f) / 1.055f, 2.4f);
}

// Separable box mean (radius r, edge-clamped window mean via prefix sums).
std::vector<float> boxMeanPlane(const std::vector<float>& in, int w, int h, int r) {
  std::vector<float> tmp(in.size()), out(in.size());
  if (r <= 0 || w <= 0 || h <= 0) return in;
  parallelBlocks(h, [&](int y0, int y1) {
    std::vector<float> row((size_t)w + 1);
    for (int y = y0; y < y1; ++y) {
      const float* src = &in[(size_t)y * w];
      float* dst = &tmp[(size_t)y * w];
      row[0] = 0.f;
      for (int x = 0; x < w; ++x) row[x + 1] = row[x] + src[x];
      for (int x = 0; x < w; ++x) {
        const int lo = std::max(x - r, 0), hi = std::min(x + r, w - 1);
        dst[x] = (row[hi + 1] - row[lo]) / (float)(hi - lo + 1);
      }
    }
  });
  parallelBlocks(w, [&](int x0, int x1) {
    std::vector<float> col((size_t)h + 1);
    for (int x = x0; x < x1; ++x) {
      col[0] = 0.f;
      for (int y = 0; y < h; ++y) col[y + 1] = col[y] + tmp[(size_t)y * w + x];
      for (int y = 0; y < h; ++y) {
        const int lo = std::max(y - r, 0), hi = std::min(y + r, h - 1);
        out[(size_t)y * w + x] = (col[hi + 1] - col[lo]) / (float)(hi - lo + 1);
      }
    }
  });
  return out;
}

std::vector<float> guidedSelfPlane(const std::vector<float>& Y, const std::vector<float>& eps, int w, int h, int r) {
  const size_t n = Y.size();
  std::vector<float> YY(n);
  for (size_t i = 0; i < n; ++i) YY[i] = Y[i] * Y[i];
  std::vector<float> mY = boxMeanPlane(Y, w, h, r);
  std::vector<float> mYY = boxMeanPlane(YY, w, h, r);
  std::vector<float> a(n), b(n);
  for (size_t i = 0; i < n; ++i) {
    const float var = std::max(mYY[i] - mY[i] * mY[i], 0.f);
    a[i] = var / (var + eps[i] + 1e-12f);
    b[i] = (1.f - a[i]) * mY[i];
  }
  std::vector<float> aS = boxMeanPlane(a, w, h, r);
  std::vector<float> bS = boxMeanPlane(b, w, h, r);
  for (size_t i = 0; i < n; ++i) a[i] = aS[i] * Y[i] + bS[i];
  return a;
}

std::vector<float> guidedCrossPlane(const std::vector<float>& guide, const std::vector<float>& p,
                                    const std::vector<float>& eps, int w, int h, int r) {
  const size_t n = guide.size();
  std::vector<float> YY(n), YP(n);
  for (size_t i = 0; i < n; ++i) { YY[i] = guide[i] * guide[i]; YP[i] = guide[i] * p[i]; }
  std::vector<float> mY = boxMeanPlane(guide, w, h, r);
  std::vector<float> mYY = boxMeanPlane(YY, w, h, r);
  std::vector<float> mP = boxMeanPlane(p, w, h, r);
  std::vector<float> mYP = boxMeanPlane(YP, w, h, r);
  std::vector<float> a(n), b(n);
  for (size_t i = 0; i < n; ++i) {
    const float varY = std::max(mYY[i] - mY[i] * mY[i], 0.f);
    const float cov = mYP[i] - mY[i] * mP[i];
    a[i] = cov / (varY + eps[i] + 1e-12f);
    b[i] = mP[i] - a[i] * mY[i];
  }
  std::vector<float> aS = boxMeanPlane(a, w, h, r);
  std::vector<float> bS = boxMeanPlane(b, w, h, r);
  for (size_t i = 0; i < n; ++i) a[i] = aS[i] * guide[i] + bS[i];
  return a;
}

std::vector<float> down4Plane(const std::vector<float>& in, int w, int h, int& qw, int& qh) {
  qw = std::max(1, (w + 3) / 4);
  qh = std::max(1, (h + 3) / 4);
  std::vector<float> out((size_t)qw * qh, 0.f);
  parallelBlocks(qh, [&](int y0, int y1) {
    for (int qy = y0; qy < y1; ++qy) {
      for (int qx = 0; qx < qw; ++qx) {
        float s = 0.f;
        int cnt = 0;
        for (int dy = 0; dy < 4; ++dy) {
          const int y = qy * 4 + dy;
          if (y >= h) break;
          for (int dx = 0; dx < 4; ++dx) {
            const int x = qx * 4 + dx;
            if (x >= w) break;
            s += in[(size_t)y * w + x];
            ++cnt;
          }
        }
        out[(size_t)qy * qw + qx] = s / (float)std::max(cnt, 1);
      }
    }
  });
  return out;
}

void upBilinearAdd(const std::vector<float>& q, int qw, int qh, int w, int h,
                     const std::vector<float>& base, std::vector<float>& dst) {
  parallelBlocks(h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y) {
      const float sy = std::clamp((y + 0.5f) * 0.25f - 0.5f, 0.f, (float)qh - 1.f);
      const int y0q = std::min((int)std::floor(sy), qh - 2 >= 0 ? qh - 2 : 0);
      const float fy = sy - (float)y0q;
      for (int x = 0; x < w; ++x) {
        const float sx = std::clamp((x + 0.5f) * 0.25f - 0.5f, 0.f, (float)qw - 1.f);
        const int x0q = std::min((int)std::floor(sx), qw - 2 >= 0 ? qw - 2 : 0);
        const float fx = sx - (float)x0q;
        const size_t i = (size_t)y * w + x;
        auto qv = [&](int qx, int qy) { return q[(size_t)std::clamp(qy, 0, qh - 1) * qw + std::clamp(qx, 0, qw - 1)]; };
        const float v = (qv(x0q, y0q) * (1 - fx) + qv(x0q + 1, y0q) * fx) * (1 - fy) +
                        (qv(x0q, y0q + 1) * (1 - fx) + qv(x0q + 1, y0q + 1) * fx) * fy;
        dst[i] = base[i] + v;
      }
    }
  });
}

}  // namespace

float denoiseLiteModeB(Image3& img, float Sfit, float Ofit) {
  if (!(Sfit > 0.f) || img.w < 16 || img.h < 16) return 0.f;
  const int w = img.w, h = img.h;
  const size_t n = (size_t)w * (size_t)h;
  // Luma plane + median exposure E (proto parity).
  std::vector<float> Y(n);
  parallelBlocks(h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < w; ++x) {
        const size_t i = ((size_t)y * w + x) * 3;
        Y[(size_t)y * w + x] = 0.288f * img.px[i] + 0.712f * img.px[i + 1] + 0.0001f * img.px[i + 2];
      }
  });
  float Ymed = 0.18f;
  {
    const int step = (int)std::max(1.0, std::ceil(std::sqrt((double)n / 262144.0)));
    std::vector<float> samp;
    samp.reserve(n / (size_t)(step * step) + 1);
    for (int y = 0; y < h; y += step)
      for (int x = 0; x < w; x += step) samp.push_back(Y[(size_t)y * w + x]);
    if (!samp.empty()) {
      const size_t mid = samp.size() / 2;
      std::nth_element(samp.begin(), samp.begin() + (long)mid, samp.end());
      Ymed = samp[mid];
    }
  }
  const float E = std::clamp(0.18f / std::max(Ymed, 1e-9f), 1.f, 40.f);
  const float sigInLin = std::sqrt(std::max(Sfit * 0.18f + Ofit, 0.f));
  // var_code chain (proto): var_raw = S*x + O on luma x; dcode = E * dsrgb(x*E).
  std::vector<float> varCode(n);
  auto varChain = [&](float S, float O, std::vector<float>& vc) {
    for (size_t i = 0; i < n; ++i) {
      const float x = std::max(Y[i], 1e-6f);
      const float xe = std::clamp(x * E, 0.f, 1.f);
      const float d = (xe <= 0.0031308f) ? 12.92f : 1.055f * (1.f / 2.4f) * std::pow(std::max(xe, 1e-9f), (1.f / 2.4f - 1.f));
      const float dc = E * d;
      vc[i] = dc * dc * (S * x + O);
    }
  };
  varChain(Sfit, Ofit, varCode);
  auto medianOf = [&](const std::vector<float>& v) {
    const int step = (int)std::max(1.0, std::ceil(std::sqrt((double)n / 262144.0)));
    std::vector<float> samp;
    for (int y = 0; y < h; y += step)
      for (int x = 0; x < w; x += step) samp.push_back(v[(size_t)y * w + x]);
    if (samp.empty()) return 0.f;
    const size_t mid = samp.size() / 2;
    std::nth_element(samp.begin(), samp.begin() + (long)mid, samp.end());
    return samp[mid];
  };
  const float sigMed = std::sqrt(std::max(medianOf(varCode), 0.f));
  {
    std::vector<float> vr(n);
    varChain(4.59e-5f, 5e-7f, vr);
    const float sref = std::sqrt(std::max(medianOf(vr), 0.f));
    if (!(sigMed > 1.25f * sref)) return sigInLin;  // ISO72-floor gate: untouched
  }
  // Encoded code planes.
  std::vector<float> cR(n), cG(n), cB(n), Yc(n);
  parallelBlocks(h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < w; ++x) {
        const size_t i3 = ((size_t)y * w + x) * 3;
        const size_t i = (size_t)y * w + x;
        cR[i] = srgbEnc169(img.px[i3] * E);
        cG[i] = srgbEnc169(img.px[i3 + 1] * E);
        cB[i] = srgbEnc169(img.px[i3 + 2] * E);
        Yc[i] = 0.2126f * cR[i] + 0.7152f * cG[i] + 0.0722f * cB[i];
      }
  });
  // NR-4 constants (proto parity).
  const float kNr = 1.5556f, nrKeep = 0.40f, kLow = 2.1213f, lowKeep = 0.18f;
  const float epsLowUnit = kLow * kLow * 1.9f / 16.f;
  const float epsChrUnit = 4.f * 1.9f / 16.f * 0.5f;
  const float cKeep = 0.30f;
  int qw = 0, qh = 0;
  std::vector<float> qY = down4Plane(Yc, w, h, qw, qh);
  std::vector<float> U(n), V(n);
  for (size_t i = 0; i < n; ++i) { U[i] = cB[i] - Yc[i]; V[i] = cR[i] - Yc[i]; }
  std::vector<float> qU = down4Plane(U, w, h, qw, qh);
  std::vector<float> qV = down4Plane(V, w, h, qw, qh);
  std::vector<float> qVar = down4Plane(varCode, w, h, qw, qh);
  std::vector<float> epsLow(qVar.size()), epsChr(qVar.size());
  for (size_t i = 0; i < qVar.size(); ++i) { epsLow[i] = epsLowUnit * qVar[i]; epsChr[i] = epsChrUnit * qVar[i]; }
  std::vector<float> ydGuided = guidedSelfPlane(qY, epsLow, qw, qh, 2);
  std::vector<float> ydQ(qY.size());
  for (size_t i = 0; i < qY.size(); ++i) ydQ[i] = ydGuided[i] + lowKeep * (qY[i] - ydGuided[i]);
  std::vector<float> rU = guidedCrossPlane(ydQ, qU, epsChr, qw, qh, 3);
  std::vector<float> rV = guidedCrossPlane(ydQ, qV, epsChr, qw, qh, 3);
  std::vector<float> pUq(qU.size()), pVq(qV.size()), dYq(qY.size());
  for (size_t i = 0; i < qY.size(); ++i) {
    pUq[i] = rU[i] + cKeep * (qU[i] - rU[i]);
    pVq[i] = rV[i] + cKeep * (qV[i] - rV[i]);
    dYq[i] = ydQ[i] - qY[i];
  }
  std::vector<float> dUq(qU.size()), dVq(qV.size());
  for (size_t i = 0; i < qU.size(); ++i) { dUq[i] = pUq[i] - qU[i]; dVq[i] = pVq[i] - qV[i]; }
  // Pixel guided luma.
  std::vector<float> epsPix(n);
  for (size_t i = 0; i < n; ++i) epsPix[i] = kNr * kNr * varCode[i];
  std::vector<float> qPix = guidedSelfPlane(Yc, epsPix, w, h, 2);
  std::vector<float> Yo(n), Uo(n), Vo(n);
  std::vector<float> YoBase(n);
  for (size_t i = 0; i < n; ++i) YoBase[i] = qPix[i] + nrKeep * (Yc[i] - qPix[i]);
  upBilinearAdd(dYq, qw, qh, w, h, YoBase, Yo);
  upBilinearAdd(dUq, qw, qh, w, h, U, Uo);
  upBilinearAdd(dVq, qw, qh, w, h, V, Vo);
  parallelBlocks(h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < w; ++x) {
        const size_t i = (size_t)y * w + x;
        const size_t i3 = i * 3;
        const float Ro = Yo[i] + Vo[i];
        const float Bo = Yo[i] + Uo[i];
        const float Go = (Yo[i] - 0.2126f * Ro - 0.0722f * Bo) / 0.7152f;
        img.px[i3] = srgbDec169(std::clamp(Ro, 0.f, 1.f)) / E;
        img.px[i3 + 1] = srgbDec169(std::clamp(Go, 0.f, 1.f)) / E;
        img.px[i3 + 2] = srgbDec169(std::clamp(Bo, 0.f, 1.f)) / E;
      }
  });
  (void)cR; (void)cG; (void)cB;
  return 0.55f * sigInLin;  // residual approx after lite NR (documented)
}

}  // namespace fc
