#pragma once
// Film grain: port of spektrafilm model/grain.py math (layer particle model,
// poisson-binomial, sublayers, micro-structure, blur pair).
// RNG differs from numpy/scipy (own PCG32, seeded per reference seed scheme
// ch + sublayer*10) — grain is stochastic; §13 validates RMS statistics, not pixels.
#include "pack.h"
#include "spatial.h"

namespace fc {

// densityCurves: (n,4) logE + final normalized density per channel (film_curves.f32, NaN-filtered by loader)
// layers: (n,9) layout log-point x channel x sublayer (film_layers.f32), n = nLayersPts
// positive: profile_type == positive (silver = dmax - density in layer interp)
// cmy: interleaved density image, modified in place.
void applyGrain(Image3& cmy, float pixelSizeUm, const Pack& pack,
                const std::vector<float>& densityCurves /*n x4*/,
                const std::vector<float>& layers /*n x9*/, bool positive, float grainScale, float grainSize = 1.f);

// Digital-sim grain (beta.61 Mode B, design section 3): post-tone additive
// Gaussian noise, midtone-weighted envelope, single-channel blur per channel.
// amt = sim.grainAmount * grainScale * isoSq (isoSq = f_iso^2 from the shared
// ISO factor formula); NOT the density particle model above.
void applyDigitalGrain(Image3& img, const SimPack& sim, float grainScale, float grainSize, float isoSq);

// Mode B lite NR (beta.64 Stage 6b): sim-prototyped guided denoise on the
// scene-linear image (pre-LUT): quarter-res luma-guided chroma + pixel guided
// luma (Grain NR-4 keeps), strength from the measured (S,O) profile. Bypassed
// at/below the ISO72-equivalent measured-sigma floor (texture retention).
// Returns the post-NR midtone noise sigma in linear units (for grain top-up);
// 0 when no measurement was supplied. Mode A never calls this.
float denoiseLiteModeB(Image3& img, float Sfit, float Ofit);

}  // namespace fc
