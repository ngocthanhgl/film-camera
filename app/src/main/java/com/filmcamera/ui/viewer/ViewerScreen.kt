package com.filmcamera.ui.viewer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextAlign
import com.filmcamera.ui.AppIcon
import com.filmcamera.ui.AppIcons


import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.filmcamera.diagnostics.CrashReporter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.unit.sp
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.filmcamera.R
import com.filmcamera.data.Prefs
import com.filmcamera.domain.Exposure
import com.filmcamera.domain.Film
import com.filmcamera.domain.FilmPath
import com.filmcamera.engine.DEFAULT_STAR_FILTER_TYPE
import com.filmcamera.engine.DEFAULT_VIEW_GLARE
import com.filmcamera.engine.DevelopRequest
import com.filmcamera.engine.EngineParams
import com.filmcamera.domain.DigitalSimDefaults
import com.filmcamera.domain.SpektraDevelop
import com.filmcamera.engine.EngineMode
import com.filmcamera.engine.displayLabel
import com.filmcamera.engine.NativeFilmEngine
import com.filmcamera.engine.STAR_FILTER_OFF
import com.filmcamera.engine.OutputGamut
import com.filmcamera.ui.GlassColor
import com.filmcamera.ui.IosTopBar
import com.filmcamera.ui.IosSegmented
import com.filmcamera.ui.Muted55
import com.filmcamera.ui.ToolbarGlyph
import com.filmcamera.ui.ToolbarGlyphIcon
import com.filmcamera.ui.TopBarTitle
import com.filmcamera.ui.glass
import com.filmcamera.ui.lastFilmAccent
import com.filmcamera.ui.rememberReduceMotionFromSettings
import com.filmcamera.ui.roll.parseFilmLabel
import com.filmcamera.ui.theme.FilmTokens
import com.filmcamera.ui.theme.bottomSystemInset
import com.filmcamera.ui.theme.topSystemInset
import com.filmcamera.work.MediaSaver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Apply EXIF orientation exactly once (our JPEGs are pre-rotated with EXIF=1; older shots may differ). */
private fun rotateByExif(context: android.content.Context, uri: Uri, bmp: Bitmap): Bitmap {
    val orientation = runCatching {
        context.contentResolver.openInputStream(uri)?.use {
            androidx.exifinterface.media.ExifInterface(it)
                .getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL)
        } ?: androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
    }.getOrDefault(androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL)
    if (orientation == androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL) return bmp
    val m = Matrix()
    when (orientation) {
        androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
        androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
        androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
        androidx.exifinterface.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
        androidx.exifinterface.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
        androidx.exifinterface.media.ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
        androidx.exifinterface.media.ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
        else -> return bmp
    }
    return runCatching { Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true) }.getOrDefault(bmp)
}

private fun decodeSampled(context: android.content.Context, uri: Uri, maxPx: Int = 2000): Bitmap? {
    // A photo deleted/corrupted under us must degrade to "unavailable", not crash
    // the viewer (openInputStream throws FileNotFoundException on stale URIs).
    return runCatching {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        var sample = 1
        while (opts.outWidth / sample > maxPx * 2 || opts.outHeight / sample > maxPx * 2) sample *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o2) } ?: return null
        rotateByExif(context, uri, bmp)
    }.getOrNull()
}

private data class PhotoMeta(
    val film: String?,
    val engine: String?,
    val engineMode: String?,
    val packHash: String?,
    val dateMs: Long?,
    val width: Int,
    val height: Int,
    val sizeBytes: Long,
)

private fun parseMeta(context: android.content.Context, uri: Uri): PhotoMeta {
    var film: String? = null; var engine: String? = null; var engineMode: String? = null; var hash: String? = null
    var dateMs: Long? = null; var w = 0; var h = 0; var size = 0L
    runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val exif = androidx.exifinterface.media.ExifInterface(input)
            val desc = exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_IMAGE_DESCRIPTION)
            val parts = desc?.split(Regex("[·?|]"))?.map { it.trim() } ?: emptyList()
            film = parseFilmLabel(desc)
            engine = parts.getOrNull(2)?.takeIf { it.isNotEmpty() }
            engineMode = parts.getOrNull(4)?.takeIf { it.isNotEmpty() }
            hash = parts.getOrNull(3)?.removePrefix("pack")?.trim()
            val dt = exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME_ORIGINAL)
                ?: exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME)
            dateMs = dt?.let {
                runCatching { SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(it)?.time }.getOrNull()
            }
        }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        w = opts.outWidth; h = opts.outHeight
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { size = it.length }
    }
    return PhotoMeta(film, engine, engineMode, hash, dateMs, w, h, size)
}

/**
 * Resolve the kept DNG for a photo. Primary source is the DNG index file; if the
 * index entry is missing (lost mapping, older build), fall back to the DNG store
 * itself: capture JPEGs are named FC_<Film>_<frame>.jpg and their DNG lives at
 * files/dng/<film>/frame_<frame>.dng. Frame numbers come from one global counter,
 * so they are unique across film folders. A hit heals the index.
 */
private fun resolveKeptDng(context: android.content.Context, uri: Uri): String? {
    val key = uri.toString()
    Prefs.dngForUri(context, key)?.let { if (File(it).exists()) return it }
    val displayName = runCatching {
        context.contentResolver.query(
            uri, arrayOf(MediaStore.Images.Media.DISPLAY_NAME), null, null, null,
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull() ?: return null
    val frame = Regex("_(\\d+)\\.(jpe?g|png)$", RegexOption.IGNORE_CASE)
        .find(displayName)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return null
    val wanted = "frame_" + "%04d".format(Locale.US, frame) + ".dng"
    val hit = File(context.filesDir, "dng").listFiles()?.asSequence()
        ?.filter { it.isDirectory }
        ?.mapNotNull { dir -> dir.listFiles()?.firstOrNull { it.isFile && it.name == wanted } }
        ?.firstOrNull { it.exists() }
        ?: return null
    runCatching { Prefs.putDngForUri(context, key, hit.absolutePath) }
    return hit.absolutePath
}

/**
 * Photo detail — edge-to-edge image, iOS glass toolbar, paged swiping, hold-to-compare.
 * uris: full roll order (newest first); initialIndex selects the opened photo.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ViewerScreen(
    uris: List<Uri>,
    initialIndex: Int,
    onBack: () -> Unit,
    refreshKey: Int = 0,
    redevelopProgress: Map<String, Float> = emptyMap(),
    onRedevelop: (Uri, Film, String, Float, Int, Int, RedevelopTweaks, Boolean) -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val accent = lastFilmAccent()
    val reduceMotion = rememberReduceMotionFromSettings()
    val scope = rememberCoroutineScope()
    Prefs.init(context)
    val hapticsOn = Prefs.haptics
    // Local mutable page list: deleting a photo stays in the viewer on the
    // next photo instead of bouncing back to the gallery.
    var pages by remember(uris) { mutableStateOf(uris) }
    LaunchedEffect(pages.isEmpty()) { if (pages.isEmpty()) onBack() }
    val pagerState = rememberPagerState(initialPage = initialIndex.coerceIn(0, (uris.size - 1).coerceAtLeast(0))) { pages.size }
    val currentUri = pages.getOrNull(pagerState.currentPage.coerceIn(0, (pages.size - 1).coerceAtLeast(0))) ?: return
    // Re-develop/compare need the kept DNG to actually exist (Keep RAW off at shoot
    // time deletes it) — grey those actions out for JPEG-only photos. Resolved fresh
    // (index file + DNG-store fallback) and rechecked on resume, so a RAW kept by
    // the latest shot is immediately re-developable without restarting the app.
    var dngRecheck by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { dngRecheck++ }
    val keptDngPath = remember(currentUri, dngRecheck) { resolveKeptDng(context, currentUri) }
    // Re-parsed on refreshKey so an in-place re-develop updates the film/label/date.
    var currentMeta by remember(currentUri) { mutableStateOf<PhotoMeta?>(null) }
    LaunchedEffect(currentUri, refreshKey) {
        currentMeta = withContext(Dispatchers.IO) { parseMeta(context, currentUri) }
    }
    var photoZoomed by remember { mutableStateOf(false) }
    LaunchedEffect(pagerState.currentPage) { photoZoomed = false }
    var showInfo by remember { mutableStateOf(false) }
    var showRedevelop by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var developRequested by remember(currentUri) { mutableStateOf(false) }
    val trackedRedevelopActive = redevelopProgress[currentUri.toString()] != null
    LaunchedEffect(trackedRedevelopActive) { if (trackedRedevelopActive) developRequested = false }
    LaunchedEffect(refreshKey, currentUri) { developRequested = false }
    androidx.activity.compose.BackHandler(enabled = showInfo) { showInfo = false }
    androidx.activity.compose.BackHandler(enabled = showRedevelop) { showRedevelop = false }
    androidx.activity.compose.BackHandler(enabled = showDeleteConfirm) { showDeleteConfirm = false }
    val filmInfoDesc = stringResource(R.string.film_info)
    val compareHoldDesc = stringResource(R.string.compare_hold)
    val developDesc = stringResource(R.string.develop)
    var neutralBitmapState by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var neutralUriState by remember { mutableStateOf<Uri?>(null) }
    var showingNeutral by remember { mutableStateOf(false) }
    var compareEngaged by remember { mutableStateOf(false) }  // beta.83: tap-toggle state (button + photo long-press share it)
    // Invalidates in-flight neutral renders: bumped on release and on page change so a
    // late completion can never flip the image to neutral after the finger is up.
    var compareToken by remember { mutableIntStateOf(0) }
    LaunchedEffect(currentUri, refreshKey) {
        compareToken++
        showingNeutral = false
        compareEngaged = false
    }

    val releaseNeutral: () -> Unit = {
        compareToken++
        showingNeutral = false
        compareEngaged = false
    }
    val engageNeutral: () -> Unit = {
            if (!showInfo) {
                    compareEngaged = true
            if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.Confirm)
            Prefs.compareHintShown = true
            val dngPath = Prefs.dngForUri(context, currentUri.toString())
            if (dngPath != null) {
                val myToken = ++compareToken
                scope.launch {
                    val out = File(context.cacheDir, "neutral_${currentUri.lastPathSegment}_$myToken.rgb")
                    val bias = runCatching {
                        val sidecar = File(dngPath.replace(".dng", ".json"))
                        org.json.JSONObject(sidecar.readText()).optDouble("appliedAeBiasEv", Exposure.AE_BIAS_EV.toDouble()).toFloat()
                    }.getOrDefault(Exposure.AE_BIAS_EV)
                    // Same display rotation as the film render, or the neutral
                    // image lands rotated 90° away and can't be compared.
                    val rotationCw = runCatching {
                        val j = org.json.JSONObject(File(dngPath.replace(".dng", ".json")).readText())
                        if (j.has("sensorRotation")) {
                            Exposure.displayRotationCw(j.optInt("sensorRotation", 90), j.optInt("rotation", 0))
                        } else -1
                    }.getOrDefault(-1)
                    val ok = NativeFilmEngine(context).developNeutral(
                        File(dngPath), out,
                        if (Prefs.gamut == 1) OutputGamut.DISPLAY_P3 else OutputGamut.SRGB, bias, rotationCw,
                    )
                    if (ok && myToken == compareToken) {
                        neutralBitmapState = withContext(Dispatchers.IO) {
                            runCatching { MediaSaver.toBitmap(MediaSaver.readRgbFile(out)) }.getOrNull()
                        }
                        neutralUriState = currentUri
                        showingNeutral = myToken == compareToken && neutralBitmapState != null
                    }
                    out.delete()
                    File(out.absolutePath + ".debug.json").delete()
                }
            }
            }
    }

    val dateTitle = currentMeta?.dateMs?.let { SimpleDateFormat("d MMM yyyy", Locale.US).format(Date(it)) } ?: ""
    val timePart = currentMeta?.dateMs?.let { SimpleDateFormat("HH:mm", Locale.US).format(Date(it)) } ?: ""
    val filmPart = currentMeta?.film ?: "FilmCamera"
    val subtitle = if (timePart.isEmpty()) filmPart else "$filmPart · $timePart"

    Column(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                userScrollEnabled = !photoZoomed,
            ) { page ->
                val pageUri = pages.getOrNull(page) ?: return@HorizontalPager
                ViewerPage(
                    uri = pageUri,
                    neutralBitmap = if (showingNeutral && neutralUriState == pageUri) neutralBitmapState else null,
                    refreshKey = refreshKey,
                    onZoomedChange = { photoZoomed = it },
                    onDismissDown = onBack,
                    reduceMotion = reduceMotion,
                    onLongPressPhoto = engageNeutral,
                    onLongPressEnd = releaseNeutral,
                )
            }
            // In-place re-develop progress for the visible photo (stays on this photo;
            // controls remain usable for another pass once it finishes).
            val activeRedevelop = redevelopProgress[currentUri.toString()]
            if (activeRedevelop != null && !showInfo) {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 14.dp)
                        .glass(RoundedCornerShape(50))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        progress = { activeRedevelop.coerceIn(0f, 1f) },
                        modifier = Modifier.size(14.dp), color = accent, strokeWidth = 1.5.dp,
                        trackColor = accent.copy(alpha = 0.25f),
                    )
                    Text(
                        "Developing", color = Color.White, style = FilmTokens.CaptionStyle,
                        maxLines = 1, softWrap = false,
                    )
                }
            }
            // Top bar (fades with bars)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = topSystemInset()),
            ) {
                IosTopBar(
                    onBack = onBack,
                    backDescription = stringResource(R.string.back_action),
                    trailing = {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .glass(androidx.compose.foundation.shape.CircleShape)
                                .clickable {
                                    showInfo = true
                                    showRedevelop = false
                                    showDeleteConfirm = false
                                    showingNeutral = false
                                    compareToken++
                                }
                                .semantics { contentDescription = filmInfoDesc },
                            contentAlignment = Alignment.Center,
                        ) {
                            ToolbarGlyphIcon(ToolbarGlyph.INFO, Color.White, Modifier.size(20.dp))
                        }
                    },
                ) {
                    TopBarTitle(title = dateTitle.ifEmpty { "Photo" }, subtitle = subtitle)
                }
            }
            // Photo info as an in-place panel (not a separate window) so the
            // immersive system bars stay hidden while it is shown.
            if (showInfo) {
                Box(
                    modifier = Modifier.fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable { showInfo = false },
                ) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                            .background(Color(0xFF1C1C1E))
                            .clickable(
                                indication = null,
                                interactionSource = remember { MutableInteractionSource() },
                            ) {}
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        Box(
                            Modifier.align(Alignment.CenterHorizontally).padding(bottom = 10.dp)
                                .size(width = 36.dp, height = 4.dp)
                                .clip(RoundedCornerShape(50))
                                .background(Color.White.copy(alpha = 0.3f)),
                        )
                        val m = currentMeta
                        InfoRow("Film", m?.film ?: "—")
                        InfoRow("Engine", m?.engine ?: "—")
                        InfoRow("Data pack", m?.packHash?.take(12) ?: "—")
                        InfoRow("Captured", m?.dateMs?.let {
                            SimpleDateFormat("d MMM yyyy, HH:mm", Locale.US).format(Date(it))
                        } ?: "—")
                        InfoRow("Size", if (m != null && m.width > 0) "${m.width} × ${m.height}" else "—")
                        InfoRow("File", if ((m?.sizeBytes ?: 0) > 0) "${(m!!.sizeBytes / 1024)} KB" else "—")
                        Box(modifier = Modifier.padding(bottom = bottomSystemInset()))
                    }
                }
            }
        }

        // Bottom glass toolbar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = bottomSystemInset() + 12.dp)
                .glass(RoundedCornerShape(50))
                .height(68.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ViewerToolButton(
                glyph = ToolbarGlyph.SHARE, caption = stringResource(R.string.share),
                tint = Color.White, modifier = Modifier.weight(1f),
            ) {
                if (showInfo) return@ViewerToolButton
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "image/*"; putExtra(Intent.EXTRA_STREAM, currentUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(intent, null))
            }
            CompareButton(
                uri = currentUri,
                enabled = keptDngPath != null,
                tint = Color.White, modifier = Modifier.weight(1f),
                engaged = compareEngaged,
                onEngaged = engageNeutral,
                onReleased = releaseNeutral,
            )
            ViewerToolButton(
                glyph = ToolbarGlyph.REDEVELOP, caption = stringResource(R.string.develop),
                tint = Color.White, modifier = Modifier.weight(1f),
                enabled = !showInfo,
            ) {
                if (keptDngPath == null) {
                    // JPEG-only photo (Keep RAW was off at capture): stay pressable and
                    // tell the user how to make shots re-developable instead of doing nothing.
                    Toast.makeText(context, R.string.redevelop_need_keep_raw, Toast.LENGTH_LONG).show()
                } else {
                    showRedevelop = true
                    showInfo = false
                    showDeleteConfirm = false
                }
            }
            ViewerToolButton(
                glyph = ToolbarGlyph.DELETE, caption = stringResource(R.string.delete),
                tint = Color(0xFFFF6B5E), modifier = Modifier.weight(1f),
                enabled = !showInfo,
            ) {
                showDeleteConfirm = true
                showInfo = false
                showRedevelop = false
            }
        }
    }

    if (showRedevelop) {
        RedevelopSheet(
            dngPath = keptDngPath,
            photoKey = currentUri.toString(),
            photoUri = currentUri,
            refreshKey = refreshKey,
            initialFilm = Film.fromLabel(currentMeta?.film),
            initialEngineMode = when (currentMeta?.engineMode) {
                "Digital" -> EngineMode.DIGITAL_SIM
                else -> EngineMode.SPEKTRAFILM
            },
            isDeveloping = developRequested || redevelopProgress[currentUri.toString()] != null,
            onDismiss = { showRedevelop = false },
            onDevelop = { film, ev, gamutInt, rotationCw, tweaks ->
                showRedevelop = false
                // Develop creates a new full-resolution JPEG. Automatic previews
                // stay cache-only inside the sheet and never touch MediaStore.
                if (keptDngPath != null) {
                developRequested = true
                onRedevelop(currentUri, film, keptDngPath, ev, gamutInt, rotationCw, tweaks, true)
            }
            },
        )
    }

    if (showDeleteConfirm) {
        Box(
            modifier = Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable { showDeleteConfirm = false },
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 40.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xFF1C1C1E))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                    ) {}
                    .padding(20.dp),
            ) {
                Text(stringResource(R.string.delete), color = Color.White, style = FilmTokens.BodyStyle, maxLines = 1)
                Text(
                    stringResource(R.string.delete_confirm), color = Muted55, style = FilmTokens.CaptionStyle,
                    modifier = Modifier.padding(top = 8.dp), maxLines = 3,
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.cancel), color = accent,
                        modifier = Modifier.clickable { showDeleteConfirm = false }.padding(12.dp),
                        maxLines = 1, softWrap = false,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stringResource(R.string.delete), color = Color(0xFFFF6B5E),
                        modifier = Modifier.clickable {
                            showDeleteConfirm = false
                            val deleted = currentUri
                            context.contentResolver.delete(deleted, null, null)
                            Prefs.removeRedevelopState(context, deleted.toString())
                            val newPages = pages - deleted
                            pages = newPages
                            if (newPages.isNotEmpty()) {
                                scope.launch {
                                    pagerState.scrollToPage(
                                        pagerState.currentPage.coerceAtMost(newPages.size - 1)
                                    )
                                }
                            }
                        }.padding(12.dp),
                        maxLines = 1, softWrap = false,
                    )
                }
            }
        }
    }
    @Suppress("UNUSED_EXPRESSION") scope
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().height(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Muted55, style = FilmTokens.BodyStyle, modifier = Modifier.weight(1f), maxLines = 1, softWrap = false)
        Text(value, color = Color.White, style = FilmTokens.BodyStyle, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun ViewerToolButton(
    glyph: ToolbarGlyph,
    caption: String,
    tint: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Column(
        modifier = modifier
            .height(64.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = caption },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        ToolbarGlyphIcon(glyph, if (enabled) tint else tint.copy(alpha = 0.4f), Modifier.size(22.dp))
        Text(
            caption, color = if (enabled) Muted55 else Muted55.copy(alpha = 0.5f),
            style = FilmTokens.DataTextStyle, fontSize = FilmTokens.DataTextStyle.fontSize,
            maxLines = 1, softWrap = false, modifier = Modifier.padding(top = 2.dp),
        )
    }
}

/** Tap-to-compare button (beta.83): tap toggles neutral/raw preview on/off. */
@Composable
private fun CompareButton(
    uri: Uri,
    enabled: Boolean = true,
    tint: Color,
    modifier: Modifier = Modifier,
    engaged: Boolean = false,
    onEngaged: () -> Unit,
    onReleased: () -> Unit,
) {
    val curEngaged by rememberUpdatedState(engaged)
    val caption = stringResource(R.string.compare_caption)
    val compareHoldDesc = stringResource(R.string.compare_hold)
    Column(
        modifier = modifier
            .height(64.dp)
            .then(
                if (enabled) Modifier.pointerInput(uri) {
                    detectTapGestures(onTap = {
                        if (curEngaged) onReleased() else onEngaged()
                    })
                } else Modifier,
            )
            .semantics {
                contentDescription = compareHoldDesc
                if (enabled) {
                    onClick {
                        if (curEngaged) onReleased() else onEngaged()
                        true
                    }
                }
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        ToolbarGlyphIcon(
            ToolbarGlyph.COMPARE,
            when {
                !enabled -> tint.copy(alpha = 0.35f)
                engaged -> tint
                else -> tint.copy(alpha = 0.85f)
            },
            Modifier.size(22.dp),
        )
        Text(
            caption,
            color = if (enabled) Muted55 else Muted55.copy(alpha = 0.45f),
            style = FilmTokens.DataTextStyle,
            maxLines = 1, softWrap = false, modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun ViewerPage(
    uri: Uri,
    neutralBitmap: Bitmap? = null,
    refreshKey: Int = 0,
    onZoomedChange: (Boolean) -> Unit,
    onDismissDown: () -> Unit,
    reduceMotion: Boolean,
    onLongPressPhoto: () -> Unit = {},
    onLongPressEnd: () -> Unit = {},
) {
    val context = LocalContext.current
    var loadFailed by remember(uri) { mutableStateOf(false) }
    // Keep the old frame visible while an in-place re-develop reloads (refreshKey),
    // so the photo updates without a white/spinner flash; reset on page change.
    var bitmap by remember(uri) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(uri, refreshKey) {
        val decoded = withContext(Dispatchers.IO) { decodeSampled(context, uri) }
        if (decoded != null) {
            bitmap = decoded
            loadFailed = false
        } else if (bitmap == null) {
            loadFailed = true
        }
    }
    val bmp = neutralBitmap ?: bitmap
    val currentBmp by rememberUpdatedState(bmp)
    val scope = rememberCoroutineScope()
    // Gesture-driven transform lives in Animatables: pinch snaps directly (no lag),
    // double-tap animates to its target. Offsets are clamped to the scaled content.
    val scaleA = remember(uri) { Animatable(1f) }
    val offXA = remember(uri) { Animatable(0f) }
    val offYA = remember(uri) { Animatable(0f) }
    LaunchedEffect(scaleA.value) { onZoomedChange(scaleA.value > 1.01f) }
    var dismissDy by remember(uri) { mutableStateOf(0f) }
    var dragging by remember(uri) { mutableStateOf(false) }
    var boxW by remember(uri) { mutableStateOf(1) }
    var boxH by remember(uri) { mutableStateOf(1) }

    fun clampedOffsets(s: Float, ox: Float, oy: Float): Pair<Float, Float> {
        val b = currentBmp
        val bw = boxW.coerceAtLeast(1).toFloat()
        val bh = boxH.coerceAtLeast(1).toFloat()
        val fitW: Float; val fitH: Float
        if (b != null && b.width > 0 && b.height > 0) {
            val imgAspect = b.width.toFloat() / b.height.toFloat()
            if (imgAspect > bw / bh) { fitW = bw; fitH = bw / imgAspect } else { fitH = bh; fitW = bh * imgAspect }
        } else { fitW = bw; fitH = bh }
        val maxX = ((fitW * s - bw) / 2f).coerceAtLeast(0f)
        val maxY = ((fitH * s - bh) / 2f).coerceAtLeast(0f)
        return ox.coerceIn(-maxX, maxX) to oy.coerceIn(-maxY, maxY)
    }

    val animatedDismiss by animateFloatAsState(
        targetValue = if (dragging) dismissDy else 0f,
        animationSpec = if (reduceMotion) tween(100) else spring(dampingRatio = 0.75f, stiffness = 320f),
        label = "dismissSpring",
    )
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { boxW = it.width.coerceAtLeast(1); boxH = it.height.coerceAtLeast(1) }
            .pointerInput(uri) {
                var longHeld = false
                detectTapGestures(
                    onPress = { _ ->
                        tryAwaitRelease()
                        if (longHeld) { longHeld = false; onLongPressEnd() }
                    },
                    onLongPress = {
                        longHeld = true
                        onLongPressPhoto()
                    },
                    onDoubleTap = { tap ->
                        scope.launch {
                            val spec = if (reduceMotion) tween<Float>(100) else spring<Float>(dampingRatio = 0.85f, stiffness = 320f)
                            if (scaleA.value > 1.5f) {
                                dismissDy = 0f
                                launch { scaleA.animateTo(1f, spec) }
                                launch { offXA.animateTo(0f, spec) }
                                launch { offYA.animateTo(0f, spec) }
                            } else {
                                val target = 2.5f
                                val ox = -(tap.x - boxW / 2f) * (target - 1f)
                                val oy = -(tap.y - boxH / 2f) * (target - 1f)
                                val (cox, coy) = clampedOffsets(target, ox, oy)
                                launch { scaleA.animateTo(target, spec) }
                                launch { offXA.animateTo(cox, spec) }
                                launch { offYA.animateTo(coy, spec) }
                            }
                        }
                    },
                )
            }
            .pointerInput(uri) {
                detectVerticalDragGestures(
                    onDragStart = { if (scaleA.value <= 1.01f) dragging = true },
                    onDragCancel = {
                        dragging = false
                        dismissDy = 0f
                    },
                    onDragEnd = {
                        dragging = false
                        val thresholdPx = with(density) { 140.dp.toPx() }
                        if (dismissDy > thresholdPx) onDismissDown() else dismissDy = 0f
                    },
                    onVerticalDrag = { change, amount ->
                        if (scaleA.value <= 1.01f) {
                            change.consume()
                            dismissDy += amount
                        }
                    },
                )
            }
            .pointerInput(uri) {
                // Two-finger pinch/pan only: single-finger gestures are left alone so
                // horizontal photo swiping (pager) and vertical dismiss-drag keep working.
                // At zoom > 1x a single finger pans instead (pager is locked then).
                awaitPointerEventScope {
                    var prevCentroid: Offset? = null
                    var prevDist = 0f
                    var prevSingle: Offset? = null
                    var singleStart: Offset? = null
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val active = event.changes.filter { it.pressed }
                        if (active.size >= 2) {
                            prevSingle = null
                            singleStart = null
                            val centroid = active.fold(Offset.Zero) { acc, c -> acc + c.position } / active.size.toFloat()
                            val dist = (active[0].position - active[1].position).getDistance()
                            val pc = prevCentroid
                            val pd = prevDist
                            val s0 = scaleA.value
                            if (pc != null && pd > 0f && dist > 0f && (s0 > 1.01f || dist != pd)) {
                                val s1 = (s0 * (dist / pd)).coerceIn(1f, 6f)
                                val ratio = if (s0 > 0f) s1 / s0 else 1f
                                val pan = centroid - pc
                                val (cox, coy) = clampedOffsets(s1, offXA.value * ratio + pan.x, offYA.value * ratio + pan.y)
                                scope.launch {
                                    scaleA.snapTo(s1)
                                    offXA.snapTo(cox)
                                    offYA.snapTo(coy)
                                }
                                event.changes.forEach { it.consume() }
                            }
                            prevCentroid = centroid
                            prevDist = dist
                        } else if (active.size == 1 && scaleA.value > 1.01f) {
                            prevCentroid = null
                            prevDist = 0f
                            val pos = active[0].position
                            val start = singleStart ?: pos.also { singleStart = it }
                            val pp = prevSingle
                            // Only consume once past touch slop: sub-slop jitter left
                            // unconsumed keeps double-tap working while zoomed.
                            if (pp != null && (pos - start).getDistance() > viewConfiguration.touchSlop) {
                                val d = pos - pp
                                val (cox, coy) = clampedOffsets(scaleA.value, offXA.value + d.x, offYA.value + d.y)
                                scope.launch {
                                    offXA.snapTo(cox)
                                    offYA.snapTo(coy)
                                }
                                event.changes.forEach { it.consume() }
                            }
                            prevSingle = pos
                        } else {
                            prevCentroid = null
                            prevDist = 0f
                            prevSingle = null
                            singleStart = null
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (bmp != null) {
            val imgMod = Modifier.fillMaxSize()
            Image(
                bitmap = bmp.asImageBitmap(), contentDescription = null,
                modifier = imgMod.graphicsLayer {
                    scaleX = scaleA.value; scaleY = scaleA.value
                    translationX = offXA.value
                    translationY = offYA.value + if (scaleA.value <= 1.01f) animatedDismiss else 0f
                },
                contentScale = ContentScale.Fit,
            )
        } else if (loadFailed) {
            Text(
                "Couldn't load this photo", color = Color.White.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            CircularProgressIndicator(color = Color.White.copy(alpha = 0.7f), modifier = Modifier.size(34.dp))
        }
    }
}

/** All optional re-develop adjustments beyond film/EV/gamut/rotation (defaults = stock behaviour). */
data class RedevelopTweaks(
    val halationScale: Float = 1f,
    val grainScale: Float = 1f,
    val bloomScale: Float = 0f,
    val caScale: Float = 0f,
    val printExposureCompensationEv: Float = 0f,
    val autoPrintExposure: Boolean = true,
    val scatterScale: Float = 1f,
    val halationSize: Float = 1f,
    val boostScale: Float = 1f,
    val grainSize: Float = 1f,
    val dirAmount: Float = 1f,
    val dirSpread: Float = 1f,
    val unsharpScale: Float = 1f,
    val bwCorrection: Boolean = true,
    val printGamma: Float = 1f,
    val printGammaR: Float = 1f,
    val printGammaG: Float = 1f,
    val printGammaB: Float = 1f,
    val lensBlurUm: Float = 0f,
    val scannerBlurUm: Float = 6f,
    val viewGlare: Float = DEFAULT_VIEW_GLARE,
    val preflashExposure: Float = 0f,
    val preflashM: Float = 0f,
    val preflashY: Float = 0f,
    val filtrationM: Float = 0f,
    val filtrationY: Float = 0f,
    val diffusionStrength: Float = 0f,
    val diffusionFamily: Int = 0,
    val diffusionSize: Float = 1f,
    val diffusionWarmth: Float = 0f,
    /** Fuji DR mode (beta.82 T2, Digital only): 0=DR100/off, 200, 400, -1=DR Auto. */
    val drMode: Int = 0,
    /** Clarity steps offset (beta.82 T7, Digital only; decoupled from unsharpScale). */
    val claritySteps: Float = 0f,
    val starFilterType: Int = DEFAULT_STAR_FILTER_TYPE,
    val paperProfileId: String = "",
    /** Dual-engine mode (beta.61): sheet effective mode at develop time. */
    val engineMode: EngineMode = EngineMode.SPEKTRAFILM,
    /** Spektrafilm parity overrides (diff vs reference defaults; Mode A only). */
    val spektraOverrides: String = "",
)

/** Build the same engine payload as a production re-develop, with an explicit
 * resolution scale for the sheet's cache-only preview path. */
private fun RedevelopTweaks.toEngineParams(
    film: Film,
    ev: Float,
    gamutInt: Int,
    rotationCw: Int,
    drGainEv: Float,
    previewScale: Float,
): EngineParams = EngineParams(
    film = film,
    filmEv = Exposure.DEFAULT_DEVELOP_EV + ev.coerceIn(Exposure.EV_COMP_MIN, Exposure.EV_COMP_MAX),
    autoPrintExposure = autoPrintExposure,
    printExposureCompensationEv = printExposureCompensationEv,
    gamut = if (gamutInt == 1) OutputGamut.DISPLAY_P3 else OutputGamut.SRGB,
    rotationDegrees = rotationCw,
    halationScale = halationScale,
    grainScale = grainScale,
    bloomScale = bloomScale,
    caScale = caScale,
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
    paperProfileIdOverride = paperProfileId.takeIf { it.isNotBlank() },
    engineMode = engineMode,
    drMode = drMode,
    drGainEv = drGainEv,
    claritySteps = claritySteps,
    spektraOverrides = spektraOverrides,
    resolutionScale = previewScale,
)

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("LocalContextGetResourceValueCall")
@Composable
private fun RedevelopSheet(
    dngPath: String?,
    photoKey: String,
    photoUri: android.net.Uri?,
    refreshKey: Int,
    initialFilm: Film? = null,
    initialEngineMode: EngineMode = EngineMode.SPEKTRAFILM,
    isDeveloping: Boolean = false,
    onDismiss: () -> Unit,
    onDevelop: (Film, Float, Int, Int, RedevelopTweaks) -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val developDesc = stringResource(R.string.develop)
    val evResetDesc = stringResource(R.string.redevelop_ev_reset)
    val reduceMotion = rememberReduceMotionFromSettings()
    // One-slot look clipboard shared by every Develop sheet (persisted in Prefs).
    var clipboard by remember { mutableStateOf(Prefs.copiedLook(context)) }
    var showResetConfirm by remember { mutableStateOf(false) }
    val packDefaultsCache = remember { HashMap<String, Map<String, String>>() }
    // Live preview zone: decodes the currently developed JPEG (sampled) and
    // reloads it whenever an in-place re-develop lands (refreshKey bump), so
    // with Auto preview on a slider change is visible at the top in seconds.
    var previewBmp by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var nativePreviewReady by remember(photoKey) { mutableStateOf(false) }
    var previewZoom by remember(photoKey) { mutableStateOf(1f) }
    var previewPan by remember(photoKey) { mutableStateOf(Offset.Zero) }
    var previewBoxW by remember(photoKey) { mutableIntStateOf(1) }
    var previewBoxH by remember(photoKey) { mutableIntStateOf(1) }
    val compactHeight = LocalConfiguration.current.screenHeightDp < 680
    var previewHeightFraction by remember { mutableStateOf(if (compactHeight) 0.22f else 0.26f) }
    fun clampPreviewPan(zoom: Float, pan: Offset): Offset {
        val bw = previewBoxW.coerceAtLeast(1).toFloat()
        val bh = previewBoxH.coerceAtLeast(1).toFloat()
        val bmp = previewBmp
        val imageAspect = if (bmp != null && bmp.height > 0) bmp.width.toFloat() / bmp.height else bw / bh
        val fitW: Float
        val fitH: Float
        if (imageAspect > bw / bh) { fitW = bw; fitH = bw / imageAspect } else { fitH = bh; fitW = bh * imageAspect }
        val maxX = ((fitW * zoom - bw) / 2f).coerceAtLeast(0f)
        val maxY = ((fitH * zoom - bh) / 2f).coerceAtLeast(0f)
        return Offset(pan.x.coerceIn(-maxX, maxX), pan.y.coerceIn(-maxY, maxY))
    }
    LaunchedEffect(photoUri, refreshKey) {
        val uri = photoUri ?: return@LaunchedEffect
        val decoded = withContext(Dispatchers.IO) { decodeSampled(context, uri, maxPx = 1400) }
        if (decoded != null && !nativePreviewReady) previewBmp = decoded
    }
    // Last applied re-develop settings for this photo: re-opening the sheet shows the
    // exact film/EV/sliders that produced the image on screen instead of defaults.
    val saved = remember(photoKey) { Prefs.redevelopState(context, photoKey) }
    // Source look for the sheet's current values. Starts as the photo's saved
    // state; Paste look temporarily points it at the clipboard state, Reset all
    // clears it so the sheet behaves like a fresh stock sheet again.
    var lookSource by remember(photoKey) { mutableStateOf(saved) }
    var stateRevision by remember(photoKey) { mutableIntStateOf(0) }
    var selected by remember(photoKey, initialFilm) {
        mutableStateOf(
            Film.entries.firstOrNull { it.profileId == saved?.filmProfileId }
                ?: initialFilm ?: Film.PORTRA_400
        )
    }
    val accent = Color(selected.accentArgb)
    // Dual-engine (beta.61): effective mode = current Prefs at sheet open.
    // Saved-mode mismatch -> banner + engine-specific sliders reset to
    // defaultsFor(film, mode); shared sliders import from saved state.
    val savedMode = lookSource?.let { runCatching { EngineMode.valueOf(it.engineMode) }.getOrDefault(EngineMode.SPEKTRAFILM) }
        ?: EngineMode.SPEKTRAFILM
    // beta.83: engine mode choosable in-sheet (cross-mode re-develop from the
    // same DNG; both engines develop from RAW). Initial = photo's saved mode,
    // else current Prefs mode. Sheet-local choice (saved per photo on Develop).
    var effectiveMode by remember(photoKey) {
        mutableStateOf(if (saved != null) savedMode else initialEngineMode)
    }
    val modeMismatch = lookSource != null && savedMode != effectiveMode
    val simDefsInit = DigitalSimDefaults.forFilm(selected)
    fun <T> engPick(savedVal: T?, def: T): T = if (saved != null && !modeMismatch) savedVal ?: def else def
    // Cards open independently so expanding one never collapses another above
    // it and shifts the scroll position under the finger. Exposure opens first
    // as the quick action.
    var openSections by remember { mutableStateOf(setOf("exposure")) }
    var activeCategory by remember { mutableStateOf("quick") }
    var filterQuery by remember { mutableStateOf("") }
    val listScroll = rememberScrollState()
    LaunchedEffect(activeCategory, filterQuery, effectiveMode) {
        // New tab/search results start at the top instead of inheriting the old
        // pixel offset and landing halfway down a different list.
        listScroll.scrollTo(0)
    }
    LaunchedEffect(effectiveMode) { activeCategory = "quick" }
    // Spektrafilm parity state (Mode A): full path->value map initialized from
    // the selected pack's reference defaults.kv (+ saved overrides / legacy
    // translation). Diff vs defaults is what gets sent to the native engine.
    val spektraValues = remember { mutableStateMapOf<String, String>() }
    var spektraDefaults by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    val spektraSpecs = remember(context) { loadSpektraManifestSpecs(context) }
    // workflow.auto_preview (reference GUI behavior): re-develop automatically
    // after every parity-relevant change, without closing the sheet. Rev counts
    // changes since open; Applied is the last revision sent to the engine.
    var autoPreviewRev by remember { mutableIntStateOf(0) }
    var autoPreviewApplied by remember { mutableIntStateOf(0) }
    // The pack-load effect also runs on the sheet's initial load — that must
    // not fire a develop, only film/paper switches after it should.
    var autoPreviewInit by remember { mutableStateOf(false) }
    // Extra develop EV on top of the automatic baseline (0 = unchanged). Lets a dark
    // shot be rescued at re-develop time instead of being thrown away.
    var ev by remember { mutableStateOf(saved?.ev ?: 0f) }
    var gamutIndex by remember { mutableStateOf((saved?.gamut ?: Prefs.gamut).coerceIn(0, 1)) }
    var drMode by remember { mutableStateOf(saved?.drMode ?: Prefs.drMode) }  // beta.82 T2
    var claritySteps by remember { mutableStateOf(saved?.claritySteps ?: ((saved?.unsharpScale ?: 1f) - 1f) * 5f) }  // beta.82 T7 (legacy states derive from coupled unsharp)
    var rotationIndex by remember { mutableStateOf(saved?.rotationIndex ?: 0) } // 0 = Auto (from capture), else 0/90/180/270
    var halationScale by remember { mutableStateOf(engPick(saved?.halationScale, selected.halationScaleDefault)) }
    var grainScale by remember {
        mutableStateOf(saved?.grainScale ?: when (effectiveMode) {
            EngineMode.DIGITAL_SIM -> simDefsInit.grainScale
            else -> selected.grainScaleDefault
        })
    }
    var bloomScale by remember { mutableStateOf(saved?.bloomScale ?: 0f) }
    var caScale by remember { mutableStateOf(saved?.caScale ?: 0f) }
    // Wave 1-3 controls (defaults = stock behaviour):
    var printExpEv by remember { mutableStateOf(saved?.printExposureCompensationEv ?: 0f) }
    var autoPrint by remember { mutableStateOf(engPick(saved?.autoPrintExposure, effectiveMode != EngineMode.DIGITAL_SIM)) }
    var scatterScale by remember { mutableStateOf(engPick(saved?.scatterScale, selected.scatterScaleDefault)) }
    var halationSize by remember { mutableStateOf(engPick(saved?.halationSize, 1f)) }
    var boostScale by remember { mutableStateOf(engPick(saved?.boostScale, 1f)) }
    var grainSize by remember {
        mutableStateOf(saved?.grainSize ?: when (effectiveMode) {
            EngineMode.DIGITAL_SIM -> simDefsInit.grainSize
            else -> selected.grainSizeDefault
        })
    }
    var dirAmount by remember { mutableStateOf(engPick(saved?.dirAmount, 1f)) }
    var dirSpread by remember { mutableStateOf(engPick(saved?.dirSpread, 1f)) }
    var unsharpScale by remember { mutableStateOf(saved?.unsharpScale ?: 1f) }
    var bwCorrection by remember { mutableStateOf(saved?.bwCorrection ?: true) }
    var printGamma by remember { mutableStateOf(engPick(saved?.printGamma, selected.printGammaDefault)) }
    var printGammaR by remember { mutableStateOf(engPick(saved?.printGammaR, selected.printGammaRDefault)) }
    var printGammaG by remember { mutableStateOf(engPick(saved?.printGammaG, selected.printGammaGDefault)) }
    var printGammaB by remember { mutableStateOf(engPick(saved?.printGammaB, selected.printGammaBDefault)) }
    var lensBlurUm by remember { mutableStateOf(saved?.lensBlurUm ?: 0f) }
    var scannerBlurUm by remember {
        mutableStateOf(saved?.scannerBlurUm ?: when (effectiveMode) {
            EngineMode.DIGITAL_SIM -> 0f
            else -> 6f
        })
    }
    var viewGlare by remember { mutableStateOf(engPick(saved?.viewGlare, if (effectiveMode == EngineMode.DIGITAL_SIM) 0f else DEFAULT_VIEW_GLARE)) }
    var preflashExposure by remember { mutableStateOf(engPick(saved?.preflashExposure, 0f)) }
    var preflashM by remember { mutableStateOf(engPick(saved?.preflashM, 0f)) }
    var preflashY by remember { mutableStateOf(engPick(saved?.preflashY, 0f)) }
    var filtrationM by remember { mutableStateOf(engPick(saved?.filtrationM, 0f)) }
    var filtrationY by remember { mutableStateOf(engPick(saved?.filtrationY, 0f)) }
    var diffusionStrength by remember { mutableStateOf(engPick(saved?.diffusionStrength, 0f)) }
    var diffusionFamily by remember { mutableIntStateOf(engPick(saved?.diffusionFamily, 0)) }
    var diffusionSize by remember { mutableStateOf(engPick(saved?.diffusionSize, 1f)) }
    var diffusionWarmth by remember { mutableStateOf(engPick(saved?.diffusionWarmth, 0f)) }
    var starFilterType by remember {
        mutableIntStateOf(STAR_FILTER_OFF)
    }
    // Adaptive per-film defaults: switching stock in the picker (with no saved
    // per-photo state) resets the film-profile sliders to that stock's
    // researched defaults, so the sheet always starts from the recommended
    // values for the selected film.
    LaunchedEffect(selected.profileId, effectiveMode, stateRevision) {
        if (lookSource == null) {
            if (effectiveMode == EngineMode.DIGITAL_SIM) {
                val d = DigitalSimDefaults.forFilm(selected)
                // Mode-aware default (post-beta.83 local): Digital = 1.0, or 0
                // for films with halationScaleDefault 0 (bastibe cores) --
                // mirrors DevelopWorker sentinel resolution. Physics branch
                // below uses halationScaleDefault directly (Gold 200 = 2.0).
                halationScale = selected.digitalHalationScaleEff
                grainScale = d.grainScale
                grainSize = d.grainSize
                scatterScale = 1f
                printGamma = 1f
                printGammaR = 1f
                printGammaG = 1f
                printGammaB = 1f
                scannerBlurUm = 0f
                viewGlare = 0f
                bloomScale = 0f
                autoPrint = false
            } else {
                halationScale = selected.halationScaleDefault
                grainScale = selected.grainScaleDefault
                grainSize = selected.grainSizeDefault
                scatterScale = selected.scatterScaleDefault
                printGamma = selected.printGammaDefault
                printGammaR = selected.printGammaRDefault
                printGammaG = selected.printGammaGDefault
                printGammaB = selected.printGammaBDefault
                scannerBlurUm = 6f
                viewGlare = DEFAULT_VIEW_GLARE
                bloomScale = 0f
            }
        }
    }
    var paperIndex by remember {
        mutableIntStateOf(
            saved?.paperProfileId
                ?.takeIf { it.isNotBlank() }
                ?.let { pid -> selected.paperOptions().indexOf(pid) }
                ?.takeIf { it >= 0 } ?: 0
        )
    }
    // Load reference defaults for the selected film+paper pack and initialize
    // the parity values (saved overrides when the photo matches, legacy-sheet
    // translation for pre-parity saved states, otherwise pure defaults).
    // Switching film/paper resets to that pack's reference defaults, mirroring
    // the reference GUI's apply_profile_defaults.
    LaunchedEffect(selected.profileId, paperIndex, effectiveMode, stateRevision) {
        if (effectiveMode == EngineMode.SPEKTRAFILM) {
            val paperPid = selected.paperOptions().getOrNull(paperIndex)
                ?: selected.paperProfileId ?: ""
            val defs = loadSpektraPackDefaults(context, selected, paperPid, packDefaultsCache)
            spektraDefaults = defs
            val base = LinkedHashMap(defs)
            val src = lookSource
            val sameSaved = src != null && src.filmProfileId == selected.profileId &&
                (src.paperProfileId.isBlank() || src.paperProfileId == paperPid)
            if (src != null && sameSaved) {
                if (src.spektraOverrides.isNotBlank()) {
                    base.putAll(SpektraDevelop.parseKv(src.spektraOverrides))
                } else {
                    applyLegacySavedToSpektra(base, src)
                }
            }
            if (base.isNotEmpty() && !(src != null && sameSaved && src.spektraOverrides.isNotBlank())) {
                // Keep the quick gamut segmented (Prefs/saved) in sync when no
                // explicit parity output-space override was restored.
                base["io.output_color_space"] = if (gamutIndex == 1) "Display P3" else "sRGB"
            }
            // App UX default: Auto preview ON so slider changes are visible in
            // the sheet's preview zone. The reference default is OFF; an
            // explicitly saved OFF (stored in the overrides diff) is respected.
            val savedExplicitAutoPreview = src != null && sameSaved && src.spektraOverrides.isNotBlank() &&
                SpektraDevelop.parseKv(src.spektraOverrides).containsKey("workflow.auto_preview")
            if (!savedExplicitAutoPreview) base["workflow.auto_preview"] = "1"
            spektraValues.clear()
            spektraValues.putAll(base)
            if (autoPreviewInit) autoPreviewRev++ else autoPreviewInit = true
        }
    }
    val evAnnounced = when {
        ev > 0.01f -> "Exposure compensation, plus ${"%.1f".format(ev)}"
        ev < -0.01f -> "Exposure compensation, minus ${"%.1f".format(-ev)}"
        else -> "Exposure compensation, zero"
    }
    val evReset: () -> Unit = {
        if (ev != 0f) {
            ev = 0f
            spektraValues["camera.exposure_compensation_ev"] =
                spektraDefaults["camera.exposure_compensation_ev"] ?: "0"
            autoPreviewRev++
            if (Prefs.haptics) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }
    // beta.73: Digital Sim re-develop lists only verified stocks.
    val films = Film.visibleFilms(effectiveMode == EngineMode.DIGITAL_SIM)
    val pagerState = rememberPagerState(initialPage = films.indexOf(selected).coerceAtLeast(0)) { films.size }
    LaunchedEffect(selected) {
        val idx = films.indexOf(selected)
        if (idx >= 0 && idx != pagerState.currentPage) pagerState.scrollToPage(idx)
    }
    LaunchedEffect(pagerState.currentPage) {
        val picked = films.getOrNull(pagerState.currentPage) ?: return@LaunchedEffect
        if (picked != selected) {
            selected = picked
            paperIndex = 0
            if ("print" in openSections && picked.path != FilmPath.NEGATIVE_PRINT) {
                openSections = (openSections - "print") + "film"
            }
            if (Prefs.haptics) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }
    // Derived labels so each collapsed card summarises what is set without opening it.
    val evText = when {
        ev > 0.01f -> "EV +${"%.1f".format(ev)}"
        ev < -0.01f -> "EV ${"%.1f".format(ev)}"
        else -> "EV 0.0"
    }
    val rotationLabels = listOf("Auto", "0°", "90°", "180°", "270°")
    val diffusionFamilies = listOf("Blk Pro-Mist", "Pro-Mist", "Glimmerglass", "CineBloom")
    val filmChanges = mutableListOf<String>()
    if (halationScale != selected.halationScaleDefault) filmChanges += "Halation ${"%.1f".format(halationScale)}×"
    if (grainScale != selected.grainScaleDefault) filmChanges += "Grain ${"%.1f".format(grainScale)}×"
    if (bloomScale != 0f) filmChanges += "Bloom ${"%.1f".format(bloomScale)}×"
    if (caScale != 0f) filmChanges += "CA ${"%.1f".format(caScale)}×"
    if (effectiveMode == EngineMode.SPEKTRAFILM && scatterScale != selected.scatterScaleDefault) filmChanges += "Scatter ${"%.1f".format(scatterScale)}×"
    if (halationSize != 1f) filmChanges += "Halation size ${"%.2f".format(halationSize)}×"
    if (boostScale != 1f) filmChanges += "${if (effectiveMode == EngineMode.DIGITAL_SIM) "Highlight tone" else "Highlight boost"} ${"%.1f".format(boostScale)}×"
    if (dirAmount != 1f) filmChanges += "${if (effectiveMode == EngineMode.DIGITAL_SIM) "LUT amount" else "DIR"} ${"%.2f".format(dirAmount)}×"
    if (dirSpread != 1f) filmChanges += "${if (effectiveMode == EngineMode.DIGITAL_SIM) "Color Chrome" else "DIR spread"} ${"%.2f".format(dirSpread)}×"
    if (grainSize != selected.grainSizeDefault) filmChanges += "Grain size ${"%.2f".format(grainSize)}×"
    val printChanges = mutableListOf<String>()
    if (printExpEv > 0.01f || printExpEv < -0.01f) printChanges += "Print EV ${if (printExpEv > 0) "+" else ""}${"%.1f".format(printExpEv)}"
    if (!autoPrint) printChanges += "Auto print off"
    if (printGamma != selected.printGammaDefault) printChanges += "Gamma ${"%.2f".format(printGamma)}×"
    if (printGammaR != 1f) printChanges += "R ${"%.2f".format(printGammaR)}×"
    if (printGammaG != 1f) printChanges += "G ${"%.2f".format(printGammaG)}×"
    if (printGammaB != 1f) printChanges += "B ${"%.2f".format(printGammaB)}×"
    if (filtrationM != 0f) printChanges += "M ${filtrationM.toInt()} CC"
    if (filtrationY != 0f) printChanges += "Y ${filtrationY.toInt()} CC"
    if (preflashExposure != 0f) printChanges += "Preflash ${"%.2f".format(preflashExposure)}"
    if (preflashM != 0f) printChanges += "Preflash M ${preflashM.toInt()} CC"
    if (preflashY != 0f) printChanges += "Preflash Y ${preflashY.toInt()} CC"
    if (abs(viewGlare - DEFAULT_VIEW_GLARE) > 1e-4f) printChanges += "Veil ${String.format(Locale.US, "%.1f", viewGlare * 100)}%"
    val opticsChanges = mutableListOf<String>()
    if (lensBlurUm != 0f) opticsChanges += "Lens blur ${lensBlurUm.toInt()} µm"
    if (scannerBlurUm != 0f) opticsChanges += "Scanner blur ${scannerBlurUm.toInt()} µm"
    if (effectiveMode == EngineMode.DIGITAL_SIM) {
        if (claritySteps != 0f) opticsChanges += "Clarity ${"%+.1f".format(claritySteps)}"
        if (unsharpScale != 1f) opticsChanges += "Sharpening ${"%.1f".format(unsharpScale)}×"
    } else if (unsharpScale != 1f) opticsChanges += "Unsharp ${"%.1f".format(unsharpScale)}×"
    if (effectiveMode == EngineMode.SPEKTRAFILM && !bwCorrection) opticsChanges += "B/W correction off"
    val diffusionChanged = diffusionStrength != 0f || diffusionFamily != 0 || diffusionSize != 1f || diffusionWarmth != 0f
    fun summarize(changes: List<String>): String =
        if (changes.isEmpty()) "Default" else changes.joinToString(" · ")

    fun currentTweaks(): RedevelopTweaks {
        val paperPid = selected.paperOptions().getOrNull(paperIndex) ?: selected.paperProfileId ?: ""
        val spektraOv = if (effectiveMode == EngineMode.SPEKTRAFILM) {
            SpektraDevelop.formatOverrides(spektraValues, spektraDefaults)
        } else ""
        return RedevelopTweaks(
            halationScale = halationScale, grainScale = grainScale, bloomScale = bloomScale, caScale = caScale,
            printExposureCompensationEv = printExpEv, autoPrintExposure = autoPrint,
            scatterScale = scatterScale, halationSize = halationSize, boostScale = boostScale,
            grainSize = grainSize, dirAmount = dirAmount, dirSpread = dirSpread,
            unsharpScale = unsharpScale, bwCorrection = bwCorrection,
            printGamma = printGamma, printGammaR = printGammaR, printGammaG = printGammaG, printGammaB = printGammaB,
            lensBlurUm = lensBlurUm, scannerBlurUm = scannerBlurUm, viewGlare = viewGlare,
            preflashExposure = preflashExposure, preflashM = preflashM, preflashY = preflashY,
            filtrationM = filtrationM, filtrationY = filtrationY,
            diffusionStrength = diffusionStrength, diffusionFamily = diffusionFamily,
            diffusionSize = diffusionSize, diffusionWarmth = diffusionWarmth,
            starFilterType = starFilterType, paperProfileId = paperPid,
            engineMode = effectiveMode, drMode = drMode, claritySteps = claritySteps,
            spektraOverrides = spektraOv,
        )
    }
    // Explicit Develop creates a new full-resolution JPEG. The worker saves
    // this job's exact state on the NEW uri (never on the unchanged source).
    val applyRedevelop: () -> Unit = {
        val rotationCw = if (rotationIndex == 0) -1 else (rotationIndex - 1) * 90
        onDevelop(selected, ev, gamutIndex, rotationCw, currentTweaks())
    }

    // Shared look snapshot/apply helpers: Copy look, Paste look, Reset all and
    // Develop all read the same state representation (Prefs.RedevelopState).
    fun snapshotState(): Prefs.RedevelopState {
        val tw = currentTweaks()
        return Prefs.RedevelopState(
            filmProfileId = selected.profileId,
            ev = ev,
            gamut = gamutIndex.coerceIn(0, 1),
            rotationIndex = rotationIndex.coerceIn(0, 4),
            paperProfileId = tw.paperProfileId,
            halationScale = tw.halationScale,
            grainScale = tw.grainScale,
            bloomScale = tw.bloomScale,
            caScale = tw.caScale,
            printExposureCompensationEv = tw.printExposureCompensationEv,
            autoPrintExposure = tw.autoPrintExposure,
            scatterScale = tw.scatterScale,
            halationSize = tw.halationSize,
            boostScale = tw.boostScale,
            grainSize = tw.grainSize,
            dirAmount = tw.dirAmount,
            dirSpread = tw.dirSpread,
            unsharpScale = tw.unsharpScale,
            bwCorrection = tw.bwCorrection,
            printGamma = tw.printGamma,
            printGammaR = tw.printGammaR,
            printGammaG = tw.printGammaG,
            printGammaB = tw.printGammaB,
            lensBlurUm = tw.lensBlurUm,
            scannerBlurUm = tw.scannerBlurUm,
            viewGlare = tw.viewGlare,
            preflashExposure = tw.preflashExposure,
            preflashM = tw.preflashM,
            preflashY = tw.preflashY,
            filtrationM = tw.filtrationM,
            filtrationY = tw.filtrationY,
            diffusionStrength = tw.diffusionStrength,
            diffusionFamily = tw.diffusionFamily,
            diffusionSize = tw.diffusionSize,
            diffusionWarmth = tw.diffusionWarmth,
            starFilterType = tw.starFilterType,
            engineMode = tw.engineMode.name,
            drMode = tw.drMode,
            claritySteps = tw.claritySteps,
            spektraOverrides = tw.spektraOverrides,
        )
    }

    // Applies a look (or stock defaults for the current film/engine when null)
    // to every sheet control. Paste keeps the target photo's rotation.
    fun applyState(src: Prefs.RedevelopState?, keepRotation: Boolean) {
        val film = if (src != null) {
            Film.entries.firstOrNull { it.profileId == src.filmProfileId } ?: return
        } else selected
        val mode = if (src != null) {
            runCatching { EngineMode.valueOf(src.engineMode) }.getOrDefault(EngineMode.SPEKTRAFILM)
        } else effectiveMode
        val s = src ?: stockRedevelopState(film, mode, Prefs.gamut, Prefs.drMode)
        val keepRotationIndex = rotationIndex
        selected = film
        effectiveMode = mode
        paperIndex = if (mode == EngineMode.SPEKTRAFILM) {
            val opts = film.paperOptions()
            if (s.paperProfileId.isBlank()) 0
            else opts.indexOf(s.paperProfileId).takeIf { it >= 0 } ?: 0
        } else 0
        ev = s.ev
        gamutIndex = s.gamut.coerceIn(0, 1)
        drMode = s.drMode
        claritySteps = s.claritySteps
        rotationIndex = if (keepRotation) keepRotationIndex else s.rotationIndex.coerceIn(0, 4)
        halationScale = s.halationScale
        grainScale = s.grainScale
        bloomScale = s.bloomScale
        caScale = s.caScale
        printExpEv = s.printExposureCompensationEv
        autoPrint = s.autoPrintExposure
        scatterScale = s.scatterScale
        halationSize = s.halationSize
        boostScale = s.boostScale
        grainSize = s.grainSize
        dirAmount = s.dirAmount
        dirSpread = s.dirSpread
        unsharpScale = s.unsharpScale
        bwCorrection = s.bwCorrection
        printGamma = s.printGamma
        printGammaR = s.printGammaR
        printGammaG = s.printGammaG
        printGammaB = s.printGammaB
        lensBlurUm = s.lensBlurUm
        scannerBlurUm = s.scannerBlurUm
        viewGlare = s.viewGlare
        preflashExposure = s.preflashExposure
        preflashM = s.preflashM
        preflashY = s.preflashY
        filtrationM = s.filtrationM
        filtrationY = s.filtrationY
        diffusionStrength = s.diffusionStrength
        diffusionFamily = s.diffusionFamily
        diffusionSize = s.diffusionSize
        diffusionWarmth = s.diffusionWarmth
        starFilterType = s.starFilterType
        // lookSource drives the pack/overrides loader; null = stock sheet.
        lookSource = src
        stateRevision++
        autoPreviewRev++
    }

    fun isStockState(): Boolean {
        val cur = snapshotState()
        val stock = stockRedevelopState(selected, effectiveMode, Prefs.gamut, Prefs.drMode)
        if (cur.copy(spektraOverrides = "") != stock.copy(spektraOverrides = "")) return false
        if (effectiveMode == EngineMode.SPEKTRAFILM) {
            val defs = loadSpektraPackDefaults(context, selected, stock.paperProfileId, packDefaultsCache)
            val expected = LinkedHashMap(defs)
            if (expected.isNotEmpty()) expected["io.output_color_space"] = if (stock.gamut == 1) "Display P3" else "sRGB"
            expected["workflow.auto_preview"] = "1"
            if (spektraValues.toMap() != expected) return false
        }
        return true
    }

    val copyLookAction: () -> Unit = {
        val look = snapshotState().copy(rotationIndex = 0)
        Prefs.saveCopiedLook(context, look)
        clipboard = look
        if (Prefs.haptics) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        Toast.makeText(
            context,
            context.getString(R.string.look_copied, selected.displayLabel(effectiveMode == EngineMode.DIGITAL_SIM)),
            Toast.LENGTH_SHORT,
        ).show()
    }

    val pasteLookAction: () -> Unit = {
        val look = clipboard
        if (look != null) {
            val film = Film.entries.firstOrNull { it.profileId == look.filmProfileId }
            val mode = runCatching { EngineMode.valueOf(look.engineMode) }.getOrDefault(EngineMode.SPEKTRAFILM)
            var valid = film != null && film in Film.visibleFilms(mode == EngineMode.DIGITAL_SIM)
            if (valid && film != null) {
                valid = if (mode == EngineMode.DIGITAL_SIM) {
                    runCatching {
                        context.assets.open("packs_sim/${film.profileId}/pack.sha256")
                            .use { it.readBytes().isNotEmpty() }
                    }.getOrDefault(false)
                } else {
                    val opts = film.paperOptions()
                    val paperOk = look.paperProfileId.isBlank() || look.paperProfileId in opts
                    val paperPid = look.paperProfileId.takeIf { it.isNotBlank() }
                        ?: opts.firstOrNull() ?: film.paperProfileId ?: ""
                    val packId = if (paperPid.isBlank() || paperPid == film.paperProfileId) film.profileId
                        else "${film.profileId}__$paperPid"
                    paperOk && runCatching {
                        context.assets.open("packs/$packId/defaults.kv").use { it.readBytes().isNotEmpty() }
                    }.getOrDefault(false)
                }
            }
            if (!valid || film == null) {
                Toast.makeText(context, R.string.look_paste_unavailable, Toast.LENGTH_SHORT).show()
            } else {
                applyState(look, keepRotation = true)
                if (Prefs.haptics) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                Toast.makeText(
                    context,
                    context.getString(R.string.look_pasted, film.displayLabel(mode == EngineMode.DIGITAL_SIM)),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    val resetAllAction: () -> Unit = {
        applyState(null, keepRotation = false)
        if (Prefs.haptics) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        Toast.makeText(context, R.string.look_reset_done, Toast.LENGTH_SHORT).show()
    }
    val canResetAll = !isStockState()

    val previewEngine = remember(context) { NativeFilmEngine(context.applicationContext) }
    val previewMutex = remember { Mutex() }
    var previewBusy by remember { mutableStateOf(false) }
    var previewError by remember { mutableStateOf<String?>(null) }
    val autoPreviewOn = effectiveMode == EngineMode.DIGITAL_SIM ||
        SpektraDevelop.isBoolTrue(spektraValues["workflow.auto_preview"] ?: "0")
    // Digital controls use the same live-preview path; one effect avoids
    // touching every legacy slider callback individually.
    LaunchedEffect(
        effectiveMode, selected.profileId, halationScale, grainScale, bloomScale, caScale,
        printExpEv, autoPrint, scatterScale, halationSize, boostScale, grainSize,
        dirAmount, dirSpread, unsharpScale, bwCorrection,
        printGamma, printGammaR, printGammaG, printGammaB,
        lensBlurUm, scannerBlurUm, viewGlare,
        preflashExposure, preflashM, preflashY, filtrationM, filtrationY,
        diffusionStrength, diffusionFamily, diffusionSize, diffusionWarmth,
        paperIndex, drMode, claritySteps,
    ) {
        if (effectiveMode == EngineMode.DIGITAL_SIM) {
            autoPreviewRev++
            autoPreviewInit = true
        }
    }
    // Manual "Refresh preview" (Auto preview off): bumping manualPreviewReq renders
    // one preview even though the automatic path is disabled.
    var manualPreviewReq by remember { mutableIntStateOf(0) }
    var manualPreviewDone by remember { mutableIntStateOf(0) }
    LaunchedEffect(autoPreviewOn, autoPreviewRev, manualPreviewReq, isDeveloping) {
        val autoWanted = autoPreviewOn && autoPreviewRev != 0 && autoPreviewRev != autoPreviewApplied
        val manualWanted = manualPreviewReq != 0 && manualPreviewReq != manualPreviewDone
        if (!autoWanted && !manualWanted) return@LaunchedEffect
        val sourceDng = dngPath ?: return@LaunchedEffect
        if (isDeveloping) return@LaunchedEffect
        if (!manualWanted) delay(350)
        val requestRev = autoPreviewRev
        previewMutex.withLock {
            // A newer slider revision supersedes this request before native work starts.
            if (autoPreviewOn && autoPreviewRev != requestRev) return@withLock
            autoPreviewApplied = requestRev
            manualPreviewDone = manualPreviewReq
            previewBusy = true
            previewError = null
            val out = File(context.cacheDir, "develop_preview_${photoKey.hashCode()}.jpg")
            try {
                val sidecar = runCatching {
                    org.json.JSONObject(File(sourceDng.replace(".dng", ".json")).readText())
                }.getOrNull()
                val bias = sidecar?.optDouble("appliedAeBiasEv", Exposure.AE_BIAS_EV.toDouble())?.toFloat()
                    ?.takeIf { it.isFinite() }?.coerceIn(-4f, 4f) ?: Exposure.AE_BIAS_EV
                val sceneEv = sidecar?.optDouble("evCompensationEv", 0.0)?.toFloat()
                    ?.takeIf { it.isFinite() }?.coerceIn(-4f, 4f) ?: 0f
                val drGain = sidecar?.optDouble("drGainEv", 0.0)?.toFloat()
                    ?.takeIf { it.isFinite() }?.coerceIn(0f, 2f) ?: 0f
                val rotationCw = if (rotationIndex != 0) (rotationIndex - 1) * 90 else {
                    if (sidecar == null || !sidecar.has("sensorRotation")) -1 else Exposure.displayRotationCw(
                        sidecar.optInt("sensorRotation", 90),
                        if (sidecar.has("rotation")) sidecar.optInt("rotation", 0) else 0,
                    )
                }
                val tweaks = currentTweaks()
                // Spektra only: merge the reference preview_mode overrides into the
                // user's diff as a map (preview values win, no duplicate keys). Digital
                // mode ignores Spektra overrides entirely.
                val previewOverrides = if (effectiveMode == EngineMode.SPEKTRAFILM) {
                    SpektraDevelop.withPreviewModeOverrides(tweaks.spektraOverrides)
                } else ""
                val previewTweaks = tweaks.copy(spektraOverrides = previewOverrides)
                previewEngine.develop(
                    DevelopRequest(
                        dngFile = File(sourceDng),
                        params = previewTweaks.toEngineParams(selected, ev, gamutIndex, rotationCw, drGain, previewScale = 0.18f),
                        appliedAeBiasEv = bias,
                        sceneEvCompensationEv = sceneEv,
                        outputFile = out,
                    ),
                )
                val rendered = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(out.absolutePath) }
                if (rendered != null) {
                    nativePreviewReady = true
                    previewBmp = rendered
                }
                if (rendered == null) {
                    CrashReporter.diag(context, "preview: decode returned null")
                    previewError = "Preview unavailable"
                }
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                CrashReporter.diag(context, "preview: ${e.javaClass.simpleName}: ${e.message}")
                previewError = "Preview failed — Develop still uses full resolution"
            } finally {
                previewBusy = false
                out.delete()
                File(out.absolutePath + ".debug.json").delete()
            }
        }
    }

    // ---- Sheet UI state (chrome only; never touches saved payload) ----
    var searchOpen by remember { mutableStateOf(false) }
    var lookMenuOpen by remember { mutableStateOf(false) }
    var guide by remember { mutableStateOf<GuideContent?>(null) }
    val searchFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val searchHint = stringResource(R.string.sheet_search_hint)
    val searchDesc = stringResource(R.string.sheet_search)
    val searchClearDesc = stringResource(R.string.sheet_search_clear)
    val cancelLabel = stringResource(R.string.cancel)
    val resetLabel = stringResource(R.string.reset)
    val copyLabel = stringResource(R.string.look_copy)
    val pasteLabel = stringResource(R.string.look_paste)
    val moreActionsLabel = stringResource(R.string.sheet_more_actions)
    val pasteEmptyLabel = stringResource(R.string.look_paste_empty)
    val resetDefaultsLabel = stringResource(R.string.look_reset_to_defaults)
    val resetDisabledLabel = stringResource(R.string.look_reset_disabled)
    val resetSubtitle = stringResource(R.string.look_reset_subtitle)
    val defaultLabel = stringResource(R.string.sheet_default)
    val oneChangeLabel = stringResource(R.string.sheet_changes_one)
    val changesManyLabel = stringResource(R.string.sheet_changes_many)
    val developFullLabel = stringResource(R.string.sheet_develop_full)
    val developingLabel = stringResource(R.string.sheet_developing)
    val previewApproxLabel = stringResource(R.string.sheet_preview_approx)
    val refreshPreviewLabel = stringResource(R.string.sheet_refresh_preview)
    val engineNote = stringResource(R.string.sheet_engine_note)
    val autoPreviewFooter = stringResource(R.string.sheet_auto_preview_footer)
    val paperFooter = stringResource(R.string.sheet_paper_footer)
    val previewEntryHelp = stringResource(R.string.sheet_preview_entry_help)
    val exposureLabel = stringResource(R.string.redevelop_exposure)
    val filmLabel = selected.displayLabel(effectiveMode == EngineMode.DIGITAL_SIM)
    val accentText = readableAccent(accent, SheetTokens.Card)
    val accentTextOnPage = readableAccent(accent, SheetTokens.Page)
    val paperLabelNow = Film.paperLabel(selected.paperOptions().getOrNull(paperIndex) ?: selected.paperProfileId ?: "")
    val trustText = if (effectiveMode == EngineMode.SPEKTRAFILM) {
        stringResource(R.string.sheet_trust_spektra, paperLabelNow)
    } else {
        stringResource(R.string.sheet_trust_digital, filmLabel)
    }
    val printStageActive = if (effectiveMode == EngineMode.SPEKTRAFILM) {
        selected.path == FilmPath.NEGATIVE_PRINT && !SpektraDevelop.isBoolTrue(spektraValues["io.scan_film"] ?: "0")
    } else {
        selected.path == FilmPath.NEGATIVE_PRINT || effectiveMode == EngineMode.DIGITAL_SIM
    }
    val categories = buildList {
        add("quick" to "Quick")
        add("look" to "Look")
        if (printStageActive) add("print" to "Print")
        add("scan" to "Scan")
        if (effectiveMode == EngineMode.SPEKTRAFILM) add("advanced" to "Advanced")
    }
    // Print tab can disappear when Scan film is switched on (or the stock has no print stage).
    LaunchedEffect(printStageActive) {
        if (activeCategory == "print" && !printStageActive) activeCategory = "quick"
        if (activeCategory !in categories.map { it.first }) activeCategory = "quick"
    }
    fun changeSummary(count: Int): String = when (count) {
        0 -> defaultLabel
        1 -> oneChangeLabel
        else -> changesManyLabel.format(count)
    }

    LaunchedEffect(searchOpen) {
        if (searchOpen) {
            delay(60)
            runCatching { searchFocus.requestFocus() }
        }
    }
    BackHandler(enabled = searchOpen) {
        filterQuery = ""
        searchOpen = false
        focusManager.clearFocus()
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val ctx = LocalContext.current
        // Fixed 94% bottom sheet: clears the status bar / display cutout instead
        // of drawing edge-to-edge behind them.
        val sheetHeight = maxHeight * 0.94f
        val sheetHeightPx = with(LocalDensity.current) { sheetHeight.toPx() }
        val handleInteraction = remember { MutableInteractionSource() }
        val handleDragging by handleInteraction.collectIsDraggedAsState()
        // Scrim is a sibling *behind* the sheet, not a clickable parent: taps on
        // the scrollable sheet (the controls, the Develop button) can never fall
        // through to it and silently dismiss the sheet.
        Box(
            modifier = Modifier.matchParentSize()
                .background(SheetTokens.Scrim)
                .clickable {
                    CrashReporter.diag(ctx, "sheet: scrim tap -> dismiss")
                    onDismiss()
                },
        )
        // Sheet card: fixed preview + pull strip, pinned film picker + trust strip +
        // tab/search/Look row, scrollable inset-grouped cards, pinned Develop button.
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(sheetHeight)
                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .background(SheetTokens.Page)
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                ) {},
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // ---- Live preview zone: top of the bottom sheet ----
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(sheetHeight * previewHeightFraction)
                        .background(Color.Black)
                        .clipToBounds()
                        .onSizeChanged { previewBoxW = it.width; previewBoxH = it.height }
                        .pointerInput(photoKey) {
                            detectTapGestures(
                                onDoubleTap = {
                                    if (previewZoom > 1.01f) {
                                        previewZoom = 1f
                                        previewPan = Offset.Zero
                                    } else previewZoom = 2.5f
                                },
                            )
                        }
                        .pointerInput(photoKey) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                val nextZoom = (previewZoom * zoom).coerceIn(1f, 6f)
                                previewPan = clampPreviewPan(nextZoom, previewPan + pan)
                                previewZoom = nextZoom
                                previewPan = clampPreviewPan(nextZoom, previewPan)
                            }
                        },
                ) {
                    val pb = previewBmp
                    if (pb != null) {
                        Image(
                            bitmap = pb.asImageBitmap(),
                            contentDescription = "Developed photo preview. Pinch to zoom; double tap to reset.",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().graphicsLayer {
                                scaleX = previewZoom; scaleY = previewZoom
                                translationX = previewPan.x; translationY = previewPan.y
                            },
                        )
                    } else {
                        Box(Modifier.fillMaxSize())
                    }
                    // Minimal top-right controls only — no blocking title/caption pill.
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.End,
                    ) {
                        if (previewZoom > 1.01f) {
                            PreviewGlassPill(resetLabel, description = "Reset preview zoom") {
                                previewZoom = 1f
                                previewPan = Offset.Zero
                            }
                            Spacer(Modifier.width(6.dp))
                        }
                        PreviewGlassPill("Close", description = "Close Develop") { onDismiss() }
                    }
                    // Bottom-left: Refresh preview (only when Auto preview is off and a
                    // change has not been previewed yet) + persistent Preview approx badge.
                    Column(
                        modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (!autoPreviewOn && autoPreviewRev != autoPreviewApplied) {
                            PreviewGlassPill(refreshPreviewLabel, description = refreshPreviewLabel) {
                                manualPreviewReq++
                            }
                        }
                        PreviewGlassPill(previewApproxLabel, description = previewApproxLabel) {
                            guide = GuideContent(
                                title = previewApproxLabel,
                                subtitle = filmLabel,
                                entries = listOf(
                                    GuideEntry(
                                        label = "Preview",
                                        value = "Approx",
                                        default = "Full resolution",
                                        help = previewEntryHelp,
                                    ),
                                ),
                            )
                        }
                    }
                    previewError?.let {
                        Text(
                            it, color = Color.White, style = SheetTokens.Footnote, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                            modifier = Modifier.align(Alignment.BottomCenter)
                                .padding(start = 8.dp, end = 8.dp, bottom = 58.dp)
                                .glass(RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        visible = isDeveloping || previewBusy,
                        enter = fadeIn(), exit = fadeOut(),
                        modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.glass(RoundedCornerShape(50)).padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp), color = accent, strokeWidth = 1.5.dp,
                                trackColor = accent.copy(alpha = 0.25f),
                            )
                            Text(
                                if (previewBusy && !isDeveloping) "Rendering preview" else developingLabel,
                                color = Color.White, style = SheetTokens.Footnote, maxLines = 1, softWrap = false,
                            )
                        }
                    }
                }
                // Pull indicator: boundary tracks the finger; drag down lowers the panel
                // (taller preview), drag up pulls it up (shorter preview, more controls).
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(24.dp)
                        .background(SheetTokens.Page)
                        .draggable(
                            orientation = Orientation.Vertical,
                            state = rememberDraggableState { delta ->
                                previewHeightFraction = (previewHeightFraction + delta / sheetHeightPx)
                                    .coerceIn(0.15f, 0.60f)
                            },
                            interactionSource = handleInteraction,
                            onDragStarted = {
                                if (Prefs.haptics) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            },
                        )
                        .semantics { contentDescription = "Resize preview. Drag down to lower the controls panel, drag up to pull it up." },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 44.dp, height = 4.dp)
                            .clip(RoundedCornerShape(50))
                            .background(if (handleDragging) accent else Color.White.copy(alpha = 0.35f)),
                    )
                }
                if (dngPath == null) {
                    Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Text(
                            stringResource(R.string.redevelop_unavailable), color = Muted55, style = FilmTokens.CaptionStyle,
                            modifier = Modifier.padding(horizontal = 8.dp), maxLines = 2,
                        )
                    }
                    Box(modifier = Modifier.padding(bottom = bottomSystemInset() + 12.dp))
                } else {
                    // Film picker stays pinned so changing stock never loses your place.
                    BoxWithConstraints(modifier = Modifier.fillMaxWidth().height(52.dp)) {
                        val sidePad = ((maxWidth - 220.dp) / 2).coerceAtLeast(8.dp)
                        HorizontalPager(
                            state = pagerState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = sidePad),
                            pageSpacing = 8.dp,
                            flingBehavior = PagerDefaults.flingBehavior(
                                state = pagerState,
                                snapAnimationSpec = spring(dampingRatio = 1f, stiffness = 400f),
                            ),
                        ) { page ->
                            val f = films[page]
                            val dist = abs(pagerState.currentPage - page + pagerState.currentPageOffsetFraction)
                            val t = (1f - dist).coerceIn(0f, 1f)
                            Column(
                                modifier = Modifier.fillMaxSize()
                                    .clickable { selected = f; scope.launch { pagerState.animateScrollToPage(page) } }
                                    .semantics { contentDescription = "Film ${f.displayLabel(effectiveMode == EngineMode.DIGITAL_SIM)}" },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Text(
                                    f.displayLabel(effectiveMode == EngineMode.DIGITAL_SIM), fontFamily = FilmTokens.displayFont(),
                                    color = lerp(Muted55, Color(f.accentArgb), t),
                                    fontSize = (17.0 + 4.0 * t).sp, maxLines = 1, softWrap = false,
                                )
                                Text(
                                    "ISO ${f.iso}", style = SheetTokens.Caption2, color = Muted55.copy(alpha = t),
                                    maxLines = 1, softWrap = false,
                                )
                            }
                        }
                    }
                    // Trust strip: what will be developed, on which stock, and that the preview is approximate.
                    Text(
                        trustText, style = SheetTokens.Footnote, color = SheetTokens.TextSecondary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp).height(20.dp),
                    )
                    // Category chips + collapsed search button + Look menu trigger; when
                    // search is open the chips and Look are replaced by the field + Cancel.
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (searchOpen) {
                            Row(
                                modifier = Modifier.weight(1f).height(48.dp)
                                    .clip(RoundedCornerShape(10.dp)).background(SheetTokens.Control)
                                    .padding(start = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                AppIcon(AppIcons.Search, SheetTokens.TextTertiary, Modifier.size(16.dp))
                                Spacer(Modifier.width(8.dp))
                                BasicTextField(
                                    value = filterQuery,
                                    onValueChange = { filterQuery = it },
                                    singleLine = true,
                                    textStyle = SheetTokens.Body.copy(color = SheetTokens.TextPrimary),
                                    cursorBrush = SolidColor(accent),
                                    modifier = Modifier.weight(1f).focusRequester(searchFocus),
                                    decorationBox = { inner ->
                                        Box(contentAlignment = Alignment.CenterStart) {
                                            if (filterQuery.isEmpty()) {
                                                Text(
                                                    searchHint, style = SheetTokens.Body,
                                                    color = SheetTokens.TextTertiary,
                                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            inner()
                                        }
                                    },
                                )
                                if (filterQuery.isNotEmpty()) {
                                    Box(
                                        modifier = Modifier.size(48.dp).clip(CircleShape)
                                            .clickable(role = Role.Button) { filterQuery = "" }
                                            .semantics { contentDescription = searchClearDesc },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        AppIcon(AppIcons.X, SheetTokens.TextSecondary, Modifier.size(16.dp))
                                    }
                                } else {
                                    Spacer(Modifier.width(8.dp))
                                }
                            }
                            Box(
                                modifier = Modifier.height(48.dp).clip(RoundedCornerShape(50))
                                    .clickable(role = Role.Button) {
                                        filterQuery = ""
                                        searchOpen = false
                                        focusManager.clearFocus()
                                    }
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(cancelLabel, style = SheetTokens.Subhead, color = accentTextOnPage, maxLines = 1)
                            }
                        } else {
                            Row(
                                modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                for ((key, label) in categories) {
                                    SheetCategoryChip(
                                        label = label,
                                        selected = activeCategory == key && filterQuery.isBlank(),
                                        accent = accent,
                                        accentText = accentText,
                                        onClick = {
                                            activeCategory = key
                                            filterQuery = ""
                                            openSections = when (key) {
                                                "quick" -> setOf("exposure")
                                                else -> emptySet()
                                            }
                                        },
                                    )
                                }
                            }
                            Spacer(Modifier.width(6.dp))
                            Box(
                                modifier = Modifier.size(48.dp).clip(RoundedCornerShape(50))
                                    .background(SheetTokens.Card)
                                    .border(1.dp, SheetTokens.HighlightBorder, RoundedCornerShape(50))
                                    .clickable(role = Role.Button) { searchOpen = true }
                                    .semantics { contentDescription = searchDesc },
                                contentAlignment = Alignment.Center,
                            ) {
                                AppIcon(AppIcons.Search, SheetTokens.TextPrimary, Modifier.size(18.dp))
                            }
                            Spacer(Modifier.width(6.dp))
                            val clipboardFilmLabel = clipboard?.let { c ->
                                val cf = Film.entries.firstOrNull { it.profileId == c.filmProfileId }
                                val cm = runCatching { EngineMode.valueOf(c.engineMode) }.getOrDefault(EngineMode.SPEKTRAFILM)
                                cf?.displayLabel(cm == EngineMode.DIGITAL_SIM) ?: c.filmProfileId
                            }
                            val lookItems = listOf(
                                IosMenuItem(
                                    title = copyLabel,
                                    subtitle = filmLabel,
                                    onSelect = { lookMenuOpen = false; copyLookAction() },
                                ),
                                IosMenuItem(
                                    title = pasteLabel,
                                    subtitle = clipboardFilmLabel?.let { "From $it" } ?: pasteEmptyLabel,
                                    enabled = clipboard != null,
                                    onSelect = { lookMenuOpen = false; pasteLookAction() },
                                ),
                                IosMenuItem(
                                    title = resetDefaultsLabel,
                                    subtitle = if (canResetAll) resetSubtitle else resetDisabledLabel,
                                    destructive = true,
                                    enabled = canResetAll,
                                    dividerBefore = true,
                                    onSelect = { lookMenuOpen = false; showResetConfirm = true },
                                ),
                            )
                            SheetMenu(
                                expanded = lookMenuOpen,
                                onDismiss = { lookMenuOpen = false },
                                items = lookItems,
                                accent = accent,
                                alignEnd = true,
                            ) {
                                Box(
                                    modifier = Modifier.size(48.dp).clip(CircleShape)
                                        .background(if (lookMenuOpen) SheetTokens.Control else SheetTokens.Card)
                                        .border(1.dp, SheetTokens.HighlightBorder, CircleShape)
                                        .clickable(role = Role.Button) { lookMenuOpen = true }
                                        .semantics { contentDescription = moreActionsLabel },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    AppIcon(AppIcons.Ellipsis, SheetTokens.TextPrimary, Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                    // Scrollable stack of inset-grouped category cards.
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(listScroll)
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val stock = stockRedevelopState(selected, effectiveMode, Prefs.gamut, Prefs.drMode)
                        val handleSpektraChange: (String, String) -> Unit = { path, value ->
                            spektraValues[path] = value
                            if (path == "workflow.auto_preview") {
                                if (SpektraDevelop.isBoolTrue(value)) autoPreviewRev++
                            } else {
                                autoPreviewRev++
                            }
                            if (path == "camera.exposure_compensation_ev") {
                                ev = value.toDoubleOrNull()?.toFloat() ?: ev
                            }
                            if (path == "io.output_color_space") {
                                gamutIndex = if (value == "Display P3") 1 else 0
                            }
                        }
                        val quickQuery = filterQuery.trim().lowercase(Locale.US)
                        val quickTokens = quickQuery.split(Regex("\\s+")).filter { it.isNotBlank() }
                        val quickHaystack = buildString {
                            append("quick engine spektra digital exposure compensation ev colour color rotation dynamic range auto auto-exposure method metering ")
                            append(ControlHelp.sectionIntro("engine").orEmpty()).append(' ')
                            append(ControlHelp.sectionIntro("exposure").orEmpty()).append(' ')
                            append(ControlHelp.sectionIntro("colour").orEmpty()).append(' ')
                            if (effectiveMode == EngineMode.SPEKTRAFILM) {
                                for (p in SpektraLayout.QUICK_PATHS) {
                                    val sp = spektraSpecs.firstOrNull { it.path == p } ?: continue
                                    append(sp.label).append(' ').append(sp.tooltip).append(' ')
                                    append(ControlHelp.helpFor(sp.path, sp.tooltip, group = sp.group, min = sp.min, max = sp.max)).append(' ')
                                }
                            }
                        }.lowercase(Locale.US)
                        val showQuickCards = (activeCategory == "quick" && quickTokens.isEmpty()) ||
                            (quickTokens.isNotEmpty() && quickTokens.all { quickHaystack.contains(it) })
                        if (showQuickCards) {
                            // ---- Engine (cross-mode re-develop toggle) ----
                            SheetCard(
                                title = "Engine",
                                summary = if (effectiveMode == EngineMode.DIGITAL_SIM) "Digital" else "Spektra",
                                hasChanges = false,
                                expanded = filterQuery.isNotEmpty() || "engine" in openSections,
                                accent = accent, reduceMotion = reduceMotion,
                                onToggle = {
                                    openSections = if ("engine" in openSections) openSections - "engine" else openSections + "engine"
                                },
                                onInfo = {
                                    val digital = effectiveMode == EngineMode.DIGITAL_SIM
                                    guide = GuideContent(
                                        title = "Engine",
                                        subtitle = filmLabel,
                                        entries = listOf(
                                            GuideEntry(
                                                label = "Spektra",
                                                value = if (digital) "Off" else "On",
                                                default = "On",
                                                help = ControlHelp.helpFor("trust.engine_spektra"),
                                            ),
                                            GuideEntry(
                                                label = "Digital",
                                                value = if (digital) "On" else "Off",
                                                default = "Off",
                                                help = ControlHelp.helpFor("trust.engine_digital"),
                                            ),
                                        ),
                                    )
                                },
                            ) {
                                SheetSegmentedBlock(
                                    label = "Engine mode",
                                    options = EngineMode.entries.map { it.displayLabel() },
                                    selected = if (effectiveMode == EngineMode.DIGITAL_SIM) 1 else 0,
                                    accent = accent,
                                    accentText = accentText,
                                    reduceMotion = reduceMotion,
                                    description = "Engine mode",
                                    showDivider = false,
                                    onSelect = { idx ->
                                        val target = if (idx == 1) EngineMode.DIGITAL_SIM else EngineMode.SPEKTRAFILM
                                        if (target != effectiveMode) {
                                            effectiveMode = target
                                            if (target == EngineMode.DIGITAL_SIM) {
                                                selected = selected.counterpartForMode(true)
                                            } else if (selected.simOnly) {
                                                selected = selected.counterpartForMode(false)
                                            }
                                            paperIndex = 0
                                        }
                                    },
                                )
                                SheetFooter(
                                    when (effectiveMode) {
                                        EngineMode.DIGITAL_SIM -> "Digital film recipes: measured color LUT cores on a neutral digital base — no virtual negative."
                                        else -> "Physical film simulation: RAW exposes a virtual negative (measured film curves), then prints and scans — grain and halation formed in the negative."
                                    },
                                )
                                if (modeMismatch) {
                                    SheetFooter(
                                        "Originally developed in ${if (savedMode == EngineMode.DIGITAL_SIM) "Digital" else "Spektra"} — engine-specific sliders reset",
                                        accent = true, accentText = accentText,
                                    )
                                }
                                SheetFooter(engineNote, accent = true, accentText = accentText)
                            }

                            // ---- Exposure ----
                            val autoExpSpec = if (effectiveMode == EngineMode.SPEKTRAFILM)
                                spektraSpecs.firstOrNull { it.path == "camera.auto_exposure" } else null
                            val autoMethodSpec = if (effectiveMode == EngineMode.SPEKTRAFILM)
                                spektraSpecs.firstOrNull { it.path == "camera.auto_exposure_method" } else null
                            SheetCard(
                                title = "Exposure",
                                summary = if (ev != 0f) evText else defaultLabel,
                                hasChanges = ev != 0f,
                                expanded = filterQuery.isNotEmpty() || "exposure" in openSections,
                                accent = accent, reduceMotion = reduceMotion,
                                onToggle = {
                                    openSections = if ("exposure" in openSections) openSections - "exposure" else openSections + "exposure"
                                },
                                onInfo = {
                                    val entries = mutableListOf(
                                        legacyGuideEntry(
                                            label = exposureLabel,
                                            value = evText, default = "EV 0.0", helpKey = "legacy.exposure",
                                        ),
                                    )
                                    entries += spektraGuideEntries(
                                        listOfNotNull(autoExpSpec, autoMethodSpec), spektraValues, spektraDefaults, "Exposure",
                                    )
                                    guide = GuideContent(title = "Exposure", subtitle = filmLabel, entries = entries)
                                },
                            ) {
                                SheetSliderBlock(
                                    label = exposureLabel,
                                    valueText = evText,
                                    changed = ev != 0f,
                                    accentText = accentText,
                                    defaultText = "EV 0.0",
                                    onReset = { evReset() },
                                    showDivider = false,
                                    ticks = listOf("-2", "0", "+2"),
                                    slider = {
                                        RedevelopEvSlider(
                                            value = ev,
                                            onValue = {
                                                ev = it
                                                spektraValues["camera.exposure_compensation_ev"] =
                                                    SpektraDevelop.formatNumber(it.toDouble())
                                                autoPreviewRev++
                                            },
                                            accent = accent,
                                            hapticsOn = Prefs.haptics,
                                            description = evAnnounced,
                                        )
                                    },
                                )
                                if (autoExpSpec != null) {
                                    SpektraControl(
                                        spec = autoExpSpec,
                                        value = spektraValues[autoExpSpec.path] ?: spektraDefaults[autoExpSpec.path] ?: "",
                                        defaultValue = spektraDefaults[autoExpSpec.path],
                                        accent = accent, accentText = accentText, reduceMotion = reduceMotion,
                                        onChange = handleSpektraChange,
                                    )
                                }
                                if (autoMethodSpec != null) {
                                    var methodOpen by remember(filterQuery) { mutableStateOf(filterQuery.isNotEmpty()) }
                                    if (filterQuery.isEmpty()) {
                                        MoreOptionsRow(
                                            expanded = methodOpen,
                                            accentText = accentText,
                                            showDivider = true,
                                            onToggle = { methodOpen = !methodOpen },
                                        )
                                    }
                                    if (filterQuery.isNotEmpty() || methodOpen) {
                                        SpektraControl(
                                            spec = autoMethodSpec,
                                            value = spektraValues[autoMethodSpec.path] ?: spektraDefaults[autoMethodSpec.path] ?: "",
                                            defaultValue = spektraDefaults[autoMethodSpec.path],
                                            accent = accent, accentText = accentText, reduceMotion = reduceMotion,
                                            onChange = handleSpektraChange,
                                        )
                                    }
                                }
                            }

                            // ---- Colour & rotation ----
                            val drValues = listOf(0, 200, 400, -1)
                            val drLabels = listOf("DR100", "DR200", "DR400", "DR Auto")
                            val drIndex = drValues.indexOf(drMode).coerceAtLeast(0)
                            SheetCard(
                                title = "Colour & rotation",
                                summary = "${if (gamutIndex == 1) "Display P3" else "sRGB"} · ${rotationLabels[rotationIndex.coerceIn(0, 4)]}",
                                hasChanges = rotationIndex != 0 || gamutIndex != (stock.gamut),
                                expanded = filterQuery.isNotEmpty() || "colour" in openSections,
                                accent = accent, reduceMotion = reduceMotion,
                                onToggle = {
                                    openSections = if ("colour" in openSections) openSections - "colour" else openSections + "colour"
                                },
                                onInfo = {
                                    val entries = mutableListOf(
                                        GuideEntry(
                                            label = "Colour space",
                                            value = if (gamutIndex == 1) "Display P3" else "sRGB",
                                            default = "sRGB",
                                            help = ControlHelp.helpFor("legacy.colour_space"),
                                        ),
                                    )
                                    if (effectiveMode == EngineMode.DIGITAL_SIM) {
                                        entries += GuideEntry(
                                            label = "Dynamic range",
                                            value = drLabels[drIndex], default = "DR100",
                                            help = ControlHelp.helpFor("legacy.dynamic_range"),
                                        )
                                    }
                                    entries += GuideEntry(
                                        label = "Rotation",
                                        value = rotationLabels[rotationIndex.coerceIn(0, 4)], default = "Auto",
                                        help = ControlHelp.helpFor("legacy.rotation"),
                                    )
                                    guide = GuideContent(title = "Colour & rotation", subtitle = filmLabel, entries = entries)
                                },
                            ) {
                                SheetSegmentedBlock(
                                    label = "Colour space",
                                    options = listOf("sRGB", "Display P3"),
                                    selected = gamutIndex,
                                    accent = accent, accentText = accentText, reduceMotion = reduceMotion,
                                    description = "Colour space",
                                    changed = gamutIndex != stock.gamut,
                                    showDivider = false,
                                    onSelect = {
                                        gamutIndex = it.coerceIn(0, 1)
                                        spektraValues["io.output_color_space"] = if (gamutIndex == 1) "Display P3" else "sRGB"
                                        autoPreviewRev++
                                    },
                                )
                                if (effectiveMode == EngineMode.DIGITAL_SIM) {
                                    SheetSegmentedBlock(
                                        label = "Dynamic range",
                                        options = drLabels,
                                        selected = drIndex,
                                        accent = accent, accentText = accentText, reduceMotion = reduceMotion,
                                        description = "Dynamic range",
                                        changed = drIndex != 0,
                                        onSelect = { idx ->
                                            val v = drValues[idx.coerceIn(0, 3)]
                                            drMode = v
                                            Prefs.drMode = v
                                        },
                                    )
                                }
                                SheetSegmentedBlock(
                                    label = "Rotation",
                                    options = rotationLabels,
                                    selected = rotationIndex,
                                    accent = accent, accentText = accentText, reduceMotion = reduceMotion,
                                    description = "Rotation",
                                    changed = rotationIndex != 0,
                                    onSelect = { rotationIndex = it.coerceIn(0, 4); autoPreviewRev++ },
                                )
                            }
                        }  // quick cards

                        if (effectiveMode == EngineMode.SPEKTRAFILM) {
                            // ---- Spektrafilm: photo-oriented cards driven by the manifest ----
                            val scanFilmNow = SpektraDevelop.isBoolTrue(spektraValues["io.scan_film"] ?: "0")
                            val printActive = selected.path == FilmPath.NEGATIVE_PRINT && !scanFilmNow
                            val query = filterQuery.trim().lowercase(Locale.US)
                            val queryTokens = query.split(Regex("\\s+")).filter { it.isNotBlank() }
                            fun textMatches(text: String): Boolean {
                                if (queryTokens.isEmpty()) return true
                                val hay = text.lowercase(Locale.US)
                                return queryTokens.all { hay.contains(it) }
                            }
                            fun specSearchText(spec: SpektraSpecUi): String = listOf(
                                spec.label, spec.group, spec.path, spec.tooltip,
                                spec.enum.joinToString(" ") { humanizeSpektraEnum(it) },
                                ControlHelp.helpFor(spec.path, spec.tooltip, group = spec.group, min = spec.min, max = spec.max),
                            ).joinToString(" ")
                            fun specMatches(spec: SpektraSpecUi): Boolean = queryTokens.isEmpty() || textMatches(specSearchText(spec))
                            val paperOptions = selected.paperOptions()
                            val paperPidNow = paperOptions.getOrNull(paperIndex) ?: selected.paperProfileId ?: ""
                            val paperHaystack = "print paper stock profile ${Film.paperLabel(paperPidNow)} paper stock for the print stage"
                            val paperMatches = printActive && paperOptions.size > 1 && query.isNotEmpty() && textMatches(paperHaystack)
                            val paperVisible = printActive && paperOptions.size > 1 &&
                                ((activeCategory == "print" && query.isEmpty()) || paperMatches)
                            val availableSpecs = spektraSpecs.filter { spec ->
                                spec.path !in setOf(
                                    "selection.film_stock", "selection.print_paper",
                                    "io.input_color_space", "io.input_cctf_decoding",
                                ) && spec.path !in SpektraLayout.QUICK_PATHS &&
                                    spec.path != SpektraLayout.SCAN_MODE_PATH &&
                                    (!spec.negativeOnly || selected.path == FilmPath.NEGATIVE_PRINT || scanFilmNow)
                            }
                            val scanModeSpec = spektraSpecs.firstOrNull { it.path == SpektraLayout.SCAN_MODE_PATH }
                            val unmatchedSpecs = availableSpecs.filter { SpektraLayout.cardIdFor(it.path) == null }

                            fun cardViews(tab: String): List<Pair<SpektraLayout.CardDef, List<SpektraSpecUi>>> {
                                val out = ArrayList<Pair<SpektraLayout.CardDef, List<SpektraSpecUi>>>()
                                for (def in SpektraLayout.cardsFor(tab, printActive)) {
                                    val cardSpecs = availableSpecs.filter { SpektraLayout.cardIdFor(it.path) == def.id }
                                    if (cardSpecs.isEmpty()) continue
                                    if (query.isEmpty()) {
                                        if (activeCategory == tab) out.add(def to cardSpecs)
                                    } else {
                                        val matched = cardSpecs.filter { spec -> specMatches(spec) }
                                        if (matched.isNotEmpty()) {
                                            out.add(def to matched)
                                        } else {
                                            val defHay = def.title + " " + def.intro + " " + cardSpecs.joinToString(" ") { specSearchText(it) }
                                            if (textMatches(defHay)) out.add(def to cardSpecs)
                                        }
                                    }
                                }
                                return out
                            }

                            fun otherCardView(): Pair<SpektraLayout.CardDef, List<SpektraSpecUi>>? {
                                if (unmatchedSpecs.isEmpty()) return null
                                if (query.isEmpty()) {
                                    return if (activeCategory == SpektraLayout.TAB_ADVANCED) SpektraLayout.OTHER_CARD to unmatchedSpecs else null
                                }
                                val matched = unmatchedSpecs.filter { spec -> specMatches(spec) }
                                if (matched.isNotEmpty()) return SpektraLayout.OTHER_CARD to matched
                                val defHay = SpektraLayout.OTHER_CARD.title + " " + SpektraLayout.OTHER_CARD.intro + " " +
                                    unmatchedSpecs.joinToString(" ") { specSearchText(it) }
                                return if (textMatches(defHay)) SpektraLayout.OTHER_CARD to unmatchedSpecs else null
                            }

                            var spektraRendered = 0

                            if (paperVisible) {
                                val paperSel = paperIndex.coerceIn(0, paperOptions.size - 1)
                                var paperMenuOpen by remember { mutableStateOf(false) }
                                spektraRendered++
                                SheetCard(
                                    title = "Print paper",
                                    summary = Film.paperLabel(paperOptions[paperSel]),
                                    hasChanges = paperSel != 0,
                                    expanded = paperMatches || SpektraLayout.PAPER_CARD_ID in openSections,
                                    accent = accent, reduceMotion = reduceMotion,
                                    onToggle = {
                                        if (query.isEmpty()) {
                                            openSections = if (SpektraLayout.PAPER_CARD_ID in openSections) openSections - SpektraLayout.PAPER_CARD_ID else openSections + SpektraLayout.PAPER_CARD_ID
                                        }
                                    },
                                    onInfo = {
                                        guide = GuideContent(
                                            title = "Print paper",
                                            subtitle = filmLabel,
                                            entries = listOf(
                                                GuideEntry(
                                                    label = "Paper",
                                                    value = Film.paperLabel(paperOptions[paperSel]),
                                                    default = Film.paperLabel(paperOptions.first()),
                                                    help = ControlHelp.helpFor("legacy.paper"),
                                                ),
                                            ),
                                        )
                                    },
                                ) {
                                    SheetMenu(
                                        expanded = paperMenuOpen,
                                        onDismiss = { paperMenuOpen = false },
                                        items = paperOptions.map { pid ->
                                            IosMenuItem(
                                                title = Film.paperLabel(pid),
                                                checked = pid == paperOptions[paperSel],
                                                onSelect = {
                                                    paperMenuOpen = false
                                                    paperIndex = paperOptions.indexOf(pid).coerceAtLeast(0)
                                                },
                                            )
                                        },
                                        accent = accent,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        SheetRow(
                                            label = "Paper",
                                            valueText = Film.paperLabel(paperOptions[paperSel]),
                                            accentText = accentText,
                                            changed = paperSel != 0,
                                            onClick = { paperMenuOpen = true },
                                            trailingChevron = true,
                                            chevronUp = paperMenuOpen,
                                            showDivider = false,
                                            resetDescription = stringResource(
                                                R.string.sheet_reset_value, "Paper", Film.paperLabel(paperOptions.first()),
                                            ),
                                            onReset = if (paperSel != 0) ({ paperIndex = 0 }) else null,
                                        )
                                    }
                                    SheetFooter(paperFooter)
                                }
                            }

                            if (spektraSpecs.isEmpty()) {
                                if (filterQuery.isNotBlank() || activeCategory != "quick") {
                                    Text(
                                        "Spektrafilm settings manifest unavailable in this build — reference defaults will be used.",
                                        color = SheetTokens.TextSecondary, style = SheetTokens.Footnote, maxLines = 2,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                    )
                                }
                            } else {
                                val tabsToRender = if (query.isEmpty()) listOf(activeCategory) else SpektraLayout.TAB_ORDER
                                for (tab in tabsToRender) {
                                    if (tab == SpektraLayout.TAB_PRINT && !printActive) continue
                                    if (tab == SpektraLayout.TAB_SCAN && scanModeSpec != null &&
                                        (query.isEmpty() || specMatches(scanModeSpec))) {
                                        val scanOn = SpektraDevelop.isBoolTrue(spektraValues[scanModeSpec.path] ?: spektraDefaults[scanModeSpec.path] ?: "0")
                                        spektraRendered++
                                        SheetCard(
                                            title = "Scan film",
                                            summary = if (scanOn) "Negative scan" else "Print",
                                            hasChanges = false,
                                            expanded = query.isNotEmpty() || SpektraLayout.SCAN_MODE_CARD_ID in openSections,
                                            accent = accent, reduceMotion = reduceMotion,
                                            onToggle = {
                                                if (query.isEmpty()) {
                                                    openSections = if (SpektraLayout.SCAN_MODE_CARD_ID in openSections) openSections - SpektraLayout.SCAN_MODE_CARD_ID else openSections + SpektraLayout.SCAN_MODE_CARD_ID
                                                }
                                            },
                                            onInfo = {
                                                guide = GuideContent(
                                                    title = "Scan film",
                                                    subtitle = filmLabel,
                                                    entries = spektraGuideEntries(listOf(scanModeSpec), spektraValues, spektraDefaults, "Scan film"),
                                                )
                                            },
                                        ) {
                                            SheetIntro("Show a scan of the developed negative directly instead of making a darkroom print.")
                                            SheetToggleRow(
                                                label = "Scan the negative directly",
                                                checked = scanOn,
                                                accent = accent, accentText = accentText, reduceMotion = reduceMotion,
                                                description = "Scan the negative directly",
                                                changed = false,
                                                showDivider = false,
                                                onCheckedChange = { checked ->
                                                    handleSpektraChange(scanModeSpec.path, if (checked) "1" else "0")
                                                },
                                            )
                                            SheetFooter(autoPreviewFooter)
                                        }
                                    }
                                    val views = ArrayList(cardViews(tab))
                                    if (tab == SpektraLayout.TAB_ADVANCED) otherCardView()?.let { views.add(it) }
                                    for ((def, cardSpecs) in views) {
                                        val key = def.id
                                        val changedCount = cardSpecs.count { spec ->
                                            (spektraValues[spec.path] ?: spektraDefaults[spec.path]) != spektraDefaults[spec.path]
                                        }
                                        spektraRendered++
                                        SheetCard(
                                            title = def.title,
                                            summary = changeSummary(changedCount),
                                            hasChanges = changedCount > 0,
                                            expanded = query.isNotEmpty() || key in openSections,
                                            accent = accent, reduceMotion = reduceMotion,
                                            onToggle = {
                                                if (query.isEmpty()) {
                                                    openSections = if (key in openSections) openSections - key else openSections + key
                                                }
                                            },
                                            onInfo = {
                                                guide = GuideContent(
                                                    title = def.title,
                                                    subtitle = filmLabel,
                                                    entries = spektraGuideEntries(cardSpecs, spektraValues, spektraDefaults, def.title),
                                                )
                                            },
                                        ) {
                                            SpektraCardControls(
                                                specs = cardSpecs,
                                                values = spektraValues,
                                                defaults = spektraDefaults,
                                                accent = accent,
                                                accentText = accentText,
                                                reduceMotion = reduceMotion,
                                                autoExpandAdvanced = query.isNotEmpty(),
                                                intro = def.intro,
                                                footer = if (def.id == "adv-preview") autoPreviewFooter else null,
                                                onChange = handleSpektraChange,
                                            )
                                        }
                                    }
                                }
                                if (query.isNotEmpty() && !showQuickCards && spektraRendered == 0) {
                                    Text(
                                        "No settings match “$filterQuery”.", color = SheetTokens.TextSecondary,
                                        style = SheetTokens.Body,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 16.dp),
                                    )
                                }
                            }
                        } else {
                            // ---- Digital-mode cards (fixed controls) ----
                            val digitalQuery = filterQuery.trim().lowercase(Locale.US)
                            val digitalTokens = digitalQuery.split(Regex("\\s+")).filter { it.isNotBlank() }
                            fun digitalMatches(keywords: String): Boolean = digitalTokens.isNotEmpty() &&
                                digitalTokens.all { keywords.contains(it) }
                            val digitalHelpHaystack =
                                ControlHelp.sectionIntros.values.joinToString(" ") + " " + ControlHelp.legacy.values.joinToString(" ") { it.oneLine }
                            val digitalHelpMatches = digitalTokens.isNotEmpty() &&
                                digitalTokens.all { digitalHelpHaystack.lowercase(Locale.US).contains(it) }
                            fun showDigitalCard(tab: String, keywords: String): Boolean =
                                (activeCategory == tab && digitalTokens.isEmpty()) ||
                                    digitalMatches(keywords) ||
                                    (digitalHelpMatches && digitalTokens.any { it in keywords })
                            val halationKeywords = "halation glow scatter bloom chromatic aberration fringing color size light texture"
                            val grainKeywords = "grain texture particle clumping size"
                            val chemistryKeywords = "film chemistry highlight tone boost lut amount dir couplers color chrome spread contrast color"
                            val printKeywords = "print paper exposure auto gamma red green blue filtration magenta yellow preflash scan veiling glare"
                            val opticsKeywords = "optics scanner lens blur sharpening unsharp clarity correction"
                            val showHalationCard = showDigitalCard("look", halationKeywords)
                            val showGrainCard = showDigitalCard("look", grainKeywords)
                            val showChemistryCard = showDigitalCard("look", chemistryKeywords)
                            val showPrintCard = showDigitalCard("print", printKeywords) &&
                                (selected.path == FilmPath.NEGATIVE_PRINT || effectiveMode == EngineMode.DIGITAL_SIM)
                            val showOpticsCard = showDigitalCard("scan", opticsKeywords)

                            val highlightLabel = if (effectiveMode == EngineMode.DIGITAL_SIM) "Highlight tone" else "Highlight boost"
                            val dirLabel = if (effectiveMode == EngineMode.DIGITAL_SIM) "LUT amount" else "DIR couplers"
                            val spreadLabel = if (effectiveMode == EngineMode.DIGITAL_SIM) "Color Chrome" else "DIR spread"
                            val fHalation = abs(halationScale - stock.halationScale) > 1e-4f
                            val fGrain = abs(grainScale - stock.grainScale) > 1e-4f
                            val fBloom = abs(bloomScale - 0f) > 1e-4f
                            val fCa = abs(caScale - 0f) > 1e-4f
                            val fScatter = effectiveMode == EngineMode.SPEKTRAFILM && abs(scatterScale - stock.scatterScale) > 1e-4f
                            val fHalSize = abs(halationSize - 1f) > 1e-4f
                            val fBoost = abs(boostScale - 1f) > 1e-4f
                            val fDirAmt = abs(dirAmount - 1f) > 1e-4f
                            val fDirSpread = abs(dirSpread - 1f) > 1e-4f
                            val fGrainSize = abs(grainSize - stock.grainSize) > 1e-4f

                            if (showHalationCard) {
                                val count = listOf(fHalation, fScatter, fBloom, fHalSize, fCa).count { it }
                                var moreOpen by remember(digitalQuery) { mutableStateOf(digitalTokens.isNotEmpty()) }
                                SheetCard(
                                    title = "Halation & glow",
                                    summary = changeSummary(count),
                                    hasChanges = count > 0,
                                    expanded = digitalQuery.isNotEmpty() || "look-halation" in openSections,
                                    accent = accent, reduceMotion = reduceMotion,
                                    onToggle = {
                                        openSections = if ("look-halation" in openSections) openSections - "look-halation" else openSections + "look-halation"
                                    },
                                    onInfo = {
                                        val entries = mutableListOf<GuideEntry>()
                                        entries += legacyGuideEntry("Halation", "%.1f×".format(halationScale), "%.1f×".format(stock.halationScale), "legacy.halation")
                                        if (effectiveMode == EngineMode.SPEKTRAFILM) {
                                            entries += legacyGuideEntry("Scatter", "%.1f×".format(scatterScale), "%.1f×".format(stock.scatterScale), "legacy.scatter")
                                        }
                                        entries += legacyGuideEntry("Bloom", "%.1f×".format(bloomScale), "0.0×", "legacy.bloom")
                                        entries += legacyGuideEntry("Halation size", "%.2f×".format(halationSize), "1.00×", "legacy.halation_size")
                                        entries += legacyGuideEntry("Chromatic aberration", "%.1f×".format(caScale), "0.0×", "legacy.ca")
                                        guide = GuideContent(title = "Halation & glow", subtitle = filmLabel, entries = entries)
                                    },
                                ) {
                                    SheetIntro("Red glow around highlights, scatter in the emulsion, and lens bloom.")
                                    LegacySliderRow("Halation", halationScale, "%.1f×".format(halationScale), stock.halationScale, "%.1f×".format(stock.halationScale), 0f..4f, 40, accent, accentText, reduceMotion, "Halation ${"%.1f".format(halationScale)} times", showDivider = false) { halationScale = it }
                                    if (effectiveMode == EngineMode.SPEKTRAFILM) {
                                        LegacySliderRow("Scatter", scatterScale, "%.1f×".format(scatterScale), stock.scatterScale, "%.1f×".format(stock.scatterScale), 0f..2f, 20, accent, accentText, reduceMotion, "Scatter ${"%.1f".format(scatterScale)} times") { scatterScale = it }
                                    }
                                    LegacySliderRow("Bloom", bloomScale, "%.1f×".format(bloomScale), 0f, "0.0×", 0f..2f, 20, accent, accentText, reduceMotion, "Bloom ${"%.1f".format(bloomScale)} times") { bloomScale = it }
                                    if (digitalTokens.isEmpty()) {
                                        MoreOptionsRow(expanded = moreOpen, accentText = accentText, showDivider = true) { moreOpen = !moreOpen }
                                    }
                                    if (digitalTokens.isNotEmpty() || moreOpen) {
                                        LegacySliderRow("Halation size", halationSize, "%.2f×".format(halationSize), 1f, "1.00×", 0.25f..3f, 55, accent, accentText, reduceMotion, "Halation size ${"%.2f".format(halationSize)}") { halationSize = it }
                                        LegacySliderRow("Chromatic aberration", caScale, "%.1f×".format(caScale), 0f, "0.0×", 0f..2f, 20, accent, accentText, reduceMotion, "Chromatic aberration ${"%.1f".format(caScale)} times") { caScale = it }
                                    }
                                }
                            }

                            if (showGrainCard) {
                                val count = listOf(fGrain, fGrainSize).count { it }
                                var moreOpen by remember(digitalQuery) { mutableStateOf(digitalTokens.isNotEmpty()) }
                                SheetCard(
                                    title = "Grain",
                                    summary = changeSummary(count),
                                    hasChanges = count > 0,
                                    expanded = digitalQuery.isNotEmpty() || "look-grain" in openSections,
                                    accent = accent, reduceMotion = reduceMotion,
                                    onToggle = {
                                        openSections = if ("look-grain" in openSections) openSections - "look-grain" else openSections + "look-grain"
                                    },
                                    onInfo = {
                                        guide = GuideContent(
                                            title = "Grain", subtitle = filmLabel,
                                            entries = listOf(
                                                legacyGuideEntry("Grain", "%.1f×".format(grainScale), "%.1f×".format(stock.grainScale), "legacy.grain"),
                                                legacyGuideEntry("Grain size", "%.2f×".format(grainSize), "%.2f×".format(stock.grainSize), "legacy.grain_size"),
                                            ),
                                        )
                                    },
                                ) {
                                    SheetIntro("Film grain: how much grain appears and how coarse it is.")
                                    LegacySliderRow("Grain", grainScale, "%.1f×".format(grainScale), stock.grainScale, "%.1f×".format(stock.grainScale), 0f..3f, 30, accent, accentText, reduceMotion, "Grain ${"%.1f".format(grainScale)} times", showDivider = false) { grainScale = it }
                                    if (digitalTokens.isEmpty()) {
                                        MoreOptionsRow(expanded = moreOpen, accentText = accentText, showDivider = true) { moreOpen = !moreOpen }
                                    }
                                    if (digitalTokens.isNotEmpty() || moreOpen) {
                                        LegacySliderRow("Grain size", grainSize, "%.2f×".format(grainSize), stock.grainSize, "%.2f×".format(stock.grainSize), 0.5f..3f, 50, accent, accentText, reduceMotion, "Grain size ${"%.2f".format(grainSize)}") { grainSize = it }
                                    }
                                }
                            }

                            if (showChemistryCard) {
                                val count = listOf(fBoost, fDirAmt, fDirSpread).count { it }
                                var moreOpen by remember(digitalQuery) { mutableStateOf(digitalTokens.isNotEmpty()) }
                                SheetCard(
                                    title = "Film chemistry",
                                    summary = changeSummary(count),
                                    hasChanges = count > 0,
                                    expanded = digitalQuery.isNotEmpty() || "look-chemistry" in openSections,
                                    accent = accent, reduceMotion = reduceMotion,
                                    onToggle = {
                                        openSections = if ("look-chemistry" in openSections) openSections - "look-chemistry" else openSections + "look-chemistry"
                                    },
                                    onInfo = {
                                        guide = GuideContent(
                                            title = "Film chemistry", subtitle = filmLabel,
                                            entries = listOf(
                                                legacyGuideEntry(highlightLabel, "%.1f×".format(boostScale), "1.0×", if (effectiveMode == EngineMode.DIGITAL_SIM) "legacy.highlight_tone" else "legacy.highlight_boost"),
                                                legacyGuideEntry(dirLabel, "%.2f×".format(dirAmount), "1.00×", if (effectiveMode == EngineMode.DIGITAL_SIM) "legacy.lut_amount" else "legacy.dir_couplers"),
                                                legacyGuideEntry(spreadLabel, "%.2f×".format(dirSpread), "1.00×", if (effectiveMode == EngineMode.DIGITAL_SIM) "legacy.color_chrome" else "legacy.dir_spread"),
                                            ),
                                        )
                                    },
                                ) {
                                    SheetIntro("How the film dyes and couplers shape highlights and colour.")
                                    LegacySliderRow(highlightLabel, boostScale, "%.1f×".format(boostScale), 1f, "1.0×", 0f..2f, 20, accent, accentText, reduceMotion, "Highlight boost ${"%.1f".format(boostScale)} times", showDivider = false) { boostScale = it }
                                    LegacySliderRow(dirLabel, dirAmount, "%.2f×".format(dirAmount), 1f, "1.00×", 0f..1f, 20, accent, accentText, reduceMotion, "$dirLabel ${"%.2f".format(dirAmount)}") { dirAmount = it }
                                    if (digitalTokens.isEmpty()) {
                                        MoreOptionsRow(expanded = moreOpen, accentText = accentText, showDivider = true) { moreOpen = !moreOpen }
                                    }
                                    if (digitalTokens.isNotEmpty() || moreOpen) {
                                        LegacySliderRow(spreadLabel, dirSpread, "%.2f×".format(dirSpread), 1f, "1.00×", 0.25f..3f, 55, accent, accentText, reduceMotion, "$spreadLabel ${"%.2f".format(dirSpread)}") { dirSpread = it }
                                    }
                                }
                            }

                            // ---- Print (negative stocks only; always in Digital Sim) ----
                            if (showPrintCard) {
                                val papers = selected.paperOptions()
                                val paperSel = paperIndex.coerceIn(0, (papers.size - 1).coerceAtLeast(0))
                                val pExp = abs(printExpEv) > 0.01f
                                val pAuto = autoPrint != stock.autoPrintExposure
                                val pGamma = abs(printGamma - stock.printGamma) > 1e-4f
                                val pR = abs(printGammaR - stock.printGammaR) > 1e-4f
                                val pG = abs(printGammaG - stock.printGammaG) > 1e-4f
                                val pB = abs(printGammaB - stock.printGammaB) > 1e-4f
                                val pM = abs(filtrationM) > 1e-4f
                                val pY = abs(filtrationY) > 1e-4f
                                val pPre = abs(preflashExposure) > 1e-4f
                                val pPreM = abs(preflashM) > 1e-4f
                                val pPreY = abs(preflashY) > 1e-4f
                                val pGlare = abs(viewGlare - stock.viewGlare) > 1e-4f
                                val pPaper = paperIndex != 0
                                val printChangedCount = listOf(pExp, pAuto, pGamma, pR, pG, pB, pM, pY, pPre, pPreM, pPreY, pGlare, pPaper).count { it }
                                val printEvText = when {
                                    printExpEv > 0.01f -> "EV +${"%.1f".format(printExpEv)}"
                                    printExpEv < -0.01f -> "EV ${"%.1f".format(printExpEv)}"
                                    else -> "EV 0.0"
                                }
                                val printEvDefaultText = "EV 0.0"
                                var paperMenuOpen by remember { mutableStateOf(false) }
                                SheetCard(
                                    title = "Print",
                                    summary = changeSummary(printChangedCount),
                                    hasChanges = printChangedCount > 0,
                                    expanded = digitalQuery.isNotEmpty() || "print" in openSections,
                                    accent = accent, reduceMotion = reduceMotion,
                                    onToggle = {
                                        openSections = if ("print" in openSections) openSections - "print" else openSections + "print"
                                    },
                                    onInfo = {
                                        val entries = mutableListOf<GuideEntry>()
                                        if (papers.size > 1) {
                                            entries += legacyGuideEntry("Paper", Film.paperLabel(papers[paperSel]), Film.paperLabel(papers.first()), "legacy.paper")
                                        }
                                        entries += legacyGuideEntry("Print exposure", printEvText, printEvDefaultText, "legacy.print_exposure")
                                        entries += legacyGuideEntry("Auto print exposure", if (autoPrint) "On" else "Off", if (stock.autoPrintExposure) "On" else "Off", "legacy.auto_print")
                                        entries += legacyGuideEntry("Print gamma", "%.2f×".format(printGamma), "%.2f×".format(stock.printGamma), "legacy.print_gamma")
                                        entries += legacyGuideEntry("Red gamma", "%.2f×".format(printGammaR), "%.2f×".format(stock.printGammaR), "legacy.print_gamma_r")
                                        entries += legacyGuideEntry("Green gamma", "%.2f×".format(printGammaG), "%.2f×".format(stock.printGammaG), "legacy.print_gamma_g")
                                        entries += legacyGuideEntry("Blue gamma", "%.2f×".format(printGammaB), "%.2f×".format(stock.printGammaB), "legacy.print_gamma_b")
                                        entries += legacyGuideEntry("Magenta filtration", "${filtrationM.toInt()} CC", "0 CC", "legacy.filtration_m")
                                        entries += legacyGuideEntry("Yellow filtration", "${filtrationY.toInt()} CC", "0 CC", "legacy.filtration_y")
                                        entries += legacyGuideEntry("Preflash exposure", "%.2f".format(preflashExposure), "0.00", "legacy.preflash_exposure")
                                        entries += legacyGuideEntry("Preflash magenta", "${preflashM.toInt()} CC", "0 CC", "legacy.preflash_m")
                                        entries += legacyGuideEntry("Preflash yellow", "${preflashY.toInt()} CC", "0 CC", "legacy.preflash_y")
                                        entries += legacyGuideEntry("Veiling glare", String.format(Locale.US, "%.1f%%", viewGlare * 100), String.format(Locale.US, "%.1f%%", stock.viewGlare * 100), "legacy.view_glare")
                                        guide = GuideContent(title = "Print", subtitle = filmLabel, entries = entries)
                                    },
                                ) {
                                    if (papers.size > 1) {
                                        SheetMenu(
                                            expanded = paperMenuOpen,
                                            onDismiss = { paperMenuOpen = false },
                                            items = papers.map { pid ->
                                                IosMenuItem(
                                                    title = Film.paperLabel(pid),
                                                    checked = pid == papers[paperSel],
                                                    onSelect = {
                                                        paperMenuOpen = false
                                                        CrashReporter.diag(ctx, "sheet: paper pick $pid")
                                                        paperIndex = papers.indexOf(pid).coerceAtLeast(0)
                                                    },
                                                )
                                            },
                                            accent = accent,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            SheetRow(
                                                label = "Paper",
                                                valueText = Film.paperLabel(papers[paperSel]),
                                                accentText = accentText,
                                                changed = paperIndex != 0,
                                                onClick = { paperMenuOpen = true },
                                                trailingChevron = true,
                                                chevronUp = paperMenuOpen,
                                                showDivider = false,
                                                resetDescription = stringResource(R.string.sheet_reset_value, "Paper", Film.paperLabel(papers.first())),
                                                onReset = if (paperIndex != 0) ({ paperIndex = 0 }) else null,
                                            )
                                        }
                                    }
                                    SheetGroupHeader("Exposure & tone", first = papers.size <= 1)
                                    LegacySliderRow("Print exposure", printExpEv, printEvText, 0f, printEvDefaultText, -2f..2f, 12, accent, accentText, reduceMotion, "Print exposure ${"%.1f".format(printExpEv)} EV", bipolar = true) { printExpEv = it }
                                    SheetToggleRow(
                                        label = "Auto print exposure",
                                        checked = autoPrint,
                                        accent = accent, accentText = accentText, reduceMotion = reduceMotion,
                                        description = "Auto print exposure",
                                        changed = pAuto,
                                        onCheckedChange = { autoPrint = it },
                                    )
                                    SheetGroupHeader("Gamma")
                                    LegacySliderRow("Print gamma", printGamma, "%.2f×".format(printGamma), stock.printGamma, "%.2f×".format(stock.printGamma), 0.5f..1.5f, 100, accent, accentText, reduceMotion, "Print gamma ${"%.2f".format(printGamma)}") { printGamma = it }
                                    LegacySliderRow("Red gamma", printGammaR, "%.2f×".format(printGammaR), stock.printGammaR, "%.2f×".format(stock.printGammaR), 0.5f..1.5f, 100, accent, accentText, reduceMotion, "Red gamma ${"%.2f".format(printGammaR)}") { printGammaR = it }
                                    LegacySliderRow("Green gamma", printGammaG, "%.2f×".format(printGammaG), stock.printGammaG, "%.2f×".format(stock.printGammaG), 0.5f..1.5f, 100, accent, accentText, reduceMotion, "Green gamma ${"%.2f".format(printGammaG)}") { printGammaG = it }
                                    LegacySliderRow("Blue gamma", printGammaB, "%.2f×".format(printGammaB), stock.printGammaB, "%.2f×".format(stock.printGammaB), 0.5f..1.5f, 100, accent, accentText, reduceMotion, "Blue gamma ${"%.2f".format(printGammaB)}") { printGammaB = it }
                                    SheetGroupHeader("Filtration")
                                    LegacySliderRow("Magenta filtration", filtrationM, "${filtrationM.toInt()} CC", 0f, "0 CC", -100f..100f, 200, accent, accentText, reduceMotion, "Magenta filtration ${filtrationM.toInt()} CC") { filtrationM = it }
                                    LegacySliderRow("Yellow filtration", filtrationY, "${filtrationY.toInt()} CC", 0f, "0 CC", -100f..100f, 200, accent, accentText, reduceMotion, "Yellow filtration ${filtrationY.toInt()} CC") { filtrationY = it }
                                    SheetGroupHeader("Pre-flash")
                                    LegacySliderRow("Preflash exposure", preflashExposure, "%.2f".format(preflashExposure), 0f, "0.00", 0f..0.5f, 50, accent, accentText, reduceMotion, "Preflash exposure ${"%.2f".format(preflashExposure)}") { preflashExposure = it }
                                    LegacySliderRow("Preflash magenta", preflashM, "${preflashM.toInt()} CC", 0f, "0 CC", -100f..100f, 200, accent, accentText, reduceMotion, "Preflash magenta ${preflashM.toInt()} CC") { preflashM = it }
                                    LegacySliderRow("Preflash yellow", preflashY, "${preflashY.toInt()} CC", 0f, "0 CC", -100f..100f, 200, accent, accentText, reduceMotion, "Preflash yellow ${preflashY.toInt()} CC") { preflashY = it }
                                    SheetGroupHeader("Scan")
                                    LegacySliderRow("Veiling glare", viewGlare, String.format(Locale.US, "%.1f%%", viewGlare * 100), stock.viewGlare, String.format(Locale.US, "%.1f%%", stock.viewGlare * 100), 0f..0.02f, 20, accent, accentText, reduceMotion, String.format(Locale.US, "Veiling glare %.1f percent", viewGlare * 100)) { viewGlare = it }
                                }
                            }

                            // ---- Optics & scanner (Scan tab) ----
                            if (showOpticsCard) {
                                val oLens = abs(lensBlurUm - stock.lensBlurUm) > 1e-4f
                                val oScanner = abs(scannerBlurUm - stock.scannerBlurUm) > 1e-4f
                                val oClarity = effectiveMode == EngineMode.DIGITAL_SIM && abs(claritySteps - stock.claritySteps) > 1e-4f
                                val oSharpen = abs(unsharpScale - stock.unsharpScale) > 1e-4f
                                val oBw = effectiveMode == EngineMode.SPEKTRAFILM && bwCorrection != stock.bwCorrection
                                val opticsChangedCount = listOf(oLens, oScanner, oClarity, oSharpen, oBw).count { it }
                                val sharpenLabel = if (effectiveMode == EngineMode.DIGITAL_SIM) "Sharpening" else "Unsharp mask"
                                val sharpenText = "%.1f×".format(unsharpScale)
                                val sharpenDefault = "%.1f×".format(stock.unsharpScale)
                                SheetCard(
                                    title = "Optics & scanner",
                                    summary = changeSummary(opticsChangedCount),
                                    hasChanges = opticsChangedCount > 0,
                                    expanded = digitalQuery.isNotEmpty() || "optics" in openSections,
                                    accent = accent, reduceMotion = reduceMotion,
                                    onToggle = {
                                        openSections = if ("optics" in openSections) openSections - "optics" else openSections + "optics"
                                    },
                                    onInfo = {
                                        val entries = mutableListOf(
                                            legacyGuideEntry("Lens blur", "${lensBlurUm.toInt()} µm", "${stock.lensBlurUm.toInt()} µm", "legacy.lens_blur"),
                                            legacyGuideEntry("Scanner blur", "${scannerBlurUm.toInt()} µm", "${stock.scannerBlurUm.toInt()} µm", "legacy.scanner_blur"),
                                        )
                                        if (effectiveMode == EngineMode.DIGITAL_SIM) {
                                            entries += legacyGuideEntry("Clarity", "%+.1f".format(claritySteps), "%+.1f".format(stock.claritySteps), "legacy.clarity")
                                            entries += legacyGuideEntry("Sharpening", sharpenText, sharpenDefault, "legacy.sharpening")
                                        } else {
                                            entries += legacyGuideEntry("Unsharp mask", sharpenText, sharpenDefault, "legacy.unsharp_mask")
                                            entries += legacyGuideEntry("Scanner B/W correction", if (bwCorrection) "On" else "Off", if (stock.bwCorrection) "On" else "Off", "legacy.bw_correction")
                                        }
                                        guide = GuideContent(title = "Optics & scanner", subtitle = filmLabel, entries = entries)
                                    },
                                ) {
                                    SheetGroupHeader("Lens & scanner", first = true)
                                    LegacySliderRow("Lens blur", lensBlurUm, "${lensBlurUm.toInt()} µm", stock.lensBlurUm, "${stock.lensBlurUm.toInt()} µm", 0f..40f, 40, accent, accentText, reduceMotion, "Lens blur ${lensBlurUm.toInt()} micrometers") { lensBlurUm = it }
                                    LegacySliderRow("Scanner blur", scannerBlurUm, "${scannerBlurUm.toInt()} µm", stock.scannerBlurUm, "${stock.scannerBlurUm.toInt()} µm", 0f..40f, 40, accent, accentText, reduceMotion, "Scanner blur ${scannerBlurUm.toInt()} micrometers") { scannerBlurUm = it }
                                    SheetGroupHeader("Sharpening")
                                    if (effectiveMode == EngineMode.DIGITAL_SIM) {
                                        LegacySliderRow("Clarity", claritySteps, "%+.1f".format(claritySteps), stock.claritySteps, "%+.1f".format(stock.claritySteps), -5f..5f, 50, accent, accentText, reduceMotion, "Clarity ${"%+.1f".format(claritySteps)}") { claritySteps = it }
                                    }
                                    LegacySliderRow(sharpenLabel, unsharpScale, sharpenText, stock.unsharpScale, sharpenDefault, 0f..2f, 20, accent, accentText, reduceMotion, "$sharpenLabel ${"%.1f".format(unsharpScale)} times") { unsharpScale = it }
                                    if (effectiveMode == EngineMode.SPEKTRAFILM) {
                                        SheetToggleRow(
                                            label = "Scanner B/W correction",
                                            checked = bwCorrection,
                                            accent = accent, accentText = accentText, reduceMotion = reduceMotion,
                                            description = "Scanner B/W correction",
                                            changed = oBw,
                                            onCheckedChange = { bwCorrection = it },
                                        )
                                    }
                                }
                            }
                            if (digitalTokens.isNotEmpty() && !showQuickCards && !showHalationCard && !showGrainCard && !showChemistryCard && !showPrintCard && !showOpticsCard) {
                                Text(
                                    "No settings match “$filterQuery”.", color = SheetTokens.TextSecondary,
                                    style = SheetTokens.Body,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 16.dp),
                                )
                            }
                        }  // engine branches
                    }
                    // Pinned primary action: always reachable without scrolling to the end.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 8.dp, end = 8.dp, top = 4.dp)
                            .padding(bottom = bottomSystemInset() + 12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .clip(RoundedCornerShape(50))
                                .clickable(enabled = !isDeveloping) {
                                    CrashReporter.diag(ctx, "sheet: Develop tap")
                                    applyRedevelop()
                                }
                                .background(if (isDeveloping) SheetTokens.Control else accent, RoundedCornerShape(50))
                                .semantics { contentDescription = developFullLabel },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isDeveloping) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp), color = SheetTokens.TextDisabled,
                                        strokeWidth = 1.8.dp, trackColor = SheetTokens.Control,
                                    )
                                    Text(
                                        developingLabel, color = SheetTokens.TextDisabled,
                                        style = SheetTokens.Headline, maxLines = 1, softWrap = false,
                                    )
                                }
                            } else {
                                Text(
                                    developFullLabel, color = Color.Black,
                                    style = SheetTokens.Headline, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        // ---- Reset all confirmation (custom iOS alert) ----
        if (showResetConfirm) {
            IosAlert(
                title = stringResource(R.string.look_reset_confirm_title),
                message = stringResource(
                    R.string.look_reset_confirm_message,
                    selected.displayLabel(effectiveMode == EngineMode.DIGITAL_SIM),
                ),
                confirmLabel = resetLabel,
                dismissLabel = cancelLabel,
                confirmDestructive = true,
                cancelTint = accentTextOnPage,
                onConfirm = {
                    showResetConfirm = false
                    resetAllAction()
                },
                onDismiss = { showResetConfirm = false },
            )
        }
        // ---- Per-card control guide bottom sheet ----
        guide?.let { content ->
            ControlGuideSheet(
                content = content,
                accentText = accentTextOnPage,
                onDismiss = { guide = null },
            )
        }
    }
}

/** 48dp disclosure row that reveals advanced-tier controls inside a card. */
@Composable
private fun MoreOptionsRow(
    expanded: Boolean,
    accentText: Color,
    showDivider: Boolean,
    onToggle: () -> Unit,
) {
    SheetRow(
        label = stringResource(if (expanded) R.string.sheet_fewer_options else R.string.sheet_more_options),
        valueText = "",
        accentText = accentText,
        onClick = onToggle,
        trailingChevron = true,
        chevronUp = expanded,
        showDivider = showDivider,
    )
}

/** 48dp glass pill used for the preview overlay controls. */
@Composable
private fun PreviewGlassPill(label: String, description: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(48.dp)
            .glass(RoundedCornerShape(50))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Color.White, style = SheetTokens.Subhead, maxLines = 1, softWrap = false)
    }
}

/** 48dp category tab chip: accent capsule when selected, hairline-outlined card fill otherwise. */
@Composable
private fun SheetCategoryChip(
    label: String,
    selected: Boolean,
    accent: Color,
    accentText: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(50))
            .background(if (selected) accent else SheetTokens.Card)
            .then(if (selected) Modifier else Modifier.border(1.dp, SheetTokens.HighlightBorder, RoundedCornerShape(50)))
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics {
                contentDescription = "$label settings category"
                this.selected = selected
            }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = SheetTokens.Subhead,
            color = if (selected) Color.Black else SheetTokens.TextPrimary,
            maxLines = 1, softWrap = false,
        )
    }
}

