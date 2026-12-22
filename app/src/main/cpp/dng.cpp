// DNG parser + develop (see dng.h). TIFF/DNG tag constants per DNG spec.
#include "dng.h"

#include "color.h"
#include "spatial.h"

#include <zlib.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <map>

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

LinearImage developDngToLinear(const std::string& path, int forcedCwDegrees) {
  LinearImage result;
  std::ifstream in(path, std::ios::binary);
  if (!in) { result.error = "cannot open DNG"; return result; }
  std::vector<uint8_t> buf((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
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
      for (size_t s = 0; s < required && decoded; ++s) {
        int y0 = (int)s * rowsPerStrip;
        int bh = std::min(rowsPerStrip, H - y0);
        decoded = decodeBlock((size_t)(*offs)[s], (size_t)(*counts)[s], 0, y0, W, bh, W, samples, W);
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
  for (int y = 0; y < ch; ++y)
    for (int x = 0; x < cw; ++x) {
      int gx = aLeft + x, gy = aTop + y;
      double bl = levelAt(blackVals, x, y);
      double wl = shifted ? 65535.0 : levelAt(whiteVals, x, y);
      double v = ((double)samples[(size_t)gy * W + gx] - bl) / std::max(wl - bl, 1.0);
      plane[(size_t)y * cw + x] = (float)std::max(v, 0.0);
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
    for (int y = 0; y < ch; ++y)
      for (int x = 0; x < cw; ++x) {
        int k = (((y & 1) << 1) | (x & 1));
        m[k] += plane[(size_t)y * cw + x];
        mc[k]++;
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

  // --- Lens shading correction (spec §7 step 2, after levels, before WB/demosaic) ---
  // Apply the Camera2 map regardless of SENSOR_INFO_LENS_SHADING_APPLIED: complete
  // gains when false, residual gains when true (Camera2 docs). Runs after the CFA
  // phase fix so per-channel gains target the true R/G/B mosaic sites.
  LensShading lsm = loadLensShading(path);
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

  // --- Bilinear demosaic (on cropped plane, pattern offset by active origin) ---
  auto P2 = [&](int x, int y) -> float {
    x = std::clamp(x, 0, cw - 1); y = std::clamp(y, 0, ch - 1);
    return plane[(size_t)y * cw + x];
  };
  Image3 rgb(cw, ch);
  for (int y = 0; y < ch; ++y)
    for (int x = 0; x < cw; ++x) {
      int cHere = colorAt(x, y);
      float here = plane[(size_t)y * cw + x];
      for (int c = 0; c < 3; ++c) {
        if (c == cHere) { rgb.at(x, y, c) = here; continue; }
        // neighbors holding color c: orthogonal vs diagonal by geometry
        float sum = 0.f; int cnt = 0;
        const int dx4[4] = {1, -1, 0, 0}, dy4[4] = {0, 0, 1, -1};
        const int dxD[4] = {1, 1, -1, -1}, dyD[4] = {1, -1, 1, -1};
        // Determine neighbor positions of color c around (x,y)
        for (int k = 0; k < 4; ++k) {
          int nx = x + dx4[k], ny = y + dy4[k];
          if (nx < 0 || ny < 0 || nx >= cw || ny >= ch) continue;
          if (colorAt(nx, ny) == c) { sum += P2(nx, ny); ++cnt; }
        }
        if (cnt == 0) {
          for (int k = 0; k < 4; ++k) {
            int nx = x + dxD[k], ny = y + dyD[k];
            if (nx < 0 || ny < 0 || nx >= cw || ny >= ch) continue;
            if (colorAt(nx, ny) == c) { sum += P2(nx, ny); ++cnt; }
          }
        }
        rgb.at(x, y, c) = cnt ? sum / cnt : here;
      }
    }

  double gains[3];
  for (int c = 0; c < 3; ++c) gains[c] = neutral[1] / std::max(neutral[c], 1e-9);
  parallelBlocks(rgb.h, [&](int y0, int y1) {
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < rgb.w; ++x)
        for (int c = 0; c < 3; ++c) {
          size_t i = ((size_t)y * rgb.w + x) * 3 + c;
          rgb.px[i] *= (float)gains[c];
        }
  });

  // --- Clip-aware highlight desaturation: channels that clipped at the
  // sensor (or were pushed past white by WB gains) hue-shift because one
  // channel pins while the others keep rising. Near white, blend each
  // channel toward luminance (luma preserved) so clipped areas trend
  // neutral instead of magenta/green. No effect below 90% of white. ---
  parallelBlocks(rgb.h, [&](int y0, int y1) {
    const float wy_[3] = {0.28807107f, 0.71184331f, 0.00008565f};
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < rgb.w; ++x) {
        size_t i = ((size_t)y * rgb.w + x) * 3;
        const float m = std::max({rgb.px[i], rgb.px[i + 1], rgb.px[i + 2]});
        if (m <= 0.90f) continue;
        const float k = std::clamp((m - 0.90f) / 0.10f, 0.f, 1.f) * 0.65f;
        const float Y = wy_[0] * rgb.px[i] + wy_[1] * rgb.px[i + 1] + wy_[2] * rgb.px[i + 2];
        for (int c = 0; c < 3; ++c) rgb.px[i + c] = rgb.px[i + c] * (1.f - k) + Y * k;
      }
  });

  // --- Light chroma denoise (documented v1 deviation from noise-profile denoise §7.7) ---
  {
    // ISO-adaptive: stronger blur + a little deep-shadow luma smoothing as
    // ISO rises (grain added later in the film stage re-textures shadows).
    double iso = tags.get(34855, 400.0);
    if (!std::isfinite(iso) || iso <= 0.0) iso = 400.0;
    iso = std::clamp(iso, 50.0, 12800.0);
    const float isoF = std::clamp((float)std::sqrt(iso / 400.0), 0.7f, 2.0f);
    const float sigV = 0.7f * isoF;
    Image3 blurred(cw, ch);
    float sig[3] = {sigV, sigV, sigV};
    gaussianFilter(rgb, blurred, sig);
    // Y from ProPhoto->XYZ row (luma); keep luma sharp, smooth chroma.
    const float wy[3] = {0.28807107f, 0.71184331f, 0.00008565f};  // verified vs colour-science (color.cpp test)
    for (size_t i = 0; i + 2 < rgb.px.size(); i += 3) {
      float Y = wy[0] * rgb.px[i] + wy[1] * rgb.px[i + 1] + wy[2] * rgb.px[i + 2];
      float Yb = wy[0] * blurred.px[i] + wy[1] * blurred.px[i + 1] + wy[2] * blurred.px[i + 2];
      float d = Y - Yb;
      // Deep-shadow luma smoothing grows with ISO (0 at/below ISO 400):
      // partial luma restore instead of full, only below 4% luminance.
      const float lw = std::clamp((0.04f - Y) / 0.04f, 0.f, 1.f) * 0.30f * std::clamp(isoF - 1.f, 0.f, 1.f);
      d *= (1.f - lw);
      rgb.px[i] += d; rgb.px[i + 1] += d; rgb.px[i + 2] += d;
    }
  }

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
  } else if (haveFM2) {
    // No ColorMatrix to anchor neutrals: plain average is wrong in general; use FM1 only.
    FM = FM1;
  }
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
        "\"lsm\":%d,\"lsmCols\":%d,\"lsmRows\":%d,\"lsmMin\":%.4f,\"lsmMax\":%.4f,\"lsmCenterR\":%.4f,\"lsmCornerR\":%.4f}",
        (int)tags.get(274,1), haveFM1?1:0, haveFM2?1:0, haveCM1?1:0, haveCM2?1:0,
        (int)tags.get(50778,0), (int)tags.get(50779,0), interpW,
        neutral[0], neutral[1], neutral[2], san(gains[0]), san(gains[1]), san(gains[2]),
        san(levelAt(blackVals,0,0)), san(levelAt(blackVals,1,0)), san(levelAt(blackVals,0,1)), san(levelAt(blackVals,1,1)),
        san(levelAt(whiteVals,0,0)), san(levelAt(whiteVals,1,0)), san(levelAt(whiteVals,0,1)), san(levelAt(whiteVals,1,1)),
        shifted?1:0, sampleMax, bits,
        cfaDeclared, cfaUsed, cfaCostDeclared, cfaCostUsed, cfaGreenRatio,
        lsm.valid ? 1 : 0, lsm.valid ? lsm.cols : 0, lsm.valid ? lsm.rows : 0,
        lsmMin, lsmMax, lsmCenterR, lsmCornerR);
    result.debugJson = buf;
  }

  Mat3 toPro = mul(xyzToProPhoto(), FM);
  struct ColorCtx { Image3* img; Mat3 m; };
  ColorCtx cctx{&rgb, toPro};
  parallelRows(rgb.h, [](int y0, int y1, void* v) {
    auto* ctx = (ColorCtx*)v;
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < ctx->img->w; ++x) {
        size_t i = ((size_t)y * ctx->img->w + x) * 3;
        std::array<float, 3> in{ctx->img->px[i], ctx->img->px[i + 1], ctx->img->px[i + 2]};
        auto o = matVec(ctx->m, in);
        ctx->img->px[i] = o[0]; ctx->img->px[i + 1] = o[1]; ctx->img->px[i + 2] = o[2];
      }
  }, &cctx);

  // --- DefaultCrop (tags 50719 Origin / 50720 Size), sensor space, pre-rotation ---
  // Coordinator reversal of the 2026-12-13 full-sensor decision (beta.27 P0-4;
  // sign-off given). Origin = (left, top), Size = (width, height) in FULL-IMAGE
  // sensor coordinates; intersected with ActiveArea and converted to plane
  // coords. Applied here — after the pattern-anchored stages above (levels,
  // shading, demosaic, WB, FM) and before the orientation rotation below — so
  // border geometry is sensor-space correct and the inactive margin (rendered
  // at the film-black floor) no longer pollutes downstream placement and
  // local-exposure statistics. Absent/invalid tags: full ActiveArea, as before.
  if (auto* co = tags.arr(50719); co && co->size() >= 2) {
    if (auto* cs = tags.arr(50720); cs && cs->size() >= 2) {
      auto finiteI = [](double v, int fb) {
        return std::isfinite(v) && v >= -1000000 && v <= 1000000 ? (int)v : fb;
      };
      const int ox = finiteI((*co)[0], aLeft), oy = finiteI((*co)[1], aTop);
      const int cwid = finiteI((*cs)[0], 0), chei = finiteI((*cs)[1], 0);
      const int x0 = std::clamp(std::max(ox, aLeft) - aLeft, 0, cw);
      const int y0 = std::clamp(std::max(oy, aTop) - aTop, 0, ch);
      const int x1 = std::clamp(std::min(ox + cwid, aRight) - aLeft, x0, cw);
      const int y1 = std::clamp(std::min(oy + chei, aBottom) - aTop, y0, ch);
      if (x1 > x0 && y1 > y0 && (x1 - x0 < cw || y1 - y0 < ch)) {
        Image3 cropped(x1 - x0, y1 - y0);
        for (int y = y0; y < y1; ++y) {
          const float* srcRow = &rgb.px[(size_t)y * cw * 3 + (size_t)x0 * 3];
          std::memcpy(&cropped.px[(size_t)(y - y0) * cropped.w * 3], srcRow,
                      (size_t)(x1 - x0) * 3 * sizeof(float));
        }
        rgb = std::move(cropped);
      }
    }
  }

  // --- Fully-black padding trim (beta.28; geometry-proven definite fix) ---
  // vivo-class sensors deliver inactive padding BEYOND DefaultCrop (0117/0118:
  // ~64 sensor rows + ~88 sensor cols survive the 8px DefaultCrop inset and
  // render as film-floor black bands after rotation). In sensor space (here,
  // pre-orientation) those border rows/cols carry no signal: every channel
  // <= 1e-5 linear (black-level clamp upstream made them exactly 0 apart from
  // a 1px denoise fringe). Trim all-black borders inward from each edge,
  // capped at 1/4 of the dimension per side as a safety net. Live all-black
  // border lines (extreme night) trim harmlessly — they carried no image.
  {
    auto rowBlack = [&](int y) {
      const float* row = &rgb.px[(size_t)y * rgb.w * 3];
      float mx = 0.f;
      for (int i = 0; i < rgb.w * 3; ++i) mx = std::max(mx, std::fabs(row[i]));
      return mx <= 1e-5f;
    };
    auto colBlack = [&](int x) {
      float mx = 0.f;
      for (int y = 0; y < rgb.h; ++y) {
        const float* p = &rgb.px[((size_t)y * rgb.w + x) * 3];
        mx = std::max(mx, std::fabs(p[0]));
        mx = std::max(mx, std::fabs(p[1]));
        mx = std::max(mx, std::fabs(p[2]));
        if (mx > 1e-5f) return false;
      }
      return true;
    };
    const int capY = rgb.h / 4, capX = rgb.w / 4;
    int ty0 = 0, ty1 = rgb.h, tx0 = 0, tx1 = rgb.w;
    while (ty0 < capY && ty0 < ty1 - 8 && rowBlack(ty0)) ++ty0;
    while (ty1 > rgb.h - capY && ty1 > ty0 + 8 && rowBlack(ty1 - 1)) --ty1;
    while (tx0 < capX && tx0 < tx1 - 8 && colBlack(tx0)) ++tx0;
    while (tx1 > rgb.w - capX && tx1 > tx0 + 8 && colBlack(tx1 - 1)) --tx1;
    if ((tx1 - tx0 < rgb.w || ty1 - ty0 < rgb.h) && tx1 > tx0 && ty1 > ty0) {
      Image3 trimmed(tx1 - tx0, ty1 - ty0);
      for (int y = ty0; y < ty1; ++y) {
        const float* srcRow = &rgb.px[(size_t)y * rgb.w * 3 + (size_t)tx0 * 3];
        std::memcpy(&trimmed.px[(size_t)(y - ty0) * trimmed.w * 3], srcRow,
                    (size_t)(tx1 - tx0) * 3 * sizeof(float));
      }
      rgb = std::move(trimmed);
    }
  }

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

  result.w = rgb.w; result.h = rgb.h; result.rgb = std::move(rgb.px); result.ok = true;
  return result;
}

}  // namespace fc
