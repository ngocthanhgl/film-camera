#include "color.h"

#include <cmath>

namespace fc {

Mat3 mul(const Mat3& a, const Mat3& b) {
  Mat3 r{};
  for (int i = 0; i < 3; ++i)
    for (int j = 0; j < 3; ++j) {
      float s = 0.f;
      for (int k = 0; k < 3; ++k) s += a[i][k] * b[k][j];
      r[i][j] = s;
    }
  return r;
}

std::array<float, 3> matVec(const Mat3& a, const std::array<float, 3>& v) {
  return {a[0][0] * v[0] + a[0][1] * v[1] + a[0][2] * v[2],
          a[1][0] * v[0] + a[1][1] * v[1] + a[1][2] * v[2],
          a[2][0] * v[0] + a[2][1] * v[1] + a[2][2] * v[2]};
}

Mat3 inverse(const Mat3& a) {
  float det = a[0][0] * (a[1][1] * a[2][2] - a[1][2] * a[2][1])
            - a[0][1] * (a[1][0] * a[2][2] - a[1][2] * a[2][0])
            + a[0][2] * (a[1][0] * a[2][1] - a[1][1] * a[2][0]);
  float inv = 1.f / det;
  Mat3 r{};
  r[0][0] =  (a[1][1] * a[2][2] - a[1][2] * a[2][1]) * inv;
  r[0][1] = -(a[0][1] * a[2][2] - a[0][2] * a[2][1]) * inv;
  r[0][2] =  (a[0][1] * a[1][2] - a[0][2] * a[1][1]) * inv;
  r[1][0] = -(a[1][0] * a[2][2] - a[1][2] * a[2][0]) * inv;
  r[1][1] =  (a[0][0] * a[2][2] - a[0][2] * a[2][0]) * inv;
  r[1][2] = -(a[0][0] * a[1][2] - a[0][2] * a[1][0]) * inv;
  r[2][0] =  (a[1][0] * a[2][1] - a[1][1] * a[2][0]) * inv;
  r[2][1] = -(a[0][0] * a[2][1] - a[0][1] * a[2][0]) * inv;
  r[2][2] =  (a[0][0] * a[1][1] - a[0][1] * a[1][0]) * inv;
  return r;
}

namespace {
std::array<float, 3> xyToXyz(Xy xy) {  // Y = 1
  return {xy.x / xy.y, 1.f, (1.f - xy.x - xy.y) / xy.y};
}
}  // namespace

Mat3 rgbToXyz(const Xy primaries[3], Xy white) {
  // P columns = primaries as XYZ (Y=1); solve P * S = W for scales S; M = P * diag(S).
  Mat3 P{};
  for (int c = 0; c < 3; ++c) {
    auto v = xyToXyz(primaries[c]);
    P[0][c] = v[0]; P[1][c] = v[1]; P[2][c] = v[2];
  }
  auto W = xyToXyz(white);
  auto S = matVec(inverse(P), W);
  Mat3 M{};
  for (int r = 0; r < 3; ++r)
    for (int c = 0; c < 3; ++c) M[r][c] = P[r][c] * S[c];
  return M;
}

Mat3 bradfordAdapt(Xy srcWhite, Xy dstWhite) {
  // CAT02 cone matrix (published constants, colour-science CAT02 - the
  // adaptation spektrafilm's scanning stage uses via colour.XYZ_to_RGB
  // default chromatic_adaptation_transform="CAT02"). Was Bradford: measured
  // vs reference golden, Bradford shifts saturated/dark blues by up to +33%
  // relative (beta.51 audit). Function name kept for call-site stability.
  static const float B[3][3] = {{0.7328000f, 0.4296000f, -0.1624000f},
                                {-0.7036000f, 1.6975000f, 0.0061000f},
                                {0.0030000f, 0.0136000f, 0.9834000f}};
  Mat3 Bm{}; for (int i = 0; i < 3; ++i) for (int j = 0; j < 3; ++j) Bm[i][j] = B[i][j];
  auto coneSrc = matVec(Bm, xyToXyz(srcWhite));
  auto coneDst = matVec(Bm, xyToXyz(dstWhite));
  Mat3 Binv = inverse(Bm);
  Mat3 D{};
  for (int i = 0; i < 3; ++i) D[i][i] = coneDst[i] / coneSrc[i];
  return mul(Binv, mul(D, Bm));
}

}  // namespace fc
