package com.filmcamera.domain

import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Exposure model (spec §6.3, §7.9, §8.3, §8.4). Pure math.
 */
object Exposure {
    /**
     * Highlight-protecting AE bias applied at capture, EV.
     * Spec §6.3 DECISION start was −0.7; tuned to −0.3 on the reference Vivo device
     * (on-device photos too dark at −0.7 with correct restore; −0.3 keeps highlight
     * headroom while lifting midtones ~0.4 EV). User EV wheel adds on top (±2 EV).
     */
    const val AE_BIAS_EV = -0.3f

    /**
     * Default develop-stage EV applied automatically on every shot. Owner decision
     * (beta.29 reset follow-up): baseline is 0 — brightness comes from the scene-HDR
     * percentile placement (calibrated at this same filmEv), not a blanket +1 EV lift.
     * The re-develop sheet's rescue EV still adds on top when a shot needs it.
     */
    const val DEFAULT_DEVELOP_EV = 0.0f

    /** User EV compensation range from tap sun handle (§11.4): −2…+2 EV. */
    const val EV_COMP_MIN = -2f
    const val EV_COMP_MAX = 2f

    fun clampEvComp(ev: Float): Float = when {
        ev.isNaN() -> 0f
        ev == Float.POSITIVE_INFINITY -> EV_COMP_MAX
        ev == Float.NEGATIVE_INFINITY -> EV_COMP_MIN
        else -> ev.coerceIn(EV_COMP_MIN, EV_COMP_MAX)
    }

    /**
     * Develop-stage restore factor for capture bias.
     * [biasEv] is the SIGNED exposure compensation applied at capture (−0.7 EV
     * highlight-protecting). Capture therefore recorded 2^bias of metered light;
     * restore multiplies by 2^(−bias) back to metered. (Spec §6.3 writes
     * 2^(+bias) using the opposite sign convention for "bias amount" — physics
     * here is unambiguous; v0.2.0 shipped the wrong direction and photos were
     * ~1.4 EV too dark — fixed in 0.2.1.)
     */
    fun restoreFactor(biasEv: Float): Float {
        if (!biasEv.isFinite()) return 1f
        return 2f.pow(-biasEv.coerceIn(-16f, 16f))
    }

    /**
     * Exposure normalisation (§7.9): value × 2^(−bias) × K_device, so an 18% grey
     * card lands at 0.18. K_device is calibrated per phone model (M8, §13).
     */
    fun normalize(value: Float, biasEv: Float, kDevice: Float): Float {
        if (!value.isFinite() || !kDevice.isFinite()) return 0f
        val out = value * restoreFactor(biasEv) * kDevice
        return if (out.isFinite()) out else 0f
    }

    /**
     * K_device from a grey-card measurement: K = 0.18 / measuredLinearGrey
     * (measured AFTER bias restore, i.e. measured × 2^bias already applied is handled by caller
     * passing the post-restore measurement).
     */
    fun kDeviceFromGreyCard(measuredLinearGreyPostRestore: Float): Float {
        require(measuredLinearGreyPostRestore > 0f && measuredLinearGreyPostRestore.isFinite()) { "grey measurement must be positive" }
        val k = 0.18f / measuredLinearGreyPostRestore
        require(k.isFinite()) { "grey measurement too small" }
        return k
    }

    /**
     * Blur sigma conversion, film mm → px (§8.3):
     * sigma_px = sigma_mm × (image_width_px / 36), 36mm = 35mm frame long edge (§7.11).
     */
    fun sigmaPx(sigmaMm: Float, imageWidthPx: Int): Float {
        require(imageWidthPx > 0) { "image width must be positive" }
        require(sigmaMm.isFinite() && sigmaMm >= 0f) { "sigma must be finite and >= 0" }
        return sigmaMm * (imageWidthPx.toFloat() / 36f)
    }

    /**
     * Snap device tilt degrees to the nearest 90°, with hysteresis: keep [previous]
     * until the angle is more than 53° away from it. -1 (flat/unknown) keeps previous.
     * Independent of Android auto-rotate lock (reads motion sensors directly).
     */
    fun snapOrientationDegrees(degrees: Int, previous: Int): Int {
        fun snapped(v: Int) = ((v + 45) / 90 * 90) % 360
        if (degrees < 0) return snapped(((previous % 360) + 360) % 360)
        val prevSnapped = snapped(((previous % 360) + 360) % 360)
        var diff = (degrees - prevSnapped) % 360
        if (diff > 180) diff -= 360
        if (diff < -180) diff += 360
        return if (kotlin.math.abs(diff) <= 53) prevSnapped else snapped(degrees)
    }

    /**
     * Clockwise display rotation needed for the final image.
     * [sensorRotationDegrees] is the raw CameraInfo.sensorRotationDegrees() return (90 on the
     * reference Vivo), [deviceDegrees] is the snapped OrientationEventListener angle
     * (0 portrait, 90 top-left, 270 top-right). Correct CW = (sensor + device) mod 360:
     * verified against real shots — portrait needs 90, top-left landscape needs 180,
     * top-right landscape needs 0. (The mirrored (360-sensor-device) form was 180° off
     * in portrait; the naive (sensor-device) form was wrong for top-right landscape.)
     */
    fun displayRotationCw(sensorRotationDegrees: Int, deviceDegrees: Int): Int {
        // Snap both inputs to the nearest 90° multiple first: downstream (native EXIF
        // mapping, focus rotation) assumes 0/90/180/270, and a corrupt/unsnapped input
        // would otherwise map to different angles in different layers.
        fun snap90(v: Int): Int {
            val n = ((v % 360) + 360) % 360
            return ((n + 45) / 90 * 90) % 360
        }
        return (snap90(sensorRotationDegrees) + snap90(deviceDegrees)) % 360
    }

    // ---- RAW metering v2 (beta.35; RAW_METERING_V2_DESIGN.md §3/§6) ----
    // Pure helpers only (JVM-testable): the capture-side ladder + manual split.
    // The metering bias reaches develop ONLY via sceneEv (see design §5);
    // appliedAeBiasEv/filmEv/evSteps are never touched by metering.

    /** Highlight target for negative packs (fraction of sensor white). */
    const val RAW_METER_TARGET_NEG = 0.88f
    /** Highlight target for slide/positive packs (no placement shoulder to save them). */
    const val RAW_METER_TARGET_SLIDE = 0.70f
    /** Hard clamp on the intended metering bias (EV). */
    const val RAW_METER_CLAMP_EV = 2f
    /** |bias| below this is not worth a manual still (legacy AE wins). */
    const val RAW_METER_DEADBAND_EV = 0.25f
    /** Handheld shutter cap when brightening: 1/30 s in ns (D3 tele 1/60 cap is OFF in v1). */
    const val RAW_METER_SHUTTER_CAP_NS = 33_333_333L

    /**
     * Bias ladder (§3.3), clamped to ±[RAW_METER_CLAMP_EV], WITHOUT the
     * deadband (caller applies |bias| < deadband ⇒ legacy). Saturated-tail
     * branches: p98-based estimate with −0.5 EV fudge, else hard protect
     * −1.5 EV at the negative target (slide: −1.5 + log2(0.70/0.88) ≈ −1.83).
     */
    fun meteringBiasEv(p999: Float, p98: Float, target: Float): Float {
        if (!p999.isFinite() || p999 <= 0f || !target.isFinite() || target <= 0f) return 0f
        val bias = when {
            p999 < 0.97f -> log2((target / p999).toDouble())
            p98.isFinite() && p98 > 0f && p98 < 0.97f -> log2((target / p98).toDouble()) - 0.5
            else -> -1.5 + log2((target / RAW_METER_TARGET_NEG).toDouble())
        }
        return bias.toFloat().coerceIn(-RAW_METER_CLAMP_EV, RAW_METER_CLAMP_EV)
    }

    /** Manual still exposure plan from [splitExposure] (exactBiasEv = delivered vs metered, EV). */
    data class ManualExposurePlan(
        val exposureTimeNs: Long,
        val sensitivity: Int,
        val frameDurationNs: Long,
        val exactBiasEv: Float,
    )

    /**
     * Manual split policy (§3.4): desired product t_m·iso_m·2^bias; darken by
     * shutter first, brighten by shutter up to the [RAW_METER_SHUTTER_CAP_NS]
     * handheld cap then ISO (analog cap first, digital as last resort).
     * frameDuration = max(t, meterDurNs) — never below a proven-viable frame
     * duration. Returns null on invalid inputs/ranges.
     */
    fun splitExposure(
        meterTns: Long,
        meterIso: Int,
        meterDurNs: Long,
        biasEv: Float,
        expRange: LongRange,
        sensRange: IntRange,
        maxAnalog: Int?,
    ): ManualExposurePlan? {
        if (meterTns <= 0 || meterIso <= 0 || !biasEv.isFinite()) return null
        if (expRange.first > expRange.last || sensRange.first > sensRange.last) return null
        if (expRange.first <= 0 || sensRange.first <= 0) return null
        val biasC = biasEv.coerceIn(-RAW_METER_CLAMP_EV, RAW_METER_CLAMP_EV)
        val desired = meterTns.toDouble() * meterIso.toDouble() * 2.0.pow(biasC.toDouble())
        val sensCap1 = minOf(sensRange.last, maxAnalog ?: sensRange.last).coerceAtLeast(sensRange.first)
        val sensCap2 = sensRange.last
        val tMax = if (biasC < 0f) expRange.last else minOf(expRange.last, RAW_METER_SHUTTER_CAP_NS)
        fun solve(capIso: Int): Pair<Long, Int> {
            var t = (meterTns.toDouble() * 2.0.pow(biasC.toDouble())).roundToLong().coerceIn(expRange.first, tMax)
            var iso = (desired / t.toDouble()).roundToLong().toInt().coerceIn(sensRange.first, capIso)
            t = (desired / iso.toDouble()).roundToLong().coerceIn(expRange.first, tMax)
            return t to iso
        }
        var (t, iso) = solve(sensCap1)
        if (t.toDouble() * iso.toDouble() < desired * 0.999 && sensCap2 > sensCap1) {
            val (t2, iso2) = solve(sensCap2)
            t = t2; iso = iso2
        }
        val exact = log2((t.toDouble() * iso.toDouble()) / (meterTns.toDouble() * meterIso.toDouble()))
        return ManualExposurePlan(
            exposureTimeNs = t,
            sensitivity = iso,
            frameDurationNs = maxOf(t, meterDurNs),
            exactBiasEv = exact.toFloat(),
        )
    }

    /** Pixel size in µm for a frame of [imageWidthPx] treated as 36mm long edge. Port helper for native spatial passes. */
    fun pixelSizeUm(imageWidthPx: Int): Float {
        require(imageWidthPx > 0)
        return 36_000f / imageWidthPx.toFloat()
    }
}
