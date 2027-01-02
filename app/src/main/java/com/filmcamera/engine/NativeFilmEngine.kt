package com.filmcamera.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Native (C++ CPU/NEON) FilmEngine — see cpp/engine.cpp for the chain.
 * Packs (baked tables, spec §8.2) ship in APK assets and are copied to
 * app-private storage on first use per film. Missing pack ⇒
 * EngineNotBakedException (honest failure, DNG preserved, §11.5).
 */
class NativeFilmEngine(private val appContext: Context) : FilmEngine {

    companion object {
        /** Native develops are memory-heavy; serialize worker, preview and neutral
         * renders across engine instances so closing the sheet cannot overlap jobs. */
        private val nativeGate = Mutex()
    }

    override val engineVersion: String = "native-0.2.0"
    override val dataPackHash: String = "see-pack-sha256"

    private val _progress = MutableStateFlow(0f)
    val progress: StateFlow<Float> = _progress.asStateFlow()

    /** JNI callback target (called from native thread at real stage completions). */
    fun onNativeProgress(p: Float) { _progress.value = p }

    private val loaded: Boolean = runCatching {
        System.loadLibrary("filmcamera_engine")
        true
    }.getOrDefault(false)

    private external fun nativeDevelop(
        dngPath: String,
        outputPath: String,
        profileId: String,
        paperProfileId: String?,
        filmEv: Float,
        appliedAeBiasEv: Float,
        kDevice: Float,
        gamut: Int,
        assetsDir: String,
        rotationDegrees: Int,
        sceneEv: Float,
        halationScale: Float,
        grainScale: Float,
        bloomScale: Float,
        caScale: Float,
        autoPrintExposure: Boolean,
        printExposureCompensationEv: Float,
        scatterScale: Float,
        halationSize: Float,
        boostScale: Float,
        grainSize: Float,
        dirAmount: Float,
        dirSpread: Float,
        unsharpScale: Float,
        bwCorrection: Boolean,
        printGamma: Float,
        printGammaR: Float,
        printGammaG: Float,
        printGammaB: Float,
        lensBlurUm: Float,
        scannerBlurUm: Float,
        scannerWhiteCorrection: Boolean = false,
        scannerBlackCorrection: Boolean = false,
        scannerWhiteLevel: Float = 0.98f,
        scannerBlackLevel: Float = 0.01f,
        densityCurveGamma: Float = 1.0f,
        glarePercent: Float = 0.03f,
        glareRoughness: Float = 0.7f,
        glareBlur: Float = 0.5f,
        viewGlare: Float,
        preflashExposure: Float,
        preflashM: Float,
        preflashY: Float,
        filtrationM: Float,
        filtrationY: Float,
        diffusionStrength: Float,
        diffusionFamily: Int,
        diffusionSize: Float,
        diffusionWarmth: Float,
        starFilterType: Int,
        engineMode: Int,
        drMode: Int,
        drGainEv: Float,
        wbShiftR: Float,
        wbShiftB: Float,
        claritySteps: Float,
        spektraOverrides: String,
        resolutionScale: Float,
    ): Int

    private fun ensurePack(profileId: String, mode: EngineMode = EngineMode.SPEKTRAFILM): File? {
        val root = if (mode == EngineMode.DIGITAL_SIM) "packs_sim" else "packs"
        val dest = File(appContext.filesDir, "$root/$profileId")
        val marker = File(dest, "pack.sha256")
        // Compare against asset marker; recopy when missing or changed.
        val assetHash = runCatching {
            appContext.assets.open("$root/$profileId/pack.sha256").bufferedReader().use { it.readText().trim() }
        }.getOrNull() ?: return null
        val required = if (mode == EngineMode.DIGITAL_SIM) listOf(
            "sim_lut.f16", "sim.bin", "pack.sha256", "scalars.json", "PROVENANCE.txt",
        ) else listOf(
            "pack.bin", "pack.sha256", "lut_a.f16", "film_curves.f32",
            "film_curves0.f32", "film_layers.f32", "scalars.json", "wires.json",
            "spectral.bin", "defaults.kv",
        )
        val complete = required.all { f -> File(dest, f).let { it.exists() && it.length() > 0L } }
        val localHash = if (marker.exists()) runCatching { marker.readText().trim() }.getOrNull() else null
        if (localHash == assetHash && complete) return dest
        val names = appContext.assets.list("$root/$profileId") ?: return null
        if (names.isEmpty()) return null
        // Atomic replace: copy beside the destination (marker LAST), then rename over
        // it. A kill mid-copy can no longer leave a hash-matching partial pack behind.
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, "$profileId.new")
        tmp.deleteRecursively()
        tmp.mkdirs()
        val ordered = names.filter { it != "pack.sha256" } + "pack.sha256"
        for (name in ordered) {
            appContext.assets.open("$root/$profileId/$name").use { input ->
                File(tmp, name).outputStream().use { input.copyTo(it) }
            }
        }
        if (dest.exists()) dest.deleteRecursively()
        if (!tmp.renameTo(dest)) {
            // Cross-device rename shouldn't happen (same parent); fall back to a plain copy.
            dest.mkdirs()
            tmp.listFiles()?.forEach { f -> f.copyTo(File(dest, f.name), overwrite = true) }
            tmp.deleteRecursively()
        }
        return dest
    }

    /** Copy the shared Spektrafilm spectral core to app-private storage when
     *  missing or its SHA-256 differs from the bundled pinned core. */
    private fun ensureSpektraCore() {
        val destDir = File(appContext.filesDir, "spektra")
        val coreAsset = "spektra/spectral_core.bin"
        val expectedHash = try {
            appContext.assets.open(coreAsset).use { SpektraCoreCache.sha256(it) }
        } catch (error: IOException) {
            throw IllegalStateException("pinned Spektra core asset unavailable: $coreAsset", error)
        }
        val core = File(destDir, "spectral_core.bin")
        if (!SpektraCoreCache.matches(core, expectedHash)) {
            try {
                SpektraCoreCache.copyVerified(appContext.assets.open(coreAsset), core, expectedHash)
            } catch (error: IOException) {
                throw IllegalStateException("cannot restore pinned Spektra core from $coreAsset", error)
            }
        }

        val manifest = File(destDir, "develop_manifest.json")
        val manifestAsset = "spektra/develop_manifest.json"
        val manifestSize = runCatching {
            appContext.assets.open(manifestAsset).use { it.available().toLong() }
        }.getOrNull() ?: return
        if (!manifest.isFile || manifest.length() != manifestSize) {
            runCatching {
                appContext.assets.open(manifestAsset).use { input ->
                    val temporary = File(destDir, "${manifest.name}.new")
                    temporary.outputStream().use { input.copyTo(it) }
                    if (manifest.exists()) manifest.delete()
                    temporary.renameTo(manifest)
                }
            }
        }
    }

    fun packHashFor(profileId: String, mode: EngineMode = EngineMode.SPEKTRAFILM): String = runCatching {
        val root = if (mode == EngineMode.DIGITAL_SIM) "packs_sim" else "packs"
        appContext.assets.open("$root/$profileId/pack.sha256").bufferedReader().readText().trim()
    }.getOrDefault("unbaked")

    override suspend fun develop(request: DevelopRequest, onProgress: suspend (Float) -> Unit): DevelopResult {
        if (!loaded) throw IllegalStateException("native engine library not loaded")
        fun fin(v: Float, fallback: Float) = if (v.isFinite()) v else fallback
        fun gam(v: Float) = fin(v, 1f).takeIf { it > 0f }?.coerceIn(0.2f, 3f) ?: 1f
        // Pack dir encodes film+paper (alt-paper packs are "<film>__<paper>").
        // Digital Sim (beta.61) ignores the paper override: sim packs are per-film only.
        val simMode = request.params.engineMode == EngineMode.DIGITAL_SIM
        val packId = if (simMode) request.params.film.profileId else request.params.paperProfileIdOverride
            ?.takeIf { it.isNotBlank() && it != request.params.film.paperProfileId }
            ?.let { "${request.params.film.profileId}__$it" }
            ?: request.params.film.profileId
        _progress.value = 0f
        val t0 = System.nanoTime()
        val rc = nativeGate.withLock {
            ensurePack(packId, request.params.engineMode)
                ?: throw EngineNotBakedException("no baked tables for $packId — run bake (see CI)")
            if (!simMode) ensureSpektraCore()
            withContext(Dispatchers.Default) {
            nativeDevelop(
                request.dngFile.absolutePath,
                request.outputFile.absolutePath,
                packId,
                request.params.film.paperProfileId,
                fin(request.params.filmEv, 0f),
                fin(request.appliedAeBiasEv, com.filmcamera.domain.Exposure.AE_BIAS_EV),
                fin(request.kDevice, 1f).takeIf { it > 0f } ?: 1f,
                if (request.params.gamut == OutputGamut.SRGB) 0 else 1,
                appContext.filesDir.absolutePath,
                request.params.rotationDegrees,
                fin(request.sceneEvCompensationEv, 0f).coerceIn(-8f, 8f),
                fin(request.params.halationScale, 1f).coerceIn(0f, 4f),
                fin(request.params.grainScale, 1f).coerceIn(0f, 4f),
                fin(request.params.bloomScale, 0f).coerceIn(0f, 4f),
                fin(request.params.caScale, 0f).coerceIn(0f, 4f),
                request.params.autoPrintExposure,
                fin(request.params.printExposureCompensationEv, 0f).coerceIn(-4f, 4f),
                fin(request.params.scatterScale, 1f).coerceIn(0f, 4f),
                fin(request.params.halationSize, 1f).coerceIn(0.05f, 4f),
                fin(request.params.boostScale, 1f).coerceIn(0f, 4f),
                fin(request.params.grainSize, 1f).coerceIn(0.05f, 4f),
                fin(request.params.dirAmount, 1f).coerceIn(0f, 1f),
                fin(request.params.dirSpread, 1f).coerceIn(0.05f, 4f),
                fin(request.params.unsharpScale, 1f).coerceIn(0f, 4f),
                request.params.bwCorrection,
                gam(request.params.printGamma),
                gam(request.params.printGammaR),
                gam(request.params.printGammaG),
                gam(request.params.printGammaB),
                fin(request.params.lensBlurUm, 0f).coerceIn(0f, 100f),
                fin(request.params.scannerBlurUm, 6f).coerceIn(0f, 100f),
                request.params.scannerWhiteCorrection,
                request.params.scannerBlackCorrection,
                fin(request.params.scannerWhiteLevel, 0.98f).coerceIn(0.5f, 1f),
                fin(request.params.scannerBlackLevel, 0.01f).coerceIn(0f, 0.5f),
                fin(request.params.densityCurveGamma, 1f).coerceIn(0.1f, 4f),
                fin(request.params.glarePercent, 0.03f).coerceIn(0f, 1f),
                fin(request.params.glareRoughness, 0.7f).coerceIn(0f, 2f),
                fin(request.params.glareBlur, 0.5f).coerceIn(0f, 4f),
                fin(request.params.viewGlare, DEFAULT_VIEW_GLARE).coerceIn(0f, 0.5f),
                fin(request.params.preflashExposure, 0f).coerceIn(0f, 2f),
                fin(request.params.preflashM, 0f).coerceIn(-200f, 200f),
                fin(request.params.preflashY, 0f).coerceIn(-200f, 200f),
                fin(request.params.filtrationM, 0f).coerceIn(-200f, 200f),
                fin(request.params.filtrationY, 0f).coerceIn(-200f, 200f),
                fin(request.params.diffusionStrength, 0f).coerceIn(0f, 1f),
                request.params.diffusionFamily.coerceIn(0, 3),
                fin(request.params.diffusionSize, 1f).coerceIn(0.1f, 4f),
                fin(request.params.diffusionWarmth, 0f).coerceIn(-1.5f, 1.5f),
                request.params.starFilterType.coerceIn(0, 3),
                request.params.engineMode.ordinal,
                request.params.drMode,
                fin(request.params.drGainEv, 0f).coerceIn(0f, 2f),
                fin(request.params.wbShiftR, 1f).coerceIn(0.25f, 4f),
                fin(request.params.wbShiftB, 1f).coerceIn(0.25f, 4f),
                fin(request.params.claritySteps, 0f).coerceIn(-5f, 5f),
                request.params.spektraOverrides,
                fin(request.params.resolutionScale, 1f).coerceIn(0.1f, 1f),
            )
            }
        }
        if (rc == -1) throw EngineNotBakedException("pack missing/corrupt for $packId (rc=$rc)")
        if (rc != 0) throw IllegalStateException(
            if (rc == -4) "Unsupported DNG variant (rc=-4): engine supports uncompressed/Deflate 8/16-bit DNG only ($packId)"
            else "native develop rc=$rc ($packId)"
        )
        onProgress(1f)
        return DevelopResult(
            uriString = request.outputFile.absolutePath, // temp RGB file; worker saves to MediaStore
            engineVersion = engineVersion,
            dataPackHash = packHashFor(packId, request.params.engineMode),
            elapsedMs = (System.nanoTime() - t0) / 1_000_000,
        )
    }

    /** Neutral (no-film) render for Viewer Compare (§11.4 S4): plain develop of the same DNG. */
    suspend fun developNeutral(dngFile: File, outFile: File, gamut: OutputGamut, appliedAeBiasEv: Float, rotationDegrees: Int = -1): Boolean {
        if (!loaded) return false
        val rc = try {
            nativeGate.withLock {
            withContext(Dispatchers.Default) {
            nativeDevelop(
                dngFile.absolutePath, outFile.absolutePath, "__neutral__", null,
                0f, if (appliedAeBiasEv.isFinite()) appliedAeBiasEv else com.filmcamera.domain.Exposure.AE_BIAS_EV, 1.0f,
                if (gamut == OutputGamut.SRGB) 0 else 1,
                appContext.filesDir.absolutePath, rotationDegrees, 0f, 1f, 1f, 0f, 0f, true, 0f,
                1f, 1f, 1f, 1f, 1f, 1f, 1f, true,
                1f, 1f, 1f, 1f, 0f, 0f, false, false, 0.98f, 0.01f, 1f, 0.03f, 0.7f, 0.5f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0, 1f, 0f,
                STAR_FILTER_OFF,
                EngineMode.SPEKTRAFILM.ordinal,
                0, 0f, 1f, 1f, 0f, "", 1.0f,
            )
            }
            }
        } catch (e: Throwable) {
            // LinkageError etc. must degrade to "no neutral" — never crash the Viewer.
            android.util.Log.w("NativeFilmEngine", "neutral develop unavailable", e)
            return false
        }
        return rc == 0 && outFile.exists()
    }
}
