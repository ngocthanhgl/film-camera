#include "engine.h"
#include <cstdio>
#include <cstdlib>
// usage: modeb_harness dng simpackdir out grainScale grainSize [drMode wbR wbB]
// Minimal Mode B (Digital Sim) CLI for offline audit renders (T0+). Defaults
// mirror the app's Mode B sheet: scannerBlur 0, veil 0, halation 1, exposure
// restore aeScale (appliedAeBiasEv=-0.3). Bastibe-core placement always runs
// in-engine regardless of autoPrintExposure.
int main(int argc, char** argv) {
  if (argc < 6) { printf("usage: modeb_harness dng simpack out grain grainSize [dr wbR wbB]\n"); return 2; }
  fc::EngineParams p;
  p.engineMode = 1;  // Digital Sim
  p.filmEv = 0.f;
  p.appliedAeBiasEv = -0.3f;
  p.autoPrintExposure = !(argc > 6);  // off when drMode arg given (bastibe placement is in-engine always-on)
  p.scannerBlurUm = 0.f;
  p.viewGlare = 0.f;
  p.grainScale = (float)atof(argv[4]);
  p.grainSize = (float)atof(argv[5]);
  p.halationScale = argc > 9 ? (float)atof(argv[9]) : 1.f;
  p.claritySteps = argc > 10 ? (float)atof(argv[10]) : 0.f;
  p.unsharpScale = argc > 11 ? (float)atof(argv[11]) : 1.f;
  p.drMode = argc > 6 ? atoi(argv[6]) : 0;
  p.wbShiftR = argc > 7 ? (float)atof(argv[7]) : 1.f;
  p.wbShiftB = argc > 8 ? (float)atof(argv[8]) : 1.f;
  int rc = fc::developFilm(argv[1], argv[3], argv[2], p, nullptr);
  printf("rc=%d\n", rc);
  return rc != 0;
}
