#include "dng.h"
#include <cstdio>
#include <fstream>
// usage: dumpraw dng out.raw   (full-frame linear ProPhoto float32 dump, T0 audit tool)
int main(int argc, char** argv) {
  if (argc < 3) { printf("usage: dumpraw dng out.raw\n"); return 2; }
  auto im = fc::developDngToLinear(argv[1], -1);
  if (!im.ok) { printf("ERR %s\n", im.error.c_str()); return 1; }
  std::ofstream o(argv[2], std::ios::binary);
  o.write((const char*)im.rgb.data(), im.rgb.size() * sizeof(float));
  printf("dumped %dx%d iso=%d\n", im.w, im.h, im.iso);
  return 0;
}
