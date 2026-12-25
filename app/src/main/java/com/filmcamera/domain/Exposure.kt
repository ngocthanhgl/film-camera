package com.filmcamera.domain

import kotlin.math.log2
import kotlin.math.pow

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

    // ---- RAW metering (beta.35 ladder; beta.39 v3 comp-delta still) ----
    // Pure helper (JVM-testable): the capture-side bias ladder. The manual
    // sensor split (beta.35 splitExposure) was REMOVED in beta.39 v3 -- the
    // metered still now uses an AE-compensation delta on the converged AE
    // state (beta.20-proven), so no shutter/ISO split is computed any more.
    // The metering bias reaches develop ONLY via sceneEv (see design §5);
    // appliedAeBiasEv/filmEv/evSteps are never touched by metering.

    /** Highlight target for negative packs (fraction of sensor white). */
    const val RAW_METER_TARGET_NEG = 0.88f
    /** Highlight target for slide/positive packs (no placement shoulder to save them). */
    const val RAW_METER_TARGET_SLIDE = 0.70f
    /** Hard clamp on the intended metering bias (EV). */
    const val RAW_METER_CLAMP_EV = 2f
    /** |bias| below this is not worth metering (legacy AE wins). */
    const val RAW_METER_DEADBAND_EV = 0.25f
    /** Soft shadow-floor guard (dual-anchor): highlight anchor still computed first,
     *  then negative bias is softly capped so shadows are not pushed arbitrarily
     *  dark by a tiny highlight. Negatives are stricter than slides. */
    const val RAW_METER_SHADOW_FLOOR_NEG_EV = -1.25f
    const val RAW_METER_SHADOW_FLOOR_SLIDE_EV = -1.75f
    /** Asymptotic knee: guarded bias approaches floor - knee, never goes below it. */
    const val RAW_METER_SHADOW_FLOOR_KNEE_EV = 0.25f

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

    /**
     * Shadow-floor soft guard (post-highlight anchor). [biasEv] is the raw highlight
     * bias; [pathTarget] is the path's rawMeterTarget (slide 0.70 / negative 0.88).
     * Positive biases and biases above the floor are untouched. Deeper negative
     * biases approach floor - knee asymptotically (C1 continuous, monotonic), so a
     * small bright specular cannot force unlimited shadow underexposure while the
     * hard negative cap becomes floor - knee (approx -1.5 EV neg / -2.0 EV slide).
     */
    fun shadowFloorBias(biasEv: Float, pathTarget: Float): Float {
        if (!biasEv.isFinite()) return 0f
        val floor = if (pathTarget <= RAW_METER_TARGET_SLIDE + 1e-3f) {
            RAW_METER_SHADOW_FLOOR_SLIDE_EV
        } else {
            RAW_METER_SHADOW_FLOOR_NEG_EV
        }
        if (biasEv >= floor) return biasEv
        val excess = (floor - biasEv).toDouble()
        val guarded = floor - RAW_METER_SHADOW_FLOOR_KNEE_EV * (1.0 - kotlin.math.exp(-excess / RAW_METER_SHADOW_FLOOR_KNEE_EV))
        return guarded.toFloat().coerceIn(-RAW_METER_CLAMP_EV, RAW_METER_CLAMP_EV)
    }

    /**
     * beta.64 Stage 8a (Mode B only): sensor-fraction metering target from a
     * pack's whiteEv probe (EV re 18% grey where the neutral reaches pack
     * white). The ladder places p999 1.5 EV below film white (headroom for
     * the shoulder): target = clamp(0.18 * 2^(whiteEv-1.5), 0.60, 0.95),
     * in the same sensor-normalized units as p999 (18% grey ~= 0.18 at
     * converged AE). whiteEv >= 8.9 (probe unavailable) or <= 0 -> legacy
     * targets (caller checks).
     */
    fun whiteMeterTarget(whiteEv: Float): Float {
        if (!whiteEv.isFinite() || whiteEv <= 0f || whiteEv >= 8.9f) return 0f
        val t = 0.18 * Math.pow(2.0, (whiteEv - 1.5f).toDouble())
        return t.toFloat().coerceIn(0.60f, 0.95f)
    }

    /** Pixel size in µm for a frame of [imageWidthPx] treated as 36mm long edge. Port helper for native spatial passes. */
    fun pixelSizeUm(imageWidthPx: Int): Float {
        require(imageWidthPx > 0)
        return 36_000f / imageWidthPx.toFloat()
    }
}
