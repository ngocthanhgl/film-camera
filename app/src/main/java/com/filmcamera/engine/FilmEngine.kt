package com.filmcamera.engine

import com.filmcamera.domain.Exposure
import com.filmcamera.domain.Film
import com.filmcamera.domain.FilmPath
import java.io.File

/**
 * Film engine contract (spec §4.3, §5, §8). The app MUST keep this interface so a
 * different base can be swapped if licensing ever requires it — stop and ask the
 * owner in that case (see docs/VERIFY.md).
 *
 * Implementations (native, app/src/main/cpp) must port spektrafilm math exactly
 * (pinned commit in README). No invented physics, no look-LUT final path (§0 rules).
 * Baked tables are allowed only as the validated factorization in ADR-001.
 */

enum class OutputGamut { SRGB, DISPLAY_P3 }

/** Dual-engine mode (beta.61): 0 = Spektrafilm film simulation (default, bit-exact legacy), 1 = Digital Sim (log-domain LUT sims). */
enum class EngineMode { SPEKTRAFILM, DIGITAL_SIM, SCANNER }

/** User-facing mode label (Roll EXIF + pickers). Single source of truth. */
fun EngineMode.displayLabel(): String = when (this) {
    EngineMode.SPEKTRAFILM -> "Spektra"
    EngineMode.DIGITAL_SIM -> "Digital"
    EngineMode.SCANNER -> "Spektra Beta"
}

/** Default veiling glare: neutral linear ProPhoto veil on Path N prints. 0 after loop ablation (veil contribution to black floor measured ~0.004 encoded; reference-scan blacks sit at ~0). */
const val DEFAULT_VIEW_GLARE = 0.0f

/** Star filter / glints type values (camera-filter look, automatic on normal shots). */
const val STAR_FILTER_OFF = 0
const val STAR_FILTER_4_POINT = 1
const val STAR_FILTER_6_POINT = 2
const val STAR_FILTER_8_POINT = 3
/** Default automatic star filter / glints type (8-point star, matches the reference glints). */
const val DEFAULT_STAR_FILTER_TYPE = STAR_FILTER_OFF

/** Per-film runtime scalars — deliberately OUTSIDE baked tables (spec §8.2). */
data class EngineParams(
    val film: Film,
    /** Film exposure compensation EV; default 0 = box speed (§8.4). Path P: brightness set here (§8.1). */
    val filmEv: Float = 0f,
    /** Path N only: auto print exposure ON mimics lab printer (§8.1). Inert on Path P. */
    val autoPrintExposure: Boolean = true,
    val printExposureCompensationEv: Float = 0f,
    val gamut: OutputGamut = OutputGamut.SRGB,
    /** Clockwise display rotation to apply (0/90/180/270), or -1 to use the DNG tag. Auto from orientation sensors. */
    val rotationDegrees: Int = -1,
    /** Runtime multiplier on baked halation amounts (1 = pack values). */
    val halationScale: Float = 1f,
    /** Runtime grain amount: 0 = off, 1 = pack values, >1 = stronger/coarser grain. */
    val grainScale: Float = 1f,
    /** Highlight bloom amount (0 = off, default; re-develop option). */
    val bloomScale: Float = 0f,
    /** Lateral chromatic aberration strength (0 = off, default; re-develop option). */
    val caScale: Float = 0f,
    // --- Upstream-parity re-develop controls (all default = stock behaviour) ---
    /** In-emulsion scatter multiplier (split from halation; 1 = pack). */
    val scatterScale: Float = 1f,
    /** Spatial scale for scatter+halation sigmas (1 = pack). */
    val halationSize: Float = 1f,
    /** Highlight-boost amount multiplier (1 = pack boost). */
    val boostScale: Float = 1f,
    /** Grain particle size multiplier (1 = pack; scales particle area by size^2). */
    val grainSize: Float = 1f,
    /** DIR coupler correction amount 0..1 (1 = pack; clamped natively). */
    val dirAmount: Float = 1f,
    /** DIR inhibitor diffusion size multiplier (1 = pack). */
    val dirSpread: Float = 1f,
    /** Scanner unsharp amount multiplier (1 = pack). */
    val unsharpScale: Float = 1f,
    /** Scanner B/W point correction on/off (on = stock behaviour). */
    val bwCorrection: Boolean = true,
    /** Print curve gamma (Path N; 1 = pack curves). */
    val printGamma: Float = 1f,
    val printGammaR: Float = 1f,
    val printGammaG: Float = 1f,
    val printGammaB: Float = 1f,
    /** Camera lens blur sigma in µm (0 = off). */
    val lensBlurUm: Float = 0f,
    /** Scanner lens blur sigma in µm (0 = off). */
    val scannerBlurUm: Float = 6f,
    /** Veiling glare: constant neutral linear veil added after the print B/W correction (Path N only; 0 = off, default 0.1% lifts blacks like a real scan). */
    val viewGlare: Float = DEFAULT_VIEW_GLARE,
    /** Paper preflash exposure (linear, relative mid-grey ≈1; 0 = off; Path N). */
    val preflashExposure: Float = 0f,
    /** Preflash filtration shifts in CC units (Path N). */
    val preflashM: Float = 0f,
    val preflashY: Float = 0f,
    /** Enlarger filtration shifts in CC units (Path N; approximate per-channel exposure). */
    val filtrationM: Float = 0f,
    val filtrationY: Float = 0f,
    /** Camera diffusion filter strength 0..1 (0 = off; 100% = reference 2-stop max). */
    val diffusionStrength: Float = 0f,
    /** Diffusion family: 0=Black Pro-Mist, 1=Pro-Mist, 2=Glimmerglass, 3=CineBloom. */
    val diffusionFamily: Int = 0,
    /** Diffusion halo spatial scale multiplier. */
    val diffusionSize: Float = 1f,
    /** Diffusion halo warmth -1.5..1.5 (+ warm outer halo, - cool). */
    val diffusionWarmth: Float = 0f,
    /** Star filter / glints: 0=off, 1=4-point cross, 2=6-point star, 3=8-point star (default). */
    val starFilterType: Int = DEFAULT_STAR_FILTER_TYPE,
    /** Print paper override (pack selection); null = film's target paper. */
    val paperProfileIdOverride: String? = null,
    /** Dual-engine mode (beta.61): SPEKTRAFILM (default, legacy path bit-exact) or DIGITAL_SIM. */
    val engineMode: EngineMode = EngineMode.SPEKTRAFILM,
    /** Fuji DR mode (beta.82 T2, Digital only): 0=DR100/off, 200, 400, -1=DR Auto. */
    val drMode: Int = 0,
    /** Capture DR gain compensation: +n EV when captured at -n EV DR underexposure. */
    val drGainEv: Float = 0f,
    /** Fuji WB shift R-B axis multipliers (beta.82 T2, G=1): */
    val wbShiftR: Float = 1f,
    val wbShiftB: Float = 1f,
    /** Clarity steps offset (beta.82 T7; decoupled from unsharpScale). */
    val claritySteps: Float = 0f,
)

data class DevelopRequest(
    /** Kept DNG (capture/develop contract, §5) — never deleted on failure (§11.5). */
    val dngFile: File,
    val params: EngineParams,
    /** Capture AE bias actually applied (§6.3); develop restores ×2^(−appliedBias) (§7.9). */
    val appliedAeBiasEv: Float = Exposure.AE_BIAS_EV,
    /** Per-device constant (§7.9/M8). 1.0 until calibrated — flagged in XMP until then. */
    val kDevice: Float = 1.0f,
    /**
     * Capture wheel EV (reference camera.exposure_compensation_ev equivalent). Keys the
     * baked auto print-exposure compensation table (Path N): underexposed shots get a
     * lifted print, overexposed shots get held highlights. Baseline/rescue EV in
     * [EngineParams.filmEv] is deliberately NOT part of this value.
     */
    val sceneEvCompensationEv: Float = 0f,
    val outputFile: File,
)

data class DevelopResult(
    /** Temp RGB file path written by the engine (worker saves it to MediaStore). */
    val uriString: String,
    val engineVersion: String,
    val dataPackHash: String,
    val elapsedMs: Long,
)

/** Thrown when baked assets for a film/gamut are missing — honest failure, DNG preserved. */
class EngineNotBakedException(message: String) : IllegalStateException(message)

interface FilmEngine {
    val engineVersion: String
    /** Hash of the baked data pack, recorded in output XMP (§10). */
    val dataPackHash: String

    /**
     * Develop one frame end-to-end: DNG → scene-linear (§7) → film engine (§8) → encode (§10).
     * Must honour Path: NEGATIVE_PRINT runs S6–S8; POSITIVE_SCAN runs S8′ only (§8.1).
     * Progress callback receives real work-unit progress 0..1 (§11.5) — never faked.
     */
    suspend fun develop(request: DevelopRequest, onProgress: suspend (Float) -> Unit = {}): DevelopResult
}

/** Convenience for the §11.5 stage label of a film's path. */
val Film.isPositive: Boolean get() = path == FilmPath.POSITIVE_SCAN
