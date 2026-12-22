package com.filmcamera.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.filmcamera.diagnostics.CrashReporter
import android.os.Bundle
import android.provider.Settings
import android.view.OrientationEventListener
import android.view.KeyEvent
import android.hardware.SensorManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.filmcamera.R
import com.filmcamera.capture.CameraViewModel
import com.filmcamera.capture.DngCapture
import com.filmcamera.data.Prefs
import com.filmcamera.domain.Exposure
import com.filmcamera.domain.GridType
import com.filmcamera.ui.camera.CameraScreen
import com.filmcamera.ui.onboarding.OnboardingScreen
import com.filmcamera.ui.roll.RollScreen
import com.filmcamera.ui.roll.queryPhotos
import com.filmcamera.ui.settings.SettingsScreen
import com.filmcamera.ui.theme.FilmCameraTheme
import com.filmcamera.ui.viewer.RedevelopTweaks
import com.filmcamera.ui.viewer.ViewerScreen
import com.filmcamera.work.DevelopWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.lifecycleScope

private sealed interface Dest {
    data object Camera : Dest
    data object Roll : Dest
    data object Settings : Dest
    data class Viewer(val uris: List<Uri>, val index: Int) : Dest
}

/** Saveable form of [Dest]: "camera" | "roll" | "settings" | ["viewer", index, uri...]. */
private val DestSaver = listSaver<Dest, String>(
    save = { dest ->
        when (dest) {
            Dest.Camera -> listOf("camera")
            Dest.Roll -> listOf("roll")
            Dest.Settings -> listOf("settings")
            is Dest.Viewer -> listOf("viewer", dest.index.toString()) + dest.uris.map { it.toString() }
        }
    },
    restore = { saved ->
        when (saved.firstOrNull()) {
            "roll" -> Dest.Roll
            "settings" -> Dest.Settings
            "viewer" -> Dest.Viewer(
                uris = saved.drop(2).map { Uri.parse(it) },
                index = saved.getOrNull(1)?.toIntOrNull() ?: 0,
            )
            else -> Dest.Camera
        }
    },
)

/**
 * Entry + navigation. Edge-to-edge over the punch-hole cutout (manifest +
 * runtime fallback below); preview extends behind the hole, bars inset.
 * Shutter path (§11.5): RAW capture (never blocked) → WorkManager develop →
 * proof ring updates from real WorkManager progress. A second shot can be
 * taken while an earlier one develops.
 */
class MainActivity : ComponentActivity() {

    /** Immersive: status + navigation bars hidden (transiently restored by swipe). */
    private fun hideSystemBars() {
        val controller = androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    // Real-time device orientation from motion sensors — independent of auto-rotate
    // lock and activity orientation. Snapped with hysteresis; flat keeps last value.
    private var lastSnapOrientation = 0
    private val deviceDegreesState = androidx.compose.runtime.mutableIntStateOf(0)
    private var orientationListener: OrientationEventListener? = null
    /** Latest shutter action (volume/camera keys), refreshed every recomposition. */
    private var volumeShutterAction: (() -> Unit)? = null
    private var cameraKeyFocusAction: (() -> Unit)? = null
    private var isOnCameraDest: Boolean = true

    /**
     * Hardware shutter keys. KEYCODE_CAMERA (e.g. Sony camera button) always shoots
     * (half-press KEYCODE_FOCUS focuses center) on the camera screen; a volume key
     * shoots when Settings -> Shutter button selects it (Volume up by default).
     * The configured key is consumed on both DOWN and UP (and repeats) so the
     * system volume panel never appears; every other key falls through to normal
     * system behaviour.
     */
    private fun handleShutterKey(event: KeyEvent): Boolean {
        if (!isOnCameraDest) return false
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
        // During onboarding (before the SideEffect below runs) no action is bound:
        // don't consume the key, let it fall through to normal volume behaviour.
        if (volumeShutterAction == null && cameraKeyFocusAction == null) return false
        val firstPress = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        return when (event.keyCode) {
            KeyEvent.KEYCODE_CAMERA -> {
                if (firstPress) volumeShutterAction?.invoke()
                true
            }
            KeyEvent.KEYCODE_FOCUS -> {
                if (firstPress) cameraKeyFocusAction?.invoke()
                true
            }
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                Prefs.init(applicationContext)
                val pref = runCatching { Prefs.shutterVolumeKey }.getOrDefault("VOLUME_UP")
                val want = when (pref) {
                    "VOLUME_UP" -> KeyEvent.KEYCODE_VOLUME_UP
                    "VOLUME_DOWN" -> KeyEvent.KEYCODE_VOLUME_DOWN
                    else -> 0
                }
                if (want == 0 || event.keyCode != want) return false
                if (firstPress) {
                    CrashReporter.diag(
                        applicationContext,
                        "key: volume shutter " +
                            (if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) "up" else "down") +
                            " -> shoot",
                    )
                    volumeShutterAction?.invoke()
                }
                // Consume the UP as well: leaving it to the system can surface the
                // volume panel on some OEM builds right after the shot.
                true
            }
            else -> false
        }
    }

    // super.* calls below trip RestrictedApi lint (ComponentActivity methods are
    // in the androidx.core group); suppressing locally is the standard workaround.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (handleShutterKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    @SuppressLint("RestrictedApi")
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (event != null && handleShutterKey(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    @SuppressLint("RestrictedApi")
    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (event != null && handleShutterKey(event)) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onDestroy() {
        orientationListener?.disable()
        orientationListener = null
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        CrashReporter.install(this)
        // No adb on the user's device: surface the previous run's crash (if any)
        // with a Share action so a native/JVM crash can be reported directly.
        CrashReporter.pending(this)?.let { report ->
            runCatching {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Crash report (previous run)")
                    .setMessage(report.take(12000))
                    .setPositiveButton("Share") { _, _ ->
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "FilmCamera crash report")
                            putExtra(Intent.EXTRA_TEXT, report)
                        }
                        runCatching { startActivity(Intent.createChooser(send, "Share crash report")) }
                    }
                    .setNegativeButton("Dismiss") { _, _ -> CrashReporter.clear(this) }
                    .setCancelable(false)
                    .show()
            }
        }
        // Silent re-develop no-op from the previous run: show its breadcrumbs.
        CrashReporter.pendingAnomaly(this)?.let { log ->
            runCatching {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Re-develop diagnostics (previous run)")
                    .setMessage(log.take(12000))
                    .setPositiveButton("Share") { _, _ ->
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "FilmCamera develop diagnostics")
                            putExtra(Intent.EXTRA_TEXT, log)
                        }
                        runCatching { startActivity(Intent.createChooser(send, "Share diagnostics")) }
                        CrashReporter.clearDiag(this)
                    }
                    .setNegativeButton("Dismiss") { _, _ -> CrashReporter.clearDiag(this) }
                    .setCancelable(false)
                    .show()
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            window.attributes.layoutInDisplayCutoutMode =
                if (android.os.Build.VERSION.SDK_INT >= 31)
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        enableEdgeToEdge()
        hideSystemBars()
        orientationListener = object : OrientationEventListener(this, SensorManager.SENSOR_DELAY_NORMAL) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation in 0..359) {
                    lastSnapOrientation = com.filmcamera.domain.Exposure.snapOrientationDegrees(orientation, lastSnapOrientation)
                    deviceDegreesState.intValue = lastSnapOrientation
                }
            }
        }.also { if (it.canDetectOrientation()) it.enable() }
        setContent {
            FilmCameraTheme {
                var granted by remember {
                    mutableStateOf(
                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) ==
                            PackageManager.PERMISSION_GRANTED
                    )
                }
                var onboardingSeen by remember {
                    mutableStateOf(runCatching { Prefs.onboardingSeen }.getOrDefault(false))
                }
                var permissionDenied by remember { mutableStateOf(false) }
                val launcher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { result ->
                    granted = result
                    if (result) {
                        permissionDenied = false
                        Prefs.onboardingSeen = true
                        onboardingSeen = true
                    } else {
                        permissionDenied = true
                    }
                }
                // Develop runs foreground-promoted; without this the notification is
                // suppressed on API 33+ (the FGS itself still works, silently).
                val notifLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { /* result only affects notification visibility */ }
                // Permission can be revoked while backgrounded without process death:
                // recheck on resume instead of trusting the composition-time snapshot.
                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    granted = ContextCompat.checkSelfPermission(
                        this@MainActivity, Manifest.permission.CAMERA,
                    ) == PackageManager.PERMISSION_GRANTED
                }

                val viewModel: CameraViewModel = viewModel()
                LaunchedEffect(Unit) {
                    viewModel.deviceDegreesProvider = { deviceDegreesState.intValue }
                }
                val lifecycleOwner = LocalLifecycleOwner.current
                val uiState by viewModel.uiState.collectAsState()
                var dest by rememberSaveable(stateSaver = DestSaver) { mutableStateOf<Dest>(Dest.Camera) }
                // Hoisted so Roll scroll survives navigation round-trips (the screen
                // composition is disposed by AnimatedContent on every visit).
                val rollGridState = rememberLazyStaggeredGridState()
                val reduceMotion = remember {
                    runCatching {
                        Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
                    }.getOrDefault(false)
                }
                var thumbUri by remember { mutableStateOf<Uri?>(null) }
                // Incremented for every accepted capture (screen shutter, volume or
                // hardware camera key) so the viewfinder blink confirms all of them.
                var shutterPulse by remember { mutableIntStateOf(0) }
                var failedJobs by remember {
                    mutableStateOf(runCatching { Prefs.failedJobs(applicationContext) }.getOrDefault(emptyList()))
                }
                val workInfos by remember {
                    WorkManager.getInstance(applicationContext).getWorkInfosByTagFlow(DevelopWorker.TAG)
                }.collectAsState(initial = emptyList())
                // Serial unique-work chain: the running job is RUNNING and every queued
                // successor waits in BLOCKED (not ENQUEUED) until its prerequisite finishes.
                // Counting only RUNNING/ENQUEUED therefore always reported 1 — include
                // BLOCKED so the camera thumb and Roll show the true queue depth.
                // Ordered by frame number (oldest shot first = queue order).
                val developing = workInfos
                    .filter {
                        it.state == WorkInfo.State.RUNNING ||
                            it.state == WorkInfo.State.ENQUEUED ||
                            it.state == WorkInfo.State.BLOCKED
                    }
                    .sortedBy { DevelopWorker.frameOf(it) ?: Int.MAX_VALUE }
                val latestProgress = developing
                    .firstOrNull { it.state == WorkInfo.State.RUNNING }
                    ?.progress?.getFloat(DevelopWorker.KEY_PROGRESS, 0f)
                val pendingJobs = developing.map { info ->
                    com.filmcamera.ui.roll.PendingJobUi(
                        id = info.id.toString(),
                        frame = DevelopWorker.frameOf(info) ?: 0,
                        progress = info.progress.getFloat(DevelopWorker.KEY_PROGRESS, 0f).coerceIn(0f, 1f),
                        running = info.state == WorkInfo.State.RUNNING,
                        isRedevelop = info.tags.contains(DevelopWorker.TAG_REDEVELOP),
                        targetUri = DevelopWorker.targetOf(info),
                    )
                }
                // Per-photo progress for in-place re-develops (Viewer shows a pill on
                // the current photo and refreshes it when the job succeeds).
                val redevelopProgress = developing
                    .filter { it.tags.contains(DevelopWorker.TAG_REDEVELOP) }
                    .mapNotNull { info ->
                        val target = DevelopWorker.targetOf(info) ?: return@mapNotNull null
                        target to info.progress.getFloat(DevelopWorker.KEY_PROGRESS, 0f).coerceIn(0f, 1f)
                    }
                    .toMap()

                // Single always-enabled back handler: splitting this by destination with
                // enabled flags left a brief window during navigation transitions where
                // NO handler was enabled and the press fell through to the launcher.
                // Back on Camera: press twice within 2s to exit (toast on first press).
                var lastBackAt by remember { mutableLongStateOf(0L) }
                androidx.activity.compose.BackHandler {
                    when (dest) {
                        is Dest.Viewer -> dest = Dest.Roll
                        Dest.Roll, Dest.Settings -> dest = Dest.Camera
                        Dest.Camera -> {
                            val now = System.currentTimeMillis()
                            if (now - lastBackAt < 2000L) {
                                this@MainActivity.finish()
                            } else {
                                lastBackAt = now
                                Toast.makeText(this@MainActivity, "Press back again to exit", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }

                var succeededCount by remember { mutableIntStateOf(0) }
                var viewerRefresh by remember { mutableIntStateOf(0) }
                var seenFailedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
                var failedSeenInit by remember { mutableStateOf(false) }
                LaunchedEffect(dest) {
                    // Returning to Camera: refresh the dock thumbnail (the newest
                    // photo may have been deleted from Roll/Viewer meanwhile).
                    if (dest == Dest.Camera) {
                        thumbUri = withContext(Dispatchers.IO) { queryPhotos(applicationContext).firstOrNull()?.uri }
                    }
                }

                LaunchedEffect(workInfos) {
                    // Surface failures that happen before doWork can record them
                    // (system-cancelled/pre-start failures leave no FailedJob record):
                    // toast the recorded error once per new failed job.
                    val failedNow = workInfos.filter {
                        it.state == WorkInfo.State.FAILED || it.state == WorkInfo.State.CANCELLED
                    }
                    if (!failedSeenInit) {
                        seenFailedIds = failedNow.map { it.id.toString() }.toSet()
                        failedSeenInit = true
                    } else {
                        val fresh = failedNow.filter { it.id.toString() !in seenFailedIds }
                        if (fresh.isNotEmpty()) {
                            seenFailedIds = seenFailedIds + fresh.map { it.id.toString() }
                            fresh.forEach { info ->
                                val reason = info.outputData.getString(DevelopWorker.KEY_ERROR)
                                    ?: if (info.state == WorkInfo.State.CANCELLED) "cancelled before starting" else "unknown error"
                                Toast.makeText(applicationContext, "Develop failed: $reason", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    // Refresh thumbnail only when the number of succeeded jobs actually
                    // increases (any historical success used to retrigger a full scan on
                    // every progress emission).
                    val succeeded = workInfos.count { it.state == WorkInfo.State.SUCCEEDED }
                    if (succeeded > succeededCount) {
                        succeededCount = succeeded
                        // In-place re-develop overwrote the photo in Viewer; bump the
                        // refresh key so the viewer re-decodes the new JPEG/EXIF now.
                        viewerRefresh++
                        thumbUri = withContext(Dispatchers.IO) { queryPhotos(applicationContext).firstOrNull()?.uri }
                    }
                    failedJobs = withContext(Dispatchers.IO) {
                        runCatching { Prefs.failedJobs(applicationContext) }.getOrDefault(emptyList())
                    }
                }

                if (!granted || !onboardingSeen) {
                    OnboardingScreen(
                        needsPermission = !granted,
                        permissionDenied = permissionDenied,
                        onRequestPermission = { launcher.launch(Manifest.permission.CAMERA) },
                        onOpenSystemSettings = {
                            startActivity(
                                Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.fromParts("package", packageName, null),
                                )
                            )
                        },
                        onFinished = {
                            Prefs.onboardingSeen = true
                            onboardingSeen = true
                        },
                    )
                    return@FilmCameraTheme
                }

                LaunchedEffect(Unit) {
                    runCatching { viewModel.setGrid(GridType.valueOf(Prefs.grid)) }
                    launch { viewModel.start(applicationContext) }
                    if (android.os.Build.VERSION.SDK_INT >= 33 &&
                        ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }

                fun shoot() {
                    // Single capture slot: a second tap/key while a capture is in flight
                    // must not allocate a frame or race the ImageReader listener.
                    if (!viewModel.tryStartCapture()) return
                    shutterPulse++
                    lifecycleScope.launch {
                        val state = viewModel.uiState.value
                        val frame = Prefs.nextFrame(applicationContext)
                        // Snapshot the capture-time Keep RAW choice once; this value is
                        // carried in the job's WorkData so a later toggle never changes
                        // what an already-queued shot does.
                        val keepRaw = runCatching { Prefs.keepDng }.getOrDefault(false)
                        CrashReporter.diag(applicationContext, "capture: frame=$frame keepRaw=$keepRaw")
                        try {
                            val rotation = lastSnapOrientation
                            val raw = DngCapture.takeRaw(
                                applicationContext,
                                viewModel::captureRaw,
                                state.film,
                                state.appliedAeBiasEv,
                                state.evComp,
                                state.zoom,
                                frame,
                                rotation,
                                state.sensorRotationDegrees,
                                lens = state.lens.name,
                                zoomRatio = viewModel.currentZoomRatio(),
                                lensMm = viewModel.lensMm.value[state.lens] ?: when (state.lens) {
                                    com.filmcamera.domain.CameraLens.ULTRA_WIDE -> 15
                                    com.filmcamera.domain.CameraLens.TELE -> 85
                                    else -> 23
                                },
                            )
                            // Keep the counter in step with the file actually written
                            // (DngCapture may have advanced past an occupied frame).
                            if (raw.frame != frame) Prefs.setNextFrame(applicationContext, raw.frame + 1)
                            DevelopWorker.enqueue(
                                applicationContext, raw.file, state.film, raw.frame, Prefs.gamut, keepRaw,
                                queueCount = developing.size + 1,
                                appliedBiasEv = state.appliedAeBiasEv,
                                exportDng = Prefs.exportDng,
                                filmEv = com.filmcamera.domain.Exposure.DEFAULT_DEVELOP_EV,  // baseline only; wheel EV already applied by camera (no double-count)
                                rotationCw = com.filmcamera.domain.Exposure.displayRotationCw(state.sensorRotationDegrees, rotation),
                                sceneEv = state.evComp,  // wheel EV only; metering bias is capture-side only (beta.41: excluded from sceneEv — printFactor double-compensated placement-renormalized prints ~1.2EV dark at +2EV bias)
                                starFilterType = com.filmcamera.engine.DEFAULT_STAR_FILTER_TYPE,  // automatic star filter on normal shots
                                png16 = Prefs.outputPng16,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Toast.makeText(applicationContext, getString(R.string.capture_failed), Toast.LENGTH_SHORT).show()
                        } finally {
                            viewModel.markCaptureIdle()
                        }
                    }
                }

                androidx.compose.runtime.SideEffect {
                    isOnCameraDest = dest == Dest.Camera
                    volumeShutterAction = { shoot() }
                    cameraKeyFocusAction = { viewModel.focusAtDisplay(0.5f, 0.5f) }
                }

                // Import an existing DNG (any camera) and develop it through the
                // same pipeline as a capture — pipeline-vs-camera isolation tests.
                fun importRaw(uri: Uri) {
                    lifecycleScope.launch {
                        try {
                            val imp = com.filmcamera.capture.RawImport.importDng(applicationContext, uri)
                            val state = viewModel.uiState.value
                            DevelopWorker.enqueue(
                                applicationContext, imp.file, state.film, imp.frame, Prefs.gamut, true,  // imported RAW always kept (re-developable)
                                queueCount = developing.size + 1,
                                appliedBiasEv = 0f,
                                exportDng = Prefs.exportDng,
                                filmEv = com.filmcamera.domain.Exposure.DEFAULT_DEVELOP_EV,
                                rotationCw = imp.rotationCw,
                                sceneEv = 0f,
                                starFilterType = com.filmcamera.engine.DEFAULT_STAR_FILTER_TYPE,
                                png16 = Prefs.outputPng16,
                            )
                            com.filmcamera.diagnostics.CrashReporter.diag(applicationContext, "import: enqueued frame=${imp.frame} file=${imp.file.name} rot=${imp.rotationCw}")
                            Toast.makeText(applicationContext, "Importing RAW photo…", Toast.LENGTH_SHORT).show()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Toast.makeText(
                                applicationContext,
                                e.message ?: "RAW import failed",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }

                fun redevelop(film: com.filmcamera.domain.Film, dngPath: String, extraEv: Float = 0f, gamutInt: Int = Prefs.gamut, rotationOverride: Int = -1, tweaks: RedevelopTweaks = RedevelopTweaks(), targetUri: String? = null) {
                    try {
                    CrashReporter.diag(applicationContext, "redevelop: enter film=${film.profileId} dng=$dngPath target=$targetUri")
                    if (!java.io.File(dngPath).exists()) {
                        // JPEG-only photo (Keep RAW was off): no DNG to re-develop from.
                        Toast.makeText(applicationContext, getString(R.string.redevelop_need_keep_raw), Toast.LENGTH_LONG).show()
                        return
                    }
                    // In-place re-develop keeps the photo's original frame number (from
                    // its kept DNG or its current file name) instead of consuming a new
                    // one and creating a duplicate photo in Roll.
                    // Re-develop keeps the target photo's format (in-place overwrite):
                    // PNG photos stay PNG, JPEG stay JPEG.
                    val targetPng16 = targetUri?.let { uriStr ->
                        runCatching {
                            applicationContext.contentResolver.query(
                                Uri.parse(uriStr),
                                arrayOf(android.provider.MediaStore.Images.Media.DISPLAY_NAME),
                                null, null, null,
                            )?.use { c -> if (c.moveToFirst()) c.getString(0)?.endsWith(".png", ignoreCase = true) == true else false }
                        }.getOrNull() ?: false
                    } ?: false
                    val frame = Regex("frame_(\\d+)\\.dng$").find(dngPath)?.groupValues?.get(1)?.toIntOrNull()
                        ?: targetUri?.let { uriStr ->
                            runCatching {
                                applicationContext.contentResolver.query(
                                    Uri.parse(uriStr),
                                    arrayOf(android.provider.MediaStore.Images.Media.DISPLAY_NAME),
                                    null, null, null,
                                )?.use { c ->
                                    if (c.moveToFirst()) {
                                        Regex("_(\\d+)\\.(jpe?g|png)$", RegexOption.IGNORE_CASE)
                                            .find(c.getString(0))?.groupValues?.get(1)?.toIntOrNull()
                                    } else null
                                }
                            }.getOrNull()
                        }
                        ?: Prefs.nextFrame(applicationContext)
                    // One sidecar parse for all recorded values. Parse failure / missing
                    // rotation fields fall back to -1 (use the DNG's own orientation tag)
                    // instead of assuming a 90° sensor; bias/scene are finite-clamped.
                    val sidecarJson = runCatching {
                        org.json.JSONObject(java.io.File(dngPath.replace(".dng", ".json")).readText())
                    }.getOrNull()
                    val bias = sidecarJson?.optDouble("appliedAeBiasEv", Exposure.AE_BIAS_EV.toDouble())?.toFloat()
                        ?.takeIf { it.isFinite() }?.coerceIn(-4f, 4f) ?: Exposure.AE_BIAS_EV
                    val capturedWheelSceneEv = sidecarJson?.optDouble("evCompensationEv", 0.0)?.toFloat()
                        ?.takeIf { it.isFinite() }?.coerceIn(-4f, 4f) ?: 0f
                    // Metering bias (sidecar meteringBiasEv) is deliberately NOT added
                    // here (beta.41, D1b triggered by owner beta.39/40 test: every film
                    // looked same-EV and dark): placement already renormalizes capture
                    // exposure, and sceneEv->printFactor compensated a second time
                    // (~1.18EV dark at +2EV metering bias, near-identical pf ratios
                    // across packs). Metering now protects highlights at capture only.
                    val capturedSceneEv = capturedWheelSceneEv
                    val rotationCw = if (rotationOverride >= 0) rotationOverride else {
                        if (sidecarJson == null || !sidecarJson.has("sensorRotation")) -1 else
                            com.filmcamera.domain.Exposure.displayRotationCw(
                                sidecarJson.optInt("sensorRotation", 90),
                                if (sidecarJson.has("rotation")) sidecarJson.optInt("rotation", 0) else 0,
                            )
                    }
                    CrashReporter.diag(applicationContext, "redevelop: enqueue frame=$frame bias=$bias rot=$rotationCw")
                    DevelopWorker.enqueue(
                        applicationContext, java.io.File(dngPath), film, frame, gamutInt, true,
                        queueCount = developing.size + 1,
                        appliedBiasEv = bias,
                        exportDng = Prefs.exportDng,
                        rotationCw = rotationCw,
                        // Automatic baseline + the sheet's rescue EV (dark shots: push +).
                        filmEv = com.filmcamera.domain.Exposure.DEFAULT_DEVELOP_EV +
                            extraEv.coerceIn(Exposure.EV_COMP_MIN, Exposure.EV_COMP_MAX),
                        isRedevelop = true,
                        sceneEv = capturedSceneEv,
                        halationScale = tweaks.halationScale,
                        grainScale = tweaks.grainScale,
                        bloomScale = tweaks.bloomScale,
                        caScale = tweaks.caScale,
                        printExposureCompensationEv = tweaks.printExposureCompensationEv,
                        autoPrintExposure = tweaks.autoPrintExposure,
                        scatterScale = tweaks.scatterScale,
                        halationSize = tweaks.halationSize,
                        boostScale = tweaks.boostScale,
                        grainSize = tweaks.grainSize,
                        dirAmount = tweaks.dirAmount,
                        dirSpread = tweaks.dirSpread,
                        unsharpScale = tweaks.unsharpScale,
                        bwCorrection = tweaks.bwCorrection,
                        printGamma = tweaks.printGamma,
                        printGammaR = tweaks.printGammaR,
                        printGammaG = tweaks.printGammaG,
                        printGammaB = tweaks.printGammaB,
                        lensBlurUm = tweaks.lensBlurUm,
                        scannerBlurUm = tweaks.scannerBlurUm,
                        viewGlare = tweaks.viewGlare,
                        preflashExposure = tweaks.preflashExposure,
                        preflashM = tweaks.preflashM,
                        preflashY = tweaks.preflashY,
                        filtrationM = tweaks.filtrationM,
                        filtrationY = tweaks.filtrationY,
                        diffusionStrength = tweaks.diffusionStrength,
                        diffusionFamily = tweaks.diffusionFamily,
                        diffusionSize = tweaks.diffusionSize,
                        diffusionWarmth = tweaks.diffusionWarmth,
                        starFilterType = tweaks.starFilterType,
                        png16 = targetPng16,
                        paperProfileId = tweaks.paperProfileId,
                        targetUri = targetUri,
                    )
                    // Stay in Viewer on the current photo: the worker overwrites it in
                    // place and the Viewer shows progress + refreshes on success.
                    CrashReporter.diag(applicationContext, "redevelop: enqueued in-place target=$targetUri")
                    } catch (e: Throwable) {
                        // Never die silently on the main thread: a throw here previously
                        // killed the process and relaunched straight back to the Viewer
                        // (saveable dest), looking like "develop does nothing".
                        android.util.Log.e("Redevelop", "redevelop() failed before enqueue", e)
                        CrashReporter.diag(applicationContext, "redevelop: FAILED ${e.javaClass.simpleName}: ${e.message}")
                        Toast.makeText(
                            applicationContext,
                            "Re-develop failed: ${e.javaClass.simpleName}: ${e.message}",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }

                SharedTransitionLayout {
                    AnimatedContent(
                        targetState = dest,
                        transitionSpec = {
                            if (reduceMotion) {
                                fadeIn(tween(120)) togetherWith fadeOut(tween(120))
                            } else {
                                (fadeIn(androidx.compose.animation.core.spring(0.75f, 320f)) + androidx.compose.animation.scaleIn(androidx.compose.animation.core.spring(0.75f, 320f), initialScale = 0.96f)) togetherWith fadeOut(tween(180))
                            }
                        },
                        label = "nav",
                    ) { d ->
                        when (d) {
                            Dest.Camera -> CameraScreen(
                                viewModel = viewModel,
                                onShutter = { shoot() },
                                onOpenRoll = { dest = Dest.Roll },
                                onOpenSettings = { dest = Dest.Settings },
                                developingCount = developing.size,
                                developProgress = latestProgress,
                                thumbUri = thumbUri,
                                shutterPulse = shutterPulse,
                            )
                            Dest.Roll -> RollScreen(
                                onBack = { dest = Dest.Camera },
                                onOpenViewer = { uris, idx -> dest = Dest.Viewer(uris, idx) },
                                onShoot = { dest = Dest.Camera },
                                onImportRaw = { uri -> importRaw(uri) },
                                pendingJobs = pendingJobs,
                                gridState = rollGridState,
                                failedJobs = failedJobs,
                                onRetryFailed = { failed ->
                                    val film = com.filmcamera.domain.Film.entries.firstOrNull { it.profileId == failed.filmProfileId }
                                    val dngFile = java.io.File(failed.dngPath)
                                    if (film != null && dngFile.exists()) {
                                        Prefs.removeFailedJob(applicationContext, failed.jobKey)
                                        failedJobs = failedJobs.filter { it.jobKey != failed.jobKey }
                                        DevelopWorker.enqueue(
                                            applicationContext, dngFile, film, failed.frame, failed.gamut,
                                            failed.keepDng,
                                            queueCount = developing.size + 1,
                                            appliedBiasEv = failed.appliedBiasEv,
                                            exportDng = failed.exportDng,
                                            filmEv = failed.filmEv,
                                            rotationCw = failed.rotationCw,
                                            isRedevelop = failed.isRedevelop,
                                            sceneEv = failed.sceneEv,
                                            halationScale = failed.halationScale,
                                            grainScale = failed.grainScale,
                                            bloomScale = failed.bloomScale,
                                            caScale = failed.caScale,
                                            printExposureCompensationEv = failed.printExposureCompensationEv,
                                            autoPrintExposure = failed.autoPrintExposure,
                                            scatterScale = failed.scatterScale,
                                            halationSize = failed.halationSize,
                                            boostScale = failed.boostScale,
                                            grainSize = failed.grainSize,
                                            dirAmount = failed.dirAmount,
                                            dirSpread = failed.dirSpread,
                                            unsharpScale = failed.unsharpScale,
                                            bwCorrection = failed.bwCorrection,
                                            printGamma = failed.printGamma,
                                            printGammaR = failed.printGammaR,
                                            printGammaG = failed.printGammaG,
                                            printGammaB = failed.printGammaB,
                                            lensBlurUm = failed.lensBlurUm,
                                            scannerBlurUm = failed.scannerBlurUm,
                                            viewGlare = failed.viewGlare,
                                            preflashExposure = failed.preflashExposure,
                                            preflashM = failed.preflashM,
                                            preflashY = failed.preflashY,
                                            filtrationM = failed.filtrationM,
                                            filtrationY = failed.filtrationY,
                                            diffusionStrength = failed.diffusionStrength,
                                            diffusionFamily = failed.diffusionFamily,
                                            diffusionSize = failed.diffusionSize,
                                            diffusionWarmth = failed.diffusionWarmth,
                                            starFilterType = failed.starFilterType,
                                            png16 = failed.png16,
                                            paperProfileId = failed.paperProfileId,
                                            targetUri = failed.targetUri.takeIf { it.isNotBlank() },
                                        )
                                    } else {
                                        Prefs.removeFailedJob(applicationContext, failed.jobKey)
                                        failedJobs = failedJobs.filter { it.jobKey != failed.jobKey }
                                    }
                                },
                                onDismissFailed = { failed ->
                                    Prefs.removeFailedJob(applicationContext, failed.jobKey)
                                    failedJobs = failedJobs.filter { it.jobKey != failed.jobKey }
                                },
                            )
                            Dest.Settings -> SettingsScreen(onBack = { dest = Dest.Camera }, onGridChanged = viewModel::setGrid)
                            is Dest.Viewer -> ViewerScreen(
                                uris = d.uris,
                                initialIndex = d.index,
                                onBack = { dest = Dest.Roll },
                                refreshKey = viewerRefresh,
                                redevelopProgress = redevelopProgress,
                                onRedevelop = { targetUri, film, dng, ev, gamutInt, rotationOverride, tweaks ->
                                    redevelop(film, dng, ev, gamutInt, rotationOverride, tweaks, targetUri.toString())
                                },
                            )
                        }
                    }
                }
            }
        }
    }

}
