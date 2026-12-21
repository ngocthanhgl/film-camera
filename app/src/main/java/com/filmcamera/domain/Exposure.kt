package com.filmcamera.domain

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
     * Default develop-stage EV applied automatically on every shot: 0 (reference
     * box speed). Brightness is scene placement (percentile HDR anchors in the
     * engine, calibrated at the actual filmEv) — NOT a blanket EV multiplier,
     * which previously masked a calibration mismatch and over-brightened
     * highlights. User rescue EV adds on top in Re-develop.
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

    /** Pixel size in µm for a frame of [imageWidthPx] treated as 36mm long edge. Port helper for native spatial passes. */
    fun pixelSizeUm(imageWidthPx: Int): Float {
        require(imageWidthPx > 0)
        return 36_000f / imageWidthPx.toFloat()
    }
}
