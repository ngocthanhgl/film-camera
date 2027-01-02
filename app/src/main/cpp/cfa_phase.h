#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>

namespace fc {

using BayerTile = std::array<uint8_t, 4>;
using CfaPlaneColors = std::array<uint8_t, 3>;

struct BayerPhaseResolution {
  BayerTile pattern{};
  bool authoritative = false;
  bool refined = false;
  double fallbackCost = -1.0;
  double selectedCost = -1.0;
  double greenRatio = 0.0;
};

inline bool isStandardBayerPattern(const BayerTile& pattern,
                                   const CfaPlaneColors& planeColor) {
  int counts[3] = {};
  for (uint8_t plane : pattern) {
    if (plane >= planeColor.size() || planeColor[plane] > 2) return false;
    ++counts[planeColor[plane]];
  }
  return counts[0] == 1 && counts[1] == 2 && counts[2] == 1;
}

inline BayerTile defaultRggbPattern(const CfaPlaneColors& planeColor) {
  auto planeFor = [&](uint8_t color) {
    for (uint8_t plane = 0; plane < planeColor.size(); ++plane)
      if (planeColor[plane] == color) return plane;
    return color;
  };
  return {planeFor(0), planeFor(1), planeFor(1), planeFor(2)};
}

inline BayerPhaseResolution resolveBayerPhase(
    const BayerTile& declaredPattern, bool declarationPresent,
    const CfaPlaneColors& planeColor, const std::array<double, 4>& parityMeans,
    const std::array<double, 3>& neutral) {
  BayerPhaseResolution result;
  if (declarationPresent && isStandardBayerPattern(declaredPattern, planeColor)) {
    result.pattern = declaredPattern;
    result.authoritative = true;
    return result;
  }

  const BayerTile fallback = defaultRggbPattern(planeColor);
  result.pattern = fallback;
  for (double value : neutral) {
    if (!std::isfinite(value) || value <= 0.0) return result;
  }

  struct Candidate {
    BayerTile pattern;
    double cost;
    double greenRatio;
    bool greenDominates;
  };
  Candidate candidates[4];
  int n = 0;
  for (int oy = 0; oy < 2; ++oy) {
    for (int ox = 0; ox < 2; ++ox) {
      Candidate candidate{};
      double sum[3] = {};
      int count[3] = {};
      for (int sy = 0; sy < 2; ++sy) {
        for (int sx = 0; sx < 2; ++sx) {
          const int i = sy * 2 + sx;
          const uint8_t plane = fallback[((sy + oy) & 1) * 2 + ((sx + ox) & 1)];
          const uint8_t color = plane < planeColor.size() ? planeColor[plane] : 3;
          candidate.pattern[i] = plane;
          if (color > 2) continue;
          sum[color] += parityMeans[i];
          ++count[color];
        }
      }
      if (count[0] != 1 || count[1] != 2 || count[2] != 1) continue;
      double mean[3];
      for (int c = 0; c < 3; ++c) mean[c] = sum[c] / count[c];
      const double green = std::max(mean[1], 1e-9);
      const double redRatio = mean[0] / green;
      const double blueRatio = mean[2] / green;
      const double neutralRedRatio = neutral[0] / std::max(neutral[1], 1e-9);
      const double neutralBlueRatio = neutral[2] / std::max(neutral[1], 1e-9);
      candidate.cost =
          std::pow(std::log(std::max(redRatio, 1e-9) / neutralRedRatio), 2.0) +
          std::pow(std::log(std::max(blueRatio, 1e-9) / neutralBlueRatio), 2.0);
      const double brightest = std::max(mean[0], mean[2]);
      if (brightest > green) candidate.cost += (brightest - green) / green * 6.0;
      candidate.greenRatio = green / std::max(brightest, 1e-9);
      candidate.greenDominates = green > 1.02 * brightest;
      candidates[n++] = candidate;
    }
  }
  if (n != 4) return result;

  std::sort(candidates, candidates + n,
            [](const Candidate& a, const Candidate& b) { return a.cost < b.cost; });
  result.fallbackCost = candidates[0].cost;
  result.selectedCost = candidates[0].cost;
  result.greenRatio = candidates[0].greenRatio;
  // Scene averages are only a conservative fallback when the DNG declaration
  // cannot identify a standard Bayer tile; ambiguous or poor fits keep RGGB.
  if (candidates[0].greenDominates && candidates[0].cost < 0.5 &&
      candidates[0].cost * 2.0 < candidates[1].cost) {
    result.pattern = candidates[0].pattern;
    result.refined = true;
  }
  return result;
}

}  // namespace fc
