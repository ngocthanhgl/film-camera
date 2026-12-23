#pragma once
// Colour matrices derived from published primaries/whitepoints (no invented values).
// Verification: matrices cross-checked against colour-science (see tools/verify_matrices.py notes in repo history / CI validate).
#include <array>

namespace fc {

struct Mat3 {
  float m[3][3]{};
  float* operator[](int r) { return m[r]; }
  const float* operator[](int r) const { return m[r]; }
};

Mat3 mul(const Mat3& a, const Mat3& b);
Mat3 inverse(const Mat3& a);  // caller guarantees nonsingular
std::array<float, 3> matVec(const Mat3& a, const std::array<float, 3>& v);

struct Xy { float x, y; };

// RGB->XYZ matrix from primaries + whitepoint (standard derivation: P = [R G B] columns
// with xy->XYZ (Y=1), scales solved so white maps to whitepoint XYZ (Y=1)).
Mat3 rgbToXyz(const Xy primaries[3], Xy white);

// Bradford chromatic adaptation matrix from source white xy to dest white xy.
Mat3 bradfordAdapt(Xy srcWhite, Xy dstWhite);

inline const Xy kD50{0.3457f, 0.3585f};
inline const Xy kD65{0.3127f, 0.3290f};
inline const Xy kProPhotoPrim[3] = {{0.7347f, 0.2653f}, {0.1596f, 0.8404f}, {0.0366f, 0.0001f}};
inline const Xy kSrgbPrim[3] = {{0.64f, 0.33f}, {0.30f, 0.60f}, {0.15f, 0.06f}};
inline const Xy kP3Prim[3] = {{0.680f, 0.320f}, {0.265f, 0.690f}, {0.150f, 0.060f}};
// ITU-R BT.2020 primaries (== Fujifilm F-Gamut primaries), D65.
inline const Xy kRec2020Prim[3] = {{0.708f, 0.292f}, {0.170f, 0.797f}, {0.131f, 0.046f}};

// XYZ(D50) -> linear ProPhoto (native D50 working space).
inline Mat3 xyzToProPhoto() { return inverse(rgbToXyz(kProPhotoPrim, kD50)); }
// Linear ProPhoto -> XYZ(D50).
inline Mat3 proPhotoToXyz() { return rgbToXyz(kProPhotoPrim, kD50); }
// Linear ProPhoto -> linear sRGB (via XYZ D50 -> Bradford -> XYZ D65 -> sRGB).
// NOTE: XYZ->RGB is inverse(rgbToXyz(...)) — verified vs colour-science.
inline Mat3 proPhotoToSrgb() {
  return mul(inverse(rgbToXyz(kSrgbPrim, kD65)), mul(bradfordAdapt(kD50, kD65), proPhotoToXyz()));
}
// Linear ProPhoto -> linear Display P3 (D65).
inline Mat3 proPhotoToP3() {
  return mul(inverse(rgbToXyz(kP3Prim, kD65)), mul(bradfordAdapt(kD50, kD65), proPhotoToXyz()));
}

}  // namespace fc
