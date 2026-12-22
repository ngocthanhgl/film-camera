#include "png_encode.h"

#include <zlib.h>

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <memory>
#include <vector>

namespace fc {
namespace {

void putBE32(std::vector<uint8_t>& v, uint32_t x) {
  v.push_back((uint8_t)(x >> 24));
  v.push_back((uint8_t)(x >> 16));
  v.push_back((uint8_t)(x >> 8));
  v.push_back((uint8_t)x);
}

bool writeChunk(std::ofstream& out, const char type[4], const uint8_t* data, size_t len) {
  uint8_t hdr[4];
  hdr[0] = (uint8_t)(len >> 24);
  hdr[1] = (uint8_t)(len >> 16);
  hdr[2] = (uint8_t)(len >> 8);
  hdr[3] = (uint8_t)len;
  out.write((const char*)hdr, 4);
  out.write(type, 4);
  if (len) out.write((const char*)data, (std::streamsize)len);
  uLong crc = crc32(0L, Z_NULL, 0);
  crc = crc32(crc, (const Bytef*)type, 4);
  if (len) crc = crc32(crc, data, (uInt)len);
  uint8_t c[4];
  c[0] = (uint8_t)(crc >> 24);
  c[1] = (uint8_t)(crc >> 16);
  c[2] = (uint8_t)(crc >> 8);
  c[3] = (uint8_t)crc;
  out.write((const char*)c, 4);
  return (bool)out;
}

int paeth(int a, int b, int c) {
  const int p = a + b - c;
  const int pa = std::abs(p - a), pb = std::abs(p - b), pc = std::abs(p - c);
  if (pa <= pb && pa <= pc) return a;
  if (pb <= pc) return b;
  return c;
}

}  // namespace

bool writePng16(const std::string& outPath, const uint16_t* samples, int w, int h, int gamut) {
  std::ofstream out(outPath, std::ios::binary);
  if (!out) return false;
  static const uint8_t kSig[8] = {137, 80, 78, 71, 13, 10, 26, 10};
  out.write((const char*)kSig, 8);
  // IHDR
  {
    std::vector<uint8_t> ihdr;
    putBE32(ihdr, (uint32_t)w);
    putBE32(ihdr, (uint32_t)h);
    ihdr.push_back(16);  // bit depth
    ihdr.push_back(2);   // color type RGB
    ihdr.push_back(0);   // compression
    ihdr.push_back(0);   // filter
    ihdr.push_back(0);   // interlace
    if (!writeChunk(out, "IHDR", ihdr.data(), ihdr.size())) return false;
  }
  if (gamut == 0) {
    const uint8_t srgb = 0;  // perceptual intent
    if (!writeChunk(out, "sRGB", &srgb, 1)) return false;
    std::vector<uint8_t> gama;
    putBE32(gama, 45455);
    if (!writeChunk(out, "gAMA", gama.data(), gama.size())) return false;
  } else {
    std::vector<uint8_t> chrm;
    // White point D65, R, G, B primaries (x,y) x 100000: Display P3.
    const uint32_t vals[8] = {31270, 32900, 68000, 32000, 26500, 69000, 15000, 6000};
    for (uint32_t v : vals) putBE32(chrm, v);
    if (!writeChunk(out, "cHRM", chrm.data(), chrm.size())) return false;
    std::vector<uint8_t> gama;
    putBE32(gama, 45455);
    if (!writeChunk(out, "gAMA", gama.data(), gama.size())) return false;
  }
  // IDAT via zlib deflate stream; rows Paeth-filtered, samples big-endian.
  z_stream zs{};
  if (deflateInit2(&zs, 6, Z_DEFLATED, 15, 8, Z_DEFAULT_STRATEGY) != Z_OK) return false;
  struct ZGuard {
    z_stream* z;
    ~ZGuard() { deflateEnd(z); }
  } guard{&zs};
  const int bpp = 6;  // bytes per pixel (3ch x 16bit)
  const size_t rowBytes = (size_t)w * bpp;
  std::vector<uint8_t> raw(rowBytes), prev(rowBytes, 0), filt(rowBytes + 1);
  std::vector<uint8_t> plain(rowBytes);
  uint8_t compBuf[65536];
  auto flushOut = [&](bool finish) -> bool {
    zs.next_out = compBuf;
    zs.avail_out = sizeof(compBuf);
    const int rc = deflate(&zs, finish ? Z_FINISH : Z_NO_FLUSH);
    if (finish ? (rc != Z_STREAM_END) : (rc != Z_OK && rc != Z_BUF_ERROR)) return false;
    const size_t have = sizeof(compBuf) - zs.avail_out;
    if (have) {
      // IDAT chunk framing is stripped on write: stream is written as a
      // single logical zlib stream across chunks; simplest correct form is
      // one chunk per flush with proper length+CRC.
      uint8_t hdr[4];
      hdr[0] = (uint8_t)(have >> 24);
      hdr[1] = (uint8_t)(have >> 16);
      hdr[2] = (uint8_t)(have >> 8);
      hdr[3] = (uint8_t)have;
      out.write((const char*)hdr, 4);
      out.write("IDAT", 4);
      out.write((const char*)compBuf, (std::streamsize)have);
      uLong crc = crc32(0L, Z_NULL, 0);
      crc = crc32(crc, (const Bytef*)"IDAT", 4);
      crc = crc32(crc, compBuf, (uInt)have);
      uint8_t c[4];
      c[0] = (uint8_t)(crc >> 24);
      c[1] = (uint8_t)(crc >> 16);
      c[2] = (uint8_t)(crc >> 8);
      c[3] = (uint8_t)crc;
      out.write((const char*)c, 4);
      if (!out) return false;
    }
    return true;
  };
  for (int y = 0; y < h; ++y) {
    const uint16_t* row = samples + (size_t)y * w * 3;
    for (int x = 0; x < w * 3; ++x) {
      const uint16_t v = row[x];
      plain[(size_t)x * 2] = (uint8_t)(v >> 8);
      plain[(size_t)x * 2 + 1] = (uint8_t)v;
    }
    filt[0] = 4;  // Paeth
    for (size_t i = 0; i < rowBytes; ++i) {
      const int a = i >= (size_t)bpp ? plain[i - bpp] : 0;
      const int b = prev[i];
      const int c = i >= (size_t)bpp ? prev[i - bpp] : 0;
      filt[1 + i] = (uint8_t)(plain[i] - paeth(a, b, c));
    }
    zs.next_in = filt.data();
    zs.avail_in = (uInt)(rowBytes + 1);
    while (zs.avail_in > 0) {
      if (!flushOut(false)) return false;
    }
    prev = plain;
  }
  if (!flushOut(true)) return false;
  if (!writeChunk(out, "IEND", nullptr, 0)) return false;
  out.flush();
  return (bool)out;
}

}  // namespace fc
