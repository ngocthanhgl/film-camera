#include "engine.h"
#include <cstdio>
#include <cstdlib>

// Offline Mode B (Digital Sim) regression harness with explicit shared args.
// usage: modeb_harness dng simpack out grain grainSize halation scannerBlur
//        autoPrint printGamma viewGlare engineMode [bloom]
int main(int argc, char** argv) {
  if (argc < 12) {
    std::printf("usage: modeb_harness dng simpack out grain grainSize halation scannerBlur autoPrint printGamma viewGlare engineMode [bloom]\n");
    return 2;
  }
  fc::EngineParams p;
  p.engineMode = 1;
  p.scannerBlurUm = std::atof(argv[7]);
  p.autoPrintExposure = std::atoi(argv[8]) != 0;
  p.printGamma = std::atof(argv[9]);
  p.viewGlare = std::atof(argv[10]);
  p.grainScale = std::atof(argv[4]);
  p.grainSize = std::atof(argv[5]);
  p.halationScale = std::atof(argv[6]);
  p.filmEv = 0.f;
  p.appliedAeBiasEv = -0.3f;
  p.bloomScale = argc > 12 ? std::atof(argv[12]) : 0.f;
  p.drMode = 0;
  p.wbShiftR = 1.f;
  p.wbShiftB = 1.f;
  p.claritySteps = 0.f;
  p.unsharpScale = 1.f;
  p.rotationDegrees = argc > 13 ? std::atoi(argv[13]) : -1;
  const int rc = fc::developFilm(argv[1], argv[3], argv[2], p, nullptr);
  std::printf("rc=%d\n", rc);
  return rc != 0;
}
