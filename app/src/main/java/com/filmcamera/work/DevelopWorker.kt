package com.filmcamera.work

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.filmcamera.data.Prefs
import com.filmcamera.diagnostics.CrashReporter
import com.filmcamera.domain.Exposure
import com.filmcamera.domain.Film
import com.filmcamera.engine.DEFAULT_STAR_FILTER_TYPE
import com.filmcamera.engine.DEFAULT_VIEW_GLARE
import com.filmcamera.engine.DevelopRequest
import com.filmcamera.engine.EngineNotBakedException
import com.filmcamera.engine.EngineParams
import com.filmcamera.engine.EngineMode
import com.filmcamera.engine.displayLabel
import com.filmcamera.engine.NativeFilmEngine
import com.filmcamera.engine.OutputGamut
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Background develop job (spec §5/§11.5/§12): DNG -> native film engine ->
 * JPEG in MediaStore.
 *
 * Jobs are INDEPENDENT works serialised by a process-wide gate below: one
 * develop at a time, but a failed job never cancels the jobs queued behind
 * it (the old APPEND_OR_REPLACE chain did exactly that). Failures are real
 * WorkManager failures AND persisted to Prefs.failedJobs so Roll can offer
 * Retry; the DNG is always preserved on failure.
 */
class DevelopWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val count = inputData.getInt(KEY_QUEUE_COUNT, 1)
        return ForegroundInfo(
            NOTIFICATION_ID,
            DevelopNotification.build(applicationContext, count),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    override suspend fun doWork(): Result {
        val dngPath = inputData.getString(KEY_DNG_PATH) ?: return Result.failure(err("missing dng path"))
        val filmId = inputData.getString(KEY_FILM_PROFILE) ?: return Result.failure(err("missing film"))
        val frame = inputData.getInt(KEY_FRAME, 1)
        val gamutInt = inputData.getInt(KEY_GAMUT, 0)
        val keepDng = inputData.getBoolean(KEY_KEEP_DNG, true)
        val appliedBias = inputData.getFloat(KEY_BIAS, Exposure.AE_BIAS_EV)
        val filmEv = inputData.getFloat(KEY_FILM_EV, 0f)
        val sceneEv = inputData.getFloat(KEY_SCENE_EV, 0f)
        val rotationCw = inputData.getInt(KEY_ROTATION_CW, -1)
        val exportDng = inputData.getBoolean(KEY_EXPORT_DNG, false)
        val exportDebugBundle = inputData.getBoolean(KEY_EXPORT_DEBUG_BUNDLE, false)
        val isRedevelop = inputData.getBoolean(KEY_REDEVELOP, false)
        val halationScale = inputData.getFloat(KEY_HALATION, 1f)
        val grainScale = inputData.getFloat(KEY_GRAIN, 1f)
        val bloomScale = inputData.getFloat(KEY_BLOOM, 0f)
        val caScale = inputData.getFloat(KEY_CA, 0f)
        val printExposureCompensationEv = inputData.getFloat(KEY_PRINT_EXP_EV, 0f)
        val autoPrintExposure = inputData.getBoolean(KEY_AUTO_PRINT, true)
        val scatterScale = inputData.getFloat(KEY_SCATTER, 1f)
        val halationSize = inputData.getFloat(KEY_HALATION_SIZE, 1f)
        val boostScale = inputData.getFloat(KEY_BOOST, 1f)
        val grainSize = inputData.getFloat(KEY_GRAIN_SIZE, 1f)
        val dirAmount = inputData.getFloat(KEY_DIR_AMOUNT, 1f)
        val dirSpread = inputData.getFloat(KEY_DIR_SPREAD, 1f)
        val unsharpScale = inputData.getFloat(KEY_UNSHARP, 1f)
        val bwCorrection = inputData.getBoolean(KEY_BW_CORRECTION, true)
        val printGamma = inputData.getFloat(KEY_PRINT_GAMMA, 1f)
        val printGammaR = inputData.getFloat(KEY_PRINT_GAMMA_R, 1f)
        val printGammaG = inputData.getFloat(KEY_PRINT_GAMMA_G, 1f)
        val printGammaB = inputData.getFloat(KEY_PRINT_GAMMA_B, 1f)
        val lensBlurUm = inputData.getFloat(KEY_LENS_BLUR, 0f)
        val scannerBlurUm = inputData.getFloat(KEY_SCANNER_BLUR, 6f)
        val scannerWhiteCorrection = inputData.getBoolean(KEY_SCANNER_WHITE_CORR, false)
        val scannerBlackCorrection = inputData.getBoolean(KEY_SCANNER_BLACK_CORR, false)
        val scannerWhiteLevel = inputData.getFloat(KEY_SCANNER_WHITE_LEVEL, 0.98f)
        val scannerBlackLevel = inputData.getFloat(KEY_SCANNER_BLACK_LEVEL, 0.01f)
        val densityCurveGamma = inputData.getFloat(KEY_DENSITY_CURVE_GAMMA, 1f)
        val glarePercent = inputData.getFloat(KEY_GLARE_PERCENT, 0.03f)
        val glareRoughness = inputData.getFloat(KEY_GLARE_ROUGHNESS, 0.7f)
        val glareBlur = inputData.getFloat(KEY_GLARE_BLUR, 0.5f)
        val viewGlare = inputData.getFloat(KEY_VIEW_GLARE, DEFAULT_VIEW_GLARE)
        val preflashExposure = inputData.getFloat(KEY_PREFLASH, 0f)
        val preflashM = inputData.getFloat(KEY_PREFLASH_M, 0f)
        val preflashY = inputData.getFloat(KEY_PREFLASH_Y, 0f)
        val filtrationM = inputData.getFloat(KEY_FILT_M, 0f)
        val filtrationY = inputData.getFloat(KEY_FILT_Y, 0f)
        val diffusionStrength = inputData.getFloat(KEY_DIFFUSION_STRENGTH, 0f)
        val diffusionFamily = inputData.getInt(KEY_DIFFUSION_FAMILY, 0)
        val diffusionSize = inputData.getFloat(KEY_DIFFUSION_SIZE, 1f)
        val diffusionWarmth = inputData.getFloat(KEY_DIFFUSION_WARMTH, 0f)
        val starFilterType = inputData.getInt(KEY_STAR_FILTER_TYPE, DEFAULT_STAR_FILTER_TYPE).coerceIn(0, 3)
        val paperProfileId = inputData.getString(KEY_PAPER_PROFILE) ?: ""
        // Re-develop updates the current photo in place through this URI; capture
        // jobs and legacy records leave it blank and insert a new photo.
        val targetUri = inputData.getString(KEY_TARGET_URI)?.takeIf { it.isNotBlank() }
        val progressUri = inputData.getString(KEY_PROGRESS_URI)?.takeIf { it.isNotBlank() }
        val engineMode = com.filmcamera.engine.EngineMode.entries
            .getOrElse(inputData.getInt(KEY_ENGINE_MODE, 0).coerceIn(0, com.filmcamera.engine.EngineMode.entries.lastIndex)) { com.filmcamera.engine.EngineMode.SPEKTRAFILM }
        val drMode = inputData.getInt(KEY_DR_MODE, 0)
        val drGainEv = inputData.getFloat(KEY_DR_GAIN, 0f)
        val wbShiftR = inputData.getFloat(KEY_WB_R, 1f)
        val wbShiftB = inputData.getFloat(KEY_WB_B, 1f)
        val claritySteps = inputData.getFloat(KEY_CLARITY_STEPS, 0f)
        val spektraOverrides = inputData.getString(KEY_SPEKTRA_OVERRIDES) ?: ""
        val jobKey = inputData.getString(KEY_JOB_KEY) ?: "$dngPath|$frame|${System.nanoTime()}"
        // A re-develop NEVER deletes its source RAW: the Keep-RAW toggle is a
        // capture-time choice for NEW shots, and deleting the only copy as a
        // side effect of re-developing an old photo destroyed re-developability.
        val effectiveKeep = keepDng || isRedevelop
        CrashReporter.diag(applicationContext, "worker: start job=$jobKey film=$filmId frame=$frame redevelop=$isRedevelop keepRaw=$keepDng")

        fun recordFailure(reason: String) {
            runCatching {
                Prefs.init(applicationContext)
                Prefs.addFailedJob(
                    applicationContext,
                    Prefs.FailedJob(
                        jobKey = jobKey,
                        dngPath = dngPath,
                        filmProfileId = filmId,
                        frame = frame,
                        error = reason,
                        gamut = gamutInt,
                        keepDng = keepDng,
                        appliedBiasEv = appliedBias,
                        exportDng = exportDng,
                        exportDebugBundle = exportDebugBundle,
                        filmEv = filmEv,
                        rotationCw = rotationCw,
                        isRedevelop = isRedevelop,
                        sceneEv = sceneEv,
                        halationScale = halationScale,
                        grainScale = grainScale,
                        bloomScale = bloomScale,
                        caScale = caScale,
                        printExposureCompensationEv = printExposureCompensationEv,
                        autoPrintExposure = autoPrintExposure,
                        scatterScale = scatterScale,
                        halationSize = halationSize,
                        boostScale = boostScale,
                        grainSize = grainSize,
                        dirAmount = dirAmount,
                        dirSpread = dirSpread,
                        unsharpScale = unsharpScale,
                        bwCorrection = bwCorrection,
                        printGamma = printGamma,
                        printGammaR = printGammaR,
                        printGammaG = printGammaG,
                        printGammaB = printGammaB,
                        lensBlurUm = lensBlurUm,
                        scannerBlurUm = scannerBlurUm,
                        viewGlare = viewGlare,
                        preflashExposure = preflashExposure,
                        preflashM = preflashM,
                        preflashY = preflashY,
                        filtrationM = filtrationM,
                        filtrationY = filtrationY,
                        diffusionStrength = diffusionStrength,
                        diffusionFamily = diffusionFamily,
                        diffusionSize = diffusionSize,
                        diffusionWarmth = diffusionWarmth,
                        starFilterType = starFilterType,
                        paperProfileId = paperProfileId,
                        targetUri = targetUri ?: "",
                        png16 = false,  // legacy FailedJob field kept for JSON compat; JPEG-only since beta.62
                        engineMode = engineMode.name,
                        spektraOverrides = spektraOverrides,
                    ),
                )
            }.onFailure { Log.w(LOG_TAG, "could not record failed job", it) }
        }
        fun fail(reason: String): Result {
            CrashReporter.diag(applicationContext, "worker: FAIL job=$jobKey -> $reason")
            recordFailure(reason)
            return Result.failure(err(reason))
        }

        val film = Film.entries.firstOrNull { it.profileId == filmId }
            ?: return fail("unknown film $filmId")
        val dng = File(dngPath).takeIf { it.exists() }
            ?: return fail("dng missing (never delete on failure)")
        val tmpRgb = File(applicationContext.cacheDir, "dev_${film.profileId}_$frame.rgb")
        val debugJson = File(tmpRgb.absolutePath + ".debug.json")
        var diagnosticManifestFile: File? = null
        val engine = NativeFilmEngine(applicationContext)

        // Promote to foreground BEFORE acquiring the serial gate: expedited jobs
        // must call setForegroundAsync promptly (system FGS-start timeout ~5s),
        // while a predecessor develop can hold the gate for tens of seconds.
        // Promoting inside the lock let queued jobs die silently on timeout.
        try {
            setForegroundAsync(getForegroundInfo())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LOG_TAG, "foreground promotion unavailable", e)
        }

        // Serialise develops within this process without chain dependencies.
        return serialGate.withLock {
            try {
                setProgress(workDataOf(KEY_PROGRESS to 0f))
                val result = coroutineScope {
                    val job = async(Dispatchers.Default) {
                        CrashReporter.diag(applicationContext, "worker: engine start job=$jobKey")
                        engine.develop(
                            DevelopRequest(
                                dngFile = dng,
                                params = EngineParams(
                                    film = film,
                                    filmEv = filmEv,
                                    gamut = if (gamutInt == 1) OutputGamut.DISPLAY_P3 else OutputGamut.SRGB,
                                    rotationDegrees = rotationCw,
                                    halationScale = halationScale,
                                    grainScale = grainScale,
                                    bloomScale = bloomScale,
                                    caScale = caScale,
                                    printExposureCompensationEv = printExposureCompensationEv,
                                    autoPrintExposure = autoPrintExposure,
                                    scatterScale = scatterScale,
                                    halationSize = halationSize,
                                    boostScale = boostScale,
                                    grainSize = grainSize,
                                    dirAmount = dirAmount,
                                    dirSpread = dirSpread,
                                    unsharpScale = unsharpScale,
                                    bwCorrection = bwCorrection,
                                    printGamma = printGamma,
                                    printGammaR = printGammaR,
                                    printGammaG = printGammaG,
                                    printGammaB = printGammaB,
                                    lensBlurUm = lensBlurUm,
                                    scannerBlurUm = scannerBlurUm,
                                    scannerWhiteCorrection = scannerWhiteCorrection,
                                    scannerBlackCorrection = scannerBlackCorrection,
                                    scannerWhiteLevel = scannerWhiteLevel,
                                    scannerBlackLevel = scannerBlackLevel,
                                    densityCurveGamma = densityCurveGamma,
                                    glarePercent = glarePercent,
                                    glareRoughness = glareRoughness,
                                    glareBlur = glareBlur,
                                    viewGlare = viewGlare,
                                    preflashExposure = preflashExposure,
                                    preflashM = preflashM,
                                    preflashY = preflashY,
                                    filtrationM = filtrationM,
                                    filtrationY = filtrationY,
                                    diffusionStrength = diffusionStrength,
                                    diffusionFamily = diffusionFamily,
                                    diffusionSize = diffusionSize,
                                    diffusionWarmth = diffusionWarmth,
                                    starFilterType = starFilterType,
                                    paperProfileIdOverride = paperProfileId.takeIf { it.isNotBlank() },
                                    engineMode = engineMode,
                                    drMode = drMode,
                                    drGainEv = drGainEv,
                                    wbShiftR = wbShiftR,
                                    wbShiftB = wbShiftB,
                                    claritySteps = claritySteps,
                                    spektraOverrides = spektraOverrides,
                                ),
                                appliedAeBiasEv = appliedBias,
                                sceneEvCompensationEv = sceneEv,
                                outputFile = tmpRgb,
                            )
                        )
                    }
                    while (job.isActive) {
                        setProgress(workDataOf(KEY_PROGRESS to engine.progress.value))
                        delay(200)
                    }
                    job.await()
                }
                CrashReporter.diag(applicationContext, "worker: engine done job=$jobKey")
                // JPEG name follows the DNG actually captured (frame_####.dng) so JPEG and RAW
                // always share a base name; a re-develop gets the fresh frame allocated for it.
                val frameFromFile = Regex("frame_(\\d+)\\.dng$").find(dngPath)?.groupValues?.get(1)?.toIntOrNull()
                val frameNo = if (isRedevelop) frame else (frameFromFile ?: frame)
                val displayFilmLabel = film.displayLabel(engineMode == EngineMode.DIGITAL_SIM)
                val base = "FC_${displayFilmLabel.replace(" ", "")}_" + "%04d".format(java.util.Locale.US, frameNo)
                val displayName = "$base.jpg"
                val sidecar = runCatching { org.json.JSONObject(File(dngPath.replace(".dng", ".json")).readText()) }.getOrNull()

                // Beta.38: metering outcome breadcrumb (sidecars are internal-only
                // now; the diag share is how metering engagement is reported).
                sidecar?.let {
                    CrashReporter.diag(
                        applicationContext,
                        "worker: metering frame=$frameNo bias=${it.optDouble("meteringBiasEv", 0.0)} manual=${it.optInt("meteringManual", 0)} fail=${it.optString("meteringFail", "")} p999=${it.optDouble("meteringP999", 0.0)} plan=${it.optDouble("meteringBiasPlan", 0.0)}",
                    )
                }

                // Export the DNG first; diagnostic JSON is published after the JPEG
                // exists so MediaStore can relate the sidecars to that image.
                val exportNotes = mutableListOf<String>()
                if ((exportDng && !isRedevelop) || exportDebugBundle) {
                    exportNotes += MediaSaver.saveRawCopy(applicationContext, dng, "$base.dng")
                }
                if (exportDebugBundle) {
                    check(debugJson.isFile) { "native DNG debug JSON missing" }
                    val nativeDebug = org.json.JSONObject(debugJson.readText())
                    val appPackageInfo = applicationContext.packageManager.getPackageInfo(
                        applicationContext.packageName, 0,
                    )
                    val debugName = "$base.debug.json"

                    val manifestFile = File(applicationContext.cacheDir, "$base.manifest.json")
                    diagnosticManifestFile = manifestFile
                    try {
                        val aeScale = Math.pow(2.0, -appliedBias.toDouble())
                        val manifest = org.json.JSONObject().apply {
                            put("schemaVersion", 1)
                            put("createdAtEpochMs", System.currentTimeMillis())
                            put("app", org.json.JSONObject()
                                .put("versionName", appPackageInfo.versionName ?: "unknown")
                                .put("versionCode", appPackageInfo.versionCode))
                            put("output", org.json.JSONObject()
                                .put("jpeg", displayName)
                                .put("sourceDng", "$base.dng")
                                .put("nativeDebugJson", debugName))
                            put("engine", org.json.JSONObject()
                                .put("mode", engineMode.name)
                                .put("version", result.engineVersion)
                                .put("dataPackHash", result.dataPackHash))
                            put("develop", org.json.JSONObject()
                                .put("film", org.json.JSONObject()
                                    .put("profileId", film.profileId)
                                    .put("label", film.label))
                                .put("paperProfileId", paperProfileId.ifBlank { film.paperProfileId ?: "" })
                                .put("gamut", if (gamutInt == 1) "Display P3" else "sRGB")
                                .put("isRedevelop", isRedevelop)
                                .put("exposure", org.json.JSONObject()
                                    .put("appliedAeBiasEv", appliedBias.toDouble())
                                    .put("kDevice", 1.0)
                                    .put("aeScale", aeScale)
                                    .put("filmEv", filmEv.toDouble())
                                    .put("sceneEv", sceneEv.toDouble())
                                    .put("drGainEv", drGainEv.toDouble())
                                    .put("drMode", drMode)
                                    .put("rotationCw", rotationCw))
                                .put("settings", org.json.JSONObject()
                                    .put("autoPrintExposure", autoPrintExposure)
                                    .put("printExposureCompensationEv", printExposureCompensationEv.toDouble())
                                    .put("halationScale", halationScale.toDouble())
                                    .put("grainScale", grainScale.toDouble())
                                    .put("grainSize", grainSize.toDouble())
                                    .put("bloomScale", bloomScale.toDouble())
                                    .put("caScale", caScale.toDouble())
                                    .put("scatterScale", scatterScale.toDouble())
                                    .put("halationSize", halationSize.toDouble())
                                    .put("boostScale", boostScale.toDouble())
                                    .put("dirAmount", dirAmount.toDouble())
                                    .put("dirSpread", dirSpread.toDouble())
                                    .put("unsharpScale", unsharpScale.toDouble())
                                    .put("claritySteps", claritySteps.toDouble())
                                    .put("bwCorrection", bwCorrection)
                                    .put("printGamma", printGamma.toDouble())
                                    .put("printGammaR", printGammaR.toDouble())
                                    .put("printGammaG", printGammaG.toDouble())
                                    .put("printGammaB", printGammaB.toDouble())
                                    .put("lensBlurUm", lensBlurUm.toDouble())
                                    .put("scannerBlurUm", scannerBlurUm.toDouble())
                                    .put("scannerWhiteCorrection", scannerWhiteCorrection)
                                    .put("scannerBlackCorrection", scannerBlackCorrection)
                                    .put("scannerWhiteLevel", scannerWhiteLevel.toDouble())
                                    .put("scannerBlackLevel", scannerBlackLevel.toDouble())
                                    .put("densityCurveGamma", densityCurveGamma.toDouble())
                                    .put("glarePercent", glarePercent.toDouble())
                                    .put("glareRoughness", glareRoughness.toDouble())
                                    .put("glareBlur", glareBlur.toDouble())
                                    .put("viewGlare", viewGlare.toDouble())
                                    .put("preflashExposure", preflashExposure.toDouble())
                                    .put("preflashM", preflashM.toDouble())
                                    .put("preflashY", preflashY.toDouble())
                                    .put("filtrationM", filtrationM.toDouble())
                                    .put("filtrationY", filtrationY.toDouble())
                                    .put("diffusionStrength", diffusionStrength.toDouble())
                                    .put("diffusionFamily", diffusionFamily)
                                    .put("diffusionSize", diffusionSize.toDouble())
                                    .put("diffusionWarmth", diffusionWarmth.toDouble())
                                    .put("starFilterType", starFilterType)
                                    .put("wbShiftR", wbShiftR.toDouble())
                                    .put("wbShiftB", wbShiftB.toDouble())
                                    .put("spektraOverrides", spektraOverrides)))
                            put("dngDecodeAndStageDebug", nativeDebug)
                        }
                        manifestFile.writeText(manifest.toString(2))
                    } catch (e: Exception) {
                        manifestFile.delete()
                        throw e
                    }
                }

                val uri = withContext(Dispatchers.IO) {
                    MediaSaver.saveJpeg(
                        applicationContext, tmpRgb, displayName, displayFilmLabel,
                        result.engineVersion, result.dataPackHash, dng.lastModified().let { if (it > 0) it else System.currentTimeMillis() },
                        lensMm = sidecar?.optInt("lensMm", 0) ?: 0,
                        zoomRatio = (sidecar?.optDouble("zoomRatio", 1.0)?.toFloat() ?: 1f)
                            .takeIf { it.isFinite() && it > 0f && it < 100f } ?: 1f,
                        evCompensationEv = sceneEv,
                        replaceUri = if (isRedevelop && targetUri != null) Uri.parse(targetUri) else null,
                        preEncoded = true,  // native engine writes final encoded JPEG; neutral compare never reaches here
                        modeLabel = engineMode.displayLabel(),
                        gamut = gamutInt,
                    )
                }
                if (exportDebugBundle) {
                    val manifestFile = diagnosticManifestFile
                        ?: error("diagnostic manifest was not prepared")
                    try {
                        exportNotes += withContext(Dispatchers.IO) {
                            MediaSaver.saveDiagnosticSidecars(
                                applicationContext,
                                listOf(
                                    DiagnosticSidecar(debugJson, "$base.debug.json"),
                                    DiagnosticSidecar(manifestFile, "$base.manifest.json"),
                                ),
                                uri,
                            )
                        }
                    } finally {
                        manifestFile.delete()
                    }
                }
                Prefs.init(applicationContext)
                // Only photos shot with Keep RAW register a DNG for re-develop/compare.
                // (Previously the map was written even when !keepDng deleted the file below,
                // leaving a dangling path that enabled Re-develop on un-developable photos.)
                if (effectiveKeep) Prefs.putDngForUri(applicationContext, uri.toString(), dngPath)
                // Save this job's exact settings on the NEW photo. Never copy a
                // later source state: queued develops may use different values.
                if (isRedevelop && targetUri == null) {
                    Prefs.saveRedevelopState(
                        applicationContext, uri.toString(),
                        Prefs.RedevelopState(
                            filmProfileId = filmId,
                            ev = filmEv - Exposure.DEFAULT_DEVELOP_EV,
                            gamut = gamutInt,
                            rotationIndex = when (rotationCw) {
                                0 -> 1; 90 -> 2; 180 -> 3; 270 -> 4; else -> 0
                            },
                            paperProfileId = paperProfileId,
                            halationScale = halationScale, grainScale = grainScale,
                            bloomScale = bloomScale, caScale = caScale,
                            printExposureCompensationEv = printExposureCompensationEv,
                            autoPrintExposure = autoPrintExposure, scatterScale = scatterScale,
                            halationSize = halationSize, boostScale = boostScale,
                            grainSize = grainSize, dirAmount = dirAmount, dirSpread = dirSpread,
                            unsharpScale = unsharpScale, claritySteps = claritySteps,
                            bwCorrection = bwCorrection,
                            printGamma = printGamma, printGammaR = printGammaR,
                            printGammaG = printGammaG, printGammaB = printGammaB,
                            lensBlurUm = lensBlurUm, scannerBlurUm = scannerBlurUm,
                            viewGlare = viewGlare,
                            preflashExposure = preflashExposure, preflashM = preflashM, preflashY = preflashY,
                            filtrationM = filtrationM, filtrationY = filtrationY,
                            diffusionStrength = diffusionStrength, diffusionFamily = diffusionFamily,
                            diffusionSize = diffusionSize, diffusionWarmth = diffusionWarmth,
                            starFilterType = starFilterType, engineMode = engineMode.name,
                            drMode = drMode, spektraOverrides = spektraOverrides,
                        ),
                    )
                }
                runCatching { Prefs.removeFailedJob(applicationContext, jobKey) }
                tmpRgb.delete()
                debugJson.delete()
                diagnosticManifestFile?.delete()
                if (!effectiveKeep) {
                    dng.delete()
                    File(dngPath.replace(".dng", ".json")).delete()
                    File(dngPath.replace(".dng", ".lsm")).delete()
                }
                CrashReporter.diag(applicationContext, "worker: OK job=$jobKey uri=$uri")
                Result.success(
                    workDataOf(
                        KEY_URI to uri.toString(),
                        KEY_ENGINE to result.engineVersion,
                        KEY_PACK_HASH to result.dataPackHash,
                        KEY_FRAME to frameNo,
                        KEY_EXPORT_INFO to exportNotes.joinToString(" | "),
                    )
                )
            } catch (e: CancellationException) {
                tmpRgb.delete(); debugJson.delete(); diagnosticManifestFile?.delete()
                throw e
            } catch (e: EngineNotBakedException) {
                tmpRgb.delete(); debugJson.delete(); diagnosticManifestFile?.delete()
                fail(e.message ?: "engine not baked")
            } catch (e: Exception) {
                tmpRgb.delete(); debugJson.delete(); diagnosticManifestFile?.delete()
                fail(e.message ?: e.javaClass.simpleName)
            } catch (e: Throwable) {
                // Errors (LinkageError from a native signature mismatch, OOM, ...)
                // are not Exceptions: without this catch they escape doWork with
                // no failure recorded — the job just vanishes from Roll.
                tmpRgb.delete(); debugJson.delete(); diagnosticManifestFile?.delete()
                Log.e(LOG_TAG, "develop died with ${e.javaClass.simpleName}", e)
                fail(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun err(reason: String) = workDataOf(KEY_ERROR to reason)

    companion object {
        private const val LOG_TAG = "DevelopWorker"
        /** Process-wide develop serialisation (replaces the old unique-work chain). */
        private val serialGate = Mutex()

        const val KEY_DNG_PATH = "dng_path"
        const val KEY_FILM_PROFILE = "film_profile"
        const val KEY_QUEUE_COUNT = "queue_count"
        const val KEY_PROGRESS = "progress"
        const val KEY_URI = "uri"
        const val KEY_ENGINE = "engine_version"
        const val KEY_PACK_HASH = "pack_hash"
        const val KEY_ERROR = "error"
        const val KEY_FRAME = "frame"
        const val KEY_GAMUT = "gamut"
        const val KEY_KEEP_DNG = "keep_dng"
        const val KEY_BIAS = "applied_bias"
        const val KEY_FILM_EV = "film_ev"
        const val KEY_SCENE_EV = "scene_ev"
        const val KEY_ROTATION_CW = "rotation_cw"
        const val KEY_EXPORT_DNG = "export_dng"
        const val KEY_EXPORT_DEBUG_BUNDLE = "export_debug_bundle"
        const val KEY_REDEVELOP = "is_redevelop"
        const val KEY_HALATION = "halation_scale"
        const val KEY_GRAIN = "grain_scale"
        const val KEY_BLOOM = "bloom_scale"
        const val KEY_CA = "ca_scale"
        const val KEY_PRINT_EXP_EV = "print_exp_ev"
        const val KEY_AUTO_PRINT = "auto_print"
        const val KEY_SCATTER = "scatter_scale"
        const val KEY_HALATION_SIZE = "halation_size"
        const val KEY_BOOST = "boost_scale"
        const val KEY_GRAIN_SIZE = "grain_size"
        const val KEY_DIR_AMOUNT = "dir_amount"
        const val KEY_DIR_SPREAD = "dir_spread"
        const val KEY_UNSHARP = "unsharp_scale"
        const val KEY_BW_CORRECTION = "bw_correction"
        const val KEY_PRINT_GAMMA = "print_gamma"
        const val KEY_PRINT_GAMMA_R = "print_gamma_r"
        const val KEY_PRINT_GAMMA_G = "print_gamma_g"
        const val KEY_PRINT_GAMMA_B = "print_gamma_b"
        const val KEY_LENS_BLUR = "lens_blur_um"
        const val KEY_SCANNER_BLUR = "scanner_blur_um"
    const val KEY_SCANNER_WHITE_CORR = "scannerWhiteCorrection"
    const val KEY_SCANNER_BLACK_CORR = "scannerBlackCorrection"
    const val KEY_SCANNER_WHITE_LEVEL = "scannerWhiteLevel"
    const val KEY_SCANNER_BLACK_LEVEL = "scannerBlackLevel"
    const val KEY_DENSITY_CURVE_GAMMA = "densityCurveGamma"
    const val KEY_GLARE_PERCENT = "glarePercent"
    const val KEY_GLARE_ROUGHNESS = "glareRoughness"
    const val KEY_GLARE_BLUR = "glareBlur"
        const val KEY_VIEW_GLARE = "view_glare"
        const val KEY_PREFLASH = "preflash_exposure"
        const val KEY_PREFLASH_M = "preflash_m"
        const val KEY_PREFLASH_Y = "preflash_y"
        const val KEY_FILT_M = "filtration_m"
        const val KEY_FILT_Y = "filtration_y"
        const val KEY_DIFFUSION_STRENGTH = "diffusion_strength"
        const val KEY_DIFFUSION_FAMILY = "diffusion_family"
        const val KEY_DIFFUSION_SIZE = "diffusion_size"
        const val KEY_DIFFUSION_WARMTH = "diffusion_warmth"
        const val KEY_STAR_FILTER_TYPE = "star_filter_type"
        const val KEY_ENGINE_MODE = "engine_mode"
        const val KEY_DR_MODE = "dr_mode"
        const val KEY_DR_GAIN = "dr_gain_ev"
        const val KEY_WB_R = "wb_shift_r"
        const val KEY_WB_B = "wb_shift_b"
        const val KEY_CLARITY_STEPS = "clarity_steps"
        const val KEY_SPEKTRA_OVERRIDES = "spektra_overrides"
        const val KEY_PAPER_PROFILE = "paper_profile"
        const val KEY_TARGET_URI = "target_uri"
        const val KEY_PROGRESS_URI = "progress_uri"
        const val KEY_JOB_KEY = "job_key"
        const val KEY_EXPORT_INFO = "export_info"
        const val NOTIFICATION_ID = 1001
        /** Legacy name kept for compatibility; jobs are no longer a chained unique-work. */
        const val UNIQUE_NAME = "develop-serial"
        const val TAG = "develop"
        const val TAG_REDEVELOP = "redevelop"
        /** Marks a re-develop that inserts a new photo (targetUri == null) instead of replacing one. */
        const val TAG_NEW_PHOTO = "newphoto"
        /** WorkInfo tag prefix carrying the re-develop progress/target photo URI. */
        const val TAG_TARGET_PREFIX = "target:"

        fun frameTag(frame: Int): String = "frame:$frame"

        /** Re-develop progress/target photo URI encoded in [TAG_TARGET_PREFIX], or null. */
        fun targetOf(info: androidx.work.WorkInfo): String? =
            info.tags.firstOrNull { it.startsWith(TAG_TARGET_PREFIX) }
                ?.removePrefix(TAG_TARGET_PREFIX)
                ?.takeIf { it.isNotEmpty() }

        /** True for Viewer re-develops that produce a new photo (save-as-new). */
        fun isNewPhoto(info: androidx.work.WorkInfo): Boolean =
            info.tags.contains(TAG_NEW_PHOTO)

        /** Frame number encoded by [frameTag], or null for jobs enqueued without one. */
        fun frameOf(info: androidx.work.WorkInfo): Int? =
            info.tags.firstOrNull { it.startsWith("frame:") }
                ?.removePrefix("frame:")
                ?.toIntOrNull()

        fun enqueue(context: Context, dng: File, film: Film, frame: Int, gamut: Int, keepDng: Boolean, queueCount: Int = 1, appliedBiasEv: Float = Exposure.AE_BIAS_EV, exportDng: Boolean = false, exportDebugBundle: Boolean = false, filmEv: Float = 0f, rotationCw: Int = -1, isRedevelop: Boolean = false, sceneEv: Float = 0f, halationScale: Float = -1f, grainScale: Float = -1f, bloomScale: Float = -1f, caScale: Float = 0f, printExposureCompensationEv: Float = 0f, autoPrintExposure: Boolean = true, scatterScale: Float = -1f, halationSize: Float = 1f, boostScale: Float = 1f, grainSize: Float = -1f, dirAmount: Float = 1f, dirSpread: Float = 1f, unsharpScale: Float = 1f, bwCorrection: Boolean = true, printGamma: Float = -1f, printGammaR: Float = -1f, printGammaG: Float = -1f, printGammaB: Float = -1f, lensBlurUm: Float = 0f, scannerBlurUm: Float = -1f, scannerWhiteCorrection: Boolean = false, scannerBlackCorrection: Boolean = false, scannerWhiteLevel: Float = 0.98f, scannerBlackLevel: Float = 0.01f, densityCurveGamma: Float = 1f, glarePercent: Float = 0.03f, glareRoughness: Float = 0.7f, glareBlur: Float = 0.5f, viewGlare: Float = -1f, preflashExposure: Float = 0f, preflashM: Float = 0f, preflashY: Float = 0f, filtrationM: Float = 0f, filtrationY: Float = 0f, diffusionStrength: Float = 0f, diffusionFamily: Int = 0, diffusionSize: Float = 1f, diffusionWarmth: Float = 0f, starFilterType: Int = DEFAULT_STAR_FILTER_TYPE, paperProfileId: String = "", targetUri: String? = null, engineMode: Int = 0, drMode: Int = 0, drGainEv: Float = 0f, wbShiftR: Float = 1f, wbShiftB: Float = 1f, claritySteps: Float = 0f, spektraOverrides: String = "", progressUri: String? = null) {
            // Per-film halation default; sentinel -1 = film default, resolved
            // mode-aware (post-beta.83 local): Physics uses
            // film.halationScaleDefault (Gold 200 = 3.0, owner autoshot
            // directive); Digital uses film.digitalHalationScaleEff
            // (Gold 200 = 2.0, bastibe cores 0 per T5). Explicit values pass through.
            val simModeEff = engineMode == 1
            val halationScaleEff = if (halationScale >= 0f) halationScale
                else if (simModeEff) film.digitalHalationScaleEff
                else film.halationScaleDefault
            val grainScaleEff = if (grainScale < 0f) {
                when {
                    simModeEff -> com.filmcamera.domain.DigitalSimDefaults.forFilm(film).grainScale
                    engineMode == 2 -> (film.grainScaleDefault * 2.0f).coerceAtMost(3f) // Mode C scanner: coarse grain (absolute 2.0 for Gold after grainScaleDefault 0.5->1.0)
                    else -> film.grainScaleDefault
                }
            } else grainScale
            val grainSizeEff = if (grainSize < 0f) {
                when {
                    simModeEff -> com.filmcamera.domain.DigitalSimDefaults.forFilm(film).grainSize
                    engineMode == 2 -> (film.grainSizeDefault * 2.8f).coerceAtMost(3f) // Mode C scanner absolute size 2.8
                    else -> film.grainSizeDefault
                }
            } else grainSize
            // Scanner blur sentinel: -1 = mode default (A/C: 6um conservative MTF, B: 0 digital-sharp).
            val scannerBlurEff = if (scannerBlurUm < 0f) (if (simModeEff) 0f else 6f) else scannerBlurUm
            // Bloom sentinel (test-newscan): -1 = mode default (C: 0.8 scanner bloom, else 0). Explicit passes through.
            val bloomScaleEff = if (bloomScale >= 0f) bloomScale else if (engineMode == 2) 0.8f else 0f
            val scatterScaleEff = if (scatterScale < 0f) film.scatterScaleDefault else scatterScale
            val printGammaEff = if (printGamma < 0f) film.printGammaDefault else printGamma
            // Veil sentinel: Path N reference veil; Digital has no analog veil.
            val viewGlareEff = if (viewGlare >= 0f) viewGlare else if (simModeEff) 0f else DEFAULT_VIEW_GLARE
            val printGammaREff = if (printGammaR < 0f) film.printGammaRDefault else printGammaR
            val printGammaGEff = if (printGammaG < 0f) film.printGammaGDefault else printGammaG
            val printGammaBEff = if (printGammaB < 0f) film.printGammaBDefault else printGammaB
            val jobKey = "${dng.absolutePath}|$frame|${System.nanoTime()}"
            val data = workDataOf(
                KEY_DNG_PATH to dng.absolutePath,
                KEY_FILM_PROFILE to film.profileId,
                KEY_QUEUE_COUNT to queueCount,
                KEY_FRAME to frame,
                KEY_GAMUT to gamut,
                KEY_KEEP_DNG to keepDng,
                KEY_BIAS to appliedBiasEv,
                KEY_EXPORT_DNG to exportDng,
                KEY_EXPORT_DEBUG_BUNDLE to exportDebugBundle,
                KEY_FILM_EV to filmEv,
                KEY_SCENE_EV to sceneEv,
                KEY_ROTATION_CW to rotationCw,
                KEY_REDEVELOP to isRedevelop,
                KEY_HALATION to halationScaleEff,
                KEY_GRAIN to grainScaleEff,
                KEY_BLOOM to bloomScaleEff,
                KEY_CA to caScale,
                KEY_PRINT_EXP_EV to printExposureCompensationEv,
                KEY_AUTO_PRINT to autoPrintExposure,
                KEY_SCATTER to scatterScaleEff,
                KEY_HALATION_SIZE to halationSize,
                KEY_BOOST to boostScale,
                KEY_GRAIN_SIZE to grainSizeEff,
                KEY_DIR_AMOUNT to dirAmount,
                KEY_DIR_SPREAD to dirSpread,
                KEY_UNSHARP to unsharpScale,
                KEY_BW_CORRECTION to bwCorrection,
                KEY_PRINT_GAMMA to printGammaEff,
                KEY_PRINT_GAMMA_R to printGammaREff,
                KEY_PRINT_GAMMA_G to printGammaGEff,
                KEY_PRINT_GAMMA_B to printGammaBEff,
                KEY_LENS_BLUR to lensBlurUm,
                KEY_SCANNER_BLUR to scannerBlurEff,
                KEY_SCANNER_WHITE_CORR to scannerWhiteCorrection,
                KEY_SCANNER_BLACK_CORR to scannerBlackCorrection,
                KEY_SCANNER_WHITE_LEVEL to scannerWhiteLevel,
                KEY_SCANNER_BLACK_LEVEL to scannerBlackLevel,
                KEY_DENSITY_CURVE_GAMMA to densityCurveGamma,
                KEY_GLARE_PERCENT to glarePercent,
                KEY_GLARE_ROUGHNESS to glareRoughness,
                KEY_GLARE_BLUR to glareBlur,
                KEY_ENGINE_MODE to engineMode.coerceIn(0, com.filmcamera.engine.EngineMode.entries.lastIndex),
                KEY_DR_MODE to drMode,
                KEY_DR_GAIN to drGainEv,
                KEY_WB_R to wbShiftR,
                KEY_WB_B to wbShiftB,
                KEY_CLARITY_STEPS to claritySteps,
                KEY_SPEKTRA_OVERRIDES to spektraOverrides,
                KEY_VIEW_GLARE to viewGlareEff,
                KEY_PREFLASH to preflashExposure,
                KEY_PREFLASH_M to preflashM,
                KEY_PREFLASH_Y to preflashY,
                KEY_FILT_M to filtrationM,
                KEY_FILT_Y to filtrationY,
                KEY_DIFFUSION_STRENGTH to diffusionStrength,
                KEY_DIFFUSION_FAMILY to diffusionFamily,
                KEY_DIFFUSION_SIZE to diffusionSize,
                KEY_DIFFUSION_WARMTH to diffusionWarmth,
                KEY_STAR_FILTER_TYPE to starFilterType.coerceIn(0, 3),
                KEY_PAPER_PROFILE to paperProfileId,
                KEY_TARGET_URI to (targetUri ?: ""),
                KEY_PROGRESS_URI to (progressUri ?: ""),
                KEY_JOB_KEY to jobKey,
            )
            val req = OneTimeWorkRequestBuilder<DevelopWorker>()
                .setInputData(data)
                .addTag(TAG)
                // WorkInfo does not expose inputData; the frame tag lets the UI order
                // pending tiles by shot order and label each loading thumbnail.
                .addTag(frameTag(frame))
                .apply {
                    if (isRedevelop) addTag(TAG_REDEVELOP)
                    // New-photo re-develops still carry the source URI as their
                    // progress key, so tag them explicitly; Roll shows a pending
                    // tile for these instead of suppressing them like in-place jobs.
                    if (isRedevelop && targetUri == null) addTag(TAG_NEW_PHOTO)
                    val trackedUri = progressUri?.takeIf { it.isNotBlank() } ?: targetUri
                    if (isRedevelop && !trackedUri.isNullOrBlank()) addTag(TAG_TARGET_PREFIX + trackedUri)
                }
                .build()
            // Independent request (NOT a unique-work chain): execution is serialised by
            // serialGate in the worker, so one failure cannot cascade-cancel the queue.
            // Deliberately NOT expedited: expedited jobs are promoted via
            // getForegroundInfo() BEFORE doWork runs, and a failure there (FGS type/
            // quota/start restrictions) kills the job before any of our code can
            // record it — develop silently vanished on device. Plain enqueue +
            // best-effort setForegroundAsync inside doWork (caught) is the safe path.
            val op = WorkManager.getInstance(context).enqueue(req)
            op.result.addListener(
                {
                    runCatching { op.result.get() }.onFailure { e ->
                        Log.e(LOG_TAG, "develop enqueue failed", e)
                        runCatching {
                            android.widget.Toast.makeText(
                                context, "Develop failed to start: ${e.message}", android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                },
                androidx.core.content.ContextCompat.getMainExecutor(context),
            )
        }
    }
}

/** Low-importance notification while developing in background (§11.5). */
object DevelopNotification {
    fun build(context: Context, count: Int): android.app.Notification {
        val channelId = "develop"
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(
                android.app.NotificationChannel(channelId, "Developing photos", android.app.NotificationManager.IMPORTANCE_LOW)
            )
        }
        return androidx.core.app.NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setContentTitle(context.getString(com.filmcamera.R.string.developing_count, count))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}
