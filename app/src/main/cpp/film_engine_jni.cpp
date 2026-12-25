// JNI bridge to the native film engine (see engine.h for codes).
// Progress: calls back NativeFilmEngine.onNativeProgress(float) on the calling
// object (thiz) at real stage completions — worker polls it into WorkManager progress.
#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <new>
#include <string>

#include "engine.h"

#define LOG_TAG "filmcamera_engine"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {
std::string jstr(JNIEnv* env, jstring s) {
  if (!s) return {};
  const char* c = env->GetStringUTFChars(s, nullptr);
  std::string out = c ? c : "";
  if (c) env->ReleaseStringUTFChars(s, c);
  return out;
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_filmcamera_engine_NativeFilmEngine_nativeDevelop(
    JNIEnv* env, jobject thiz,
    jstring dngPath, jstring outputPath,
    jstring profileId, jstring paperProfileId,
    jfloat filmEv, jfloat appliedAeBiasEv, jfloat kDevice,
    jint gamut, jstring assetsDir, jint rotationDegrees, jfloat sceneEv,
    jfloat halationScale, jfloat grainScale, jfloat bloomScale, jfloat caScale,
    jboolean autoPrintExposure, jfloat printExposureCompensationEv,
    jfloat scatterScale, jfloat halationSize, jfloat boostScale, jfloat grainSize,
    jfloat dirAmount, jfloat dirSpread, jfloat unsharpScale, jboolean bwCorrection,
    jfloat printGamma, jfloat printGammaR, jfloat printGammaG, jfloat printGammaB,
    jfloat lensBlurUm, jfloat scannerBlurUm, jfloat viewGlare,
    jfloat preflashExposure, jfloat preflashM, jfloat preflashY,
    jfloat filtrationM, jfloat filtrationY,
    jfloat diffusionStrength, jint diffusionFamily, jfloat diffusionSize, jfloat diffusionWarmth,
    jint starFilterType, jint engineMode, jint drMode, jfloat drGainEv, jfloat wbShiftR, jfloat wbShiftB, jfloat claritySteps) {
  (void)paperProfileId;  // pack selection is by film profile dir; paper encoded in pack choice
  if (!dngPath || !outputPath || !profileId || !assetsDir) return -2;
  // Modes: 0 Spektra (physics packs), 1 Digital (sim packs), 2 Spektra Beta
  // (physics packs + scanner finish). Clamping to 1 previously routed Scanner
  // captures into Digital and made the native scanner stage unreachable.
  const int modeClamped = std::clamp((int)engineMode, 0, 2);
  std::string packDir = jstr(env, assetsDir) + (modeClamped == 1 ? "/packs_sim/" : "/packs/") + jstr(env, profileId);
  // Progress callback via thiz.onNativeProgress(float) — best effort.
  jmethodID progressMid = nullptr;
  {
    jclass cls = env->GetObjectClass(thiz);
    if (cls) progressMid = env->GetMethodID(cls, "onNativeProgress", "(F)V");
    if (env->ExceptionCheck()) { env->ExceptionClear(); progressMid = nullptr; }
  }
  fc::EngineParams params;
  auto fin = [](float v, float fallback) { return std::isfinite(v) ? v : fallback; };
  params.filmEv = fin(filmEv, 0.f);
  params.appliedAeBiasEv = fin(appliedAeBiasEv, -0.3f);
  params.kDevice = fin(kDevice, 1.f);
  if (params.kDevice <= 0.f) params.kDevice = 1.f;
  params.gamut = gamut;
  params.rotationDegrees = rotationDegrees;
  params.sceneEv = fin(sceneEv, 0.f);
  params.halationScale = fin(halationScale, 1.f);
  params.grainScale = fin(grainScale, 1.f);
  params.bloomScale = fin(bloomScale, 0.f);
  params.caScale = fin(caScale, 0.f);
  params.autoPrintExposure = autoPrintExposure != JNI_FALSE;
  params.printExposureCompensationEv = fin(printExposureCompensationEv, 0.f);
  params.scatterScale = fin(scatterScale, 1.f);
  params.halationSize = fin(halationSize, 1.f);
  params.boostScale = fin(boostScale, 1.f);
  params.grainSize = fin(grainSize, 1.f);
  params.dirAmount = fin(dirAmount, 1.f);
  params.dirSpread = fin(dirSpread, 1.f);
  params.unsharpScale = fin(unsharpScale, 1.f);
  params.bwCorrection = bwCorrection != JNI_FALSE;
  params.printGamma = fin(printGamma, 1.f);
  params.printGammaR = fin(printGammaR, 1.f);
  params.printGammaG = fin(printGammaG, 1.f);
  params.printGammaB = fin(printGammaB, 1.f);
  params.lensBlurUm = fin(lensBlurUm, 0.f);
  params.scannerBlurUm = fin(scannerBlurUm, 6.f);
  params.viewGlare = fin(viewGlare, fc::kDefaultViewGlare);
  params.preflashExposure = fin(preflashExposure, 0.f);
  params.preflashM = fin(preflashM, 0.f);
  params.preflashY = fin(preflashY, 0.f);
  params.filtrationM = fin(filtrationM, 0.f);
  params.filtrationY = fin(filtrationY, 0.f);
  params.diffusionStrength = fin(diffusionStrength, 0.f);
  params.diffusionFamily = diffusionFamily;
  params.diffusionSize = fin(diffusionSize, 1.f);
  params.diffusionWarmth = fin(diffusionWarmth, 0.f);
  params.starFilterType = std::clamp((int)starFilterType, 0, 3);
  params.engineMode = modeClamped;
  params.drMode = (drMode == -1 || drMode == 100 || drMode == 200 || drMode == 400) ? (int)drMode : 0;
  params.drGainEv = std::clamp(fin(drGainEv, 0.f), 0.f, 2.f);
  params.wbShiftR = std::clamp(fin(wbShiftR, 1.f), 0.25f, 4.f);
  params.wbShiftB = std::clamp(fin(wbShiftB, 1.f), 0.25f, 4.f);
  params.claritySteps = std::clamp(fin(claritySteps, 0.f), -5.f, 5.f);
  params.importedLutDir = jstr(env, assetsDir) + "/imported_fuji";  // beta.62 user LUTs (app-private)
  auto cb = [&](float f) {
    if (progressMid) {
      env->CallVoidMethod(thiz, progressMid, (jfloat)f);
      if (env->ExceptionCheck()) env->ExceptionClear();
    }
  };
  int rc;
  try {
    rc = fc::developFilm(jstr(env, dngPath), jstr(env, outputPath), packDir, params, cb);
  } catch (const std::bad_alloc&) {
    LOGE("developFilm bad_alloc pack=%s", packDir.c_str());
    return -5;
  } catch (...) {
    // Never let a C++ exception cross JNI (it terminates the process).
    LOGE("developFilm unknown exception pack=%s", packDir.c_str());
    return -4;
  }
  if (rc != 0) LOGE("developFilm rc=%d pack=%s", rc, packDir.c_str());
  return rc;
}
