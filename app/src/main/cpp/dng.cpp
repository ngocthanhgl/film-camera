// DNG parser + develop (see dng.h). TIFF/DNG tag constants per DNG spec.
#include "dng.h"

#include "color.h"
#include "spatial.h"

#include <zlib.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <map>
#include <thread>
#include <vector>

namespace fc {
namespace {

struct Tags {
  std::map<uint32_t, std::vector<double>> num;   // numeric tags as double (rationals evaluated)
  std::map<uint32_t, std::vector<uint8_t>> bytes;
  bool has(uint32_t t) const { return num.count(t) || bytes.count(t); }
  double get(uint32_t t, double def = 0) const {
    auto it = num.find(t);
    return (it != num.end() && !it->second.empty()) ? it->second[0] : def;
  }
  const std::vector<double>* arr(uint32_t t) const {
    auto it = num.find(t);
    return it != num.end() ? &it->second : nullptr;
  }
};

uint16_t rd16(const std::vector<uint8_t>& b, size_t off, bool le) {
  return le ? (uint16_t)(b[off] | (b[off + 1] << 8)) : (uint16_t)((b[off] << 8) | b[off + 1]);
}
uint32_t rd32(const std::vector<uint8_t>& b, size_t off, bool le) {
  return le ? (uint32_t)b[off] | ((uint32_t)b[off + 1] << 8) | ((uint32_t)b[off + 2] << 16) | ((uint32_t)b[off + 3] << 24)
            : ((uint32_t)b[off] << 24) | ((uint32_t)b[off + 1] << 16) | ((uint32_t)b[off + 2] << 8) | (uint32_t)b[off + 3];
}

int typeSize(uint16_t t) {
  switch (t) {
    case 1: case 2: case 6: case 7: return 1;
    case 3: case 8: return 2;
    case 4: case 9: case 11: return 4;
    case 5: case 10: case 12: return 8;
    default: return 1;
  }
}

bool parseIfd(const std::vector<uint8_t>& buf, uint32_t off, bool le, Tags& tags) {
  // 64-bit bounds math: uint32 off+2 wraps near 4GB and would pass the check.
  if ((uint64_t)off + 2 > buf.size()) return false;
  uint32_t n = rd16(buf, off, le);
  if ((uint64_t)off + 2 + (uint64_t)n * 12 > buf.size()) return false;
  for (uint32_t i = 0; i < n; ++i) {
    size_t e = off + 2 + (size_t)i * 12;
    uint32_t tag = rd16(buf, e, le);
    uint16_t type = rd16(buf, e + 2, le);
    uint32_t count = rd32(buf, e + 4, le);
    size_t total = (size_t)typeSize(type) * count;
    size_t voff = (total <= 4) ? e + 8 : rd32(buf, e + 8, le);
    if (voff + total > buf.size()) continue;
    if (type == 1 || type == 2 || type == 6 || type == 7) {
      std::vector<uint8_t> v(buf.begin() + voff, buf.begin() + voff + total);
      tags.bytes[tag] = std::move(v);
      tags.num[tag].assign(v.begin(), v.end());
      continue;
    }
    std::vector<double> vals;
    vals.reserve(count);
    for (uint32_t k = 0; k < count; ++k) {
      size_t o = voff + (size_t)k * typeSize(type);
      switch (type) {
        case 3: vals.push_back(rd16(buf, o, le)); break;
        case 4: vals.push_back((double)rd32(buf, o, le)); break;
        case 8: { int16_t v = (int16_t)rd16(buf, o, le); vals.push_back(v); break; }
        case 9: vals.push_back((double)(int32_t)rd32(buf, o, le)); break;
        case 5: { uint32_t num = rd32(buf, o, le), den = rd32(buf, o + 4, le); vals.push_back(den ? (double)num / den : 0); break; }
        case 10: { int32_t num = (int32_t)rd32(buf, o, le), den = (int32_t)rd32(buf, o + 4, le); vals.push_back(den ? (double)num / den : 0); break; }
        case 11: { uint32_t u = rd32(buf, o, le); float f; std::memcpy(&f, &u, 4); vals.push_back(f); break; }
        case 12: { uint64_t u = 0; for (int q = 0; q < 8; ++q) u |= (uint64_t)buf[o + q] << (le ? 8 * q : 8 * (7 - q)); double d; std::memcpy(&d, &u, 8); vals.push_back(d); break; }
        default: vals.push_back(0); break;
      }
    }
    tags.num[tag] = std::move(vals);
  }
  return true;
}

bool inflateData(const uint8_t* src, size_t srcLen, size_t maxOut, std::vector<uint8_t>& out) {
  z_stream zs{};
  if (inflateInit(&zs) != Z_OK) return false;
  zs.next_in = const_cast<Bytef*>(src);
  zs.avail_in = (uInt)srcLen;
  uint8_t chunk[65536];
  int ret;
  do {
    zs.next_out = chunk;
    zs.avail_out = sizeof(chunk);
    uInt inBefore = zs.avail_in;
    ret = inflate(&zs, Z_NO_FLUSH);
    if (ret != Z_OK && ret != Z_STREAM_END && ret != Z_BUF_ERROR) { inflateEnd(&zs); return false; }
    size_t have = sizeof(chunk) - zs.avail_out;
    // No-progress guard: a corrupt/truncated stream inside its declared byte count
    // returns Z_BUF_ERROR forever; bail out instead of spinning (job hang).
    if (have == 0 && zs.avail_in == inBefore && ret != Z_STREAM_END) { inflateEnd(&zs); return false; }
    if (have > maxOut - std::min(out.size(), maxOut)) { inflateEnd(&zs); return false; }
    out.insert(out.end(), chunk, chunk + have);
    if (ret == Z_BUF_ERROR && zs.avail_in == 0) { inflateEnd(&zs); return false; }
  } while (ret != Z_STREAM_END);
  inflateEnd(&zs);
  return true;
}

void applyPredictor(std::vector<uint16_t>& data, int width, int rows, int predictor, int bits) {
  if (predictor != 2) return;
  parallelBlocks(rows, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
      for (int x = 1; x < width; ++x) {
        size_t i = (size_t)y * width + x;
        if (bits == 8) {
          data[i] = (uint16_t)(uint8_t)(data[i] + data[i - 1]);
        } else {
          data[i] = (uint16_t)(data[i] + data[i - 1]);
        }
      }
  });
}

// --- Lens shading map sidecar (Camera2 STATISTICS_LENS_SHADING_CORRECTION_MAP) ---
// Written by Camera2Controller as `frame_####.lsm` next to the DNG: magic "FLSM",
// int32 version=1, int32 cols (N), int32 rows (M), all big-endian, then rows*cols*4
// big-endian float32 gains row-major per sample [R, Geven, Godd, B]. The map spans
// the whole active pixel array (unaffected by crop); sample (x,y) sits at pixel
// ((W-1)/(N-1)*x, (H-1)/(M-1)*y), bilinearly interpolated. Missing/corrupt map is
// non-fatal: the DNG still develops unchanged (no shading correction).
struct LensShading {
  int cols = 0, rows = 0;
  std::vector<float> gains;  // rows*cols*4, order R, Geven, Godd, B
  bool valid = false;
};

uint32_t rd32be(const std::vector<uint8_t>& b, size_t o) {
  return ((uint32_t)b[o] << 24) | ((uint32_t)b[o + 1] << 16) | ((uint32_t)b[o + 2] << 8) | (uint32_t)b[o + 3];
}
float rdF32be(const std::vector<uint8_t>& b, size_t o) {
  uint32_t u = rd32be(b, o);
  float f;
  std::memcpy(&f, &u, 4);
  return f;
}

LensShading loadLensShading(const std::string& dngPath) {
  LensShading m;
  std::string lsmPath;
  if (dngPath.size() > 4 && dngPath.compare(dngPath.size() - 4, 4, ".dng") == 0)
    lsmPath = dngPath.substr(0, dngPath.size() - 4) + ".lsm";
  else
    return m;
  std::ifstream in(lsmPath, std::ios::binary);
  if (!in) return m;
  std::vector<uint8_t> buf((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
  if (buf.size() < 16) return m;
  if (!(buf[0] == 'F' && buf[1] == 'L' && buf[2] == 'S' && buf[3] == 'M')) return m;
  if (rd32be(buf, 4) != 1) return m;
  uint32_t cols = rd32be(buf, 8), rows = rd32be(buf, 12);
  if (cols == 0 || rows == 0 || cols > 256 || rows > 256) return m;
  size_t count = (size_t)cols * rows * 4;
  if (buf.size() != 16 + count * 4) return m;
  std::vector<float> gains(count);
  for (size_t i = 0; i < count; ++i) {
    float g = rdF32be(buf, 16 + i * 4);
    if (!std::isfinite(g) || g <= 0.f) return LensShading{};
    gains[i] = std::min(g, 64.f);
  }
  m.gains = std::move(gains);
  m.cols = (int)cols;
  m.rows = (int)rows;
  m.valid = true;
  return m;
}

// --- OpcodeList2 GainMap fallback (beta.37) ---
// DNG GainMap opcodes (id 9) carry per-CFA-site lens-shading gains inside the
// DNG itself (Android DngCreator writes them from the same CaptureResult
// shading map as the .lsm sidecar). Layout verified on vivo DNGs (0120/0129):
// count u32BE, then per opcode id/version/flags/paramBytes u32BE, then params:
// Area{Top,Left,Bottom,Right,Plane,Planes,RowPitch,ColPitch} u32BE x8,
// MapPointsV/H u32BE, SpacingV/H float64BE, OriginV/H float64BE, MapPlanes
// u32BE (76 bytes), then MapPointsV*MapPointsH*MapPlanes float32BE gains.
// Applied ONLY when no valid .lsm sidecar exists (never both: double-apply
// would corner-correct ~x16). Any parse failure => no shading (legacy).
double rdF64be(const std::vector<uint8_t>& b, size_t o) {
  uint64_t u = 0;
  for (int i = 0; i < 8; ++i) u = (u << 8) | b[o + i];
  double d;
  std::memcpy(&d, &u, 8);
  return d;
}

struct OpcodeGainMap {
  uint32_t top = 0, left = 0, bottom = 0, right = 0;
  uint32_t plane = 0, planes = 1, rowPitch = 1, colPitch = 1;
  uint32_t mapPointsV = 0, mapPointsH = 0, mapPlanes = 0;
  double spacingV = 0, spacingH = 0, originV = 0, originH = 0;
  std::vector<float> gains;  // mapPlanes * mapPointsV * mapPointsH, row-major
};

std::vector<OpcodeGainMap> loadOpcodeGainMaps(const Tags& tags) {
  std::vector<OpcodeGainMap> out;
  auto it = tags.bytes.find(51009);  // OpcodeList2 (type 7 -> bytes map)
  if (it == tags.bytes.end()) return out;
  const std::vector<uint8_t>& op = it->second;
  if (op.size() < 4) return out;
  uint32_t count = rd32be(op, 0);
  if (count == 0 || count > 64) return out;
  size_t pos = 4;
  for (uint32_t k = 0; k < count; ++k) {
    if (pos + 16 > op.size()) return {};
    uint32_t id = rd32be(op, pos);
    uint32_t pbytes = rd32be(op, pos + 12);
    if (pos + 16 + (size_t)pbytes > op.size()) return {};
    if (id == 9) {  // GainMap: strict parse, any inconsistency voids the source
      if (pbytes < 76) return {};
      OpcodeGainMap g;
      size_t pp = pos + 16;
      g.top = rd32be(op, pp); g.left = rd32be(op, pp + 4);
      g.bottom = rd32be(op, pp + 8); g.right = rd32be(op, pp + 12);
      g.plane = rd32be(op, pp + 16); g.planes = rd32be(op, pp + 20);
      g.rowPitch = rd32be(op, pp + 24); g.colPitch = rd32be(op, pp + 28);
      g.mapPointsV = rd32be(op, pp + 32); g.mapPointsH = rd32be(op, pp + 36);
      g.spacingV = rdF64be(op, pp + 40); g.spacingH = rdF64be(op, pp + 48);
      g.originV = rdF64be(op, pp + 56); g.originH = rdF64be(op, pp + 64);
      g.mapPlanes = rd32be(op, pp + 72);
      size_t ng = (size_t)g.mapPointsV * g.mapPointsH * g.mapPlanes;
      if (g.mapPointsV < 2 || g.mapPointsV > 256 || g.mapPointsH < 2 || g.mapPointsH > 256 ||
          g.mapPlanes < 1 || g.mapPlanes > 8 || g.rowPitch < 1 || g.colPitch < 1 ||
          !(g.right > g.left) || !(g.bottom > g.top) ||
          !(g.spacingV > 0) || !(g.spacingH > 0) ||
          !std::isfinite(g.spacingV) || !std::isfinite(g.spacingH) ||
          !std::isfinite(g.originV) || !std::isfinite(g.originH) ||
          pbytes < 76 + ng * 4) {
        return {};
      }
      g.gains.resize(ng);
      for (size_t i = 0; i < ng; ++i) {
        float v = rdF32be(op, pp + 76 + i * 4);
        if (!std::isfinite(v) || !(v > 0.f) || v > 64.f) return {};
        g.gains[i] = v;
      }
      out.push_back(std::move(g));
    }
    pos += 16 + (size_t)pbytes;
  }
  return out;
}

// Bilinear sample of one GainMap at full-image coords (gx, gy): area-relative
// fractional position, origin/spacing in area fractions, clamped to the map.
float sampleOpcodeGain(const OpcodeGainMap& g, int gx, int gy, int siteColor) {
  double vRel = (double)(gy - (int)g.top) / (double)(g.bottom - g.top);
  double uRel = (double)(gx - (int)g.left) / (double)(g.right - g.left);
  double fv = (vRel - g.originV) / g.spacingV;
  double fu = (uRel - g.originH) / g.spacingH;
  fv = std::clamp(fv, 0.0, (double)g.mapPointsV - 1.0);
  fu = std::clamp(fu, 0.0, (double)g.mapPointsH - 1.0);
  int iy0 = (int)std::floor(fv), ix0 = (int)std::floor(fu);
  int iy1 = std::min(iy0 + 1, (int)g.mapPointsV - 1);
  int ix1 = std::min(ix0 + 1, (int)g.mapPointsH - 1);
  float fy = (float)(fv - iy0), fx = (float)(fu - ix0);
  int planeIdx = 0;
  if (g.planes > 1) {
    int pi = siteColor - (int)g.plane;
    planeIdx = std::clamp(pi, 0, (int)g.mapPlanes - 1);
  }
  const float* base = &g.gains[(size_t)planeIdx * g.mapPointsV * g.mapPointsH];
  auto at = [&](int y, int x) -> float { return base[(size_t)y * g.mapPointsH + x]; };
  float top = at(iy0, ix0) * (1.f - fx) + at(iy0, ix1) * fx;
  float bot = at(iy1, ix0) * (1.f - fx) + at(iy1, ix1) * fx;
  return top * (1.f - fy) + bot * fy;
}

float sampleLensShading(const LensShading& m, int chan, float u, float v) {
  u = std::clamp(u, 0.f, (float)(m.cols - 1));
  v = std::clamp(v, 0.f, (float)(m.rows - 1));
  int x0 = (int)u, y0 = (int)v;
  int x1 = std::min(x0 + 1, m.cols - 1), y1 = std::min(y0 + 1, m.rows - 1);
  float fx = u - (float)x0, fy = v - (float)y0;
  auto at = [&](int x, int y) -> float {
    return m.gains[((size_t)y * m.cols + x) * 4 + chan];
  };
  float top = at(x0, y0) * (1.f - fx) + at(x1, y0) * fx;
  float bot = at(x0, y1) * (1.f - fx) + at(x1, y1) * fx;
  return top * (1.f - fy) + bot * fy;
}

}  // namespace


// --- Sensor noise profile denoise (beta.51 C3) ---
// Model: sigma(x) = sqrt(S*x + O) on the normalized mosaic plane (Android
// CaptureResult.SENSOR_NOISE_PROFILE pairs). Primary source: sidecar JSON
// "noiseProfile" (4 pairs, CFA raster order, captured per-frame). Fallback:
// DNG tag 51041 (3 pairs by colour plane, written by DngCreator when the HAL
// supplies a profile; vivo verified present with O=0). Calibration constant
// measured on vivo DNGs 0147/0149/0088 (predicted vs flat-patch sigma ratios
// 0.53-1.12 across ISO 72-1562): kNoiseCalib=0.85, gate sigma(0.18)>=0.0085
// keeps low-ISO frames byte-identical to the legacy path.
struct NoiseProfile {
  float S[4] = {0.f, 0.f, 0.f, 0.f};  // by raster index (n==4) or colour (n<=3)
  float O[4] = {0.f, 0.f, 0.f, 0.f};
  int n = 0;      // 0 invalid, 1 mono, 3 colour, 4 raster
  int src = 0;    // 1 sidecar, 2 DNG tag
  bool valid() const { return n > 0; }
};

NoiseProfile loadNoiseProfile(const std::string& dngPath, const Tags& tags) {
  NoiseProfile np;
  auto accept = [&](const std::vector<std::pair<double, double>>& pairs, int src) -> bool {
    if (pairs.size() != 1 && pairs.size() != 3 && pairs.size() != 4) return false;
    for (auto& pr : pairs) {
      if (!std::isfinite(pr.first) || !std::isfinite(pr.second)) return false;
      if (pr.first < 0.0 || pr.second < 0.0) return false;
      if (std::sqrt(pr.first + pr.second) > 0.25) return false;
    }
    np.n = (int)pairs.size();
    np.src = src;
    for (size_t i = 0; i < pairs.size(); ++i) {
      np.S[i] = (float)pairs[i].first;
      np.O[i] = (float)pairs[i].second;
    }
    return true;
  };
  // Primary: sidecar JSON written at capture ("noiseProfile":[[S,O],...]).
  if (dngPath.size() > 4 && dngPath.compare(dngPath.size() - 4, 4, ".dng") == 0) {
    const std::string jpath = dngPath.substr(0, dngPath.size() - 4) + ".json";
    std::ifstream in(jpath);
    if (in) {
      std::string txt((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
      if (txt.size() > 64 * 1024) txt.resize(64 * 1024);
      const size_t kpos = txt.find("\"noiseProfile\"");
      if (kpos != std::string::npos) {
        const char* cur = txt.c_str() + kpos;
        const char* arr = std::strchr(cur, '[');
        std::vector<std::pair<double, double>> pairs;
        if (arr) {
          ++arr;
          while (*arr && *arr != ']') {
            if (*arr == '[') {
              ++arr;
              char* e1 = nullptr; char* e2 = nullptr;
              const double a = std::strtod(arr, &e1);
              if (e1 == arr) break;
              const char* comma = std::strchr(e1, ',');
              if (!comma) break;
              const double b = std::strtod(comma + 1, &e2);
              if (e2 == comma + 1) break;
              pairs.emplace_back(a, b);
              arr = e2;
            } else {
              ++arr;
            }
          }
        }
        if (accept(pairs, 1)) return np;
      }
    }
  }
  // Fallback: DNG NoiseProfile tag 51041 (doubles; 6 = 3 colour pairs,
  // 7 = sensitivity + 3 pairs by colour).
  if (auto* v = tags.arr(51041)) {
    std::vector<std::pair<double, double>> pairs;
    size_t off = (v->size() == 7) ? 1 : 0;
    if (v->size() == 6 || v->size() == 7) {
      for (size_t i = off; i + 1 < v->size(); i += 2) pairs.emplace_back((*v)[i], (*v)[i + 1]);
      if (accept(pairs, 2)) return np;
    }
  }
  return np;
}

// A-trous B3 wavelet soft-threshold denoise on one CFA subplane (stride-2
// extracted). Signal-dependent sigma from the lowpass estimate; details
// below threshold are shrunk, approximation untouched beyond that.
void denoiseSubplane(std::vector<float>& a, int w, int h, float S, float O,
                     const float kLev[3], float calib) {
  static const float kNu[3] = {0.891f, 0.201f, 0.086f};
  static const float kB3[5] = {1.f / 16.f, 4.f / 16.f, 6.f / 16.f, 4.f / 16.f, 1.f / 16.f};
  std::vector<float> blur((size_t)w * h), tmp((size_t)w * h);
  auto at = [&](const std::vector<float>& v, int x, int y) -> float {
    return v[(size_t)std::clamp(y, 0, h - 1) * w + std::clamp(x, 0, w - 1)];
  };
  for (int lev = 0; lev < 3; ++lev) {
    const int step = 1 << lev;
    // Horizontal dilated B3.
    parallelBlocks(h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < w; ++x) {
          float s = 0.f;
          for (int t = -2; t <= 2; ++t) s += kB3[t + 2] * at(a, x + t * step, y);
          tmp[(size_t)y * w + x] = s;
        }
    });
    // Vertical dilated B3.
    parallelBlocks(h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < w; ++x) {
          float s = 0.f;
          for (int t = -2; t <= 2; ++t) s += kB3[t + 2] * at(tmp, x, y + t * step);
          blur[(size_t)y * w + x] = s;
        }
    });
    const float kT = kLev[lev] * kNu[lev] * calib;
    parallelBlocks(h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < w; ++x) {
          const size_t i = (size_t)y * w + x;
          const float sig = std::sqrt(S * std::clamp(blur[i], 0.f, 1.f) + O);
          const float T = kT * sig;
          const float d = a[i] - blur[i];
          const float ad = std::fabs(d);
          a[i] = blur[i] + (ad > T ? (d > 0.f ? ad - T : T - ad) : 0.f);
        }
    });
  }
}

LinearImage developDngToLinear(const std::string& path, int forcedCwDegrees, bool measureNoise) {
  LinearImage result;
  // fread load (beta.34): same bytes as the old istreambuf read, no per-byte
  // iterator overhead on multi-MB DNGs.
  std::vector<uint8_t> buf;
  {
    std::FILE* fin = std::fopen(path.c_str(), "rb");
    if (!fin) { result.error = "cannot open DNG"; return result; }
    bool rdOk = std::fseek(fin, 0, SEEK_END) == 0;
    long fsz = rdOk ? std::ftell(fin) : -1;
    rdOk = rdOk && fsz >= 0 && std::fseek(fin, 0, SEEK_SET) == 0;
    if (rdOk) {
      buf.resize((size_t)fsz);
      rdOk = fsz == 0 || std::fread(buf.data(), 1, (size_t)fsz, fin) == (size_t)fsz;
    }
    std::fclose(fin);
    if (!rdOk) { result.error = "cannot read DNG"; return result; }
  }
  if (buf.size() < 8) { result.error = "DNG too small"; return result; }
  bool le;
  if (buf[0] == 'I' && buf[1] == 'I') le = true;
  else if (buf[0] == 'M' && buf[1] == 'M') le = false;
  else { result.error = "not TIFF"; return result; }
  if (rd16(buf, 2, le) != 42) { result.error = "TIFF magic != 42"; return result; }
  Tags tags;
  if (!parseIfd(buf, rd32(buf, 4, le), le, tags)) { result.error = "IFD parse failed"; return result; }
  // Raw data sometimes lives in a SubIFD (thumbnail/EXIF preview in IFD0): if the
  // first IFD has no strips/tiles, follow the first SubIFD that does.
  if (!tags.has(273) && !tags.has(324)) {
    if (auto* subs = tags.arr(330); subs && !subs->empty()) {
      for (double subOff : *subs) {
        if (!std::isfinite(subOff) || subOff < 0 || subOff > 0xFFFFFFFFull) continue;
        Tags sub;
        if (parseIfd(buf, (uint32_t)subOff, le, sub) && (sub.has(273) || sub.has(324))) {
          tags = std::move(sub);
          break;
        }
      }
    }
  }

  // Safe tag->int: never cast unchecked doubles (NaN/huge/negative) to int (UB).
  auto tagInt = [&](uint32_t t, double def, int lo, int hi, bool& ok) -> int {
    double v = tags.get(t, def);
    ok = std::isfinite(v) && v >= (double)lo && v <= (double)hi;
    return ok ? (int)v : (int)def;
  };
  bool okDim = false;
  int W = tagInt(256, 0, 1, 1000000, okDim);
  int okH = 0; bool okHbool = false;
  int H = tagInt(257, 0, 1, 1000000, okHbool);
  (void)okH;
  if (!okDim || !okHbool || W <= 0 || H <= 0) { result.error = "unsupported dimensions"; return result; }
  if ((int64_t)W * (int64_t)H > 250000000LL) { result.error = "image too large"; return result; }
  bool okBits = false;
  int bits = tagInt(258, 16, 1, 64, okBits);
  if (!okBits || (bits != 8 && bits != 16)) { result.error = "unsupported bits-per-sample"; return result; }
  bool okComp = false;
  int compression = tagInt(259, 1, 0, 100000, okComp);
  if (!okComp) { result.error = "unsupported compression"; return result; }
  bool okPred = false;
  int predictor = tagInt(317, 1, 1, 3, okPred);
  if (!okPred || (predictor != 1 && predictor != 2)) {
    result.error = "unsupported predictor " + std::to_string(predictor);
    return result;
  }
  // SamplesPerPixel must be 1 (single mosaic plane); SampleFormat must be unsigned
  // (1) or unspecified (0). Anything else would demosaic scrambled/signed data.
  if (tags.has(277) && tags.get(277, 1) != 1) { result.error = "unsupported SamplesPerPixel"; return result; }
  if (tags.has(339) && tags.get(339, 1) != 1 && tags.get(339, 1) != 0) {
    result.error = "unsupported SampleFormat";
    return result;
  }

  // --- decode sample plane (uint16 native sample values) ---
  std::vector<uint16_t> samples((size_t)W * H, 0);
  auto decodeBlock = [&](size_t off, size_t byteCount, int dstX, int dstY, int bw, int bh, int strideW, std::vector<uint16_t>& dst, int dstW) -> bool {
    if (bw <= 0 || bh <= 0 || strideW < bw) return false;
    if (off > buf.size() || byteCount > buf.size() - off) return false;
    std::vector<uint8_t> raw;
    const uint8_t* data = buf.data() + off;
    size_t dataLen = byteCount;
    std::vector<uint8_t> inflated;
    size_t need = (size_t)strideW * bh * (bits / 8);
    if (compression == 32946 || compression == 8) {
      if (!inflateData(data, byteCount, need, inflated)) return false;
      data = inflated.data(); dataLen = inflated.size();
    } else if (compression != 1) {
      result.error = "unsupported compression " + std::to_string(compression);
      return false;
    }
    if (dataLen < need) return false;
    std::vector<uint16_t> blk((size_t)strideW * bh);
    if (bits == 16) {
      for (size_t i = 0; i < blk.size(); ++i)
        blk[i] = le ? (uint16_t)(data[i * 2] | (data[i * 2 + 1] << 8))
                    : (uint16_t)((data[i * 2] << 8) | data[i * 2 + 1]);
    } else {
      for (size_t i = 0; i < blk.size(); ++i) blk[i] = data[i];
    }
    applyPredictor(blk, strideW, bh, predictor, bits);
    for (int y = 0; y < bh; ++y)
      for (int x = 0; x < bw; ++x) {
        int gx = dstX + x, gy = dstY + y;
        if (gx >= 0 && gx < W && gy >= 0 && gy < H) dst[(size_t)gy * dstW + gx] = blk[(size_t)y * strideW + x];
      }
    return true;
  };

  bool decoded = false;
  if (tags.has(324)) {  // tiles
    bool okTw = false, okTh = false;
    int tw = tagInt(322, 0, 1, 100000, okTw);
    int th = tagInt(323, 0, 1, 100000, okTh);
    auto* offs = tags.arr(324); auto* counts = tags.arr(325);
    if (okTw && okTh && offs && counts) {
      int tilesX = (W + tw - 1) / tw;
      int tilesY = (H + th - 1) / th;
      size_t required = (size_t)tilesX * tilesY;
      if (offs->size() < required || counts->size() < offs->size()) {
        result.error = "tile offset/count arrays too short";
        return result;
      }
      decoded = true;
      for (size_t t = 0; t < required && decoded; ++t) {
        int tx = (int)(t % tilesX) * tw, ty = (int)(t / tilesX) * th;
        int bw = std::min(tw, W - tx), bh = std::min(th, H - ty);
        // Edge tiles are stored padded to full tw x th (spec): row stride is tw.
        decoded = decodeBlock((size_t)(*offs)[t], (size_t)(*counts)[t], tx, ty, bw, bh, tw, samples, W);
      }
    }
  } else if (tags.has(273)) {  // strips
    auto* offs = tags.arr(273); auto* counts = tags.arr(279);
    bool okRps = false;
    int rowsPerStrip = tagInt(278, H, 1, 1000000, okRps);
    if (!okRps || rowsPerStrip <= 0) rowsPerStrip = H;
    if (offs && counts) {
      size_t required = (size_t)((H + rowsPerStrip - 1) / rowsPerStrip);
      if (offs->size() < required || counts->size() < offs->size()) {
        result.error = "strip offset/count arrays too short";
        return result;
      }
      decoded = true;
      // Beta.34 strip fast paths (bit-identical results):
      // - Uncompressed 16-bit: validate all strips, then memcpy each strip's
      //   rows straight into the sample plane in parallel (strips are full
      //   width, dst rows contiguous); predictor 2 then runs over the whole
      //   plane (row-independent, same as per-strip when stride == W).
      // - Compressed (deflate): parallel over strips (disjoint dst rows;
      //   decodeBlock writes result.error only for unsupported compression,
      //   which is excluded by the branch condition).
      bool fastDone = false;
      if (compression == 1 && bits == 16) {
        bool allOk = true;
        for (size_t s = 0; s < required && allOk; ++s) {
          int y0 = (int)s * rowsPerStrip;
          int bh = std::min(rowsPerStrip, H - y0);
          size_t off = (size_t)(*offs)[s], cnt = (size_t)(*counts)[s];
          allOk = bh > 0 && off <= buf.size() && cnt <= buf.size() - off &&
                  cnt >= (size_t)bh * (size_t)W * 2;
        }
        if (allOk) {
          parallelBlocks((int)required, [&](int s0, int s1) {
            for (int s = s0; s < s1; ++s) {
              int y0 = s * rowsPerStrip;
              int bh = std::min(rowsPerStrip, H - y0);
              const uint8_t* src = buf.data() + (size_t)(*offs)[(size_t)s];
              uint16_t* dst = &samples[(size_t)y0 * (size_t)W];
              std::memcpy(dst, src, (size_t)bh * (size_t)W * 2);
              if (!le) {
                for (size_t i = 0; i < (size_t)bh * (size_t)W; ++i) {
                  uint16_t v = dst[i];
                  dst[i] = (uint16_t)((v << 8) | (v >> 8));
                }
              }
            }
          });
          if (predictor == 2) applyPredictor(samples, W, H, predictor, bits);
          fastDone = true;
        }
      }
      if (!fastDone && (compression == 32946 || compression == 8)) {
        std::atomic<bool> okAll{true};
        parallelBlocks((int)required, [&](int s0, int s1) {
          for (int s = s0; s < s1; ++s) {
            if (!okAll.load(std::memory_order_relaxed)) return;
            int y0 = s * rowsPerStrip;
            int bh = std::min(rowsPerStrip, H - y0);
            if (!decodeBlock((size_t)(*offs)[(size_t)s], (size_t)(*counts)[(size_t)s], 0, y0, W, bh, W, samples, W))
              okAll.store(false, std::memory_order_relaxed);
          }
        });
        decoded = okAll.load(std::memory_order_relaxed);
        fastDone = true;
      }
      if (!fastDone) {
        for (size_t s = 0; s < required && decoded; ++s) {
          int y0 = (int)s * rowsPerStrip;
          int bh = std::min(rowsPerStrip, H - y0);
          decoded = decodeBlock((size_t)(*offs)[s], (size_t)(*counts)[s], 0, y0, W, bh, W, samples, W);
        }
      }
    }
  }
  if (!decoded) { if (result.error.empty()) result.error = "no strip/tile data"; return result; }

  uint32_t sampleMax = 0;
  for (uint16_t v : samples) sampleMax = std::max(sampleMax, (uint32_t)v);

  // --- CFA pattern / planes / levels ---
  // DNG anchors both the CFA repeat pattern and the BlackLevel repeat pattern at the
  // ActiveArea top-left (not the full-image origin): cropped coords (x,y) index the
  // patterns directly. (Anchoring at the full origin rotated R/B/G whenever the
  // ActiveArea origin was odd — a plausible root of the "writer lies" UW case.)
  int patRows = 2, patCols = 2;
  {
    bool bad = false;
    if (auto* a = tags.arr(33421); a && a->size() >= 2) {
      double r0 = (*a)[0], c0 = (*a)[1];
      if (!std::isfinite(r0) || !std::isfinite(c0) || r0 < 1 || r0 > 16 || c0 < 1 || c0 > 16) bad = true;
      else { patRows = (int)r0; patCols = (int)c0; }
    }
    if (bad) { result.error = "bad CFARepeatPatternDim"; return result; }
  }
  std::vector<uint8_t> pattern;
  if (auto it = tags.bytes.find(33422); it != tags.bytes.end()) pattern = it->second;
  if (pattern.empty()) {
    if (auto* a = tags.arr(33422); a) {
      for (double v : *a) pattern.push_back(std::isfinite(v) ? (uint8_t)std::clamp((int)v, 0, 255) : 1);
    }
  }
  if (pattern.size() < (size_t)(patRows * patCols)) { result.error = "missing/truncated CFAPattern"; return result; }
  pattern.resize((size_t)patRows * patCols);
  std::vector<uint8_t> planeColor = {0, 1, 2};
  if (auto it = tags.bytes.find(50710); it != tags.bytes.end() && it->second.size() >= 3)
    planeColor = {it->second[0], it->second[1], it->second[2]};
  else if (auto* a = tags.arr(50710); a && a->size() >= 3)
    planeColor = {(uint8_t)a->at(0), (uint8_t)a->at(1), (uint8_t)a->at(2)};
  auto colorAt = [&](int x, int y) -> int {
    int rawV = pattern[(size_t)((y % patRows) * patCols + (x % patCols))];
    int v = (rawV >= 0 && rawV < (int)planeColor.size()) ? planeColor[rawV] : rawV;
    return (v >= 0 && v <= 2) ? v : 1;  // R0 G1 B2; others -> G
  };

  int brdR = 1, brdC = 1;
  if (auto* a = tags.arr(50713); a && a->size() >= 2) {
    double r0 = (*a)[0], c0 = (*a)[1];
    if (std::isfinite(r0) && std::isfinite(c0) && r0 >= 1 && r0 <= 16 && c0 >= 1 && c0 <= 16) {
      brdR = (int)r0; brdC = (int)c0;
    }
  }
  const double defaultWhite = bits == 8 ? 255.0 : 65535.0;
  std::vector<double> blackVals{0}, whiteVals{defaultWhite};
  if (auto* a = tags.arr(50714); a && !a->empty()) blackVals = *a;
  if (auto* a = tags.arr(50717); a && !a->empty()) whiteVals = *a;
  for (auto& v : blackVals) if (!std::isfinite(v)) v = 0;
  for (auto& v : whiteVals) if (!std::isfinite(v)) v = defaultWhite;
  auto levelAt = [&](const std::vector<double>& v, int x, int y) -> double {
    if (v.size() == 1) return v[0];
    // Per-CFA-position level arrays (count == pattern size) index by pattern coords;
    // repeat-pattern arrays index by repeat coords. Both in cropped (ActiveArea) space.
    if (v.size() == pattern.size() && patRows > 0 && patCols > 0) {
      size_t idx = (size_t)((y % patRows) * patCols + (x % patCols));
      return idx < v.size() ? v[idx] : v[0];
    }
    size_t idx = (size_t)(y % std::max(brdR, 1)) * std::max(brdC, 1) + (x % std::max(brdC, 1));
    return idx < v.size() ? v[idx] : v[0];
  };
  // Shifted-to-16-bit heuristic: stored samples far exceed WhiteLevel => effectively 16-bit range.
  bool shifted = bits == 16 && whiteVals[0] < 65535 && sampleMax > (uint32_t)std::max(whiteVals[0], 0.0) * 2;

  // --- ActiveArea crop (patterns anchored here, per DNG spec) ---
  int aTop = 0, aLeft = 0, aBottom = H, aRight = W;
  if (auto* a = tags.arr(50829); a && a->size() >= 4) {
    auto safeI = [&](double v, int fallback) {
      return (std::isfinite(v) && v >= -1000000 && v <= 1000000) ? (int)v : fallback;
    };
    if (std::isfinite((*a)[0]) && std::isfinite((*a)[1]) && std::isfinite((*a)[2]) && std::isfinite((*a)[3])) {
      aTop = safeI((*a)[0], 0); aLeft = safeI((*a)[1], 0);
      aBottom = safeI((*a)[2], H); aRight = safeI((*a)[3], W);
      aTop = std::clamp(aTop, 0, std::max(H - 1, 0)); aLeft = std::clamp(aLeft, 0, std::max(W - 1, 0));
      aBottom = std::clamp(aBottom, aTop + 1, H); aRight = std::clamp(aRight, aLeft + 1, W);
    }
  }
  int cw = aRight - aLeft, ch = aBottom - aTop;
  std::vector<float> plane((size_t)cw * ch);
  // Row-parallel normalize (beta.34): per-pixel double math identical to the
  // serial loop; levelAt reads only immutable level vectors.
  parallelBlocks(ch, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < cw; ++x) {
        int gx = aLeft + x, gy = aTop + y;
        double bl = levelAt(blackVals, x, y);
        double wl = shifted ? 65535.0 : levelAt(whiteVals, x, y);
        double v = ((double)samples[(size_t)gy * W + gx] - bl) / std::max(wl - bl, 1.0);
        plane[(size_t)y * cw + x] = (float)std::max(v, 0.0);
      }
  });

  // --- Sensor-space zero-padding trim (vivo-class inactive borders) ---
  // Inactive padding beyond ActiveArea carries digital-zero samples (raw == 0,
  // pre black-level clamp). Trim all-zero border rows/cols from each edge
  // (cap 1/4 of the dimension per side), rounding each edge trim down to even
  // so plane-local CFA parity (colorAt below) is preserved. No-op when no
  // zero borders exist.
  {
    auto rowZero = [&](int y) {
      const int gy = aTop + y;
      for (int x = 0; x < cw; ++x)
        if (samples[(size_t)gy * W + (aLeft + x)] != 0) return false;
      return true;
    };
    auto colZero = [&](int x) {
      const int gx = aLeft + x;
      for (int y = 0; y < ch; ++y)
        if (samples[(size_t)(aTop + y) * W + gx] != 0) return false;
      return true;
    };
    const int capY = ch / 4, capX = cw / 4;
    int tT = 0, tB = 0, tL = 0, tR = 0;
    while (tT < capY && ch - tT > 8 && rowZero(tT)) ++tT;
    while (tB < capY && ch - tT - tB > 8 && rowZero(ch - 1 - tB)) ++tB;
    while (tL < capX && cw - tL > 8 && colZero(tL)) ++tL;
    while (tR < capX && cw - tL - tR > 8 && colZero(cw - 1 - tR)) ++tR;
    tT &= ~1; tB &= ~1; tL &= ~1; tR &= ~1;
    if (tT + tB > 0 || tL + tR > 0) {
      const int nw = cw - tL - tR, nh = ch - tT - tB;
      if (nw > 8 && nh > 8) {
        std::vector<float> trimmed((size_t)nw * nh);
        for (int y = 0; y < nh; ++y)
          for (int x = 0; x < nw; ++x)
            trimmed[(size_t)y * nw + x] = plane[(size_t)(y + tT) * cw + (x + tL)];
        plane = std::move(trimmed);
        cw = nw; ch = nh;
      }
    }
  }

  // --- White balance from AsShotNeutral ---
  // DNG spec: count==3 => one value per CFA plane (CFAPaneColor order);
  // count==pattern size => one per CFA position. Values are already in linear
  // (black-corrected) space, scale ~1.0 (real Vivo DNG: [0.361, 1.0, 0.656]).
  // v0.2.0 misread count-3 as per-position (blue cast); v0.2.1 black-subtraction
  // clamped gains to 1.0 (green cast). Both fixed — verified on real DNG.
  const bool haveNeutral = tags.arr(50728) != nullptr;
  const std::vector<double>* neutralArr = tags.arr(50728);
  double neutral[3] = {1, 1, 1};
  {
    double sum[3] = {0, 0, 0}; int cnt[3] = {0, 0, 0};
    if (neutralArr) {
      auto* a = neutralArr;
      if (a->size() == 3) {
        for (int p = 0; p < 3; ++p) {
          int c = planeColor[p]; if (c < 0 || c > 2) c = p;
          neutral[c] = (*a)[p];
        }
      } else {
        size_t np = std::min(a->size(), pattern.size());
        for (size_t i = 0; i < np; ++i) {
          int c = pattern[i]; if (c < 0 || c > 2) c = 1;
          sum[c] += (*a)[i]; cnt[c]++;
        }
        for (int c = 0; c < 3; ++c) if (cnt[c]) neutral[c] = sum[c] / cnt[c];
      }
    }
  }
  if (haveNeutral) {
    for (int c = 0; c < 3; ++c) {
      if (!std::isfinite(neutral[c]) || neutral[c] <= 0) {
        result.error = "bad AsShotNeutral";
        return result;
      }
    }
  }

  // --- CFA phase correction (v0.5.6) ---
  // Some OEM DNG writers tag the Bayer tile one pixel off: the vivo V2405A ultra-wide
  // writes CFAPattern "BGGR" for a GRBG readout (verified on a real exported DNG: every
  // pixel's white balance and matrix are consistent, and only a phase rotation of the
  // pattern turns the magenta veil into the correct wooden desk / black keyboard).
  // With the wrong phase the bright sites land in the red/blue channels while the
  // dimmer pair is read as green, so green is the DARKEST channel and every film stock
  // renders magenta. Detect it from the pixels instead of trusting the tag: the declared
  // green pair must be the brightest CFA planes, and its R/B ratio must match
  // AsShotNeutral. Only rotate when the tag fails decisively, so correct DNGs are
  // untouched.
  char cfaDeclared[8] = "----", cfaUsed[8] = "----";
  float cfaCostDeclared = -1.f, cfaCostUsed = -1.f, cfaGreenRatio = 0.f;
  if (haveNeutral && patRows == 2 && patCols == 2 && pattern.size() == 4) {
    double m[4] = {0, 0, 0, 0};
    size_t mc[4] = {0, 0, 0, 0};
    // Parallel per-parity means (beta.34): 8 fixed row chunks, per-chunk
    // double partials combined in chunk order by the caller thread.
    // Summation association differs from serial in the last ulps only;
    // phase-choice margins on real DNGs are decisive (declared-dim-green
    // 0.92x + cost*0.5 gates below), verified on 0120.
    {
      const int nChunks = 8;
      double partM[8][4] = {};
      size_t partC[8][4] = {};
      const int chunkRows = (ch + nChunks - 1) / nChunks;
      auto runChunk = [&](int ci) {
        int yy0 = ci * chunkRows, yy1 = std::min(ch, yy0 + chunkRows);
        for (int y = yy0; y < yy1; ++y)
          for (int x = 0; x < cw; ++x) {
            int k = (((y & 1) << 1) | (x & 1));
            partM[ci][k] += plane[(size_t)y * cw + x];
            partC[ci][k]++;
          }
      };
      if (ch >= 256) {
        std::vector<std::thread> th;
        for (int ci = 1; ci < nChunks; ++ci) th.emplace_back(runChunk, ci);
        runChunk(0);
        for (auto& t : th) t.join();
      } else {
        for (int ci = 0; ci < nChunks; ++ci) runChunk(ci);
      }
      for (int ci = 0; ci < nChunks; ++ci)
        for (int k = 0; k < 4; ++k) { m[k] += partM[ci][k]; mc[k] += partC[ci][k]; }
    }
    for (int k = 0; k < 4; ++k) m[k] = mc[k] ? m[k] / (double)mc[k] : 0.0;
    auto phase = [&](int ox, int oy, double means[3]) -> double {
      double sum[3] = {0, 0, 0};
      int cnt[3] = {0, 0, 0};
      for (int sy = 0; sy < 2; ++sy)
        for (int sx = 0; sx < 2; ++sx) {
          int c = pattern[((sy + oy) & 1) * 2 + ((sx + ox) & 1)];
          if (c < 0 || c > 2) c = 1;
          sum[c] += m[sy * 2 + sx];
          cnt[c]++;
        }
      for (int c = 0; c < 3; ++c) means[c] = cnt[c] ? sum[c] / cnt[c] : 1e-6;
      double g = std::max(means[1], 1e-9);
      double r = means[0] / g, b = means[2] / g;
      double tr = std::max(neutral[0], 1e-6) / std::max(neutral[1], 1e-6);
      double tb = std::max(neutral[2], 1e-6) / std::max(neutral[1], 1e-6);
      double cost = std::pow(std::log(r / tr), 2.0) + std::pow(std::log(b / tb), 2.0);
      double brighter = std::max(means[0], means[2]) / g;
      if (brighter > 1.0) cost += (brighter - 1.0) * 6.0;  // green must dominate
      return cost;
    };
    auto digits = [&](const std::vector<uint8_t>& p4, char* out) {
      for (int k = 0; k < 4; ++k) out[k] = (char)('0' + (p4[k] > 2 ? 1 : p4[k]));
      out[4] = 0;
    };
    digits(pattern, cfaDeclared);
    double meansDecl[3] = {0, 0, 0}, meansBest[3] = {0, 0, 0};
    double costDecl = phase(0, 0, meansDecl);
    cfaCostDeclared = (float)costDecl;
    double bestCost = costDecl;
    int bestOx = 0, bestOy = 0;
    for (int oy = 0; oy < 2; ++oy)
      for (int ox = 0; ox < 2; ++ox) {
        if (ox == 0 && oy == 0) continue;
        double means[3] = {0, 0, 0};
        double c = phase(ox, oy, means);
        if (c < bestCost) { bestCost = c; bestOx = ox; bestOy = oy; }
      }
    if (bestOx || bestOy) phase(bestOx, bestOy, meansBest);
    cfaGreenRatio = meansDecl[1] > 0.f
        ? (float)(meansDecl[1] / std::max(std::max(meansDecl[0], meansDecl[2]), 1e-9)) : 0.f;
    bool declaredDimGreen = meansDecl[1] < 0.92 * std::max(meansDecl[0], meansDecl[2]);
    bool bestBrightGreen = meansBest[1] > 1.02 * std::max(meansBest[0], meansBest[2]);
    if ((bestOx || bestOy) && declaredDimGreen && bestBrightGreen && bestCost < costDecl * 0.5) {
      std::vector<uint8_t> fixed(4);
      for (int sy = 0; sy < 2; ++sy)
        for (int sx = 0; sx < 2; ++sx)
          fixed[sy * 2 + sx] = pattern[((sy + bestOy) & 1) * 2 + ((sx + bestOx) & 1)];
      pattern = fixed;
      cfaCostUsed = (float)bestCost;
      digits(pattern, cfaUsed);
      // Per-position neutrals were averaged under the declared pattern; recompute
      // them under the corrected one or WB gains stay attributed to wrong colours.
      if (neutralArr && neutralArr->size() != 3) {
        double sum2[3] = {0, 0, 0}; int cnt2[3] = {0, 0, 0};
        size_t np = std::min(neutralArr->size(), pattern.size());
        for (size_t i = 0; i < np; ++i) {
          int c = pattern[i]; if (c < 0 || c > 2) c = 1;
          sum2[c] += (*neutralArr)[i]; cnt2[c]++;
        }
        for (int c = 0; c < 3; ++c) if (cnt2[c]) neutral[c] = sum2[c] / cnt2[c];
      }
      // Surfaced in the exported debug sidecar (engine.cpp writes it next to the DNG).
    }
  }

  // Clip mask (beta.82 T6): sensor-saturated sites in the normalized plane
  // (pre-shading gains, pre-WB), captured before highlight reconstruction
  // rewrites clipped values. Drives post-matrix highlight desaturation.
  std::vector<uint8_t> clipMask(plane.size());
  parallelBlocks(ch, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < cw; ++x) {
        const size_t i = (size_t)y * cw + x;
        clipMask[i] = plane[i] >= 0.999f ? 1 : 0;
      }
  });
  {  // T6 evidence dump (env-gated): header u32le{w,h} + uint8 mask plane
    if (const char* md = std::getenv("FC_CLIPMASK_DUMP")) {
      std::ofstream o(md, std::ios::binary);
      uint32_t hdr[2] = {(uint32_t)cw, (uint32_t)ch};
      o.write((const char*)hdr, sizeof(hdr));
      o.write((const char*)clipMask.data(), clipMask.size());
    }
  }

  // --- Noise-profile mosaic denoise (beta.51 C3, before lens shading) ---
  // Runs on the normalized plane (profile-defined domain), after CFA phase
  // correction so subplane colours are true. Gated: no valid profile or
  // green midtone sigma below 0.0085 (calibrated) leaves the legacy path
  // bit-identical. Env overrides for lab A/B: FC_NOISE_DENOISE=0, FC_NOISE_K.
  bool denoisedApplied = false;
  {
    const NoiseProfile np = loadNoiseProfile(path, tags);
    const char* envOff = std::getenv("FC_NOISE_DENOISE");
    float kGlobal = 1.0f;
    if (const char* ek = std::getenv("FC_NOISE_K")) { const float v = (float)std::atof(ek); if (v > 0.f) kGlobal = v; }
    const bool envOffOn = envOff && envOff[0] == '0';
    if (np.valid() && !envOffOn && patRows == 2 && patCols == 2 && cw >= 64 && ch >= 64) {
      auto colorOfRaster = [&](int raster) -> int {
        const int rawV = pattern[(size_t)raster];
        int v = (rawV >= 0 && rawV < (int)planeColor.size()) ? planeColor[rawV] : rawV;
        return (v >= 0 && v <= 2) ? v : 1;
      };
      auto pairFor = [&](int raster, int color) -> std::pair<float, float> {
        if (np.n == 4) return {np.S[raster], np.O[raster]};
        if (np.n == 3) return {np.S[color], np.O[color]};
        return {np.S[0], np.O[0]};
      };
      // Green gate sigma (pooled greens for raster profiles).
      float Sg = 0.f, Og = 0.f;
      if (np.n == 4) {
        int gc = 0;
        for (int r = 0; r < 4; ++r) if (colorOfRaster(r) == 1) { Sg += np.S[r]; Og += np.O[r]; ++gc; }
        if (gc > 0) { Sg /= gc; Og /= gc; }
      } else {
        auto gp = pairFor(1, 1);
        Sg = gp.first; Og = gp.second;
      }
      const float kNoiseCalib = 0.85f;
      const float gateSig = std::sqrt(Sg * 0.18f + Og) * kNoiseCalib;
      // --- beta.64 Stage 6a noise measurement (Mode B only) ---
      // Green-subgrid 8x8 blocks, horizontal diffs, sat reject, half-stop bins
      // (>=24 blocks: p25 var/0.88 vs median mu), WLS var=Sx+O. Port of the
      // sim-prototyped Grain measureRawNoise (fuji_gaps proto.py/metrics.json:
      // vivo green pair measures 0.133x its HAL tag S; other pairs 0.26-0.32x).
      // Clamps vs tag-derived baseline: S in [0.5,1.6]*base, O in [0.5,12]*base
      // with base = green tag x 0.133 (per-frame tag, already at capture ISO).
      // Fallback when the fit is degenerate: predicted baseline itself.
      if (measureNoise) {
        float Sf = 0.f, Of = 0.f;
        int binsUsed = 0;
        int gx = -1, gy = -1;
        for (int r = 0; r < 4; ++r) {
          if (colorOfRaster(r) == 1) { gy = r / 2; gx = r % 2; break; }
        }
        const float baseS = Sg * 0.133f;
        const float baseO = Og * 0.133f;
        if (gx >= 0 && cw >= 64 && ch >= 64) {
          const int sw = (cw - gx + 1) / 2, sh = (ch - gy + 1) / 2;
          const int bw = 8, bh = 8;
          const int nbx = (sw - 1) / bw, nby = sh / bh;
          struct Blk { float mu, var; bool clip; };
          std::vector<Blk> blks;
          blks.reserve((size_t)std::max(nbx, 0) * (size_t)std::max(nby, 0));
          for (int by = 0; by < nby; ++by) {
            for (int bx = 0; bx < nbx; ++bx) {
              double sum = 0.0, sd = 0.0, sdd = 0.0;
              bool clip = false;
              for (int yy = 0; yy < bh; ++yy) {
                float prev = 0.f;
                for (int xx = 0; xx < bw + 1; ++xx) {
                  const float v = plane[(size_t)(gy + 2 * (by * bh + yy)) * cw + (gx + 2 * (bx * bw + xx))];
                  sum += v;
                  if (v >= 0.98f) clip = true;
                  if (xx > 0) {
                    const double d = (double)v - (double)prev;
                    sd += d;
                    sdd += d * d;
                  }
                  prev = v;
                }
              }
              const double mu = sum / (double)(bh * (bw + 1));
              const double var = (sdd - sd * sd / 64.0) / 63.0 / 2.0;
              blks.push_back({(float)mu, (float)std::max(var, 0.0), clip});
            }
          }
          double w0 = 0, wx = 0, wy = 0, wxx = 0, wxy = 0;
          std::vector<float> vars, mus;
          for (int b = 0; b < 22; ++b) {
            vars.clear(); mus.clear();
            for (const Blk& k : blks) {
              if (k.clip || !(k.mu > 0.0005f)) continue;
              const int bin = (int)std::floor((std::log2(std::max(k.mu, 1e-9f)) + 11.0) * 2.0);
              if (bin != b) continue;
              vars.push_back(k.var);
              mus.push_back(k.mu);
            }
            const int c = (int)vars.size();
            if (c < 24) continue;
            std::sort(vars.begin(), vars.end());
            std::sort(mus.begin(), mus.end());
            const double yy = vars[c / 4] / 0.88;
            const double xx = mus[c / 2];
            if (!(yy > 0.0) || !std::isfinite(yy) || !std::isfinite(xx)) continue;
            const double w = (double)c / (yy * yy);
            w0 += w; wx += w * xx; wy += w * yy; wxx += w * xx * xx; wxy += w * xx * yy;
            ++binsUsed;
          }
          const double det = w0 * wxx - wx * wx;
          if (binsUsed > 0 && det > 0.0 && std::isfinite(det)) {
            double S = (w0 * wxy - wx * wy) / det;
            double O = (wxx * wy - wx * wxy) / det;
            if (O < 0.0) { O = 0.0; S = (wxx > 0.0) ? wxy / wxx : 0.0; }
            if (std::isfinite(S) && std::isfinite(O) && S > 0.0) { Sf = (float)S; Of = (float)O; }
          }
        }
        if (Sf <= 0.f) { Sf = baseS; Of = baseO; }  // predicted fallback (tag x 0.133)
        if (baseS > 0.f && Sf > 0.f) Sf = std::clamp(Sf, 0.5f * baseS, 1.6f * baseS);
        if (baseO > 0.f && Of > 0.f) Of = std::clamp(Of, 0.5f * baseO, 12.f * baseO);
        Sf = std::clamp(Sf, 0.f, 0.05f);
        Of = std::clamp(Of, 0.f, 0.05f);
        result.noiseS = Sf;
        result.noiseO = Of;
        result.noiseBins = binsUsed;
      }
      if (gateSig >= 0.0085f && !measureNoise) {
        // Pooled green (S,O) for Gr/Gb symmetry when raster profile present.
        float Sp = Sg, Op = Og;
        const float kG[3] = {2.6f, 2.0f, 1.6f};  // x1.3 (beta.70): placement lift + chain gamma (~2.5x log-log in lower mids) amplify pre-film residual %noise; device A/B pending
        for (int sy = 0; sy < 2; ++sy)
          for (int sx = 0; sx < 2; ++sx) {
            const int raster = sy * 2 + sx;
            const int color = colorOfRaster(raster);
            auto pr = (np.n == 4 && color == 1) ? std::make_pair(Sp, Op) : pairFor(raster, color);
            float kk[3];
            const float mul = (color == 1) ? 1.0f : 1.25f;
            for (int l = 0; l < 3; ++l) kk[l] = kG[l] * mul * kGlobal;
            const int sw = (cw - sx + 1) / 2, sh = (ch - sy + 1) / 2;
            if (sw < 8 || sh < 8) continue;
            std::vector<float> sub((size_t)sw * sh);
            for (int yy = 0; yy < sh; ++yy)
              for (int xx = 0; xx < sw; ++xx)
                sub[(size_t)yy * sw + xx] = plane[(size_t)(sy + 2 * yy) * cw + (sx + 2 * xx)];
            denoiseSubplane(sub, sw, sh, pr.first, pr.second, kk, kNoiseCalib);
            for (int yy = 0; yy < sh; ++yy)
              for (int xx = 0; xx < sw; ++xx)
                plane[(size_t)(sy + 2 * yy) * cw + (sx + 2 * xx)] = sub[(size_t)yy * sw + xx];
          }
        denoisedApplied = true;
      }
    }
  }

  // --- Lens shading correction (spec §7 step 2, after levels, before WB/demosaic) ---
  // Apply the Camera2 map regardless of SENSOR_INFO_LENS_SHADING_APPLIED: complete
  // gains when false, residual gains when true (Camera2 docs). Runs after the CFA
  // phase fix so per-channel gains target the true R/G/B mosaic sites.
  LensShading lsm = loadLensShading(path);
  // Beta.37 opcode GainMap fallback: only when no valid .lsm sidecar (never
  // both). Odd ActiveArea offsets skip it (opcode coords are full-image;
  // parity would be ambiguous after an odd crop shift).
  std::vector<OpcodeGainMap> opMaps;
  bool opApplied = false;
  if (!lsm.valid && (aLeft & 1) == 0 && (aTop & 1) == 0) opMaps = loadOpcodeGainMaps(tags);
  if (!opMaps.empty()) {
    opApplied = true;
    parallelBlocks(ch, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < cw; ++x) {
          int gx = aLeft + x, gy = aTop + y;
          for (const OpcodeGainMap& gm : opMaps) {
            if (gy >= (int)gm.top && gy < (int)gm.bottom && gx >= (int)gm.left && gx < (int)gm.right &&
                ((gy - (int)gm.top) % (int)gm.rowPitch == 0) && ((gx - (int)gm.left) % (int)gm.colPitch == 0)) {
              plane[(size_t)y * cw + x] *= sampleOpcodeGain(gm, gx, gy, colorAt(x, y));
              break;
            }
          }
        }
    });
  }
  if (lsm.valid) {
    const float ux = cw > 1 ? (float)(lsm.cols - 1) / (float)(cw - 1) : 0.f;
    const float vy = ch > 1 ? (float)(lsm.rows - 1) / (float)(ch - 1) : 0.f;
    parallelBlocks(ch, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < cw; ++x) {
          int c = colorAt(x, y);
          // [R, Geven, Godd, B]; green even/odd by active-array row parity.
          int chan = c == 0 ? 0 : c == 2 ? 3 : ((y & 1) == 0 ? 1 : 2);
          plane[(size_t)y * cw + x] *= sampleLensShading(lsm, chan, (float)x * ux, (float)y * vy);
        }
    });
  }

  // AWB gains (pre-locus-correction values; the FM/locus block below reads
  // them, the fold after it makes them final — beta.34 order).
  double gains[3];
  for (int c = 0; c < 3; ++c) gains[c] = neutral[1] / std::max(neutral[c], 1e-9);

  // --- Color: ForwardMatrix (interp by synthetic-neutral matching) or inv(ColorMatrix) ---
  auto permuteRows = [&](const std::vector<double>& m9) -> Mat3 {
    Mat3 M{};
    for (int rgbC = 0; rgbC < 3; ++rgbC) {
      int plane = rgbC;
      for (int p = 0; p < 3; ++p) if (planeColor[p] == rgbC) plane = p;
      for (int col = 0; col < 3; ++col) M[rgbC][col] = (float)m9[plane * 3 + col];
    }
    return M;
  };
  auto illumXyz = [&](double tagVal) -> std::array<float, 3> {
    Xy xy = kD65;
    switch ((int)tagVal) {
      case 17: xy = {0.4476f, 0.4074f}; break;   // A
      case 18: xy = {0.3511f, 0.3476f}; break;   // B (approx)
      case 19: xy = {0.3101f, 0.3162f}; break;   // C
      case 20: xy = {0.3341f, 0.3488f}; break;   // D55
      case 21: xy = kD65; break;
      case 22: xy = {0.2990f, 0.3149f}; break;   // D75
      case 23: xy = kD50; break;
      default: break;
    }
    return {xy.x / xy.y, 1.f, (1.f - xy.x - xy.y) / xy.y};
  };
  Mat3 FM1{}, FM2{};
  bool haveFM1 = false, haveFM2 = false, haveCM1 = false, haveCM2 = false;
  Mat3 CM1{}, CM2{};
  if (auto* a = tags.arr(50964); a && a->size() >= 9) { FM1 = permuteRows(*a); haveFM1 = true; }
  if (auto* a = tags.arr(50965); a && a->size() >= 9) { FM2 = permuteRows(*a); haveFM2 = true; }
  if (auto* a = tags.arr(50721); a && a->size() >= 9) { CM1 = permuteRows(*a); haveCM1 = true; }
  if (auto* a = tags.arr(50722); a && a->size() >= 9) { CM2 = permuteRows(*a); haveCM2 = true; }
  // FM candidates: ForwardMatrix if present, else inv(ColorMatrix) (DNG fallback).
  // Illuminant interpolation below applies to EITHER source (v0.2.0 only interpolated
  // when ForwardMatrix2 existed — Vivo-class DNGs with only ColorMatrices got FM1
  // unconditionally, a strong colour cast under non-D65 light).
  Mat3 FM1c{}, FM2c{};
  bool haveFM1c = false, haveFM2c = false;
  if (haveFM1) { FM1c = FM1; haveFM1c = true; } else if (haveCM1) { FM1c = inverse(CM1); haveFM1c = true; }
  if (haveFM2) { FM2c = FM2; haveFM2c = true; } else if (haveCM2) { FM2c = inverse(CM2); haveFM2c = true; }
  if (!haveFM1c) { result.error = "no Forward/ColorMatrix in DNG"; return result; }
  {
    auto allFinite = [](const Mat3& m) {
      for (int r = 0; r < 3; ++r) for (int c = 0; c < 3; ++c) if (!std::isfinite(m.m[r][c])) return false;
      return true;
    };
    if (!allFinite(FM1c) || (haveFM2c && !allFinite(FM2c))) {
      result.error = "singular/non-finite colour matrix in DNG";
      return result;
    }
  }
  FM1 = FM1c; FM2 = FM2c; haveFM1 = haveFM1c; haveFM2 = haveFM2c;

  Mat3 FM = FM1;
  float interpW = 0.f;
  // C1 locus-projected WB state (beta.33; calib spec §1 Stage-1): correction
  // factors folded into gains[] after this block. Identity unless fired.
  double locusCorr[3] = {1.0, 1.0, 1.0};
  float locusW = -1.f;
  bool locusOn = false;
  if (haveFM2 && haveCM1 && haveCM2) {
    auto n1 = matVec(CM1, illumXyz(tags.get(50778, 21)));
    auto n2 = matVec(CM2, illumXyz(tags.get(50779, 21)));
    auto chrom = [](std::array<float, 3> v) {
      float s = std::max(v[0] + v[1] + v[2], 1e-9f);
      return std::array<float, 3>{std::max(v[0], 0.f) / s, std::max(v[1], 0.f) / s, std::max(v[2], 0.f) / s};
    };
    auto target = chrom({(float)neutral[0], (float)neutral[1], (float)neutral[2]});
    auto c1 = chrom(n1), c2 = chrom(n2);
    float bestW = 0.f, bestE = 1e30f;
    for (float w = 0.f; w <= 1.0001f; w += 0.01f) {
      float e = 0.f;
      for (int c = 0; c < 3; ++c) { float d = target[c] - ((1 - w) * c1[c] + w * c2[c]); e += d * d; }
      if (e < bestE) { bestE = e; bestW = w; }
    }
    Mat3 blended{};
    for (int i = 0; i < 3; ++i) for (int j = 0; j < 3; ++j) blended[i][j] = (1 - bestW) * FM1[i][j] + bestW * FM2[i][j];
    FM = blended;
    interpW = bestW;
    // C1 Stage-1 projection: matrix-WB gains from the CM neutral locus at the
    // fitted w (G-normalised n1/n2 interpolated at w, gains = 1/n_mat), as a
    // correction to the AWB gains clamped to [0.98, 1.02] per channel (G
    // normalised, so its correction is 1 by construction). Only the
    // off-locus (perpendicular) part of the AWB neutral is corrected: on-locus
    // AWB positions (0120 cloudy daylight, w≈0.05) move by <=~1.6% R / 0.6% B,
    // and a misfit locus can never cast more than the clamp away from AWB.
    // Main-lens gate (spec §1): FocalLength tag 37386 within [6.3, 6.8] mm;
    // any missing/non-finite/non-positive input leaves gains AWB-unchanged.
    {
      const double focalMm = tags.get(37386, 0.0);
      if (focalMm >= 6.3 && focalMm <= 6.8 && n1[1] > 0.f && n2[1] > 0.f &&
          std::isfinite(n1[0]) && std::isfinite(n1[1]) && std::isfinite(n1[2]) &&
          std::isfinite(n2[0]) && std::isfinite(n2[1]) && std::isfinite(n2[2])) {
        double nMat[3];
        for (int c = 0; c < 3; ++c)
          nMat[c] = (1.0 - (double)bestW) * ((double)n1[c] / n1[1]) + (double)bestW * ((double)n2[c] / n2[1]);
        if (nMat[0] > 0.0 && nMat[1] > 0.0 && nMat[2] > 0.0) {
          double corrTry[3] = {1.0, 1.0, 1.0};
          bool okCorr = true;
          for (int c = 0; c < 3; ++c) {
            const double gainsMatrix = nMat[1] / nMat[c];  // G-normalised: G gain = 1
            const double ratio = gainsMatrix / gains[c];   // gains[] still AWB here
            if (!std::isfinite(ratio) || !(gains[c] > 0.0)) { okCorr = false; break; }
            corrTry[c] = std::clamp(ratio, 0.98, 1.02);
          }
          if (okCorr) {
            for (int c = 0; c < 3; ++c) locusCorr[c] = corrTry[c];
            locusW = bestW;
            locusOn = true;
          }
        }
      }
    }
  } else if (haveFM2) {
    // No ColorMatrix to anchor neutrals: plain average is wrong in general; use FM1 only.
    FM = FM1;
  }

  for (int c = 0; c < 3; ++c) gains[c] *= locusCorr[c];  // C1 locus fold (beta.34: gains final before demosaic)
  // Beta.34 restructure: the FM/locus block above now runs BEFORE demosaic
  // (it needs only tags+neutral), so final gains (AWB x locusCorr, folded
  // here) are known before demosaic and WB is fused into the demosaic
  // stores below — same float multiply per value as the old separate
  // gains pass. CFA-phase detection earlier still consumed the raw AWB
  // neutral ratios and is intentionally unchanged.


  // --- Bilinear demosaic (on cropped plane, pattern offset by active origin) ---
  // Beta.34: row-parallel (each output pixel independent; same tap order and
  // sums as the serial loop, so bit-identical) with WB gains fused into the
  // stores (same per-value float multiply as the old separate gains pass).
  // For the common 2x2 CFA, colorAt is precomputed per parity site (identical
  // values); other patterns keep the generic colorAt everywhere (incl. the
  // 2px border, which the generic neighbor logic already handles).
  auto P2 = [&](int x, int y) -> float {
    x = std::clamp(x, 0, cw - 1); y = std::clamp(y, 0, ch - 1);
    return plane[(size_t)y * cw + x];
  };
  const bool is22 = (patRows == 2 && patCols == 2 && pattern.size() == 4);
  int col4[4] = {1, 1, 1, 1};
  if (is22) {
    for (int sy = 0; sy < 2; ++sy)
      for (int sx = 0; sx < 2; ++sx) col4[sy * 2 + sx] = colorAt(sx, sy);
  }
  auto colorAtFast = [&](int x, int y) -> int {
    return is22 ? col4[((y & 1) << 1) | (x & 1)] : colorAt(x, y);
  };
  const float gainsF[3] = {(float)gains[0], (float)gains[1], (float)gains[2]};

  // ISO hoisted for demosaic noise damping (same tag parsed again below for
  // result.iso/debug; duplicate read is harmless).
  const int isoEarly = [&] {
    double v = tags.get(34855, 0.0);
    return (std::isfinite(v) && v > 0 && v <= 1e6) ? (int)v : 0;
  }();
  const float isoDamp = (isoEarly <= 100) ? 1.0f
      : std::clamp((float)std::sqrt(100.0 / (double)isoEarly), 0.30f, 1.0f);

  // --- Green-guided highlight reconstruction (pre-demosaic, 2x2 CFA only) ---
  // Sensor-clipped sites (plane >= 0.999) in partially clipped areas are
  // re-estimated from unclipped neighbours: G sites from same-channel
  // neighbours, R/B sites from orthogonal-G average times the median local
  // channel/G ratio over a 7x7 window of unclipped same-sublattice sites.
  // Only clipped sites are written, never below their original value, capped
  // at 4x white; fully clipped neighbourhoods keep 1.0 (the post-demosaic
  // desaturation below handles hue there). Ratios always read the ORIGINAL
  // plane, so the row-parallel pass is race-free.
  if (is22) {
    std::vector<float> planeRec = plane;
    const float clipThr = 0.999f;
    parallelBlocks(ch, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < cw; ++x) {
          const size_t idx = (size_t)y * cw + x;
          const float v = plane[idx];
          if (v < clipThr) continue;
          const int c = colorAtFast(x, y);
          float est = v;
          if (c == 1) {
            float sum = 0.f; int cnt = 0;
            const int offs[8][2] = {{2,0},{-2,0},{0,2},{0,-2},{1,1},{1,-1},{-1,1},{-1,-1}};
            for (auto& o : offs) {
              const int nx = x + o[0], ny = y + o[1];
              if (nx < 0 || ny < 0 || nx >= cw || ny >= ch) continue;
              const float nv = plane[(size_t)ny * cw + nx];
              if (nv < clipThr) { sum += nv; ++cnt; }
            }
            if (cnt >= 2) est = sum / cnt;
          } else {
            float gSum = 0.f; int gCnt = 0;
            const int goffs[4][2] = {{1,0},{-1,0},{0,1},{0,-1}};
            for (auto& o : goffs) {
              const int nx = x + o[0], ny = y + o[1];
              if (nx < 0 || ny < 0 || nx >= cw || ny >= ch) continue;
              const float nv = plane[(size_t)ny * cw + nx];
              if (nv < clipThr) { gSum += nv; ++gCnt; }
            }
            const float gAvg = gCnt >= 2 ? gSum / gCnt : 0.f;
            if (gCnt >= 2 && gAvg > 0.03f) {
              float ratios[25]; int rCnt = 0;
              for (int dy = -3; dy <= 3 && rCnt < 25; ++dy)
                for (int dx = -3; dx <= 3 && rCnt < 25; ++dx) {
                  if ((dx & 1) || (dy & 1)) continue;  // same sublattice only
                  if (dx == 0 && dy == 0) continue;
                  const int nx = x + dx, ny = y + dy;
                  if (nx < 0 || ny < 0 || nx >= cw || ny >= ch) continue;
                  const float cv = plane[(size_t)ny * cw + nx];
                  if (cv >= clipThr) continue;
                  float gs = 0.f; int gc = 0;
                  for (auto& o : goffs) {
                    const int gx = nx + o[0], gy = ny + o[1];
                    if (gx < 0 || gy < 0 || gx >= cw || gy >= ch) continue;
                    const float gv = plane[(size_t)gy * cw + gx];
                    if (gv < clipThr) { gs += gv; ++gc; }
                  }
                  if (gc >= 2) {
                    const float ga = gs / gc;
                    if (ga > 0.03f) ratios[rCnt++] = cv / ga;
                  }
                }
              if (rCnt >= 3) {
                std::nth_element(ratios, ratios + rCnt / 2, ratios + rCnt);
                const float r = std::clamp(ratios[rCnt / 2], 0.1f, 8.0f);
                est = gAvg * r;
              }
            }
          }
          planeRec[idx] = std::clamp(est, v, 4.0f);
        }
    });
    plane.swap(planeRec);
  }

  Image3 rgb(cw, ch);
  if (!is22) {
    // Generic-pattern fallback: original bilinear loop, unchanged.
    parallelBlocks(ch, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < cw; ++x) {
          int cHere = colorAtFast(x, y);
          float here = plane[(size_t)y * cw + x];
          for (int c = 0; c < 3; ++c) {
            if (c == cHere) { rgb.at(x, y, c) = here * gainsF[c]; continue; }
            float sum = 0.f; int cnt = 0;
            const int dx4[4] = {1, -1, 0, 0}, dy4[4] = {0, 0, 1, -1};
            const int dxD[4] = {1, 1, -1, -1}, dyD[4] = {1, -1, 1, -1};
            for (int k = 0; k < 4; ++k) {
              int nx = x + dx4[k], ny = y + dy4[k];
              if (nx < 0 || ny < 0 || nx >= cw || ny >= ch) continue;
              if (colorAtFast(nx, ny) == c) { sum += P2(nx, ny); ++cnt; }
            }
            if (cnt == 0) {
              for (int k = 0; k < 4; ++k) {
                int nx = x + dxD[k], ny = y + dyD[k];
                if (nx < 0 || ny < 0 || nx >= cw || ny >= ch) continue;
                if (colorAtFast(nx, ny) == c) { sum += P2(nx, ny); ++cnt; }
              }
            }
            rgb.at(x, y, c) = (cnt ? sum / cnt : here) * gainsF[c];
          }
        }
    });
  } else {
    // --- Malvar-He-Cutler gradient-corrected demosaic (2x2 CFA) ---
    // Kernels verified vs colour-science malvar2004 (paper kernels/8, flatDC
    // per target channel). Applied on the raw (post-shading) plane; WB gain
    // multiplies the finished estimate (never pre-scaled tap-wise - that
    // would amplify correction terms by gainsR/gainsG ~2.77). Correction =
    // malvar-bilinear, range-clamped to the local target-tap range and
    // ISO-damped (Malvar amplifies noise 1.4-1.95x worst-case).
    auto mirrorCoord = [](int v, int n) -> int {
      if (n <= 2) return std::clamp(v, 0, n - 1);
      if (v < 0) v = -v;
      if (v >= n) v = 2 * (n - 1) - v;
      return std::clamp(v, 0, n - 1);
    };
    auto PM = [&](int x, int y) -> float {
      return plane[(size_t)mirrorCoord(y, ch) * cw + mirrorCoord(x, cw)];
    };
    parallelBlocks(ch, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < cw; ++x) {
          const int parity = ((y & 1) << 1) | (x & 1);
          const int cHere = col4[parity];
          const float here = plane[(size_t)y * cw + x];
          rgb.at(x, y, cHere) = here * gainsF[cHere];
          const float gL = PM(x - 1, y), gR = PM(x + 1, y), gU = PM(x, y - 1), gD = PM(x, y + 1);
          auto finish = [&](float bil, float mal, float lo, float hi, int c) {
            const float L = hi - lo;
            const float corr = std::clamp(mal - bil, -L, L);
            float est = bil + isoDamp * corr;
            est = std::max(est, 0.f);
            rgb.at(x, y, c) = est * gainsF[c];
          };
          if (cHere != 1) {
            // R/B site: G via K_G, opposite colour via K_x.
            const float cL2 = PM(x - 2, y), cR2 = PM(x + 2, y), cU2 = PM(x, y - 2), cD2 = PM(x, y + 2);
            const float gBil = 0.25f * (gL + gR + gU + gD);
            const float gMal = (4.f * here + 2.f * (gL + gR + gU + gD) - (cL2 + cR2 + cU2 + cD2)) / 8.f;
            float gLo = std::min(std::min(gL, gR), std::min(gU, gD));
            float gHi = std::max(std::max(gL, gR), std::max(gU, gD));
            finish(gBil, gMal, gLo, gHi, 1);
            const float oUL = PM(x - 1, y - 1), oUR = PM(x + 1, y - 1), oDL = PM(x - 1, y + 1), oDR = PM(x + 1, y + 1);
            const float oBil = 0.25f * (oUL + oUR + oDL + oDR);
            const float oMal = (6.f * here + 2.f * (oUL + oUR + oDL + oDR)
                                - 1.5f * (cL2 + cR2 + cU2 + cD2)) / 8.f;
            float oLo = std::min(std::min(oUL, oUR), std::min(oDL, oDR));
            float oHi = std::max(std::max(oUL, oUR), std::max(oDL, oDR));
            finish(oBil, oMal, oLo, oHi, cHere == 0 ? 2 : 0);
          } else {
            // G site: R/B via K_h (horizontal neighbours) and K_v (vertical).
            const bool horizIsR = (col4[parity ^ 1] == 0);
            const int cH = horizIsR ? 0 : 2;
            const int cV = horizIsR ? 2 : 0;
            const float gUL = PM(x - 1, y - 1), gUR = PM(x + 1, y - 1), gDL = PM(x - 1, y + 1), gDR = PM(x + 1, y + 1);
            const float gDiag = gUL + gUR + gDL + gDR;
            { // horizontal target (taps at +-1,0 are string cH sites - PM values)
              const float tL = gL, tR = gR;
              const float bil = 0.5f * (tL + tR);
              const float mal = (5.f * here + 4.f * (tL + tR)
                                 - (PM(x - 2, y) + PM(x + 2, y)) - gDiag
                                 + 0.5f * (PM(x, y - 2) + PM(x, y + 2))) / 8.f;
              // NOTE: PM(x+-2,y) are G sites two steps away? No: at a G site,
              // +-2 horizontally is the other G sublattice (Gr<->Gb positions
              // are +-1 vertical...). Parity: (x+-2,y) has same parity as
              // centre = G site. K_h formula uses G(+-2,0) = PM(x+-2,y). OK.
              // And PM(x,y+-2) are G sites (vertical +-2 same parity) - wait
              // K_h's +0.5 taps are G(0,+-2) which are the GR->GB... same
              // parity class G. Correct as written.
              finish(bil, mal, std::min(tL, tR), std::max(tL, tR), cH);
            }
            { // vertical target
              const float tU = gU, tD = gD;
              const float bil = 0.5f * (tU + tD);
              const float mal = (5.f * here + 4.f * (tU + tD)
                                 - (PM(x, y - 2) + PM(x, y + 2)) - gDiag
                                 + 0.5f * (PM(x - 2, y) + PM(x + 2, y))) / 8.f;
              finish(bil, mal, std::min(tU, tD), std::max(tU, tD), cV);
            }
          }
        }
    });
  }

  // --- Light chroma denoise, blur half (documented v1 deviation from
  // noise-profile denoise §7.7) ---
  // Beta.34: only the Gaussian blur runs here; the Y-preserving combine
  // (rgb += Y-Yb) is fused into the colour-matrix pass below (same float adds
  // in the same order — rgb+d computed per pixel before matVec, bit-identical
  // to the old two-pass version).
  Image3 blurred(cw, ch);
  {
    const float chromaSig = denoisedApplied ? 0.9f : 1.1f;  // beta.70: was 0.45/0.7 - chroma speckle survived to print amplified (floor B hf 6.0 codes on 0020); Y-preserving combine keeps luma detail
    float sig[3] = {chromaSig, chromaSig, chromaSig};
    gaussianFilter(rgb, blurred, sig);
  }

  // ISO from EXIF PhotographicSensitivity (tag 34855, main IFD on vivo DNGs);
  // missing/invalid => 0 sentinel (engine treats as unknown, f_iso = 1).
  const int isoVal = [&] {
    double v = tags.get(34855, 0.0);
    return (std::isfinite(v) && v > 0 && v <= 1e6) ? (int)v : 0;
  }();

  // Debug sidecar (exported with RAW for calibration/diagnosis — see engine.cpp).
  {
    // Never print inf/nan literally (invalid JSON): sanitize every float field.
    auto san = [](double v) { return std::isfinite(v) ? v : 0.0; };
    cfaCostDeclared = std::isfinite(cfaCostDeclared) ? cfaCostDeclared : -1.f;
    cfaCostUsed = std::isfinite(cfaCostUsed) ? cfaCostUsed : -1.f;
    cfaGreenRatio = std::isfinite(cfaGreenRatio) ? cfaGreenRatio : 0.f;
    float lsmMin = 1.f, lsmMax = 1.f, lsmCenterR = 1.f, lsmCornerR = 1.f;
    if (lsm.valid) {
      lsmMin = lsm.gains[0];
      lsmMax = lsm.gains[0];
      for (float g : lsm.gains) { lsmMin = std::min(lsmMin, g); lsmMax = std::max(lsmMax, g); }
      lsmCornerR = sampleLensShading(lsm, 0, 0.f, 0.f);
      lsmCenterR = sampleLensShading(lsm, 0, (lsm.cols - 1) * 0.5f, (lsm.rows - 1) * 0.5f);
    }
    lsmMin = std::isfinite(lsmMin) ? lsmMin : 1.f;
    lsmMax = std::isfinite(lsmMax) ? lsmMax : 1.f;
    lsmCenterR = std::isfinite(lsmCenterR) ? lsmCenterR : 1.f;
    lsmCornerR = std::isfinite(lsmCornerR) ? lsmCornerR : 1.f;
    char buf[1600];
    std::snprintf(buf, sizeof(buf),
        "{\"orientation\":%d,\"haveFM1\":%d,\"haveFM2\":%d,\"haveCM1\":%d,\"haveCM2\":%d,"
        "\"illum1\":%d,\"illum2\":%d,\"interpW\":%.4f,"
        "\"neutral\":[%.4f,%.4f,%.4f],\"gains\":[%.4f,%.4f,%.4f],"
        "\"black\":[%.3f,%.3f,%.3f,%.3f],\"white\":[%.1f,%.1f,%.1f,%.1f],\"shifted\":%d,\"sampleMax\":%u,\"bits\":%d,"
        "\"cfaDeclared\":\"%s\",\"cfaUsed\":\"%s\",\"cfaCostDeclared\":%.4f,\"cfaCostUsed\":%.4f,\"cfaGreenRatio\":%.4f,"
        "\"lsm\":%d,\"lsmCols\":%d,\"lsmRows\":%d,\"lsmMin\":%.4f,\"lsmMax\":%.4f,\"lsmCenterR\":%.4f,\"lsmCornerR\":%.4f,"
        "\"locusOn\":%d,\"locusW\":%.4f,\"locusCorr\":[%.4f,%.4f,%.4f],"
        "\"opGain\":%d,\"opCornerR\":%.4f,\"opCenterR\":%.4f,\"iso\":%d}",
        (int)tags.get(274,1), haveFM1?1:0, haveFM2?1:0, haveCM1?1:0, haveCM2?1:0,
        (int)tags.get(50778,0), (int)tags.get(50779,0), interpW,
        neutral[0], neutral[1], neutral[2], san(gains[0]), san(gains[1]), san(gains[2]),
        san(levelAt(blackVals,0,0)), san(levelAt(blackVals,1,0)), san(levelAt(blackVals,0,1)), san(levelAt(blackVals,1,1)),
        san(levelAt(whiteVals,0,0)), san(levelAt(whiteVals,1,0)), san(levelAt(whiteVals,0,1)), san(levelAt(whiteVals,1,1)),
        shifted?1:0, sampleMax, bits,
        cfaDeclared, cfaUsed, cfaCostDeclared, cfaCostUsed, cfaGreenRatio,
        lsm.valid ? 1 : 0, lsm.valid ? lsm.cols : 0, lsm.valid ? lsm.rows : 0,
        lsmMin, lsmMax, lsmCenterR, lsmCornerR,
        locusOn ? 1 : 0, san((double)locusW), san(locusCorr[0]), san(locusCorr[1]), san(locusCorr[2]),
        opApplied ? 1 : 0,
        san(opApplied && !opMaps.empty() && !opMaps[0].gains.empty() ? (double)opMaps[0].gains[0] : 1.0),
        san(opApplied && !opMaps.empty()
                ? (double)sampleOpcodeGain(opMaps[0],
                                           (int)opMaps[0].left + (int)(opMaps[0].right - opMaps[0].left) / 2,
                                           (int)opMaps[0].top + (int)(opMaps[0].bottom - opMaps[0].top) / 2, 1)
                : 1.0),
        isoVal);
    result.debugJson = buf;
  }

  Mat3 toPro = mul(xyzToProPhoto(), FM);
  struct ColorCtx { Image3* img; const Image3* blurred; Mat3 m; float wy[3]; };
  // Y from ProPhoto->XYZ row (luma); keep luma sharp, smooth chroma.
  const float wyDen[3] = {0.28807107f, 0.71184331f, 0.00008565f};  // verified vs colour-science (color.cpp test)
  ColorCtx cctx{&rgb, &blurred, toPro, {wyDen[0], wyDen[1], wyDen[2]}};
  parallelRows(rgb.h, [](int y0, int y1, void* v) {
    auto* ctx = (ColorCtx*)v;
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < ctx->img->w; ++x) {
        size_t i = ((size_t)y * ctx->img->w + x) * 3;
        // Chroma-denoise combine (fused, beta.34): pixel + (Y-Yb) added to all
        // channels, exactly as the old separate denoise pass stored it.
        float Y = ctx->wy[0] * ctx->img->px[i] + ctx->wy[1] * ctx->img->px[i + 1] + ctx->wy[2] * ctx->img->px[i + 2];
        float Yb = ctx->wy[0] * ctx->blurred->px[i] + ctx->wy[1] * ctx->blurred->px[i + 1] + ctx->wy[2] * ctx->blurred->px[i + 2];
        float d = Y - Yb;
        std::array<float, 3> in{ctx->img->px[i] + d, ctx->img->px[i + 1] + d, ctx->img->px[i + 2] + d};
        auto o = matVec(ctx->m, in);
        ctx->img->px[i] = o[0]; ctx->img->px[i + 1] = o[1]; ctx->img->px[i + 2] = o[2];
      }
  }, &cctx);

  // --- Clip-aware highlight desaturation (beta.82 T6 rework): driven by the
  // sensor clip mask (real per-site saturation, pre-WB/pre-shading), luma
  // computed in ProPhoto space post-matrix. Was: camera-RGB max>0.90 trigger
  // with ProPhoto weights applied pre-matrix (wrong space; fired on merely
  // bright saturated colours that never clipped).
  parallelBlocks(rgb.h, [&](int y0, int y1) {
    const float wy_[3] = {0.28807107f, 0.71184331f, 0.00008565f};
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < rgb.w; ++x) {
        int hit = 0;
        for (int dy = -1; dy <= 1; ++dy)
          for (int dx = -1; dx <= 1; ++dx) {
            const int sx = std::clamp(x + dx, 0, cw - 1), sy = std::clamp(y + dy, 0, ch - 1);
            hit += clipMask[(size_t)sy * cw + sx];
          }
        const float frac = (float)hit / 9.f;
        if (frac <= 0.f) continue;
        const float k = std::clamp(frac * 1.4f, 0.f, 1.f) * 0.85f;
        size_t i = ((size_t)y * rgb.w + x) * 3;
        const float Y = wy_[0] * rgb.px[i] + wy_[1] * rgb.px[i + 1] + wy_[2] * rgb.px[i + 2];
        for (int c = 0; c < 3; ++c) rgb.px[i + c] = rgb.px[i + c] * (1.f - k) + Y * k;
      }
  });

  // DefaultCrop intentionally NOT applied: owner decision — full sensor readout,
  // do not crop anything (2026-12-13). ActiveArea (readout bounds) above still applies.

  // --- Orientation (TIFF tag 274): sensor-native pixels -> display orientation ---
  // CameraX DNGs store sensor orientation with EXIF orientation tag; output JPEG
  // is written upright (EXIF=1), so rotate/flip pixels here. (On-device v0.2.0
  // photos were sideways because this was missing.)
  int orient = (int)tags.get(274, 1);
  if (forcedCwDegrees >= 0) {
    orient = forcedCwDegrees == 0 ? 1 : forcedCwDegrees == 90 ? 6 : forcedCwDegrees == 180 ? 3 : 8;
  }
  if (orient >= 2 && orient <= 8) {
    int sw = rgb.w, sh = rgb.h;
    bool swap = (orient >= 5);
    Image3 out(swap ? sh : sw, swap ? sw : sh);
    struct OrientCtx { const Image3* in; Image3* out; int orient; };
    OrientCtx octx{&rgb, &out, orient};
    parallelRows(out.h, [](int y0, int y1, void* v) {
      auto* ctx = (OrientCtx*)v;
      const Image3& in = *ctx->in;
      int W = in.w, H = in.h;
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < ctx->out->w; ++x) {
          int sx = 0, sy = 0;
          switch (ctx->orient) {
            case 2: sx = W - 1 - x; sy = y; break;              // flip horizontal
            case 3: sx = W - 1 - x; sy = H - 1 - y; break;      // rotate 180
            case 4: sx = x; sy = H - 1 - y; break;              // flip vertical
            case 5: sx = y; sy = x; break;                      // transpose
            case 6: sx = y; sy = H - 1 - x; break;              // rotate 90 CW
            case 7: sx = W - 1 - y; sy = H - 1 - x; break;      // transverse
            case 8: sx = W - 1 - y; sy = x; break;              // rotate 270 CW
            default: sx = x; sy = y; break;
          }
          size_t si = ((size_t)sy * W + sx) * 3, di = ((size_t)y * ctx->out->w + x) * 3;
          ctx->out->px[di] = in.px[si]; ctx->out->px[di + 1] = in.px[si + 1]; ctx->out->px[di + 2] = in.px[si + 2];
        }
    }, &octx);
    rgb = std::move(out);
  }

  result.w = rgb.w; result.h = rgb.h; result.rgb = std::move(rgb.px); result.iso = isoVal; result.noiseVarResidual = denoisedApplied ? 0.20f : 1.f; result.ok = true;
  return result;
}

}  // namespace fc
