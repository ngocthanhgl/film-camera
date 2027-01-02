import com.filmcamera.domain.AppVersion
import com.filmcamera.domain.CameraUiState
import com.filmcamera.domain.DevelopJob
import com.filmcamera.domain.DevelopJobState
import com.filmcamera.domain.DevelopTransitions
import com.filmcamera.domain.Exposure
import com.filmcamera.domain.Film
import com.filmcamera.domain.FilmPath
import com.filmcamera.domain.FrameFit
import com.filmcamera.domain.JpegIcc
import com.filmcamera.domain.Stage
import com.filmcamera.domain.stageLabel
import com.filmcamera.engine.SpektraCoreCache
import com.filmcamera.ui.viewer.ControlHelp
import com.filmcamera.ui.viewer.SpektraLayout
import com.filmcamera.ui.viewer.contrastRatioArgb
import com.filmcamera.ui.viewer.readableAccentArgb
import com.filmcamera.ui.viewer.relativeLuminanceArgb
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.system.exitProcess

/**
 * JVM tests for the pure-Kotlin core (spec §11.4 frame-fit, §11.5 labels,
 * §11.6 state model, §6.3/§7.9 exposure, §9 stocks). Run via
 * tools/run_core_tests.sh. Exit code 0 = all pass.
 */
private var failures = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS $name") else { println("FAIL $name $detail"); failures++ }
}

private fun approx(a: Float, b: Float, eps: Float = 1e-4f) = abs(a - b) <= eps

fun main() {
    // --- Shared Spektrafilm asset cache integrity ---
    val cacheDir = Files.createTempDirectory("spektra-core-test").toFile()
    try {
        val sourceBytes = "pinned core content".toByteArray()
        val cachedCore = File(cacheDir, "spectral_core.bin")
        cachedCore.writeBytes("corrupt core bytes!".toByteArray())
        val expectedHash = ByteArrayInputStream(sourceBytes).use(SpektraCoreCache::sha256)
        check("same-size core corruption detected", cachedCore.length() == sourceBytes.size.toLong() &&
            !SpektraCoreCache.matches(cachedCore, expectedHash))
        SpektraCoreCache.copyVerified(ByteArrayInputStream(sourceBytes), cachedCore, expectedHash)
        check("mismatched core cache restored", cachedCore.readBytes().contentEquals(sourceBytes) &&
            SpektraCoreCache.matches(cachedCore, expectedHash))
        val failedCopy = runCatching {
            SpektraCoreCache.copyVerified(ByteArrayInputStream(sourceBytes), cachedCore, "0".repeat(64))
        }.exceptionOrNull()
        check("bad core source hash fails clearly", failedCopy?.message.orEmpty().contains("SHA-256 mismatch") &&
            SpektraCoreCache.matches(cachedCore, expectedHash))
    } finally {
        cacheDir.deleteRecursively()
    }

    // --- §11.9: frame equals developed crop on three aspect ratios ---
    // Tall phone: width-bound. screen 1080x2400, bottom 200dp@2.625 ≈ 525px.
    val tall = FrameFit.frameSizeForScreen(1080f, 2400f, bottomAreaPx = 525f)
    check("frame tall width-bound", approx(tall.width, 1080f) && approx(tall.height, 1620f), "$tall")
    check("frame tall aspect 2:3", approx(tall.aspect, 2f / 3f))
    // Short phone: height-bound (narrower, side bars).
    val short = FrameFit.frameSizeForScreen(1080f, 1600f, bottomAreaPx = 525f)
    check("frame short height-bound", approx(short.height, 1075f) && short.width < 1080f, "$short")
    check("frame short aspect 2:3", approx(short.aspect, 2f / 3f))
    // Direct avail-height API.
    val direct = FrameFit.frameSize(900f, 2000f)
    check("frame direct", approx(direct.height, 1350f) && approx(direct.width, 900f), "$direct")
    check("bottom area constant", FrameFit.BOTTOM_AREA_DP == FrameFit.CAROUSEL_DP + FrameFit.SHUTTER_ROW_DP + FrameFit.PADDING_DP)

    // --- §9 stocks: all 20 pinned-reference films + 4 Digital-only recipes ---
    check("full Spektrafilm lineup", Film.visibleFilms(false).size == 20 && Film.entries.count { it.simOnly } == 4, "${Film.entries}")
    check("ektar profile id", Film.EKTAR_100.profileId == "kodak_ektar_100" && Film.EKTAR_100.paperProfileId == "kodak_portra_endura")
    check("portra800 profile id", Film.PORTRA_800.profileId == "kodak_portra_800" && Film.PORTRA_800.iso == 800)
    check("portra800 push profiles", Film.PORTRA_800_PUSH1.profileId == "kodak_portra_800_push1" &&
        Film.PORTRA_800_PUSH2.profileId == "kodak_portra_800_push2" &&
        Film.PORTRA_800_PUSH1.paperProfileId == "kodak_portra_endura" &&
        Film.PORTRA_800_PUSH2.paperProfileId == "kodak_portra_endura")
    check("gold reference paper + defaults", Film.GOLD_200.paperProfileId == "kodak_portra_endura" &&
        Film.GOLD_200.altPaperProfileId == "kodak_endura_premier" &&
        Film.GOLD_200.halationScaleDefault == 1.0f && Film.GOLD_200.grainScaleDefault == 1.0f &&
        Film.GOLD_200.scatterScaleDefault == 1.0f)
    check("pro400h profile id", Film.PRO_400H.profileId == "fujifilm_pro_400h" && Film.PRO_400H.paperProfileId == "fujifilm_crystal_archive_typeii")
    check("velvia is positive, no paper", Film.VELVIA_100.path == FilmPath.POSITIVE_SCAN && Film.VELVIA_100.paperProfileId == null)
    check("kodachrome is positive, no paper", Film.KODACHROME_64.path == FilmPath.POSITIVE_SCAN && Film.KODACHROME_64.iso == 64)
    check("chrome is positive, no paper", Film.CLASSIC_CHROME.path == FilmPath.POSITIVE_SCAN && Film.CLASSIC_CHROME.paperProfileId == null)
    // Added round: each stock's pipeline is its profile's target_print (pin-verified).
    // Wrong paper/path here = wrong output, so the mapping is pinned by tests.
    check("portra160 profile/paper", Film.PORTRA_160.profileId == "kodak_portra_160" && Film.PORTRA_160.iso == 160 && Film.PORTRA_160.paperProfileId == "kodak_portra_endura" && Film.PORTRA_160.path == FilmPath.NEGATIVE_PRINT)
    check("xtra400 profile/paper", Film.XTRA_400.profileId == "fujifilm_xtra_400" && Film.XTRA_400.iso == 400 && Film.XTRA_400.paperProfileId == "fujifilm_crystal_archive_typeii" && Film.XTRA_400.path == FilmPath.NEGATIVE_PRINT)
    check("ultramax400 profile/paper", Film.ULTRAMAX_400.profileId == "kodak_ultramax_400" && Film.ULTRAMAX_400.iso == 400 && Film.ULTRAMAX_400.paperProfileId == "kodak_portra_endura" && Film.ULTRAMAX_400.path == FilmPath.NEGATIVE_PRINT)
    check("ektachrome is positive, no paper", Film.EKTACHROME_100.profileId == "kodak_ektachrome_100" && Film.EKTACHROME_100.iso == 100 && Film.EKTACHROME_100.path == FilmPath.POSITIVE_SCAN && Film.EKTACHROME_100.paperProfileId == null)
    check("vision3 50d prints on 2383", Film.VISION3_50D.profileId == "kodak_vision3_50d" && Film.VISION3_50D.iso == 50 && Film.VISION3_50D.paperProfileId == "kodak_2383" && Film.VISION3_50D.path == FilmPath.NEGATIVE_PRINT)
    check("vision3 250d prints on 2383", Film.VISION3_250D.profileId == "kodak_vision3_250d" && Film.VISION3_250D.iso == 250 && Film.VISION3_250D.paperProfileId == "kodak_2383")
    check("vision3 200t prints on 2383", Film.VISION3_200T.profileId == "kodak_vision3_200t" && Film.VISION3_200T.iso == 200 && Film.VISION3_200T.paperProfileId == "kodak_2383")
    check("vision3 500t prints on 2383", Film.VISION3_500T.profileId == "kodak_vision3_500t" && Film.VISION3_500T.iso == 500 && Film.VISION3_500T.paperProfileId == "kodak_2383")
    check("verita200d prints on 2383", Film.VERITA_200D.profileId == "kodak_verita_200d" && Film.VERITA_200D.iso == 200 && Film.VERITA_200D.paperProfileId == "kodak_2383" && Film.VERITA_200D.path == FilmPath.NEGATIVE_PRINT)
    check("negatives have papers", listOf(Film.PORTRA_400, Film.GOLD_200, Film.FUJI_C200).all { it.paperProfileId != null })
    check("portra profile id", Film.PORTRA_400.profileId == "kodak_portra_400")
    check("gold profile id", Film.GOLD_200.profileId == "kodak_gold_200")
    check("c200 profile id", Film.FUJI_C200.profileId == "fujifilm_c200")
    check("edge print format", Film.PORTRA_400.edgePrint(14) == "PORTRA 400 ▸ 14 ▸ 14A", Film.PORTRA_400.edgePrint(14))
    check("film profile ids unique", Film.entries.map { it.profileId }.distinct().size == Film.entries.size)
    check("film labels unique", Film.entries.map { it.label }.distinct().size == Film.entries.size)
    check("counterpart provia->physics", Film.BASTIBE_PROVIA.counterpartForMode(false) == Film.CLASSIC_CHROME)
    check("counterpart portra400->gold", Film.PORTRA_400.counterpartForMode(true) == Film.GOLD_200)
    check("counterpart classicchrome self", Film.CLASSIC_CHROME.counterpartForMode(true) == Film.CLASSIC_CHROME)
    check("physics lineup excludes simOnly", Film.visibleFilms(false).none { it.simOnly } && Film.visibleFilms(true).all { it.simVerified })
    check("film iso sane", Film.entries.all { it.iso in 1..12800 })
    check("positives have no paper", Film.entries.filter { it.path == FilmPath.POSITIVE_SCAN }.all { it.paperProfileId == null })
    check("negatives all have papers", Film.entries.filter { it.path == FilmPath.NEGATIVE_PRINT && !it.simOnly }.all { !it.paperProfileId.isNullOrBlank() })
    check("physics defaults follow reference multipliers", Film.entries.filter { !it.simOnly }.all {
        it.halationScaleDefault == 1.0f && it.grainScaleDefault == 1.0f && it.grainSizeDefault == 1.0f &&
            it.scatterScaleDefault == 1.0f && it.printGammaDefault == 1.0f &&
            it.printGammaRDefault == 1.0f && it.printGammaGDefault == 1.0f && it.printGammaBDefault == 1.0f
    })

    // --- §6.3/§7.9 exposure ---
    check("ae bias -0.3", Exposure.AE_BIAS_EV == -0.3f)
    check("restore factor 2^0.7 (signed bias -0.7)", approx(Exposure.restoreFactor(-0.7f), 1.624505f, 1e-5f), "${Exposure.restoreFactor(-0.7f)}")
    check("ev clamp", Exposure.clampEvComp(3f) == 2f && Exposure.clampEvComp(-3f) == -2f)
    check("ev clamp NaN -> 0", Exposure.clampEvComp(Float.NaN) == 0f)
    check("ev clamp Inf -> bounds", Exposure.clampEvComp(Float.POSITIVE_INFINITY) == 2f && Exposure.clampEvComp(Float.NEGATIVE_INFINITY) == -2f)
    check("restore factor NaN finite", Exposure.restoreFactor(Float.NaN).isFinite())
    check("normalize nonfinite -> 0", Exposure.normalize(Float.NaN, 0f, 1f) == 0f && Exposure.normalize(1f, 0f, Float.NaN) == 0f)
    check("grey card rejects NaN/tiny", runCatching { Exposure.kDeviceFromGreyCard(Float.NaN) }.isFailure &&
        runCatching { Exposure.kDeviceFromGreyCard(1e-45f) }.isFailure)
    check("sigma rejects negative", runCatching { Exposure.sigmaPx(-1f, 4000) }.isFailure)
    check("grey card norm: 0.18 at K", run {
        val k = Exposure.kDeviceFromGreyCard(0.09f) // measured post-restore grey = 0.09
        approx(Exposure.normalize(0.09f, biasEv = 0f, kDevice = k), 0.18f, 1e-5f)
    })
    check("sigma mm->px (36mm frame)", approx(Exposure.sigmaPx(0.065f, 4000, ), 0.065f * 4000f / 36f, 1e-4f))
    check("pixel size um", approx(Exposure.pixelSizeUm(3600), 10f))

    // --- §11.5 stage labels ---
    check("label printing N", stageLabel(Stage.PRINT_OR_SCAN, FilmPath.NEGATIVE_PRINT) == "Printing")
    check("label scanning P", stageLabel(Stage.PRINT_OR_SCAN, FilmPath.POSITIVE_SCAN) == "Scanning")
    check("label raw/film/save", stageLabel(Stage.RAW, FilmPath.NEGATIVE_PRINT) == "Developing raw" &&
        stageLabel(Stage.FILM, FilmPath.POSITIVE_SCAN) == "Developing film" &&
        stageLabel(Stage.ENCODE, FilmPath.NEGATIVE_PRINT) == "Saving")

    // --- §11.5/§11.6 job state machine ---
    var job = DevelopJob(id = "j1", film = Film.GOLD_200, dngPath = "/tmp/a.dng", frameNumber = 1)
    check("job queued", job.state is DevelopJobState.Queued && DevelopTransitions.isDeveloping(job))
    job = job.copy(state = DevelopTransitions.next(job.state))
    check("queued->RAW", (job.state as DevelopJobState.Running).stage == Stage.RAW)
    job = job.copy(state = DevelopTransitions.progress(job.state as DevelopJobState.Running, 0.5f))
    check("progress stored", ((job.state as DevelopJobState.Running).progress) == 0.5f)
    val backwardsRejected = runCatching {
        DevelopTransitions.progress(job.state as DevelopJobState.Running, 0.4f)
    }.isFailure
    check("progress monotonic (no fake/backwards)", backwardsRejected)
    job = job.copy(state = DevelopTransitions.next(job.state))
    check("RAW->FILM", (job.state as DevelopJobState.Running).stage == Stage.FILM)
    job = job.copy(state = DevelopTransitions.next(job.state))
    check("FILM->PRINT_OR_SCAN", (job.state as DevelopJobState.Running).stage == Stage.PRINT_OR_SCAN)
    job = job.copy(state = DevelopTransitions.next(job.state))
    check("->ENCODE", (job.state as DevelopJobState.Running).stage == Stage.ENCODE)
    job = job.copy(state = DevelopTransitions.complete("content://media/1"))
    check("done terminal", job.state is DevelopJobState.Done && !DevelopTransitions.isDeveloping(job))
    check("done next() rejected", runCatching { DevelopTransitions.next(job.state) }.isFailure)
    val failed = job.copy(state = DevelopTransitions.fail("engine not baked"))
    check("retry requeues", DevelopTransitions.retry(failed).state is DevelopJobState.Queued)
    val failedNoRetry = job.copy(state = DevelopTransitions.fail("corrupt dng", retryable = false))
    check("retry non-retryable rejected", runCatching { DevelopTransitions.retry(failedNoRetry) }.isFailure)
    check("retry queued rejected", runCatching { DevelopTransitions.retry(DevelopJob("x", Film.GOLD_200, "/tmp/a.dng", 1)) }.isFailure)
    check("progress NaN rejected", runCatching {
        DevelopTransitions.progress(DevelopJobState.Running(Stage.RAW, 0f), Float.NaN)
    }.isFailure)

    // --- §11.6 UiState invariants ---
    check("ui defaults", CameraUiState().film == Film.PORTRA_400 && CameraUiState().rawSupported)
    check("ui ev range enforced", runCatching { CameraUiState(evComp = 3f) }.isFailure)
    check("ui zoom range enforced", runCatching { CameraUiState(zoom = 3f) }.isFailure)
    check("ui NaN ev/zoom rejected", runCatching { CameraUiState(evComp = Float.NaN) }.isFailure &&
        runCatching { CameraUiState(zoom = Float.NaN) }.isFailure)
    check("ui boundary values accepted", runCatching { CameraUiState(evComp = 2f, zoom = 2f) }.isSuccess &&
        runCatching { CameraUiState(evComp = -2f, zoom = 1f) }.isSuccess)

    // --- FrameFit full-sensor (the app's actual entry point) + degenerate windows ---
    check("fullsensor portrait width-bound", run {
        val s = FrameFit.frameSizeFullSensor(750f, 2000f, portrait = true)
        approx(s.width, 750f, 1e-3f) && approx(s.height, 1000f, 1e-3f)
    })
    check("fullsensor landscape height-bound", run {
        val s = FrameFit.frameSizeFullSensor(2000f, 300f, portrait = false)
        approx(s.width, 400f, 1e-3f) && approx(s.height, 300f, 1e-3f)
    })
    check("frame degenerate sizes are zero, not throws", run {
        val a = FrameFit.frameSizeFullSensor(750f, 0f, portrait = true)
        val b = FrameFit.frameSize(0f, 100f)
        val c = FrameFit.frameSizeForScreen(750f, 100f, 264f)
        a.width == 0f && b.width == 0f && c.width == 0f && a.aspect == 0f
    })

    // --- Orientation snap (hysteresis, flat keeps previous) ---
    check("snap 10 -> 0", Exposure.snapOrientationDegrees(10, 0) == 0)
    check("snap 50 -> 0 (hysteresis holds)", Exposure.snapOrientationDegrees(50, 0) == 0)
    check("snap 60 -> 90", Exposure.snapOrientationDegrees(60, 0) == 90)
    check("snap flat keeps prev", Exposure.snapOrientationDegrees(-1, 90) == 90)
    check("snap 350 -> 0", Exposure.snapOrientationDegrees(350, 0) == 0)
    check("display rotation cw (sensor+device)", Exposure.displayRotationCw(90, 0) == 90 && Exposure.displayRotationCw(90, 90) == 180 && Exposure.displayRotationCw(90, 270) == 0)
    check("display rotation snaps corrupt inputs", Exposure.displayRotationCw(180, 180) == 0 && Exposure.displayRotationCw(90, -1) == 90)
    check("snap negative keeps snapped prev", Exposure.snapOrientationDegrees(-1, 37) == 0)

    // --- Dual-engine (beta.61): EngineMode defaults + DigitalSimDefaults ---
    check("engineMode default SPEKTRAFILM ordinal 0", com.filmcamera.engine.EngineMode.SPEKTRAFILM.ordinal == 0 &&
        com.filmcamera.engine.EngineMode.DIGITAL_SIM.ordinal == 1)
    check("EngineParams default mode SPEKTRAFILM", com.filmcamera.engine.EngineParams(Film.PORTRA_400).engineMode == com.filmcamera.engine.EngineMode.SPEKTRAFILM)
    check("production develops stay full resolution by default", com.filmcamera.engine.EngineParams(Film.PORTRA_400).resolutionScale == 1.0f)
    check("legacy JSON mode parse falls back SPEKTRAFILM", run {
        // Mirrors Prefs/Worker legacy handling: missing/unknown name parses to SPEKTRAFILM.
        val legacy = runCatching { com.filmcamera.engine.EngineMode.valueOf("") }.getOrDefault(com.filmcamera.engine.EngineMode.SPEKTRAFILM)
        val sim = runCatching { com.filmcamera.engine.EngineMode.valueOf("DIGITAL_SIM") }.getOrDefault(com.filmcamera.engine.EngineMode.SPEKTRAFILM)
        legacy == com.filmcamera.engine.EngineMode.SPEKTRAFILM && sim == com.filmcamera.engine.EngineMode.DIGITAL_SIM
    })
    check("DigitalSimDefaults tuned grain scales", run {
        val chrome = com.filmcamera.domain.DigitalSimDefaults.forFilm(Film.CLASSIC_CHROME)
        val velvia = com.filmcamera.domain.DigitalSimDefaults.forFilm(Film.VELVIA_100)
        val portra = com.filmcamera.domain.DigitalSimDefaults.forFilm(Film.PORTRA_400)
        chrome.grainScale == 0f && velvia.grainScale == 0f && portra.grainScale == 0.55f  // beta.82 T5: bastibe cores default grain OFF
    })
    check("DigitalSimDefaults covers all films in range", Film.entries.all { f ->
        val d = com.filmcamera.domain.DigitalSimDefaults.forFilm(f)
        d.grainScale in 0f..1.0f && d.grainSize in 0.8f..1.2f  // beta.82 T5: 0 allowed (bastibe defaults off)
    })
    // --- Spektrafilm parity defaults/overrides (pure helpers) ---
    check("SpektraDevelop kv parse + diff round-trip", run {
        val defaults = com.filmcamera.domain.SpektraDevelop.parseKv("# comment\nfilm_render.grain.blur=0.65\nscanner.lens_blur=0.0\nenlarger.illuminant=TH-KG3\n")
        val merged = com.filmcamera.domain.SpektraDevelop.merge(defaults, "film_render.grain.blur=0.8")
        val diff = com.filmcamera.domain.SpektraDevelop.formatOverrides(merged, defaults)
        defaults["scanner.lens_blur"] == "0.0" && merged["film_render.grain.blur"] == "0.8" &&
            diff == "film_render.grain.blur=0.8" &&
            com.filmcamera.domain.SpektraDevelop.merge(defaults, diff) == merged
    })
    check("SpektraDevelop components + number format", run {
        com.filmcamera.domain.SpektraDevelop.splitComponents("0.7,0.7") == listOf("0.7", "0.7") &&
            com.filmcamera.domain.SpektraDevelop.joinComponents(listOf("1", "2")) == "1,2" &&
            com.filmcamera.domain.SpektraDevelop.formatNumber(2.0) == "2" &&
            com.filmcamera.domain.SpektraDevelop.parseDouble("bad", 1.5) == 1.5 &&
            com.filmcamera.domain.SpektraDevelop.isBoolTrue("1") &&
            !com.filmcamera.domain.SpektraDevelop.isBoolTrue("0")
    })
    // Metering ladder (beta.35, unchanged in beta.61 v3)
    check("metering ladder 0120 neg", approx(Exposure.meteringBiasEv(0.2253f, 0.2118f, Exposure.RAW_METER_TARGET_NEG), 1.97f, 0.02f))
    check("metering ladder saturated p98", approx(Exposure.meteringBiasEv(1.0f, 0.94f, Exposure.RAW_METER_TARGET_NEG), -0.60f, 0.02f))
    check("metering ladder hard slide", approx(Exposure.meteringBiasEv(1.0f, 1.0f, Exposure.RAW_METER_TARGET_SLIDE), -1.83f, 0.02f))
    // Shadow-floor soft guard after the highlight anchor.
    check("shadow floor leaves positive/inside biases untouched",
        Exposure.shadowFloorBias(0.8f, Exposure.RAW_METER_TARGET_NEG) == 0.8f &&
            Exposure.shadowFloorBias(-1.2f, Exposure.RAW_METER_TARGET_NEG) == -1.2f &&
            Exposure.shadowFloorBias(-1.7f, Exposure.RAW_METER_TARGET_SLIDE) == -1.7f)
    check("shadow floor softly caps deep negative bias (neg)",
        approx(Exposure.shadowFloorBias(-2f, Exposure.RAW_METER_TARGET_NEG), -1.48755f, 0.001f) &&
            Exposure.shadowFloorBias(-2f, Exposure.RAW_METER_TARGET_NEG) > -1.5f)
    check("shadow floor slide looser than negative",
        approx(Exposure.shadowFloorBias(-2f, Exposure.RAW_METER_TARGET_SLIDE), -1.90803f, 0.001f) &&
            Exposure.shadowFloorBias(-2f, Exposure.RAW_METER_TARGET_SLIDE) < Exposure.shadowFloorBias(-2f, Exposure.RAW_METER_TARGET_NEG))
    check("shadow floor monotone, continuous and bounded", run {
        val a = Exposure.shadowFloorBias(-2f, Exposure.RAW_METER_TARGET_NEG)
        val b = Exposure.shadowFloorBias(-1.5f, Exposure.RAW_METER_TARGET_NEG)
        val c = Exposure.shadowFloorBias(-1.25f, Exposure.RAW_METER_TARGET_NEG)
        val deep = Exposure.shadowFloorBias(-4f, Exposure.RAW_METER_TARGET_NEG)
        val eps = Exposure.shadowFloorBias(-1.24999f, Exposure.RAW_METER_TARGET_NEG)
        a < b && b < c && c == -1.25f && eps < -1.2499f &&
            deep > -1.5001f && approx(deep, -1.5f, 0.001f)
    })
    check("shadow floor pipeline hard negative/slide cases", run {
        val negRaw = Exposure.meteringBiasEv(1.0f, 1.0f, Exposure.RAW_METER_TARGET_NEG)
        val slideRaw = Exposure.meteringBiasEv(1.0f, 1.0f, Exposure.RAW_METER_TARGET_SLIDE)
        approx(negRaw, -1.5f, 0.01f) && approx(slideRaw, -1.83f, 0.02f) &&
            approx(Exposure.shadowFloorBias(negRaw, Exposure.RAW_METER_TARGET_NEG), -1.40803f, 0.001f) &&
            Exposure.shadowFloorBias(slideRaw, Exposure.RAW_METER_TARGET_SLIDE) < Exposure.shadowFloorBias(negRaw, Exposure.RAW_METER_TARGET_NEG) &&
            Exposure.shadowFloorBias(slideRaw, Exposure.RAW_METER_TARGET_SLIDE) > slideRaw
    })

    // --- Display P3 JPEG ICC embedding (APP2 ICC_PROFILE) ---
    fun jpegSeg(marker: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0xFF); out.write(marker)
        val len = payload.size + 2
        out.write((len ushr 8) and 0xFF); out.write(len and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }
    val soi = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
    val eoi = byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    val app0 = jpegSeg(0xE0, "JFIF\u0000".toByteArray())
    val app1 = jpegSeg(0xE1, "Exif\u0000\u0000".toByteArray())
    val dqt = jpegSeg(0xDB, byteArrayOf(1, 2, 3, 4))
    val sos = jpegSeg(0xDA, byteArrayOf(1, 2, 3, 4, 5, 6))
    val fakeJpeg = soi + app0 + app1 + dqt + sos + byteArrayOf(0x12, 0x34) + eoi
    val icc = ByteArray(64) { it.toByte() }
    val insertAt = soi.size + app0.size + app1.size
    val sig = byteArrayOf(0x49, 0x43, 0x43, 0x5F, 0x50, 0x52, 0x4F, 0x46, 0x49, 0x4C, 0x45, 0x00)
    val tagged = JpegIcc.inject(fakeJpeg, icc)
    check("JpegIcc keeps leading APP0/APP1 before ICC", tagged.copyOfRange(0, insertAt).contentEquals(fakeJpeg.copyOfRange(0, insertAt)))
    check("JpegIcc inserts valid APP2 ICC segment", run {
        val off = insertAt
        val len = ((tagged[off + 2].toInt() and 0xFF) shl 8) or (tagged[off + 3].toInt() and 0xFF)
        (tagged[off].toInt() and 0xFF) == 0xFF && (tagged[off + 1].toInt() and 0xFF) == 0xE2 &&
            len == 2 + 12 + 2 + icc.size &&
            tagged.copyOfRange(off + 4, off + 16).contentEquals(sig) &&
            tagged[off + 16].toInt() == 1 && tagged[off + 17].toInt() == 1 &&
            tagged.copyOfRange(off + 18, off + 18 + icc.size).contentEquals(icc) &&
            tagged.copyOfRange(off + 18 + icc.size, tagged.size).contentEquals(fakeJpeg.copyOfRange(insertAt, fakeJpeg.size))
    })
    check("JpegIcc idempotent on already tagged JPEG", run {
        val again = JpegIcc.inject(tagged, icc)
        again === tagged && again.contentEquals(tagged)
    })
    check("JpegIcc ignores non-ICC APP2 and still inserts", run {
        val otherApp2 = jpegSeg(0xE2, "not-an-icc".toByteArray())
        val jpeg2 = soi + app0 + app1 + otherApp2 + dqt + sos + eoi
        val tagged2 = JpegIcc.inject(jpeg2, icc)
        val at = soi.size + app0.size + app1.size
        tagged2.copyOfRange(at + 4, at + 16).contentEquals(sig) &&
            tagged2.copyOfRange(at + 18, at + 18 + icc.size).contentEquals(icc) &&
            tagged2.copyOfRange(at + 18 + icc.size, tagged2.size).contentEquals(jpeg2.copyOfRange(at, jpeg2.size))
    })
    check("JpegIcc splits ICC larger than one APP2 segment", run {
        val big = ByteArray(JpegIcc.MAX_CHUNK + 100) { (it * 7).toByte() }
        val out = JpegIcc.inject(fakeJpeg, big)
        val firstLen = ((out[insertAt + 2].toInt() and 0xFF) shl 8) or (out[insertAt + 3].toInt() and 0xFF)
        val secondOff = insertAt + 2 + firstLen
        val secondLen = ((out[secondOff + 2].toInt() and 0xFF) shl 8) or (out[secondOff + 3].toInt() and 0xFF)
        val combined = out.copyOfRange(insertAt + 18, insertAt + 18 + JpegIcc.MAX_CHUNK) +
            out.copyOfRange(secondOff + 18, secondOff + 18 + 100)
        firstLen == 65535 && secondLen == 116 &&
            out[insertAt + 16].toInt() == 1 && out[insertAt + 17].toInt() == 2 &&
            out[secondOff + 16].toInt() == 2 && out[secondOff + 17].toInt() == 2 &&
            combined.contentEquals(big)
    })
    check("JpegIcc rejects non-JPEG and empty ICC", runCatching { JpegIcc.inject(byteArrayOf(1, 2, 3, 4), icc) }.isFailure &&
        runCatching { JpegIcc.inject(fakeJpeg, ByteArray(0)) }.isFailure)
    check("display P3 ICC asset is a sane ICC v2 display profile and embeds", run {
        val asset = java.io.File("app/src/main/assets/display_p3.icc").readBytes()
        val declared = ((asset[0].toInt() and 0xFF) shl 24) or ((asset[1].toInt() and 0xFF) shl 16) or
            ((asset[2].toInt() and 0xFF) shl 8) or (asset[3].toInt() and 0xFF)
        val headerOk = asset.size > 132 && declared == asset.size &&
            asset[36].toInt() == 'a'.code && asset[37].toInt() == 'c'.code &&
            asset[38].toInt() == 's'.code && asset[39].toInt() == 'p'.code &&
            asset[16].toInt() == 'R'.code && asset[17].toInt() == 'G'.code &&
            asset[18].toInt() == 'B'.code && asset[19].toInt() == ' '.code &&
            asset[8].toInt() == 0x02 && asset[12].toInt() == 'm'.code
        val out = JpegIcc.inject(fakeJpeg, asset)
        val embedded = out.copyOfRange(insertAt + 18, insertAt + 18 + asset.size)
        headerOk && embedded.contentEquals(asset)
    })

    // --- Update checker version ordering ---
    check("AppVersion parses tags, leading zeros and short forms", run {
        val tag = AppVersion.parse("v1.3.03-beta.5")
        val short = AppVersion.parse("1.3+build7")
        tag == AppVersion(1, 3, 3, listOf("beta", "5")) &&
            short == AppVersion(1, 3, 0) &&
            AppVersion.parse("1") == AppVersion(1, 0, 0)
    })
    check("AppVersion orders release above prerelease of same core", run {
        val beta = AppVersion.parse("1.3.50-beta.6")!!
        val stable = AppVersion.parse("1.3.50")!!
        beta < stable && stable > beta && beta.isPrerelease && !stable.isPrerelease
    })
    check("AppVersion compares prerelease identifiers numerically", run {
        val b5 = AppVersion.parse("1.3.50-beta.5")!!
        val b6 = AppVersion.parse("1.3.50-beta.6")!!
        val b10 = AppVersion.parse("1.3.50-beta.10")!!
        val alpha = AppVersion.parse("1.3.50-alpha.99")!!
        alpha < b5 && b5 < b6 && b6 < b10
    })
    check("AppVersion detects newer stable over old beta", run {
        val oldBeta = AppVersion.parse("1.3.03-beta.5")!!
        val target = AppVersion.parse("1.3.50")!!
        target > oldBeta && AppVersion.parse("1.3.02")!! < oldBeta
    })
    check("AppVersion rejects malformed versions", listOf("", "v", "1.x.0", "1.2.3-", "1.2.3-beta..1", "1.2.3.4").all {
        AppVersion.parse(it) == null
    })

    // --- ControlHelp: WCAG contrast + readable accents ---
    check("WCAG contrast black/white is 21:1", approx(contrastRatioArgb(0xFF000000.toInt(), 0xFFFFFFFF.toInt()).toFloat(), 21f, 1e-3f) &&
        approx(relativeLuminanceArgb(0xFFFFFFFF.toInt()).toFloat(), 1f, 1e-4f) &&
        approx(relativeLuminanceArgb(0xFF000000.toInt()).toFloat(), 0f, 1e-4f))
    check("WCAG contrast is symmetric and keeps passing colors unchanged", run {
        val white = 0xFFFFFFFF.toInt()
        val accent = 0xFFE8A87C.toInt()
        contrastRatioArgb(accent, white) == contrastRatioArgb(white, accent) &&
            readableAccentArgb(0xFF000000.toInt(), white) == 0xFF000000.toInt()
    })
    check("readableAccentArgb reaches 4.5:1 for every film accent on sheet surfaces", run {
        val surfaces = listOf(0xFF2C2C2E.toInt(), 0xFF1C1C1E.toInt(), 0xFFFFFFFF.toInt())
        val bad = Film.entries.flatMap { f ->
            surfaces.mapNotNull { surface ->
                if (contrastRatioArgb(readableAccentArgb(f.accentArgb.toInt(), surface), surface) < 4.5) {
                    f.name to surface
                } else null
            }
        }
        check("readableAccentArgb no low-contrast accents", bad.isEmpty(), "$bad")
        true
    })
    // --- ControlHelp: tooltips, fallbacks, units ---
    check("cleanTooltip strips markdown, collapses space and caps at two sentences", run {
        val raw = "  **First** sentence is long enough. Second one here. Third is dropped.  "
        ControlHelp.cleanTooltip(raw) == "First sentence is long enough. Second one here." &&
            ControlHelp.cleanTooltip("too short") == null &&
            ControlHelp.cleanTooltip("   ") == null &&
            ControlHelp.cleanTooltip(null) == null
    })
    check("helpFor prefers curated plain line and never shows the raw tooltip", run {
        val curated = ControlHelp.helpFor("legacy.lens_blur", tooltip = "Raw tooltip long enough to be used.")
        val fallback = ControlHelp.helpFor(
            "unknown.key", tooltip = "**Manifest** tooltip that is long enough. Keep it.",
            section = "camera", group = "Lens",
            min = 0.0, max = 40.0, default = "6",
        )
        curated == ControlHelp.legacy["legacy.lens_blur"]!!.oneLine &&
            fallback == "Brightness and softness before the film look is applied. " +
                "Leave at the default unless you want a different look. " +
                "Usual range: 0–40. Usual starting value: 6." &&
            ControlHelp.metadataFallback("unknown.key") ==
                "Changes how this part of the photo looks. Leave at the default unless you want a different look."
    })
    check("curated help text stays plain and jargon-free", run {
        val jargon = listOf(
            "emulsion", "spectral", "gamut", "coupler", "lut", "gaussian", "sigma",
            "density curve", "chromaticity", "cctf", "inhibitor", "photon", "psf",
        )
        val allText = (ControlHelp.byPath.values + ControlHelp.legacy.values).map { it.oneLine } +
            ControlHelp.sectionIntros.values.toList()
        allText.all { line -> jargon.none { it in line.lowercase() } } &&
            ControlHelp.byPath.size >= 111
    })
    check("unitFor and suffixFor format units consistently", run {
        ControlHelp.unitFor("legacy.halation") == "×" &&
            ControlHelp.unitFor("legacy.view_glare") == "%" &&
            ControlHelp.unitFor("legacy.lens_blur") == "µm" &&
            ControlHelp.unitFor("legacy.exposure") == "EV" &&
            ControlHelp.unitFor("legacy.filtration_m") == "CC" &&
            ControlHelp.unitFor("no.such.key") == null &&
            ControlHelp.suffixFor("×") == "×" &&
            ControlHelp.suffixFor("%") == "%" &&
            ControlHelp.suffixFor("µm") == "µm" &&
            ControlHelp.suffixFor("µm²") == "µm²" &&
            ControlHelp.suffixFor("CC") == " CC" &&
            ControlHelp.suffixFor("EV") == " EV" &&
            ControlHelp.formatRange("legacy.exposure", -2.0, 2.0) == "-2–2 EV" &&
            ControlHelp.formatRange("unknown.key", 0.0, 1.0) == "0–1"
    })
    check("sectionIntros covers all Spektra sections and quick cards", run {
        listOf("camera", "film", "print", "scan", "spectral", "output", "workflow", "advanced",
            "exposure", "engine", "colour", "look", "optics").all {
            !ControlHelp.sectionIntro(it).isNullOrBlank()
        } && ControlHelp.sectionIntro("nope") == null
    })

    // --- SpektraLayout: photo-oriented card routing for the Develop sheet ---
    check("SpektraLayout cards have unique ids and valid tabs", run {
        val ids = SpektraLayout.cards.map { it.id }
        val tabs = setOf(SpektraLayout.TAB_LOOK, SpektraLayout.TAB_PRINT, SpektraLayout.TAB_SCAN, SpektraLayout.TAB_ADVANCED)
        ids.distinct().size == ids.size &&
            SpektraLayout.cards.all { it.tab in tabs && it.title.isNotBlank() && it.intro.isNotBlank() } &&
            SpektraLayout.OTHER_CARD.id !in ids
    })
    check("SpektraLayout routes manifest paths to the right card", run {
        SpektraLayout.cardIdFor("film_render.grain.blur") == "look-grain" &&
            SpektraLayout.cardIdFor("film_render.halation.halation_amount") == "look-halation" &&
            SpektraLayout.cardIdFor("enlarger.diffusion_filter.strength") == "look-diffusion" &&
            SpektraLayout.cardIdFor("camera.film_format_mm") == "look-film" &&
            SpektraLayout.cardIdFor("film_render.density_curve_gamma") == "look-film" &&
            SpektraLayout.cardIdFor("enlarger.m_filter_shift") == "print-filtration" &&
            SpektraLayout.cardIdFor("enlarger.print_exposure") == "print-exposure" &&
            SpektraLayout.cardIdFor("print_render.glare.percent") == "scan-glare" &&
            SpektraLayout.cardIdFor("camera.lens_blur_um") == "scan-scanner" &&
            SpektraLayout.cardIdFor("scanner.unsharp_mask") == "scan-scanner" &&
            SpektraLayout.cardIdFor("io.crop") == "scan-crop" &&
            SpektraLayout.cardIdFor("settings.spectral_gaussian_blur") == "adv-spectral" &&
            SpektraLayout.cardIdFor("io.input_gamut_compress.active") == "adv-gamut" &&
            SpektraLayout.cardIdFor("film_channel_swap") == "adv-channels" &&
            SpektraLayout.cardIdFor("workflow.auto_preview") == "adv-preview"
    })
    check("SpektraLayout leaves Quick/Scan-mode paths and unknown paths out of cards", run {
        SpektraLayout.QUICK_PATHS.all { SpektraLayout.cardIdFor(it) == null } &&
            SpektraLayout.cardIdFor(SpektraLayout.SCAN_MODE_PATH) == null &&
            SpektraLayout.cardIdFor("no.such.path") == null
    })
    check("SpektraLayout hides print-only cards when the print stage is inactive", run {
        val allCount = SpektraLayout.cards.count { !it.printOnly }
        val withoutPrint = SpektraLayout.cardsFor(SpektraLayout.TAB_LOOK, false).map { it.id }
        val withPrint = SpektraLayout.cardsFor(SpektraLayout.TAB_LOOK, true).map { it.id }
        "look-diffusion" !in withoutPrint && "look-diffusion" in withPrint &&
            SpektraLayout.cardsFor(SpektraLayout.TAB_PRINT, false).isEmpty() &&
            SpektraLayout.cardsFor(SpektraLayout.TAB_PRINT, true).isNotEmpty() &&
            SpektraLayout.cardsFor(SpektraLayout.TAB_SCAN, false).none { it.id == "scan-glare" } &&
            SpektraLayout.cardsFor(SpektraLayout.TAB_SCAN, true).any { it.id == "scan-glare" } &&
            SpektraLayout.cards.filter { !it.printOnly }.size == allCount
    })

    println(if (failures == 0) "\nALL PASS" else "\n$failures FAILURES")
    exitProcess(if (failures == 0) 0 else 1)
}
