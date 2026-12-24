#include "pack.h"

#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <map>
#include <mutex>
#include <sstream>

namespace fc {
namespace {

float halfToFloat(uint16_t h) {
  uint32_t sign = (h >> 15) & 1u;
  uint32_t exp = (h >> 10) & 0x1fu;
  uint32_t frac = h & 0x3ffu;
  if (exp == 0 || exp == 31) {
    // Rare cases keep the original ldexp path bit-for-bit (subnormal halves,
    // inf/NaN payloads). Normal halves use the exact bit-twiddle below:
    // float exponent = half exp - 15 + 127, mantissa shifted left 13 — pure
    // integer field moves, verified identical to the ldexp form for every
    // normal half (all 65536 values checked offline).
    float v;
    if (exp == 0) {
      v = std::ldexp((float)frac / 1024.f, -14);  // subnormal
    } else {
      v = frac ? NAN : INFINITY;
    }
    return sign ? -v : v;
  }
  uint32_t bits = (sign << 31) | ((exp + 112u) << 23) | (frac << 13);
  float v;
  std::memcpy(&v, &bits, sizeof(v));
  return v;
}

bool readFile(const std::string& path, std::vector<uint8_t>& out) {
  // fread load (beta.34): same bytes as the old istreambuf read, without the
  // per-byte iterator overhead on multi-MB LUT files.
  std::FILE* f = std::fopen(path.c_str(), "rb");
  if (!f) return false;
  if (std::fseek(f, 0, SEEK_END) != 0) { std::fclose(f); return false; }
  long sz = std::ftell(f);
  if (sz < 0) { std::fclose(f); return false; }
  if (std::fseek(f, 0, SEEK_SET) != 0) { std::fclose(f); return false; }
  out.resize((size_t)sz);
  bool ok = sz == 0 || std::fread(out.data(), 1, (size_t)sz, f) == (size_t)sz;
  std::fclose(f);
  return ok;
}

bool loadF16(const std::string& path, uint32_t res, std::vector<float>& out) {
  if (res < 2 || res > 256) return false;
  std::vector<uint8_t> b;
  if (!readFile(path, b)) return false;
  size_t need = (size_t)res * res * res * 3 * 2;
  // Exact size: a larger file means the header res disagrees with the baked res,
  // which would silently scramble every LUT lookup.
  if (b.size() != need) return false;
  out.resize((size_t)res * res * res * 3);
  for (size_t i = 0; i < out.size(); ++i) {
    uint16_t h = (uint16_t)(b[i * 2] | (b[i * 2 + 1] << 8));
    out[i] = halfToFloat(h);
  }
  return true;
}

bool loadF32(const std::string& path, std::vector<float>& out) {
  std::vector<uint8_t> b;
  if (!readFile(path, b) || b.empty() || b.size() % 4 != 0) return false;
  out.resize(b.size() / 4);
  std::memcpy(out.data(), b.data(), b.size());
  return true;
}

// Original binary-search curve interp (mirrors engine.cpp interpCurvesInPlace
// exactly, gamma = 1): used to build + self-check the uniform tables.
float curveOrig(const std::vector<float>& cu, float xv, int c) {
  int nn = (int)(cu.size() / 4);
  if (xv <= cu[0]) return cu[1 + c];
  if (xv >= cu[(size_t)(nn - 1) * 4]) return cu[(size_t)(nn - 1) * 4 + 1 + c];
  int lo = 0, hi = nn - 1;
  while (hi - lo > 1) {
    int mid = (lo + hi) / 2;
    if (cu[(size_t)mid * 4] <= xv) lo = mid; else hi = mid;
  }
  float x0 = cu[(size_t)lo * 4], x1 = cu[(size_t)(lo + 1) * 4];
  float t = x1 > x0 ? (xv - x0) / (x1 - x0) : 0.f;
  return cu[(size_t)lo * 4 + 1 + c] + t * (cu[(size_t)(lo + 1) * 4 + 1 + c] - cu[(size_t)lo * 4 + 1 + c]);
}

// Build a uniform table (8193 nodes) from a curve set; valid only if a dense
// self-check against curveOrig stays below tol (0.002 density units). On any
// failure the table stays invalid and callers use the original interp.
bool buildUniTab(const std::vector<float>& cu, UniTab& t) {
  int nn = (int)(cu.size() / 4);
  if (nn < 2) return false;
  float x0 = cu[0], xn = cu[(size_t)(nn - 1) * 4];
  if (!(xn > x0) || !std::isfinite(x0) || !std::isfinite(xn)) return false;
  const int nodes = 8193;
  t.ch = 3;
  t.nodes = nodes;
  t.x0 = x0;
  t.step = (xn - x0) / (float)(nodes - 1);
  t.y.resize((size_t)nodes * 3);
  for (int i = 0; i < nodes; ++i) {
    float x = x0 + t.step * (float)i;
    for (int c = 0; c < 3; ++c) t.y[(size_t)i * 3 + c] = curveOrig(cu, x, c);
  }
  float maxErr = 0.f;
  auto probe = [&](float x) {
    for (int c = 0; c < 3; ++c) {
      float e = std::fabs(t.eval(x, c) - curveOrig(cu, x, c));
      if (e > maxErr) maxErr = e;
    }
  };
  const int M = 65536;
  for (int i = 0; i <= M; ++i) probe(x0 + (xn - x0) * ((float)i / (float)M));
  for (int i = 0; i < nn; ++i) {
    float xk = cu[(size_t)i * 4];
    probe(xk);
    probe(xk - t.step * 0.3f);
    probe(xk + t.step * 0.3f);
  }
  for (int i = 0; i + 1 < nodes; ++i) probe(x0 + ((float)i + 0.5f) * t.step);
  if (!(maxErr < 0.002f)) { t.valid = false; t.y.clear(); return false; }
  t.valid = true;
  return true;
}

// Keep rows whose x and 3 curve values are all finite (profile arrays may pad with NaN).
void filterCurveRows(std::vector<float>& rows /*n x4*/) {
  std::vector<float> kept;
  for (size_t i = 0; i + 3 < rows.size(); i += 4) {
    if (std::isfinite(rows[i]) && std::isfinite(rows[i + 1]) && std::isfinite(rows[i + 2]) && std::isfinite(rows[i + 3])) {
      kept.insert(kept.end(), rows.begin() + i, rows.begin() + i + 4);
    }
  }
  rows.swap(kept);
}

}  // namespace

bool loadPack(const std::string& dir, Pack& p) {
  std::vector<uint8_t> bin;
  if (!readFile(dir + "/pack.bin", bin) || bin.size() < 36) return false;
  if (std::memcmp(bin.data(), "FCPAK1\x00\x00", 8) != 0) return false;
  auto u32 = [&](size_t o) { uint32_t v; std::memcpy(&v, bin.data() + o, 4); return v; };
  if (u32(8) != 1) return false;
  p.resA = u32(12); p.resBC = u32(16); p.positive = u32(20) != 0;
  p.nFilmPts = u32(24); p.nPaperPts = u32(28); p.nLayersPts = u32(32);
  size_t nf = (bin.size() - 36) / 4;
  if (nf < 78) return false;
  std::memcpy(p.f, bin.data() + 36, 78 * 4);
  if (nf > 78) {
    float extra[96 - 78];
    size_t take = std::min(nf - 78, sizeof(extra) / sizeof(extra[0]));
    std::memcpy(extra, bin.data() + 36 + 78 * 4, take * 4);
    p.filmingFactor = extra[0];
    if (nf >= 96) p.printFactors.assign(extra + 1, extra + 18);
  }
  // hash (for logging/XMP by caller)
  {
    std::vector<uint8_t> hb;
    if (readFile(dir + "/pack.sha256", hb)) p.hash.assign(hb.begin(), hb.end());
    while (!p.hash.empty() && (p.hash.back() == '\n' || p.hash.back() == '\r' || p.hash.back() == ' ')) p.hash.pop_back();
  }
  if (!loadF16(dir + "/lut_a.f16", p.resA, p.lutA)) return false;
  if (!loadF32(dir + "/film_curves.f32", p.filmCurves)) return false;
  if (!loadF32(dir + "/film_curves0.f32", p.filmCurves0)) return false;
  if (!loadF32(dir + "/film_layers.f32", p.filmLayers)) return false;
  filterCurveRows(p.filmCurves);
  filterCurveRows(p.filmCurves0);
  // Row-count cross-checks: the header is authoritative for layers, curves must be usable.
  if (p.nLayersPts == 0 || p.filmLayers.size() != (size_t)p.nLayersPts * 9) return false;
  if (p.filmCurves.size() < 8 || p.filmCurves0.size() < 8) return false;
  float gamma = p.f[77];
  if (!std::isfinite(gamma) || gamma == 0.f) gamma = 1.f;
  if (gamma != 1.f) {
    for (auto& c : p.filmCurves) { /* divide xs below */ break; }
    for (size_t i = 0; i < p.filmCurves.size(); i += 4) p.filmCurves[i] /= gamma;
    for (size_t i = 0; i < p.filmCurves0.size(); i += 4) p.filmCurves0[i] /= gamma;
  }
  if (p.positive) {
    if (!loadF16(dir + "/lut_cp.f16", p.resBC, p.lutC)) return false;
  } else {
    if (!loadF16(dir + "/lut_b.f16", p.resBC, p.lutB)) return false;
    if (!loadF16(dir + "/lut_c.f16", p.resBC, p.lutC)) return false;
    if (!loadF32(dir + "/paper_curves.f32", p.paperCurves)) return false;
    filterCurveRows(p.paperCurves);
    if (p.paperCurves.size() < 8) return false;
  }
  // Uniform curve tables (beta.34): built after gamma adjust + row filtering,
  // self-checked against the original interp; invalid tables simply leave
  // callers on the binary-search path. Never fatal to the load.
  buildUniTab(p.filmCurves, p.filmTab);
  buildUniTab(p.filmCurves0, p.film0Tab);
  if (!p.positive) buildUniTab(p.paperCurves, p.paperTab);
  return true;
}

std::shared_ptr<const Pack> loadPackCached(const std::string& dir) {
  static std::mutex cacheMutex;
  static std::map<std::string, std::shared_ptr<Pack>> cache;
  std::lock_guard<std::mutex> lk(cacheMutex);
  auto it = cache.find(dir);
  if (it != cache.end()) return it->second;
  auto p = std::make_shared<Pack>();
  if (!loadPack(dir, *p)) return nullptr;
  cache.emplace(dir, p);
  return p;
}

// Digital Sim pack load (beta.61): strict validation (magic/version/sizes/
// finite sidecar), mirroring loadPack's fail-closed behaviour. Any failure
// returns false -> develop job fails honestly with reason (never a silent
// wrong render); Mode A is unaffected.
bool loadSimPack(const std::string& dir, SimPack& s) {
  std::vector<uint8_t> bin;
  if (!readFile(dir + "/sim.bin", bin)) return false;
  if (bin.size() != 20 + 96 * 4) return false;
  if (std::memcmp(bin.data(), "FCSIM1\x00\x00", 8) != 0) return false;
  auto u32 = [&](size_t o) {
    uint32_t v;
    std::memcpy(&v, bin.data() + o, 4);
    return v;
  };
  if (u32(8) != 1) return false;  // version
  uint32_t res = u32(12);
  if (res < 16 || res > 64) return false;
  s.lutRes = res;
  float f[96];
  std::memcpy(f, bin.data() + 20, sizeof(f));
  for (float v : f) {
    if (!std::isfinite(v)) return false;
  }
  s.logMin = f[0]; s.logMax = f[1]; s.refLum = f[2]; s.anchorEv = f[3];
  if (!(s.logMax > s.logMin) || !(s.refLum > 0.f)) return false;
  s.glowBase = f[4]; s.glowSigmaUm = f[5]; s.glowKnee = f[6]; s.glowTailW = f[7];
  if (!(s.glowSigmaUm > 0.f)) return false;
  s.grainAmount = f[8]; s.grainSizePx = f[9]; s.grainChromaRatio = f[10];
  s.fadeAmount = f[11];
  for (int c = 0; c < 3; ++c) s.fadeColor[c] = f[12 + c];
  for (int c = 0; c < 3; ++c) s.splitLo[c] = f[15 + c];
  for (int c = 0; c < 3; ++c) s.splitHi[c] = f[18 + c];
  s.splitAmount = f[21];
  s.unsharpSigmaPx = f[22]; s.unsharpAmount = f[23];
  s.bwM = f[24]; s.bwQ = f[25]; s.bwEnabled = f[26] > 0.5f;
  s.defaultScannerBlurUm = f[27]; s.defaultVeil = f[28]; s.shoulderStart = f[29];
  // beta.64 inventory f[30..42]; pre-beta.64 packs carry zeros here (delta-0 safe).
  s.bakedH = f[30]; s.bakedS = f[31]; s.bakedDR = f[32]; s.bakedClarity = f[33];
  s.fxDepth = f[34]; s.chromeDepth = f[35]; s.colorStep = f[36]; s.bloomAmt = f[37];
  s.whiteEv = f[38];
  s.targetH = f[39]; s.targetS = f[40]; s.targetDREv = f[41]; s.packClaritySteps = f[42];
  s.coreType = (f[43] > 0.5f) ? 1 : 0;  // beta.82 bastibe measured-LUT core flag
  if (!loadF16(dir + "/sim_lut.f16", res, s.lut)) return false;
  {
    std::vector<uint8_t> hb;
    if (readFile(dir + "/pack.sha256", hb)) s.hash.assign(hb.begin(), hb.end());
    while (!s.hash.empty() && (s.hash.back() == '\n' || s.hash.back() == '\r' || s.hash.back() == ' ')) s.hash.pop_back();
  }
  return true;
}

std::shared_ptr<const SimPack> loadSimPackCached(const std::string& dir) {
  static std::mutex cacheMutex;
  static std::map<std::string, std::shared_ptr<SimPack>> cache;
  std::lock_guard<std::mutex> lk(cacheMutex);
  auto it = cache.find(dir);
  if (it != cache.end()) return it->second;
  auto p = std::make_shared<SimPack>();
  if (!loadSimPack(dir, *p)) return nullptr;
  cache.emplace(dir, p);
  return p;
}

// User-imported Fujifilm .cube parse (beta.62), strict: LUT_3D_SIZE must be
// present, DOMAIN_MIN/MAX (if present) must be 0/1, exactly res^3 data rows
// of 3 finite floats. Any deviation -> false (baked fallback upstream).
bool loadImportedCube(const std::string& path, ImportedLut& out) {
  std::ifstream in(path);
  if (!in) return false;
  int res = 0;
  bool sawSize = false;
  double domMin = 0.0, domMax = 1.0;
  std::vector<float> data;
  std::string line;
  while (std::getline(in, line)) {
    // Strip comments (#...) anywhere on the line.
    const size_t hash = line.find('#');
    if (hash != std::string::npos) line.erase(hash);
    std::istringstream ss(line);
    std::string tok;
    if (!(ss >> tok)) continue;
    if (tok == "LUT_3D_SIZE") {
      if (!(ss >> res) || res != 33) return false;
      sawSize = true;
      data.reserve((size_t)res * res * res * 3);
      continue;
    }
    if (tok == "DOMAIN_MIN") {
      if (!(ss >> domMin)) return false;
      continue;
    }
    if (tok == "DOMAIN_MAX") {
      if (!(ss >> domMax)) return false;
      continue;
    }
    if (tok.rfind("LUT_", 0) == 0 || tok.rfind("TITLE", 0) == 0) continue;
    // Data row: three floats (the first token already read).
    float v[3];
    if (!sawSize) return false;
    try {
      v[0] = std::stof(tok);
      if (!(ss >> v[1] >> v[2])) return false;
    } catch (...) {
      return false;
    }
    std::string extra;
    if (ss >> extra) return false;  // trailing junk on a data row
    for (float f : v) {
      if (!std::isfinite(f)) return false;
    }
    data.push_back(v[0]);
    data.push_back(v[1]);
    data.push_back(v[2]);
  }
  if (!sawSize || res != 33) return false;
  if (domMin != 0.0 || domMax != 1.0) return false;
  if (data.size() != (size_t)res * res * res * 3) return false;
  out.res = res;
  out.data = std::move(data);
  return true;
}

std::shared_ptr<const ImportedLut> loadImportedCubeCached(const std::string& path) {
  static std::mutex cacheMutex;
  static std::map<std::string, std::shared_ptr<ImportedLut>> cache;
  std::lock_guard<std::mutex> lk(cacheMutex);
  auto it = cache.find(path);
  if (it != cache.end()) return it->second;
  auto p = std::make_shared<ImportedLut>();
  if (!loadImportedCube(path, *p)) return nullptr;
  cache.emplace(path, p);
  return p;
}

}  // namespace fc
