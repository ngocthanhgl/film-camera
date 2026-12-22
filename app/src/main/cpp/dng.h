#pragma once
// DNG → scene-linear ProPhoto (spec §7 steps 1,2,5,6,8 + crop §7.11 done by caller).
// Handles: strips/tiles, compression none/deflate (zlib), predictor 2, CFA pattern,
// black/white levels (repeat-dim patterns), AsShotNeutral WB, ColorMatrix/ForwardMatrix
// with illuminant interpolation by synthetic-neutral matching (documented approximation
// of DNG-spec temperature interpolation), ActiveArea + DefaultCrop, and the Camera2
// lens shading correction map sidecar (`<same-base>.lsm`, applied per-CFA-channel
// after levels, before WB/demosaic; complete map when SENSOR_INFO_LENS_SHADING_APPLIED
// is false, residual map when true — Camera2 docs: always apply the reported map to RAW).
// NOT handled (v1 deviations, documented): noise-profile denoise (gentle chroma blur
// instead — see engine), hot pixels (median later M7+).
#include <string>
#include <vector>

namespace fc {

struct LinearImage {
  int w = 0, h = 0;
  std::vector<float> rgb;  // interleaved linear ProPhoto RGB, may exceed 1.0
  int iso = 0;  // EXIF PhotographicSensitivity (tag 34855); 0 = unknown (beta.37)
  float noiseVarResidual = 1.f;  // fraction of sensor-noise variance left after profile denoise (1 = none removed); engine grain ISO factor scales by it
  bool ok = false;
  std::string error;
  std::string debugJson;  // develop diagnostics (tags/WB/FM choice) for exported sidecar
};

// forcedCwDegrees: 0/90/180/270 clockwise rotation to display upright (from orientation
// sensors at capture), or -1 to use the DNG orientation tag.
LinearImage developDngToLinear(const std::string& path, int forcedCwDegrees = -1);

}  // namespace fc
