// Minimal 16-bit RGB PNG writer on zlib (already linked for DNG inflate).
// One color type (truecolor, bit depth 16), Paeth filter per row, sRGB or
// Display-P3 cHRM tagging. Deterministic output; no libpng needed.
#pragma once
#include <cstdint>
#include <string>

namespace fc {

// samples: interleaved uint16 RGB, big-endian conversion done inside.
// gamut: 0 = sRGB (writes sRGB+gAMA), 1 = Display P3 (writes cHRM+gAMA).
// Returns false on any IO/deflate failure.
bool writePng16(const std::string& outPath, const uint16_t* samples, int w, int h, int gamut);

}  // namespace fc
