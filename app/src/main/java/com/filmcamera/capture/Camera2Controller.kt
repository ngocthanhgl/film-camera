package com.filmcamera.capture

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.params.MeteringRectangle
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import android.graphics.SurfaceTexture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Direct Camera2 controller (the path other RAW apps use): one session per physical
 * camera on a single persistent TextureView surface, RAW ImageReader + DngCreator.
 * Lens switching = close session/device, open the target physical camera, recreate
 * the session with that sensor's own stream sizes.
 */

/** Capture outcome (beta.35 metering v2): [ok] false = nothing written, caller cleans up. */
data class RawCaptureOutcome(
    val ok: Boolean,
    val meteringBiasEv: Float = 0f,
    val manual: Boolean = false,
    // Beta.36 metering telemetry: "" when metering engaged; else the reason
    // metering did not engage (probe_*/timeout_*/stats_*/deadband/split_*/
    // zoom_discard/manual_submit_rejected/exception:<class>), plus the
    // reached stats values when metering got that far.
    val meteringFail: String = "",
    val meteringP999: Float = 0f,
    val meteringBiasPlan: Float = 0f,
    // SENSOR_NOISE_PROFILE from the still CaptureResult: (S,O) pairs in CFA
    // raster order, N(x)=sqrt(S*x+O) on normalized signal; empty if the HAL
    // returned none/invalid (native falls back to DNG tag 51041, then legacy).
    val noiseProfile: List<Pair<Double, Double>> = emptyList(),
    val noiseSensitivity: Int = 0,
    /** beta.82 T2: DR capture gain recorded for develop (+n EV), 0 = none. */
    val drGainEv: Float = 0f,
    /** Still RESULT exposure product (exposureTimeNs x sensitivity); 0 if absent.
     *  HDR bracket merge uses ratios of these as actual frame gains. */
    val exposureProduct: Double = 0.0,
)

/** HDR bracket capture result (post-beta.85 local): per-frame outcomes were
 *  captured at [gainEv] relative to the reference (0 EV) frame; [ref] is the
 *  reference frame's outcome (sidecar/develop inputs ride on it). */
data class BracketCaptureOutcome(
    val ok: Boolean,
    val ref: RawCaptureOutcome,
    val gainEv: List<Float>,
    /** Per-frame outcomes aligned with the requested frame list. */
    val outcomes: List<RawCaptureOutcome> = emptyList(),
    /** Wall time of the whole bracket capture loop (ms), for sidecar diag. */
    val captureMs: Long = 0L,
)

/** Metering frame facts (beta.35): sensor exposure of the meter frame + RAW stats. */
data class MeterFrame(
    val exposureTimeNs: Long,
    val sensitivity: Int,
    val frameDurationNs: Long,
    val stats: FloatArray,
)

/** Phase-M result incl. beta.36 telemetry (fail reason + reached stats values). */
data class MeterOutcome(
    val frame: MeterFrame?,
    val plan: ManualPlan?,
    val fail: String = "",
    val p999: Float = 0f,
    val biasPlan: Float = 0f,
)

/** Metered-still plan handed from metering to the still build (beta.39 v3). */
data class ManualPlan(
    /** Total AE compensation steps for the metered still (evSteps + delta, clamped to aeRange). */
    val compSteps: Int,
    /** Planned exact bias = (compSteps - evSteps) * aeStep (fallback persisted value). */
    val intendedBiasEv: Float,
)
class Camera2Controller(
    private val context: Context,
) {
    data class LensInfo(
        val cameraId: String,
        /** Parent logical camera id when this is a physical sensor of one, else null. */
        val logicalId: String? = null,
        val mm: Int,
        val focalMm: Float,
        val sensorRotation: Int,
        val previewSize: Size,
        /** Aspect-matching preview candidates (all formats merged), largest first. */
        val previewSizes: List<Size> = emptyList(),
        /** Sizes the HAL lists for SurfaceTexture streams (the safe set for a TextureView). */
        val textureSizes: List<Size> = emptyList(),
        val captureSize: Size,
        val pixelArray: Rect,
        val aeRange: IntRange,
        val aeStep: Float,
        val zoomMin: Float,
        val zoomMax: Float,
        val characteristics: CameraCharacteristics,
        /** FLASH_INFO_AVAILABLE (torch support); false on flashless sensors. */
        val flashAvailable: Boolean = true,
        // RAW-metering v2 probe cache (beta.35; null/false ⇒ metering never attempted):
        val aeOffAvailable: Boolean = false,
        val exposureTimeRange: android.util.Range<Long>? = null,
        val sensitivityRange: android.util.Range<Int>? = null,
        val maxAnalogSensitivity: Int? = null,
        // Beta.36 probe telemetry: physical-sensor AE-off raw value + parent fallback.
        val aeOffPhysical: Boolean = false,
        val aeOffFromParent: Boolean = false,
        val aeOffSource: String = "none",  // "phys" | "parent" | "none"
    ) {
        /** Smallest candidate preview size covering [viewW]x[viewH] px, else the largest available. */
        fun bestPreview(viewW: Int, viewH: Int): Size {
            fun px(s: Size) = s.width.toLong() * s.height.toLong()
            val target = viewW.toLong() * viewH.toLong()
            val tex = textureSizes.sortedBy { px(it) }
            val texBest = tex.firstOrNull { px(it) >= target } ?: tex.lastOrNull()
            if (texBest != null && px(texBest) >= target) return texBest
            val merged = previewSizes.sortedBy { px(it) }
            val mergedBest = merged.firstOrNull { px(it) >= target } ?: merged.lastOrNull()
                ?: return previewSize
            if (texBest == null) return mergedBest
            // Prefer the safe SurfaceTexture size unless a merged-format size is at
            // least 2x its pixels (then the softness of the safe size is the worse evil;
            // the ViewModel retries with the texture size if the HAL rejects it).
            return if (px(mergedBest) >= px(texBest) * 2) mergedBest else texBest
        }
    }

    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("cam2").apply { start() }
    private val handler = Handler(thread.looper)

    // Shared controller state is touched from Main, Dispatchers.IO and the cam2
    // handler thread: every field here is @Volatile for safe publication, and
    // open operations carry a generation token so stale callbacks from a
    // superseded lens switch can never clobber the live session.
    @Volatile private var device: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    @Volatile private var reader: ImageReader? = null
    @Volatile private var previewSurface: Surface? = null
    /** Surface the live session was created on (stale after background/Recents returns). */
    @Volatile private var sessionSurface: Surface? = null
    private var pendingOpen: Triple<LensInfo, CompletableDeferred<Boolean>, Int>? = null
    private val openSeq = AtomicInteger(0)
    /** Generation of the currently-live open (set by [beginOpenToken]/[openLens]). */
    @Volatile private var openToken = 0

    /** Mint a new open generation; callbacks carrying older tokens are rejected. */
    fun beginOpenToken(): Int {
        val t = openSeq.incrementAndGet()
        openToken = t
        return t
    }

    fun currentOpenToken(): Int = openToken

    @Volatile var current: LensInfo? = null
        private set
    @Volatile var evSteps: Int = 0
        private set
    /** RAW-metering target set by the ViewModel from film.path before capture (beta.35). */
    @Volatile var rawMeterTarget: Float = com.filmcamera.domain.Exposure.RAW_METER_TARGET_NEG
    /** beta.64 Stage 8a (Mode B only, set by ViewModel): DR capture bias in EV
     *  (per-film targetDREv). 0 = legacy. Added to preview + metering-frame +
     *  legacy-still comp identically (preview darker is honest, Grain-style). */
    @Volatile var drBiasEv: Float = 0f
    /** beta.82 T2: DR capture underexposure applied this session (+n EV recorded
     *  to sidecar for the develop gain; 0 for Mode A / DR100). */
    @Volatile var drCaptureGainEv: Float = 0f
    /** beta.64 (Mode B only): whiteEv-derived metering highlight target
     *  (sensor fraction); 0 = legacy rawMeterTarget. */
    @Volatile var meterWhiteTarget: Float = 0f
    /** HDR bracket (post-beta.85 local): extra AE-comp steps added to still
     *  builders only (preview untouched); set per bracket frame by the
     *  ViewModel, 0 = legacy single-frame behavior verbatim. */
    @Volatile var stillCompExtraSteps: Int = 0

    private fun drStepsNow(): Int {
        if (drBiasEv == 0f) return 0
        val step = (current?.aeStep ?: 0.1f).coerceAtLeast(0.01f)
        return (drBiasEv / step).roundToInt()
    }

    /** Base AE comp steps incl. Mode B DR bias (beta.64); Mode A: evSteps verbatim. */
    private fun baseCompSteps(): Int {
        val info = current ?: return evSteps
        return (evSteps + drStepsNow()).coerceIn(info.aeRange.first, info.aeRange.last)
    }

    /** EV offset -> AE comp steps for HDR bracketing (sensor step size). */
    fun compStepsForEv(ev: Float): Int {
        val step = (current?.aeStep ?: 0.1f).coerceAtLeast(0.01f)
        return (ev / step).roundToInt()
    }

    /** OIS support for this lens (post-beta.85 local fix): physical-sensor
     *  characteristics often omit LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION
     *  (published on the logical parent) -- check stored chars, then the
     *  logical parent. This is why periscope OIS never engaged while the
     *  main lens (its own logical camera) worked. */
    private fun oisSupported(info: LensInfo): Boolean {
        val modes = runCatching { info.characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) }.getOrNull()
            ?: info.logicalId?.let {
                runCatching { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) }.getOrNull()
            }
        return modes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
    }

    private fun applyOis(r: CaptureRequest.Builder, info: LensInfo) {
        if (oisSupported(info)) {
            runCatching { r.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) }
        }
    }
    @Volatile var zoomRatio: Float = 1f
        private set
    var onFocusResult: ((Boolean) -> Unit)? = null
    /** Receives the open generation the first frame belongs to. */
    var onFirstFrame: ((Int) -> Unit)? = null
    @Volatile private var firstFramePending = false
    /** Active tap-focus/metering region (sensor coords); applied to every preview request. */
    @Volatile private var focusRect: MeteringRectangle? = null
    private var focusGen = 0
    /** Flashlight (torch) state: light stays on for preview+capture when true. */
    @Volatile private var torchOn = false

    fun discover(): List<LensInfo> {
        val out = mutableListOf<LensInfo>()
        // Enumerate physical sensors per logical parent, back-facing parents first.
        // Taking only the FIRST logical camera can pick a front logical multi-camera
        // on some devices and miss every rear physical lens (only main is found).
        val parentOf = LinkedHashMap<String, String?>()
        val logicals = mutableListOf<Pair<String, Boolean>>() // id to (facing != FRONT)
        for (lid in manager.cameraIdList) {
            val ch = runCatching { manager.getCameraCharacteristics(lid) }.getOrNull() ?: continue
            val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            if (!caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) continue
            val facing = ch.get(CameraCharacteristics.LENS_FACING)
            logicals += lid to (facing != CameraCharacteristics.LENS_FACING_FRONT)
        }
        val orderedParents = logicals.filter { it.second } + logicals.filter { !it.second }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            for ((lid, _) in orderedParents) {
                runCatching { manager.getCameraCharacteristics(lid).physicalCameraIds }
                    .getOrDefault(emptySet())
                    .forEach { pid -> if (pid !in parentOf) parentOf[pid] = lid }
            }
        }
        for (lid in manager.cameraIdList) if (lid !in parentOf) parentOf[lid] = null
        for (id in parentOf.keys) {
            val parent = parentOf[id]
            val ch = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val facing = ch.get(CameraCharacteristics.LENS_FACING)
            // Some HALs omit LENS_FACING for physical sensors: only skip explicit FRONT,
            // and fall back to the parent logical's facing for physical children.
            if (facing == CameraCharacteristics.LENS_FACING_FRONT) continue
            if (facing == null && parent != null) {
                val pf = runCatching {
                    manager.getCameraCharacteristics(parent).get(CameraCharacteristics.LENS_FACING)
                }.getOrNull()
                if (pf == CameraCharacteristics.LENS_FACING_FRONT) continue
            }
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: continue
            val captureSizes = runCatching { map.getOutputSizes(ImageFormat.RAW_SENSOR) }.getOrNull()?.toList()
            if (captureSizes.isNullOrEmpty()) continue
            val captureSize = captureSizes.maxByOrNull { it.width * it.height } ?: continue
            val pixelArray = ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                ?.let { Rect(0, 0, it.width, it.height) }
                ?: Rect(0, 0, captureSize.width, captureSize.height)
            val phys = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val diag = phys?.let { sqrt(it.width * it.width + it.height * it.height) } ?: 0f
            // Fallback crop ~3.5x when a HAL omits the physical sensor size (label/classify only).
            val effFocal = if (diag > 0f) focal * (43.267f / diag) else focal * 3.5f
            val sensorAspect = pixelArray.width().toFloat() / pixelArray.height().coerceAtLeast(1)
            // Merge every format's size list: some HALs cap SurfaceTexture-class sizes
            // far below the sensor's real YUV/JPEG sizes, which starves the preview.
            val texAll = runCatching { map.getOutputSizes(SurfaceTexture::class.java) }.getOrNull()?.toList().orEmpty()
            val yuvAll = runCatching { map.getOutputSizes(ImageFormat.YUV_420_888) }.getOrNull()?.toList().orEmpty()
            val jpegAll = runCatching { map.getOutputSizes(ImageFormat.JPEG) }.getOrNull()?.toList().orEmpty()
            val allPreview = (texAll + yuvAll + jpegAll).distinctBy { it.width to it.height }
            if (allPreview.isEmpty()) continue
            fun aspectOk(s: Size): Boolean {
                val a = s.width.toFloat() / s.height.coerceAtLeast(1)
                return abs(a - sensorAspect) / sensorAspect < 0.06f
            }
            val candidates = allPreview.filter { aspectOk(it) }
                .sortedByDescending { it.width * it.height }
                .ifEmpty { allPreview.sortedByDescending { it.width * it.height } }
            val textureCandidates = texAll.filter { aspectOk(it) }
                .sortedByDescending { it.width * it.height }
                .ifEmpty { texAll }
            val previewSize = candidates.minByOrNull { abs(it.width * it.height - 1_920_000) } ?: continue
            val aeRangeArr = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val aeRange = if (aeRangeArr != null) aeRangeArr.lower..aeRangeArr.upper else -12..12
            val aeStep = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toDouble()?.toFloat() ?: 0.5f
            // RAW-metering v2 probe (beta.35): manual-sensor capability per physical
            // sensor; any missing piece disables metering for this lens (legacy AE).
            val aeModes = runCatching { ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) }.getOrNull()
            val aeOffPhysical = aeModes?.contains(CaptureRequest.CONTROL_AE_MODE_OFF) ?: false
            // Beta.36 parent fallback: physical-sensor AE modes are often absent
            // on logical-multi-camera HALs (vivo included) while the logical
            // parent publishes them. If the parent offers AE OFF, treat the
            // gate as pass (ranges stay physical; the submission ladder +
            // RESULT-exact-bias keep correctness if the HAL ignores manual keys).
            var aeOffFromParent = false
            if (!aeOffPhysical && parent != null) {
                aeOffFromParent = runCatching {
                    manager.getCameraCharacteristics(parent)
                        .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
                        ?.contains(CaptureRequest.CONTROL_AE_MODE_OFF) ?: false
                }.getOrDefault(false)
            }
            val aeOffAvailable = aeOffPhysical || aeOffFromParent
            val aeOffSource = when {
                aeOffPhysical -> "phys"
                aeOffFromParent -> "parent"
                else -> "none"
            }
            val exposureTimeRange = runCatching { ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) }.getOrNull()
            val sensitivityRange = runCatching { ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) }.getOrNull()
            val maxAnalogSensitivity = runCatching { ch.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) }.getOrNull()
            val zr = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            } else null
            out += LensInfo(
                cameraId = id,
                logicalId = parent,
                mm = effFocal.roundToInt(),
                focalMm = effFocal,
                sensorRotation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                previewSize = previewSize,
                previewSizes = candidates,
                textureSizes = textureCandidates,
                captureSize = captureSize,
                pixelArray = pixelArray,
                aeRange = aeRange,
                aeStep = aeStep,
                zoomMin = zr?.lower ?: 1f,
                zoomMax = zr?.upper ?: 10f,
                characteristics = ch,
                flashAvailable = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false,
                aeOffAvailable = aeOffAvailable,
                aeOffPhysical = aeOffPhysical,
                aeOffFromParent = aeOffFromParent,
                aeOffSource = aeOffSource,
                exposureTimeRange = exposureTimeRange,
                sensitivityRange = sensitivityRange,
                maxAnalogSensitivity = maxAnalogSensitivity,
            )
        }
        return out
    }

    fun setPreviewSurface(surface: Surface) {
        val replaced = previewSurface != null && previewSurface !== surface
        val old = previewSurface
        previewSurface = surface
        if (replaced) runCatching { old?.release() }
        val pending = pendingOpen
        if (pending != null && device != null) {
            pendingOpen = null
            createSession(pending.first, pending.second, pending.third)
            return
        }
        if (pending != null) {
            // Open still in flight (device == null): its onOpened will create the
            // session on this surface. Nothing to do here.
            return
        }
        // No open in flight: a replaced surface (returning from another screen recreates
        // the TextureView) or a missing session needs the session rebuilt on this surface —
        // sessions are bound to their surfaces at creation time.
        val info = current
        if (info != null && device != null && (session == null || replaced)) {
            runCatching { session?.close() }
            session = null
            createSession(info, CompletableDeferred<Boolean>().also { it.complete(true) }, openToken)
        }
    }

    /** Surface destroyed (leaving the camera screen): drop the session, keep the device. */
    fun clearPreviewSurface() {
        previewSurface = null
        sessionSurface = null
        runCatching { session?.close() }
        session = null
    }

    /** True when a lens is selected but no usable device/session exists (death, pause,
     *  failed open): the ViewModel should re-open the bound lens. */
    fun needsReopen(): Boolean = current != null && pendingOpen == null && (device == null || session == null)

    fun isSessionActive(): Boolean = session != null && device != null

    /** Activity paused: release session+device+reader (torch request dies with the
     *  session; torchOn state is retained and reapplied on the next session). */
    fun pauseCamera() {
        openToken = openSeq.incrementAndGet()
        pendingOpen?.let { (_, deferred, _) -> if (!deferred.isCompleted) deferred.complete(false) }
        pendingOpen = null
        runCatching { session?.close() }
        session = null
        sessionSurface = null
        runCatching { device?.close() }
        device = null
        runCatching { reader?.close() }
        reader = null
    }

    private fun cropRectFor(info: LensInfo, zoom: Float): Rect {
        val pa = info.pixelArray
        val z = zoom.coerceIn(info.zoomMin.coerceAtLeast(0.1f), info.zoomMax.coerceAtLeast(1f))
        val cw = (pa.width() / z).roundToInt().coerceAtLeast(2)
        val chh = (pa.height() / z).roundToInt().coerceAtLeast(2)
        val l = pa.left + (pa.width() - cw) / 2
        val t = pa.top + (pa.height() - chh) / 2
        return Rect(l, t, l + cw, t + chh)
    }

    fun cropRect(): Rect {
        val info = current ?: return Rect(0, 0, 1, 1)
        return cropRectFor(info, zoomRatio)
    }

    /** Apply the tap AF/AE/AWB metering region (shared by preview AND still builders —
     *  the still previously dropped it, so captures metered full-frame unlike preview). */
    private fun applyFocusRegions(b: CaptureRequest.Builder) {
        focusRect?.let { rect ->
            val arr = arrayOf(rect)
            b.set(CaptureRequest.CONTROL_AF_REGIONS, arr)
            b.set(CaptureRequest.CONTROL_AE_REGIONS, arr)
            b.set(CaptureRequest.CONTROL_AWB_REGIONS, arr)
        }
    }

    private fun previewBuilder(dev: CameraDevice): CaptureRequest.Builder {
        val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        previewSurface?.let { b.addTarget(it) }
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, baseCompSteps())
        current?.let { b.set(CaptureRequest.SCALER_CROP_REGION, cropRectFor(it, zoomRatio)) }
        applyFocusRegions(b)
        b.set(CaptureRequest.FLASH_MODE,
            if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        current?.let { applyOis(b, it) }
        return b
    }

    private fun startRepeating(seq: Int) {
        val dev = device ?: return
        val ses = session ?: return
        val surf = previewSurface ?: return
        firstFramePending = true
        val cb = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, result: android.hardware.camera2.TotalCaptureResult) {
                if (firstFramePending) { firstFramePending = false; onFirstFrame?.invoke(seq) }
            }
        }
        runCatching { ses.setRepeatingRequest(previewBuilder(dev).build(), cb, handler) }
            .onFailure { Log.w("Camera2Controller", "setRepeatingRequest rejected", it) }
        @Suppress("UNUSED_EXPRESSION") surf
    }

    /** Recovery for returning from background/Recents: if the live session is missing
     *  or bound to a stale surface, rebuild it on the current preview surface. */
    fun restartPreviewIfNeeded() {
        val info = current ?: return
        if (device == null || pendingOpen != null) return
        val surf = previewSurface ?: return
        if (session != null && sessionSurface === surf) return
        runCatching { session?.close() }
        session = null
        sessionSurface = null
        createSession(info, CompletableDeferred<Boolean>().also { it.complete(true) }, openToken)
    }

    fun setZoom(ratio: Float) {
        val info = current ?: return
        val clamped = ratio.coerceIn(info.zoomMin.coerceAtLeast(0.1f), info.zoomMax.coerceAtLeast(1f))
        // Only an actual crop change invalidates the stored focus region (EV drags
        // re-apply zoom and previously cleared metering while the reticle lingered).
        if (clamped != zoomRatio) focusRect = null
        zoomRatio = clamped
        val dev = device ?: return
        val ses = session ?: return
        runCatching { ses.setRepeatingRequest(previewBuilder(dev).build(), null, handler) }
            .onFailure { Log.w("Camera2Controller", "setZoom request rejected", it) }
    }

    /** Flashlight on/off. Torch mode (always-on during preview+capture): a RAW still
     *  capture cannot fire the flash at the right instant on most HALs, so the torch
     *  simply stays lit while enabled. */
    fun setTorch(on: Boolean) {
        torchOn = on
        val dev = device ?: return
        val ses = session ?: return
        runCatching { ses.setRepeatingRequest(previewBuilder(dev).build(), null, handler) }
            .onFailure { Log.w("Camera2Controller", "setTorch request rejected", it) }
    }

    fun setExposureSteps(steps: Int) {
        val info = current ?: return
        evSteps = steps.coerceIn(info.aeRange.first, info.aeRange.last)
        val dev = device ?: return
        val ses = session ?: return
        runCatching { ses.setRepeatingRequest(previewBuilder(dev).build(), null, handler) }
            .onFailure { Log.w("Camera2Controller", "setExposure request rejected", it) }
    }

    private fun closeSessionAndDevice() {
        focusRect = null
        sessionSurface = null
        runCatching { session?.close() }
        session = null
        runCatching { device?.close() }
        device = null
        runCatching { reader?.close() }
        reader = null
    }

    /** Reset to a clean dead state (death/disconnect/error): nothing stale may be
     *  mistaken for a live session by the recovery paths afterwards. */
    private fun resetDeadState(seq: Int) {
        if (pendingOpen?.third == seq) pendingOpen = null
        runCatching { session?.close() }
        session = null
        sessionSurface = null
        device = null
        runCatching { reader?.close() }
        reader = null
        current = null
        focusRect = null
    }

    suspend fun openLens(info: LensInfo, token: Int): Boolean {
        val seq = token
        openToken = seq
        closeSessionAndDevice()
        current = info
        val r = try {
            ImageReader.newInstance(info.captureSize.width, info.captureSize.height, ImageFormat.RAW_SENSOR, 2)
        } catch (e: Exception) {
            Log.w("Camera2Controller", "ImageReader creation failed", e)
            if (seq == openToken) resetDeadState(seq)
            return false
        }
        reader = r
        val deferred = CompletableDeferred<Boolean>()
        pendingOpen = Triple(info, deferred, seq)
        try {
            manager.openCamera(info.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(dev: CameraDevice) {
                    if (seq != openToken) {
                        // Superseded by a newer switch: this device must never become live.
                        runCatching { dev.close() }
                        return
                    }
                    device = dev
                    if (previewSurface != null) {
                        pendingOpen = null
                        createSession(info, deferred, seq)
                    }
                    // else: setPreviewSurface() will create the session when the surface arrives
                }
                override fun onDisconnected(dev: CameraDevice) {
                    runCatching { dev.close() }
                    if (seq == openToken) resetDeadState(seq)
                    if (!deferred.isCompleted) deferred.complete(false)
                }
                override fun onError(dev: CameraDevice, err: Int) {
                    Log.w("Camera2Controller", "camera error $err")
                    runCatching { dev.close() }
                    if (seq == openToken) resetDeadState(seq)
                    if (!deferred.isCompleted) deferred.complete(false)
                }
            }, handler)
        } catch (e: Exception) {
            Log.w("Camera2Controller", "openCamera failed", e)
            if (seq == openToken) resetDeadState(seq)
            if (!deferred.isCompleted) deferred.complete(false)
            return false
        }
        val ok = withTimeoutOrNull(6000) { deferred.await() } ?: false
        if (!ok && seq == openToken) {
            // Timed out with the open still pending: abandon it cleanly so a late
            // onOpened (seq now stale after resetDeadState bumps nothing) is rejected
            // by dropping pendingOpen and closing any device that shows up via seq check.
            // Bump the generation so late callbacks lose the race deterministically.
            openToken = openSeq.incrementAndGet()
            resetDeadState(seq)
        }
        return ok
    }

    private fun createSession(info: LensInfo, done: CompletableDeferred<Boolean>, seq: Int) {
        if (seq != openToken) {
            if (!done.isCompleted) done.complete(false)
            return
        }
        val dev = device ?: run { if (!done.isCompleted) done.complete(false); return }
        val surf = previewSurface ?: run { pendingOpen = Triple(info, done, seq); return }
        sessionSurface = surf
        val surfaces = listOfNotNull(surf, reader?.surface)
        @Suppress("DEPRECATION")
        val created = runCatching {
            dev.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (seq != openToken) {
                        runCatching { s.close() }
                        if (!done.isCompleted) done.complete(false)
                        return
                    }
                    session = s
                    startRepeating(seq)
                    if (!done.isCompleted) done.complete(true)
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    Log.w("Camera2Controller", "session configure failed")
                    if (sessionSurface === surf) sessionSurface = null
                    if (!done.isCompleted) done.complete(false)
                }
                override fun onClosed(s: CameraCaptureSession) {
                    if (session === s) {
                        session = null
                        if (sessionSurface === surf) sessionSurface = null
                    }
                }
            }, handler)
        }
        if (created.isFailure) {
            // Closed/stale device: never throw out of a callback into the HAL thread.
            Log.w("Camera2Controller", "createCaptureSession rejected", created.exceptionOrNull())
            sessionSurface = null
            if (!done.isCompleted) done.complete(false)
        }
    }

    /** Focus+metering at a display-space fraction (0..1). [cwDegrees] = display rotation CW needed.
     *  Returns false when no live session exists (caller must not show a searching reticle). */
    fun focusAtDisplay(fx: Float, fy: Float, cwDegrees: Int): Boolean {
        val dev = device ?: return false
        val ses = session ?: return false
        val info = current ?: return false
        val crop = cropRectFor(info, zoomRatio)
        // Rotate the display fraction into sensor space (inverse of the CW display rotation).
        val cw = ((cwDegrees % 360) + 360) % 360
        val (sx, sy) = when (cw) {
            90 -> fy to (1f - fx)
            180 -> (1f - fx) to (1f - fy)
            270 -> (1f - fy) to fx
            else -> fx to fy
        }
        val cx = crop.left + (sx * crop.width()).roundToInt()
        val cy = crop.top + (sy * crop.height()).roundToInt()
        val w = (crop.width() / 6).coerceIn(1, crop.width().coerceAtLeast(1))
        val h = (crop.height() / 6).coerceIn(1, crop.height().coerceAtLeast(1))
        val rect = MeteringRectangle(
            (cx - w / 2).coerceIn(crop.left, crop.right - w),
            (cy - h / 2).coerceIn(crop.top, crop.bottom - h),
            w, h, 800,
        )
        focusRect = rect
        val gen = ++focusGen
        var reported = false
        fun finish(ok: Boolean, reason: String) {
            if (reported || gen != focusGen) return
            reported = true
            onFocusResult?.invoke(ok)
            // Resume continuous AF/AE at the tapped region.
            runCatching {
                val b = previewBuilder(dev)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                ses.setRepeatingRequest(b.build(), null, handler)
            }.onFailure { Log.w("Camera2Controller", "focus cancel request rejected", it) }
        }
        val cb = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, result: android.hardware.camera2.TotalCaptureResult) {
                when (result.get(CaptureResult.CONTROL_AF_STATE)) {
                    CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> finish(true, "focused_locked")
                    CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> finish(false, "not_focused_locked")
                }
            }
        }
        val submitted = runCatching {
            val b = previewBuilder(dev)
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            ses.setRepeatingRequest(b.build(), cb, handler)
        }
        if (submitted.isFailure) {
            Log.w("Camera2Controller", "focus request rejected", submitted.exceptionOrNull())
            finish(false, "submit failed")
            return true
        }
        handler.postDelayed({ finish(false, "timeout") }, 3000)
        return true
    }

    /**
     * Capture one RAW frame to [file] via DngCreator.
     * Beta.39 metering v3: Phase M meters one preview-exposure RAW frame
     * (image-only await; RESULT best-effort), Phase S submits either a
     * metered AE-comp-delta still (reader-only) or -- on any metering
     * failure -- the legacy AE still, bit-for-bit today's path. The repeating
     * preview request is never touched (no light-up, no settle). The metering listener is fully
     * disarmed/drained and its image closed BEFORE the still listener arms
     * (beta.21 invariant -- the two can never coexist).
     */
    suspend fun captureRaw(file: File): RawCaptureOutcome {
        val info = current ?: return RawCaptureOutcome(false, meteringFail = "no_session")
        val dev = device ?: return RawCaptureOutcome(false, meteringFail = "no_session")
        val ses = session ?: return RawCaptureOutcome(false, meteringFail = "no_session")
        val rdr = reader ?: return RawCaptureOutcome(false, meteringFail = "no_session")
        // Snapshots: zoom/token changes during metering discard the plan (design 3.6).
        val zoomSnap = zoomRatio
        val focusSnap = focusRect
        val torchSnap = torchOn
        val tokenSnap = openToken
        // ---- Phase M (metering), BEFORE any still listener exists ----
        // Beta.36 telemetry: meterAndPlan never throws out (MeterOutcome with a
        // fail reason); runCatching here is the last-resort guard and records
        // exception:<class> instead of the old silent legacy fallback.
        val metered = runCatching { meterAndPlan(info, focusSnap) }
            .getOrElse { e ->
                Log.w("Camera2Controller", "raw meter fail: exception:${e.javaClass.simpleName}", e)
                MeterOutcome(null, null, "exception:${e.javaClass.simpleName}")
            }
        var plan: ManualPlan? = metered.plan
        val meterFrame: MeterFrame? = metered.frame
        var meteringFail = metered.fail
        val meteringP999 = metered.p999
        val meteringBiasPlan = metered.biasPlan
        if (plan != null && (tokenSnap != openToken || zoomSnap != zoomRatio)) {
            Log.w("Camera2Controller", "raw meter fail: zoom_discard (zoom/token changed during metering)")
            plan = null
            meteringFail = "zoom_discard"
        }
        // ---- Phase S (still) ----
        return captureStillOnce(info, dev, ses, rdr, plan, meterFrame, focusSnap, torchSnap, zoomSnap,
            meteringFail, meteringP999, meteringBiasPlan, file)
    }

    /** Single still submission (extracted from captureRaw Phase S, post-beta.85 local HDR):
     *  builds metered-or-legacy still (+stillCompExtraSteps), awaits result+image, writes DNG. */
    private suspend fun captureStillOnce(
        info: LensInfo, dev: CameraDevice, ses: CameraCaptureSession, rdr: ImageReader,
        plan: ManualPlan?, meterFrame: MeterFrame?, focusSnap: MeteringRectangle?,
        torchSnap: Boolean, zoomSnap: Float, meteringFail0: String,
        meteringP999: Float, meteringBiasPlan: Float, file: File,
    ): RawCaptureOutcome {
        var meteringFail = meteringFail0
        val resultDeferred = CompletableDeferred<CaptureResult?>()
        val imageDeferred = CompletableDeferred<android.media.Image?>()
        rdr.setOnImageAvailableListener({ reader ->
            val img = runCatching { reader.acquireLatestImage() }.getOrNull()
            if (img != null && !imageDeferred.isCompleted) {
                imageDeferred.complete(img)
            } else {
                // Losing the race must still close the image or maxImages exhausts.
                runCatching { img?.close() }
            }
        }, handler)
        fun buildLegacyStill(): CaptureRequest.Builder {
            val r = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            previewSurface?.let { r.addTarget(it) }
            r.addTarget(rdr.surface)
            r.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            r.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            r.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            r.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, baseCompSteps() + stillCompExtraSteps)
            applyOis(r, info)
            applyFocusRegions(r)
            r.set(CaptureRequest.FLASH_MODE,
                if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            r.set(CaptureRequest.SCALER_CROP_REGION, cropRectFor(info, zoomRatio))
            r.set(CaptureRequest.JPEG_ORIENTATION, info.sensorRotation)
            return r
        }
        fun buildMeteredStill(pp: ManualPlan): CaptureRequest.Builder {
            // Beta.39 v3 primary: reader-only still (NO preview target => zero
            // preview swing), AE ON with the metered compensation delta. The
            // repeating preview already converged AE at evSteps; the one-shot
            // comp delta applies to this frame on compliant HALs without
            // touching the repeating request (beta.20 needed settle only
            // because it changed the repeating preview comp).
            val r = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            r.addTarget(rdr.surface)
            r.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            r.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            r.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            r.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, pp.compSteps + stillCompExtraSteps)
            applyOis(r, info)
            // AF/AE/AWB regions from the snapshot (same set legacy applies).
            focusSnap?.let { rect ->
                val arr = arrayOf(rect)
                r.set(CaptureRequest.CONTROL_AF_REGIONS, arr)
                r.set(CaptureRequest.CONTROL_AE_REGIONS, arr)
                r.set(CaptureRequest.CONTROL_AWB_REGIONS, arr)
            }
            r.set(CaptureRequest.FLASH_MODE,
                if (torchSnap) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            r.set(CaptureRequest.SCALER_CROP_REGION, cropRectFor(info, zoomSnap))
            r.set(CaptureRequest.JPEG_ORIENTATION, info.sensorRotation)
            return r
        }
        val cb = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, result: android.hardware.camera2.TotalCaptureResult) {
                if (!resultDeferred.isCompleted) resultDeferred.complete(result)
            }
            override fun onCaptureFailed(s: CameraCaptureSession, req: CaptureRequest, failure: CaptureFailure) {
                if (!resultDeferred.isCompleted) resultDeferred.complete(null)
            }
        }
        var captureOk = false
        var manualUsed = false
        if (plan != null) {
            // Beta.39 v3 primary rung: metered AE-comp still, reader-only
            // (+ shading). Submit exception => legacy rung below (with its
            // existing shading-retry preserved inside).
            val b1 = buildMeteredStill(plan)
            applyLensShading(b1, info)
            captureOk = runCatching { ses.capture(b1.build(), cb, handler) }.isSuccess
            if (!captureOk) {
                Log.w("Camera2Controller", "raw meter fail: aecomp_rejected (metered still submit rejected, falling back to legacy)")
                meteringFail = "aecomp_rejected"
            }
            manualUsed = captureOk
        }
        if (!captureOk) {
            val b = buildLegacyStill()
            val shadingRequested = applyLensShading(b, info)
            captureOk = runCatching { ses.capture(b.build(), cb, handler) }.isSuccess
            if (!captureOk && shadingRequested) {
                // Never let an OEM-rejected shading key break capture: retry plain.
                Log.w("Camera2Controller", "capture rejected with lens shading keys; retrying without")
                captureOk = runCatching { ses.capture(buildLegacyStill().build(), cb, handler) }.isSuccess
            }
            manualUsed = false
        }
        if (!captureOk) {
            rdr.setOnImageAvailableListener(null, null)
            drainReader(rdr)
            return RawCaptureOutcome(false, meteringFail = meteringFail, meteringP999 = meteringP999, meteringBiasPlan = meteringBiasPlan)
        }
        // Await result and image in parallel under one deadline (previously sequential:
        // a known-failed capture still waited a second full 8 s timeout).
        val (result, image) = coroutineScope {
            val r = async { withTimeoutOrNull(8000) { resultDeferred.await() } }
            val im = async { withTimeoutOrNull(8000) { imageDeferred.await() } }
            r.await() to im.await()
        }
        rdr.setOnImageAvailableListener(null, null)
        drainReader(rdr)
        if (result == null || image == null) {
            runCatching { image?.close() }
            return RawCaptureOutcome(false, meteringFail = meteringFail, meteringP999 = meteringP999, meteringBiasPlan = meteringBiasPlan)
        }
        // Exact metering bias from RESULTs (design 2/3.1): still vs meter frame.
        // Falls back to the planned exact bias only if the RESULT fields are absent.
        val exactBiasEv: Float = if (manualUsed && plan != null && meterFrame != null) {
            val tS = runCatching { result.get(CaptureResult.SENSOR_EXPOSURE_TIME) }.getOrNull()
            val isoS = runCatching { result.get(CaptureResult.SENSOR_SENSITIVITY) }.getOrNull()
            if (tS != null && isoS != null && tS > 0 && isoS > 0 &&
                meterFrame.exposureTimeNs > 0 && meterFrame.sensitivity > 0) {
                log2((tS.toDouble() * isoS.toDouble()) /
                    (meterFrame.exposureTimeNs.toDouble() * meterFrame.sensitivity.toDouble())).toFloat()
            } else {
                Log.w("Camera2Controller", "raw meter: still RESULT exposure fields absent, persisting planned bias")
                plan.intendedBiasEv
            }
        } else 0f
        var noiseProfile: List<Pair<Double, Double>> = emptyList()
        var noiseSensitivity = 0
        val exposureProduct = runCatching {
            val tS = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val isoS = result.get(CaptureResult.SENSOR_SENSITIVITY)
            if (tS != null && isoS != null && tS > 0 && isoS > 0) tS.toDouble() * isoS.toDouble() else 0.0
        }.getOrDefault(0.0)
        return try {
            withContext(Dispatchers.IO) {
                val chars = manager.getCameraCharacteristics(info.cameraId)
                DngCreator(chars, result).use { creator ->
                    file.outputStream().use { out -> creator.writeImage(out, image) }
                }
                // Lens shading correction map for the RAW, persisted as a sidecar
                // next to the DNG (frame_####.lsm) and applied in dng.cpp. Always
                // applied to RAW per Camera2 docs regardless of LENS_SHADING_APPLIED
                // (complete map when false, residual map when true).
                val lsm = File(file.parentFile, file.nameWithoutExtension + ".lsm")
                if (!writeLensShadingMap(lsm, result)) runCatching { lsm.delete() }
                // Noise profile (per-result, normalized model). Validate hard:
                // HALs return garbage here; invalid -> empty (feature inert).
                val npRaw = runCatching { result.get(CaptureResult.SENSOR_NOISE_PROFILE) }.getOrNull()
                // HAL returns android.util.Pair[] - map to kotlin.Pair first (type mismatch otherwise).
                val npList = runCatching {
                    npRaw?.map { (it.first as Double) to (it.second as Double) }
                        ?.filter {
                            it.first.isFinite() && it.second.isFinite() && it.first >= 0.0 && it.second >= 0.0 &&
                                kotlin.math.sqrt(it.first + it.second) <= 0.25
                        }
                }.getOrNull()?.toList() ?: emptyList()
                if (npList.size in intArrayOf(1, 3, 4)) noiseProfile = npList
                noiseSensitivity = runCatching { result.get(CaptureResult.SENSOR_SENSITIVITY) }.getOrNull() ?: 0
            }
            RawCaptureOutcome(
                true, exactBiasEv.coerceIn(-4f, 4f), manualUsed,
                meteringFail, meteringP999, meteringBiasPlan,
                noiseProfile, noiseSensitivity, drCaptureGainEv,
                exposureProduct = exposureProduct,
            )
        } catch (e: Exception) {
            Log.w("Camera2Controller", "DNG write failed", e)
            RawCaptureOutcome(false, meteringFail = meteringFail, meteringP999 = meteringP999, meteringBiasPlan = meteringBiasPlan)
        } finally {
            runCatching { image.close() }
        }
    }

    /**
     * HDR bracket (post-beta.85 local v2): meter ONCE (Phase M), then N stills
     * at EV offsets reusing the plan (saves 2 metering captures vs looping
     * captureRaw). Gains from RESULT exposure products vs the 0 EV frame.
     * Zoom/token change mid-burst aborts remaining frames (failed outcomes).
     */
    suspend fun captureBrackets(files: List<File>, evOffsets: List<Float>): BracketCaptureOutcome {
        val t0 = System.nanoTime()
        fun failOutcome(reason: String) = BracketCaptureOutcome(
            ok = false, ref = RawCaptureOutcome(false, meteringFail = reason),
            gainEv = evOffsets, outcomes = emptyList(),
            captureMs = (System.nanoTime() - t0) / 1_000_000,
        )
        val info = current ?: return failOutcome("no_session")
        val dev = device ?: return failOutcome("no_session")
        val ses = session ?: return failOutcome("no_session")
        val rdr = reader ?: return failOutcome("no_session")
        val zoomSnap = zoomRatio
        val focusSnap = focusRect
        val torchSnap = torchOn
        val tokenSnap = openToken
        val metered = runCatching { meterAndPlan(info, focusSnap) }
            .getOrElse { e ->
                Log.w("Camera2Controller", "raw bracket meter fail: exception:${e.javaClass.simpleName}", e)
                MeterOutcome(null, null, "exception:${e.javaClass.simpleName}")
            }
        var plan: ManualPlan? = metered.plan
        val meterFrame: MeterFrame? = metered.frame
        var meteringFail = metered.fail
        val meteringP999 = metered.p999
        val meteringBiasPlan = metered.biasPlan
        if (plan != null && (tokenSnap != openToken || zoomSnap != zoomRatio)) {
            plan = null
            meteringFail = "zoom_discard"
        }
        val refIdx = evOffsets.indexOf(0f).let { if (it < 0) 0 else it }
        val outcomes = mutableListOf<RawCaptureOutcome>()
        try {
            for ((idx, ev) in evOffsets.withIndex()) {
                if (idx >= files.size) break
                if (tokenSnap != openToken || zoomSnap != zoomRatio) {
                    outcomes += RawCaptureOutcome(
                        false, meteringFail = "zoom_discard",
                        meteringP999 = meteringP999, meteringBiasPlan = meteringBiasPlan,
                    )
                    continue
                }
                stillCompExtraSteps = compStepsForEv(ev)
                outcomes += captureStillOnce(
                    info, dev, ses, rdr, plan, meterFrame, focusSnap, torchSnap, zoomSnap,
                    meteringFail, meteringP999, meteringBiasPlan, files[idx],
                )
            }
        } finally {
            stillCompExtraSteps = 0
        }
        val ref = outcomes.getOrNull(refIdx) ?: RawCaptureOutcome(false)
        val refProd = ref.exposureProduct
        val gains = evOffsets.mapIndexed { i, ev ->
            val p = outcomes.getOrNull(i)?.exposureProduct ?: 0.0
            if (p > 0 && refProd > 0) log2(p / refProd).toFloat() else ev
        }
        val firstOk = outcomes.firstOrNull { it.ok }
        return BracketCaptureOutcome(
            ok = ref.ok || firstOk != null,
            ref = if (ref.ok) ref else (firstOk ?: ref),
            gainEv = gains,
            outcomes = outcomes,
            captureMs = (System.nanoTime() - t0) / 1_000_000,
        )
    }

    /**
     * Phase M (beta.35): meter one preview-exposure RAW frame and plan the
     * manual still. Returns a MeterOutcome with plan=null on ANY failure
     * (probe, submit, timeout, degenerate stats, deadband, infeasible split)
     * -> legacy still; fail reason + reached stats ride along (beta.36). The
     * reader listener installed here is disarmed, drained and its image
     * closed in `finally` before returning -- the still listener cannot
     * coexist with this one (beta.21 invariant).
     */
    private suspend fun meterAndPlan(info: LensInfo, focusSnap: MeteringRectangle?): MeterOutcome {
        // Beta.39 v3: NO probe gate -- metering is attempted whenever the
        // session exists; probe values are telemetry-info only (probeDump in
        // every fail/success log). Beta.35's gate (physical-sensor AE modes /
        // ranges) silently nulled every shot on this device because those
        // keys are published on the logical parent, not the physical sensor
        // (beta.20/25 had no gate and engaged). White/black reads are still
        // required for stats normalisation; their absence is a stats failure.
        var seenP999 = 0f
        var seenBiasPlan = 0f
        val probeDump = "aeOffPhys=${info.aeOffPhysical} aeOffParent=${info.aeOffFromParent} src=${info.aeOffSource} " +
            "expR=${info.exposureTimeRange} sensR=${info.sensitivityRange} maxAnalog=${info.maxAnalogSensitivity}"
        fun fail(reason: String, detail: String = ""): MeterOutcome {
            Log.w("Camera2Controller", "raw meter fail: $reason $detail | $probeDump")
            return MeterOutcome(null, null, reason, seenP999, seenBiasPlan)
        }
        val dev = device ?: return fail("no_session")
        val ses = session ?: return fail("no_session")
        val rdr = reader ?: return fail("no_session")
        val chars = runCatching { manager.getCameraCharacteristics(info.cameraId) }.getOrNull()
            ?: return fail("whiteblack", "chars=null")
        val white = runCatching { chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) }.getOrNull()
            ?: return fail("whiteblack", "white=null")
        val blackPat = runCatching { chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN) }.getOrNull()
            ?: return fail("whiteblack", "blackPattern=null")
        val blackPerSite = FloatArray(4)
        for (oy in 0..1) for (ox in 0..1) {
            val off = runCatching { blackPat.getOffsetForIndex(ox, oy) }.getOrNull()
                ?: return fail("whiteblack", "blackOffset[$ox,$oy]=null")
            blackPerSite[oy * 2 + ox] = off.toFloat()
        }
        if (white.toFloat() - blackPerSite.max() < 64f) {
            return fail("whiteblack", "white=$white maxBlack=${blackPerSite.max()}")
        }
        val resultDeferred = CompletableDeferred<CaptureResult?>()
        val imageDeferred = CompletableDeferred<android.media.Image?>()
        var meterImg: android.media.Image? = null
        try {
            rdr.setOnImageAvailableListener({ reader ->
                val im = runCatching { reader.acquireLatestImage() }.getOrNull()
                if (im != null && !imageDeferred.isCompleted) {
                    imageDeferred.complete(im)
                } else {
                    runCatching { im?.close() }
                }
            }, handler)
            val mb = previewBuilder(dev)
            mb.addTarget(rdr.surface)
            val mcb = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, result: android.hardware.camera2.TotalCaptureResult) {
                    if (!resultDeferred.isCompleted) resultDeferred.complete(result)
                }
                override fun onCaptureFailed(s: CameraCaptureSession, req: CaptureRequest, failure: CaptureFailure) {
                    if (!resultDeferred.isCompleted) resultDeferred.complete(null)
                }
            }
            val submitted = runCatching { ses.capture(mb.build(), mcb, handler) }
            if (submitted.isFailure) {
                return fail("submit_rejected", submitted.exceptionOrNull()?.javaClass?.simpleName ?: "?")
            }
            // Beta.39: await IMAGE only as the hard requirement (2500ms;
            // beta.20 proved 1000ms image delivery on this HAL). RESULT is
            // best-effort with a short 1200ms non-fatal await -- it only feeds
            // the exact-bias recompute; missing result => planned bias, NOT
            // a legacy discard (beta.35's dual-hard-timeout was a silent-null
            // path: a late image OR late result both killed metering).
            val (mres, mimg) = coroutineScope {
                val r = async { withTimeoutOrNull(1200) { resultDeferred.await() } }
                val im = async { withTimeoutOrNull(2500) { imageDeferred.await() } }
                r.await() to im.await()
            }
            if (mimg == null) return fail("image_timeout", "result=${mres != null}")
            meterImg = mimg
            val tM = runCatching { mres?.get(CaptureResult.SENSOR_EXPOSURE_TIME) }.getOrNull() ?: 0L
            val isoM = runCatching { mres?.get(CaptureResult.SENSOR_SENSITIVITY) }.getOrNull() ?: 0
            val durM = runCatching { mres?.get(CaptureResult.SENSOR_FRAME_DURATION) }.getOrNull() ?: 0L
            val stats = withContext(Dispatchers.Default) {
                rawMeterStats(mimg, focusSnap, blackPerSite, white, info.captureSize)
            } ?: return fail("stats_null")
            val p999 = stats[0]
            val p98 = stats[3]
            seenP999 = p999
            if (!p999.isFinite() || p999 <= 1e-4f) return fail("stats_p999", "p999=$p999")
            // beta.64: Mode B highlight target from the pack whiteEv probe
            // when set (meterWhiteTarget>0); legacy target otherwise (Mode A
            // byte-identical). Ladder itself unchanged.
            val meterTarget = if (meterWhiteTarget > 0f) meterWhiteTarget else rawMeterTarget
            val rawBias = com.filmcamera.domain.Exposure.meteringBiasEv(p999, p98, meterTarget)
            // Soft shadow floor after the highlight anchor (neg stricter, slide looser).
            val bias = com.filmcamera.domain.Exposure.shadowFloorBias(rawBias, rawMeterTarget)
            seenBiasPlan = bias
            if (abs(bias) < com.filmcamera.domain.Exposure.RAW_METER_DEADBAND_EV) {
                return fail("deadband", "bias=$bias rawBias=$rawBias p999=$p999 p98=$p98")
            }
            // Beta.20-proven comp-delta method: steps from the device AE step,
            // total clamped to the AE range (range clamp may shrink the delta;
            // zero delivered delta => aecomp_rejected, legacy).
            // beta.64: base includes the Mode B DR bias (previewBuilder frame
            // above already carried it); Mode A base == evSteps verbatim.
            val aeStep = info.aeStep.coerceAtLeast(0.01f)
            val baseSteps = baseCompSteps()
            val deltaSteps = (bias / aeStep).roundToInt()
            val compSteps = (baseSteps + deltaSteps).coerceIn(info.aeRange.first, info.aeRange.last)
            val deliveredSteps = compSteps - baseSteps
            if (deliveredSteps == 0) {
                return fail("aecomp_rejected", "range clamp ate delta: baseSteps=$baseSteps delta=$deltaSteps range=${info.aeRange}")
            }
            val intendedBiasEv = deliveredSteps * aeStep
            Log.d(
                "Camera2Controller",
                "raw meter v3 p999=%.4f p98=%.4f clip=%.4f result=%s t_m=%d iso_m=%d target=%.2f rawBias=%.2f bias=%.2f compSteps=%d intended=%.2f | $probeDump".format(
                    p999, p98, stats[4], mres != null, tM, isoM, meterTarget, rawBias, bias, compSteps, intendedBiasEv,
                ),
            )
            return MeterOutcome(
                MeterFrame(tM, isoM, durM, stats),
                ManualPlan(compSteps, intendedBiasEv),
                "", p999, bias,
            )
        } finally {
            rdr.setOnImageAvailableListener(null, null)
            drainReader(rdr)
            runCatching { meterImg?.close() }
        }
    }

    /**
     * Per-CFA-site RAW statistics (beta.35, design 3.2): normalised
     * (v-black[site])/(white-black[site]) per site, digital-zero samples
     * skipped, tap-rect region only when dims match the sensor output.
     * Returns [maxSiteP999, maxSiteP995, maxSiteP99, maxSiteP98, maxSiteClipFrac]
     * or null on degenerate input (any site < 64 samples).
     */
    private fun rawMeterStats(
        img: android.media.Image,
        rectSnap: MeteringRectangle?,
        blackPerSite: FloatArray,
        white: Int,
        captureSize: Size,
    ): FloatArray? {
        val plane = img.planes.firstOrNull() ?: run {
            Log.w("Camera2Controller", "raw meter stats null: no planes w=${img.width} h=${img.height}")
            return null
        }
        if (plane.pixelStride != 2) {
            Log.w("Camera2Controller", "raw meter stats null: pixelStride=${plane.pixelStride} rowStride=${plane.rowStride} w=${img.width} h=${img.height}")
            return null
        }
        val bb = plane.buffer.duplicate()
        bb.order(ByteOrder.nativeOrder())
        val rowStride = plane.rowStride
        var x0 = 0
        var y0 = 0
        var x1 = img.width
        var y1 = img.height
        val rect = rectSnap?.rect
        if (rect != null && img.width == captureSize.width && img.height == captureSize.height &&
            rect.left >= 0 && rect.top >= 0 && rect.right <= img.width && rect.bottom <= img.height &&
            rect.right > rect.left && rect.bottom > rect.top) {
            x0 = rect.left; y0 = rect.top; x1 = rect.right; y1 = rect.bottom
        }
        val area = (x1 - x0).toLong() * (y1 - y0).toLong()
        val step = if (area <= 1_500_000L) 8 else 16
        val lists = Array(4) { ArrayList<Float>(4096) }
        val clipCnt = LongArray(4)
        val counts = LongArray(4)
        var yy = y0
        while (yy < y1) {
            var xx = x0
            while (xx < x1) {
                val off = yy * rowStride + xx * 2
                if (off + 2 <= bb.limit()) {
                    val raw = bb.getShort(off).toInt() and 0xFFFF
                    if (raw != 0) {
                        val site = ((yy and 1) shl 1) or (xx and 1)
                        val bl = blackPerSite[site]
                        val denom = white.toFloat() - bl
                        if (denom > 0f) {
                            val nv = (raw.toFloat() - bl) / denom
                            lists[site].add(nv)
                            counts[site]++
                            if (nv >= 0.995f) clipCnt[site]++
                        }
                    }
                }
                xx += step
            }
            yy += step
        }
        if (counts.any { it < 64 }) {
            Log.w("Camera2Controller", "raw meter stats null: counts=${counts.contentToString()} region=$x0,$y0..$x1,$y1 step=$step limit=${bb.limit()} rowStride=$rowStride")
            return null
        }
        fun quantile(sorted: List<Float>, p: Float): Float {
            if (sorted.isEmpty()) return 0f
            val idx = (p * (sorted.size - 1)).roundToInt().coerceIn(0, sorted.size - 1)
            return sorted[idx]
        }
        var maxP999 = 0f
        var maxP995 = 0f
        var maxP99 = 0f
        var maxP98 = 0f
        var maxClip = 0f
        for (site in 0..3) {
            val sorted = lists[site].sorted()
            maxP999 = maxOf(maxP999, quantile(sorted, 0.999f))
            maxP995 = maxOf(maxP995, quantile(sorted, 0.995f))
            maxP99 = maxOf(maxP99, quantile(sorted, 0.99f))
            maxP98 = maxOf(maxP98, quantile(sorted, 0.98f))
            if (counts[site] > 0) maxClip = maxOf(maxClip, clipCnt[site].toFloat() / counts[site].toFloat())
        }
        return floatArrayOf(maxP999, maxP995, maxP99, maxP98, maxClip)
    }

    /**
     * Request the camera's lens shading correction map (and a non-OFF shading
     * mode so the map is not identity: docs guarantee identity when SHADING_MODE
     * is OFF). Returns true when any shading key was attached to [b].
     */
    private fun applyLensShading(b: CaptureRequest.Builder, info: LensInfo): Boolean {
        var any = false
        runCatching {
            b.set(
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON,
            )
            any = true
        }.onFailure { Log.w("Camera2Controller", "lens shading map mode rejected", it) }
        runCatching {
            val chars = manager.getCameraCharacteristics(info.cameraId)
            val modes = chars.get(CameraCharacteristics.SHADING_AVAILABLE_MODES)
            val shade = when {
                modes == null -> null
                modes.contains(CaptureRequest.SHADING_MODE_HIGH_QUALITY) -> CaptureRequest.SHADING_MODE_HIGH_QUALITY
                modes.contains(CaptureRequest.SHADING_MODE_FAST) -> CaptureRequest.SHADING_MODE_FAST
                else -> null
            }
            if (shade != null) {
                b.set(CaptureRequest.SHADING_MODE, shade)
                any = true
            }
        }.onFailure { Log.w("Camera2Controller", "lens shading mode rejected", it) }
        return any
    }

    /**
     * Write STATISTICS_LENS_SHADING_CORRECTION_MAP as `FLSM` v1:
     * magic[4] "FLSM", int32 version=1, int32 cols, int32 rows (big-endian),
     * then rows*cols*4 float32 big-endian gains row-major, per sample
     * [R, Geven, Godd, B] (LensShadingMap channel order). Returns false when
     * the result has no usable map (normal if unsupported).
     */
    private fun writeLensShadingMap(target: File, result: CaptureResult): Boolean {
        val map = runCatching {
            result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        }.getOrNull() ?: return false
        val cols = map.columnCount
        val rows = map.rowCount
        if (cols !in 1..256 || rows !in 1..256) return false
        val gains = FloatArray(cols * rows * 4)
        var i = 0
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                for (chan in 0 until 4) {
                    val g = map.getGainFactor(chan, c, r)
                    if (!g.isFinite() || g <= 0f || g > 64f) return false
                    gains[i++] = g
                }
            }
        }
        val tmp = File(target.parentFile, target.name + ".tmp")
        return try {
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { out ->
                out.write(byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'S'.code.toByte(), 'M'.code.toByte()))
                out.writeInt(1)
                out.writeInt(cols)
                out.writeInt(rows)
                for (g in gains) out.writeFloat(g)
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            true
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            Log.w("Camera2Controller", "lens shading map write failed", e)
            false
        }
    }

    /** Close any queued reader images so a timed-out capture cannot hand a stale
     *  frame (or leak pool slots) to the next capture. */
    private fun drainReader(rdr: ImageReader) {
        repeat(4) {
            val img = runCatching { rdr.acquireLatestImage() }.getOrNull() ?: return
            runCatching { img.close() }
        }
    }

    fun close() {
        openSeq.incrementAndGet()
        closeSessionAndDevice()
        runCatching { thread.quitSafely() }
    }
}
