#include "app/src/main/cpp/cfa_phase.h"

#include <array>
#include <cassert>

int main() {
  const fc::CfaPlaneColors planes = {0, 1, 2};
  const std::array<double, 4> sceneMeans = {0.8, 0.4, 0.2, 0.8};
  const std::array<double, 3> neutral = {0.5, 1.0, 0.25};
  const fc::BayerTile declared = {2, 1, 1, 0};

  const auto authoritative =
      fc::resolveBayerPhase(declared, true, planes, sceneMeans, neutral);
  assert(authoritative.authoritative);
  assert(!authoritative.refined);
  assert(authoritative.pattern == declared);

  const auto fallback =
      fc::resolveBayerPhase({0, 0, 0, 0}, false, planes, sceneMeans, neutral);
  assert(!fallback.authoritative);
  assert(fallback.refined);
  assert((fallback.pattern == fc::BayerTile{1, 0, 2, 1}));

  const auto ambiguous = fc::resolveBayerPhase(
      {0, 0, 0, 0}, false, planes, {0.5, 0.5, 0.5, 0.5}, {1.0, 1.0, 1.0});
  assert(!ambiguous.refined);
  assert((ambiguous.pattern == fc::BayerTile{0, 1, 1, 2}));
}
