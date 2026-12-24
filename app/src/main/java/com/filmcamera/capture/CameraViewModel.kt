package com.filmcamera.capture

import android.content.Context
import android.os.SystemClock
import android.view.Surface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.filmcamera.data.Prefs
import com.filmcamera.domain.CameraLens
import com.filmcamera.domain.CameraUiState
import com.filmcamera.domain.Exposure
import com.filmcamera.domain.Film
import com.filmcamera.domain.FlashMode
import com.filmcamera.domain.GridType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Camera layer on direct Camera2 (Camera2Controller). One session per physical lens
 * on a persistent preview surface; switching reopens that lens only (the path that
 * works on this HAL — CameraX physical binds stall their preview for seconds).
 * Public API is unchanged for the UI: uiState, availableLenses, lensMm, switchLens,
 * onEvCompChanged (real camera exposure compensation), focusAtDisplay, captureRaw.
 */
class CameraViewModel : ViewModel() {

    private val _uiState = MutableStateFlow(CameraUiState())
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    private val _availableLenses = MutableStateFlow<Set<CameraLens>>(emptySet())
    val availableLenses: StateFlow<Set<CameraLens>> = _availableLenses.asStateFlow()

    private val _lensMm = MutableStateFlow<Map<CameraLens, Int>>(emptyMap())
    val lensMm: StateFlow<Map<CameraLens, Int>> = _lensMm.asStateFlow()

    /** Device tilt degrees provider (set by MainActivity from its OrientationEventListener). */
    var deviceDegreesProvider: () -> Int = { 0 }

    private var appContext: Context? = null
    private var controller: Camera2Controller? = null
    private var specs = mutableMapOf<CameraLens, Camera2Controller.LensInfo>()
    private var lensZoomBase = 1f
    private var boundLens: CameraLens = CameraLens.MAIN
    private var switchSeq = 0
    private var switchJob: Job? = null
    private var switchStartMs = 0L
    /** Latest preview surface, stashed so a surface that arrives before the controller
     *  exists (cold-start race) can be replayed instead of being silently dropped. */
    private var pendingSurface: Surface? = null
    /** Texture behind [pendingSurface], kept so its buffer size can be set before a session. */
    private var pendingSurfaceTexture: android.graphics.SurfaceTexture? = null
    /** Latest TextureView size in px (stored only; buffers are resized pre-session). */
    private var viewWpx: Int = 0
    private var viewHpx: Int = 0
    /** Set when the initial openLens timed out/failed with no fallback left; the next
     *  surface delivery retries the open (the usual cause is the race above). */
    private var initialOpenFailed = false
    /** Buffer-size override used by the texture-size retry after a configure failure. */
    private var forcedBufferSize: android.util.Size? = null
    private var bufferFallbackTried = false
    /** Pinch zoom restored from saved session (applied after the initial lens opens). */
    private var restoredZoom: Float? = null
    /** Latest controller open generation; first-frame callbacks for older ones are ignored. */
    @Volatile private var controllerOpenToken = 0
    @Volatile private var started = false

    fun start(appContext: Context) {
        // Guard against a second start() on the retained ViewModel (activity
        // recreation): a second controller would orphan the first one's camera.
        if (started) return
        started = true
        this.appContext = appContext.applicationContext
        // Restore the saved session (film / EV / lens / zoom) synchronously, before the
        // UI composes its pager from uiState — otherwise the pager initializes at the
        // default film and its selection effect overwrites the saved choice.
        if (runCatching { Prefs.saveState }.getOrDefault(false)) {
            val savedFilm = Film.entries.firstOrNull { it.profileId == Prefs.lastFilmId }
            val savedLens = runCatching { CameraLens.valueOf(Prefs.sessionLens) }.getOrNull()
            // Sanitise to the CameraUiState invariant (zoom 1..2): values written by
            // older builds (0.5..4) must never reach copy() and crash-loop startup.
            restoredZoom = Prefs.sessionZoom.takeIf { it.isFinite() }?.coerceIn(1f, 2f)
            // beta.73: in Digital Sim, a restored non-verified stock coerces to
            // Classic Chrome (beta.82: lineup trimmed to Classic Chrome + Velvia).
            // beta.82: in Physics, a restored Digital-only (simOnly) stock coerces to Portra 400.
            val restoredFilm = savedFilm ?: Film.PORTRA_400
            val filmSel = when {
                Prefs.engineMode == com.filmcamera.engine.EngineMode.DIGITAL_SIM &&
                    !restoredFilm.simVerified -> Film.CLASSIC_CHROME
                Prefs.engineMode != com.filmcamera.engine.EngineMode.DIGITAL_SIM &&
                    restoredFilm.simOnly -> Film.PORTRA_400
                else -> restoredFilm
            }
            _uiState.update { st ->
                st.copy(
                    film = filmSel,
                    evComp = Exposure.clampEvComp(Prefs.sessionEv),
                    lens = savedLens ?: st.lens,
                )
            }
        }
        val ctl = Camera2Controller(appContext.applicationContext)
        controller = ctl
        ctl.onFocusResult = { ok ->
            _uiState.update { it.copy(focusState = if (ok) 1 else 3) }
        }
        ctl.onFirstFrame = { seq ->
            // Only the CURRENT switch's first frame may clear isSwitching (a late
            // frame from the previous session must not re-enable the capsule mid-bind).
            if (seq == controllerOpenToken && _uiState.value.isSwitching) {
                _uiState.update { it.copy(isSwitching = false) }
            }
        }
        pendingSurface?.let { surf ->
            if (runCatching { surf.isValid }.getOrDefault(false)) {
                applyBufferSize()
                ctl.setPreviewSurface(surf)
            } else {
                pendingSurface = null
            }
        }
        viewModelScope.launch(Dispatchers.Default) {
            val infos = runCatching { ctl.discover() }.getOrDefault(emptyList())
            // Rank physical sensors by effective focal length instead of fixed
            // thresholds: modern mains are no longer ~23mm (vivo X300 Ultra's main
            // is 35mm), so the old ">34mm = tele" rule classified the 35mm main as
            // TELE and then dropped the real 85mm tele as a duplicate role —
            // leaving only 14mm + 35mm. Sort ascending, collapse the same lens
            // exposed twice (logical parent + physical id), then fill the three
            // selector slots by position.
            val ascending = infos.sortedBy { it.focalMm }
            val distinct = mutableListOf<Camera2Controller.LensInfo>()
            for (info in ascending) {
                val prev = distinct.lastOrNull()
                if (prev != null && info.focalMm <= prev.focalMm * 1.06f) continue
                distinct += info
            }
            val roleOrder = listOf(CameraLens.ULTRA_WIDE, CameraLens.MAIN, CameraLens.TELE)
            val picked: List<Pair<CameraLens, Camera2Controller.LensInfo>> = when {
                distinct.isEmpty() -> emptyList()
                distinct.size == 1 -> listOf(CameraLens.MAIN to distinct[0])
                distinct.size == 2 -> listOf(CameraLens.MAIN to distinct[0], CameraLens.TELE to distinct[1])
                distinct.size == 3 -> distinct.mapIndexed { i, info -> roleOrder[i] to info }
                else -> {
                    val main = distinct.subList(1, distinct.size - 1).minByOrNull { abs(it.mm - 26) } ?: distinct[1]
                    listOf(
                        CameraLens.ULTRA_WIDE to distinct.first(),
                        CameraLens.MAIN to main,
                        CameraLens.TELE to distinct.last(),
                    )
                }
            }
            val found = mutableSetOf<CameraLens>()
            val mm = mutableMapOf<CameraLens, Int>()
            for ((lens, info) in picked) {
                found += lens
                specs[lens] = info
                mm[lens] = info.mm
            }
            _lensMm.value = mm
            _availableLenses.value = found
            if (found.isEmpty()) {
                _uiState.update { it.copy(rawSupported = false) }
                return@launch
            }
            val initial = when {
                _uiState.value.lens in found -> _uiState.value.lens
                CameraLens.MAIN in found -> CameraLens.MAIN
                else -> found.first()
            }
            openLens(initial, seq = ++switchSeq)
            restoredZoom?.let { z ->
                _uiState.update { it.copy(zoom = z) }
                applyBiasAndZoom()
            }
        }
    }

    fun previewSizeForLens(lens: CameraLens): android.util.Size? {
        val info = specs[lens] ?: return null
        return if (viewWpx > 0 && viewHpx > 0) info.bestPreview(viewWpx, viewHpx) else info.previewSize
    }

    /** Latest TextureView size in px (stored only; buffers are sized before any
     *  session is created). A real orientation/resize recreates the TextureView in
     *  the UI (keyed on the frame size), so the session is rebuilt on a fresh
     *  SurfaceTexture with the new buffer — resizing in place left the HAL on
     *  stale geometry and stretched the preview. */
    fun setPreviewViewSize(w: Int, h: Int) {
        viewWpx = w
        viewHpx = h
    }

    /** Set the surface buffer to the lens preview size BEFORE any session is created on it.
     *  Resizing buffers after frames are queued (e.g. on size-change callbacks) leaves the
     *  TextureView stretching a mismatched buffer — the intermittent distorted view. */
    private fun applyBufferSize(lens: CameraLens = _uiState.value.lens) {
        val sz = forcedBufferSize ?: previewSizeForLens(lens) ?: return
        runCatching { pendingSurfaceTexture?.setDefaultBufferSize(sz.width, sz.height) }
    }

    /** Best true SurfaceTexture-class preview size for [lens] (configure-failure fallback). */
    private fun textureBestSize(lens: CameraLens): android.util.Size? {
        val info = specs[lens] ?: return null
        if (info.textureSizes.isEmpty()) return null
        val sorted = info.textureSizes.sortedBy { it.width.toLong() * it.height.toLong() }
        if (viewWpx <= 0 || viewHpx <= 0) return sorted.lastOrNull()
        val target = viewWpx.toLong() * viewHpx.toLong()
        return sorted.firstOrNull { it.width.toLong() * it.height.toLong() >= target } ?: sorted.lastOrNull()
    }

    fun setPreviewSurface(surface: Surface, texture: android.graphics.SurfaceTexture? = null) {
        pendingSurface = surface
        pendingSurfaceTexture = texture
        applyBufferSize()
        val ctl = controller
        if (ctl == null) {
            return
        }
        ctl.setPreviewSurface(surface)
        if (initialOpenFailed) {
            initialOpenFailed = false
            bufferFallbackTried = false
            forcedBufferSize = null
            val lens = _uiState.value.lens
            _uiState.update { it.copy(rawSupported = true) }
            switchJob?.cancel()
            switchJob = viewModelScope.launch { openLens(lens, seq = ++switchSeq) }
        }
    }

    /** Activity resumed (e.g. back from Recents): re-apply buffer size and rebuild
     *  the preview session if it is missing or bound to a stale surface. A dead
     *  controller (camera died/was evicted/paused) re-opens the bound lens. */
    fun onResumePreview() {
        applyBufferSize()
        val ctl = controller ?: return
        if (ctl.needsReopen()) {
            val lens = boundLens
            if (lens in specs) {
                switchJob?.cancel()
                switchJob = viewModelScope.launch { openLens(lens, seq = ++switchSeq) }
                return
            }
        }
        ctl.restartPreviewIfNeeded()
    }

    /** Activity paused: release the camera so other apps/OS can use it (and the
     *  torch cannot stream in the background). State is retained for resume. */
    fun onPausePreview() {
        controller?.pauseCamera()
    }

    fun onPreviewSurfaceDestroyed(st: android.graphics.SurfaceTexture? = null) {
        // A rotated/recreated TextureView can deliver the old texture's destroy
        // after the new surface arrived: never clear the live replacement.
        if (st != null && pendingSurfaceTexture !== st) return
        controller?.clearPreviewSurface()
        runCatching { pendingSurface?.release() }
        pendingSurface = null
        pendingSurfaceTexture = null
    }

    private suspend fun openLens(lens: CameraLens, seq: Int) {
        val ctl = controller ?: return
        val info = specs[lens] ?: return
        applyBufferSize(lens)
        val t0 = SystemClock.elapsedRealtime()
        switchStartMs = t0
        boundLens = lens
        lensZoomBase = 1f
        _uiState.update {
            it.copy(
                lens = lens,
                zoom = 1f,
                focusPoint = null,
                focusState = 0,
                isSwitching = true,
                flashAvailable = info.flashAvailable,
                sensorRotationDegrees = info.sensorRotation,
                sensorAspect = if (info.pixelArray.height() > 0)
                    info.pixelArray.width().toFloat() / info.pixelArray.height() else it.sensorAspect,
            )
        }
        val token = ctl.beginOpenToken()
        controllerOpenToken = token
        val ok = withContext(Dispatchers.IO) { runCatching { ctl.openLens(info, token) }.getOrDefault(false) }
        val dt = SystemClock.elapsedRealtime() - t0
        if (seq != switchSeq) { ; return }
        if (!ok && !bufferFallbackTried) {
            // The chosen buffer size may not be a TextureView-supported stream size on
            // this HAL: retry once with the best true SurfaceTexture size.
            bufferFallbackTried = true
            val fb = textureBestSize(lens)
            if (fb != null && fb != forcedBufferSize) {
                forcedBufferSize = fb
                openLens(lens, seq)
                return
            }
        }
        if (!ok) {
            // Fall back to main physical camera.
            val main = specs[CameraLens.MAIN]
            if (main != null && lens != CameraLens.MAIN) {
                bufferFallbackTried = false
                forcedBufferSize = null
                applyBufferSize(CameraLens.MAIN)
                val token2 = ctl.beginOpenToken()
                controllerOpenToken = token2
                val ok2 = withContext(Dispatchers.IO) { runCatching { ctl.openLens(main, token2) }.getOrDefault(false) }
                if (seq != switchSeq) return
                if (ok2) {
                    boundLens = CameraLens.MAIN
                    lensZoomBase = (info.focalMm / (specs[CameraLens.MAIN]?.focalMm ?: 23f)).coerceAtLeast(0.1f)
                    // Restore the MAIN sensor's own rotation/aspect (the failed lens's
                    // optimistic values must not leak into subsequent shots).
                    _uiState.update {
                        it.copy(
                            lens = CameraLens.MAIN,
                            isSwitching = false,
                            flashAvailable = main.flashAvailable,
                            sensorRotationDegrees = main.sensorRotation,
                            sensorAspect = if (main.pixelArray.height() > 0)
                                main.pixelArray.width().toFloat() / main.pixelArray.height() else it.sensorAspect,
                        )
                    }
                    applyBiasAndZoom()
                    return
                }
            }
            initialOpenFailed = true
            _uiState.update { it.copy(isSwitching = false, rawSupported = false) }
            return
        }
        initialOpenFailed = false
        runCatching { if (Prefs.saveState) Prefs.sessionLens = lens.name }
        applyBiasAndZoom()
        // First-frame callback clears isSwitching; backstop clears it anyway.
        viewModelScope.launch {
            delay(800)
            if (_uiState.value.isSwitching && seq == switchSeq) _uiState.update { it.copy(isSwitching = false) }
        }
    }

    /** Switch lens: serialized; last tap wins. Physical session per lens (Camera2 direct). */
    fun switchLens(lens: CameraLens) {
        // Never tear the session down under an in-flight capture.
        if (_uiState.value.capture == com.filmcamera.domain.CaptureState.Capturing) return
        bufferFallbackTried = false
        forcedBufferSize = null
        val seq = ++switchSeq
        if (lens == boundLens && lens == _uiState.value.lens) {
            // Same pill tapped: if the session is dead this is the recovery path —
            // re-open instead of pretending to re-centre on a black preview.
            if (controller?.needsReopen() == true && lens in specs) {
                switchJob?.cancel()
                switchJob = viewModelScope.launch { openLens(lens, seq) }
                return
            }
            // Drop any pinch offset, re-centre (and clear the now-stale focus reticle).
            _uiState.update { it.copy(zoom = 1f, focusPoint = null, focusState = 0) }
            applyBiasAndZoom()
            return
        }
        if (lens !in _availableLenses.value) {
            return
        }
        switchJob?.cancel()
        switchJob = viewModelScope.launch { openLens(lens, seq) }
    }

    /** Real exposure compensation on the camera: user EV + protective bias, snapped/clamped by device. */
    private fun applyBiasAndZoom() {
        val ctl = controller ?: return
        val info = ctl.current ?: return
        val step = info.aeStep.takeIf { it > 0f } ?: 0.5f
        val total = Exposure.AE_BIAS_EV + _uiState.value.evComp
        val idxTotal = (total / step).roundToInt().coerceIn(info.aeRange.first, info.aeRange.last)
        val idxBias = (Exposure.AE_BIAS_EV / step).roundToInt().coerceIn(info.aeRange.first, info.aeRange.last)
        ctl.setExposureSteps(idxTotal)
        val effZoom = (lensZoomBase * _uiState.value.zoom)
            .coerceIn(info.zoomMin.coerceAtLeast(0.1f), info.zoomMax.coerceAtLeast(1f))
        ctl.setZoom(effZoom)
        _uiState.update { it.copy(appliedAeBiasEv = idxBias * step) }
    }

    fun onFilmSelected(film: Film) {
        _uiState.update { it.copy(film = film) }
        // lastFilm is a Save-State choice: only persist it when Save State is on
        // (toggling it off later must not resurrect a film chosen while it was off).
        appContext?.let { ctx -> runCatching { Prefs.init(ctx); if (Prefs.saveState) Prefs.lastFilmId = film.profileId } }
    }

    /** Flashlight torch on/off (always-on while enabled; no shutter trigger). */
    fun setFlashOn(on: Boolean) {
        if (on && specs[boundLens]?.flashAvailable == false) {
            _uiState.update { it.copy(flash = FlashMode.Off) }
            return
        }
        _uiState.update { it.copy(flash = if (on) FlashMode.On else FlashMode.Off) }
        controller?.setTorch(on)
    }

    fun onEvCompChanged(ev: Float) {
        _uiState.update { it.copy(evComp = Exposure.clampEvComp(ev)) }
        runCatching { if (Prefs.saveState) Prefs.sessionEv = _uiState.value.evComp }
        applyBiasAndZoom() // live preview brightens/darkens immediately
    }

    /** Set the focus ring position (layout fraction) without starting metering. */
    fun onFocusAt(xFraction: Float, yFraction: Float, focusState: Int) {
        _uiState.update {
            it.copy(focusPoint = xFraction.coerceIn(0f, 1f) to yFraction.coerceIn(0f, 1f), focusState = focusState)
        }
    }

    fun clearFocusIndicator() = _uiState.update { it.copy(focusPoint = null) }

    /** Tap-to-focus at a display fraction; rotation handled inside the controller.
     *  Only shows the searching reticle when a live session accepted the request
     *  (tap before bind/switch previously stuck a permanent searching ring). */
    fun focusAtDisplay(fx: Float, fy: Float) {
        val accepted = controller?.focusAtDisplay(
            fx.coerceIn(0f, 1f), fy.coerceIn(0f, 1f),
            Exposure.displayRotationCw(_uiState.value.sensorRotationDegrees, deviceDegreesProvider()),
        ) ?: false
        if (accepted) {
            _uiState.update { it.copy(focusPoint = fx.coerceIn(0f, 1f) to fy.coerceIn(0f, 1f), focusState = 0) }
        } else {
            _uiState.update { it.copy(focusPoint = null, focusState = 0) }
        }
    }

    fun setGrid(grid: GridType) = _uiState.update { it.copy(grid = grid) }

    fun markCaptureStarted() = _uiState.update { it.copy(capture = com.filmcamera.domain.CaptureState.Capturing) }
    fun markCaptureIdle() = _uiState.update { it.copy(capture = com.filmcamera.domain.CaptureState.Idle) }

    /**
     * Atomically claim the single capture slot. Returns false when a capture is
     * already in flight (double-tap / hardware key bounce) — the caller must not
     * allocate a frame number or touch the controller in that case.
     */
    fun tryStartCapture(): Boolean {
        if (_uiState.value.capture == com.filmcamera.domain.CaptureState.Capturing) return false
        markCaptureStarted()
        return true
    }

    /** Capture one RAW frame to [file] from the currently open lens session. */
    suspend fun captureRaw(file: File): RawCaptureOutcome {
        // Beta.35 metering v2 (design 3.5): highlight target by pack class.
        controller?.rawMeterTarget = if (_uiState.value.film.path == com.filmcamera.domain.FilmPath.POSITIVE_SCAN) {
            com.filmcamera.domain.Exposure.RAW_METER_TARGET_SLIDE
        } else {
            com.filmcamera.domain.Exposure.RAW_METER_TARGET_NEG
        }
        // beta.64 Stage 8a (Mode B only): per-film DR capture bias (preview +
        // metering frame + stills) and whiteEv-derived highlight target.
        // Mode A: both zero -> every comp/target path is legacy verbatim.
        val isDigitalSim = runCatching {
            com.filmcamera.data.Prefs.engineMode == com.filmcamera.engine.EngineMode.DIGITAL_SIM
        }.getOrDefault(false)
        if (isDigitalSim) {
            val defs = com.filmcamera.domain.DigitalSimDefaults.forFilm(_uiState.value.film)
            // beta.82 T2: explicit DR200/400 capture underexposes by n EV on top
            // of the recipe drEv; develop gains it back (sidecar drGainEv).
            val drN = when (com.filmcamera.data.Prefs.drMode) { 200 -> 1f; 400 -> 2f; else -> 0f }
            controller?.drBiasEv = defs.drEv - drN
            controller?.drCaptureGainEv = drN
            controller?.meterWhiteTarget = com.filmcamera.domain.Exposure.whiteMeterTarget(defs.whiteEv)
        } else {
            controller?.drBiasEv = 0f
            controller?.drCaptureGainEv = 0f
            controller?.meterWhiteTarget = 0f
        }
        return controller?.captureRaw(file) ?: RawCaptureOutcome(false)
    }

    /**
     * HDR bracket (post-beta.85 local): capture [files] at [evOffsets] EV
     * sequentially through the single-frame path (stillCompExtraSteps added
     * to still AE comp only; preview untouched, metering per frame).
     * Actual gains are derived from RESULT exposure products relative to
     * the 0 EV frame, falling back to requested offsets when absent.
     */
    suspend fun captureBracket(files: List<File>, evOffsets: List<Float>): BracketCaptureOutcome {
        val refIdx = evOffsets.indexOf(0f).let { if (it < 0) 0 else it }
        val outcomes = mutableListOf<RawCaptureOutcome>()
        try {
            for ((i, ev) in evOffsets.withIndex()) {
                if (i >= files.size) break
                controller?.stillCompExtraSteps = controller?.compStepsForEv(ev) ?: 0
                outcomes += captureRaw(files[i])
            }
        } finally {
            controller?.stillCompExtraSteps = 0
        }
        val ref = outcomes.getOrNull(refIdx) ?: RawCaptureOutcome(false)
        val refProd = ref.exposureProduct
        val gains = evOffsets.mapIndexed { i, ev ->
            val p = outcomes.getOrNull(i)?.exposureProduct ?: 0.0
            if (p > 0 && refProd > 0) (Math.log(p / refProd) / Math.log(2.0)).toFloat() else ev
        }
        val firstOk = outcomes.firstOrNull { it.ok }
        return BracketCaptureOutcome(
            ok = ref.ok || firstOk != null,
            ref = if (ref.ok) ref else (firstOk ?: ref),
            gainEv = gains,
            outcomes = outcomes,
        )
    }

    fun currentZoomRatio(): Float = (lensZoomBase * _uiState.value.zoom).coerceAtLeast(0.1f)

    override fun onCleared() {
        controller?.close()
        super.onCleared()
    }

}
