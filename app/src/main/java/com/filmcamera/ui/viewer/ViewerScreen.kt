package com.filmcamera.ui.viewer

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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.unit.sp
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import com.filmcamera.R
import com.filmcamera.data.Prefs
import com.filmcamera.domain.Exposure
import com.filmcamera.domain.Film
import com.filmcamera.domain.FilmPath
import com.filmcamera.engine.DEFAULT_STAR_FILTER_TYPE
import com.filmcamera.engine.DEFAULT_VIEW_GLARE
import com.filmcamera.domain.DigitalSimDefaults
import com.filmcamera.engine.EngineMode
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
import kotlinx.coroutines.launch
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
    val packHash: String?,
    val dateMs: Long?,
    val width: Int,
    val height: Int,
    val sizeBytes: Long,
)

private fun parseMeta(context: android.content.Context, uri: Uri): PhotoMeta {
    var film: String? = null; var engine: String? = null; var hash: String? = null
    var dateMs: Long? = null; var w = 0; var h = 0; var size = 0L
    runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val exif = androidx.exifinterface.media.ExifInterface(input)
            val desc = exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_IMAGE_DESCRIPTION)
            val parts = desc?.split(Regex("[·?|]"))?.map { it.trim() } ?: emptyList()
            film = parseFilmLabel(desc)
            engine = parts.getOrNull(2)?.takeIf { it.isNotEmpty() }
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
    return PhotoMeta(film, engine, hash, dateMs, w, h, size)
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
    onRedevelop: (Uri, Film, String, Float, Int, Int, RedevelopTweaks) -> Unit,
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
                .glass(RoundedCornerShape(24.dp))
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
                glyph = ToolbarGlyph.REDEVELOP, caption = stringResource(R.string.redevelop_as),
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
            initialFilm = Film.fromLabel(currentMeta?.film),
            onDismiss = { showRedevelop = false },
            onDevelop = { film, ev, gamutInt, rotationCw, tweaks ->
                showRedevelop = false
                if (keptDngPath != null) onRedevelop(currentUri, film, keptDngPath, ev, gamutInt, rotationCw, tweaks)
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
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RedevelopSheet(
    dngPath: String?,
    photoKey: String,
    initialFilm: Film? = null,
    onDismiss: () -> Unit,
    onDevelop: (Film, Float, Int, Int, RedevelopTweaks) -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val developDesc = stringResource(R.string.develop)
    val evResetDesc = stringResource(R.string.redevelop_ev_reset)
    val reduceMotion = rememberReduceMotionFromSettings()
    // Last applied re-develop settings for this photo: re-opening the sheet shows the
    // exact film/EV/sliders that produced the image on screen instead of defaults.
    val saved = remember(photoKey) { Prefs.redevelopState(context, photoKey) }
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
    val savedMode = saved?.let { runCatching { EngineMode.valueOf(it.engineMode) }.getOrDefault(EngineMode.SPEKTRAFILM) }
        ?: EngineMode.SPEKTRAFILM
    // beta.83: engine mode choosable in-sheet (cross-mode re-develop from the
    // same DNG; both engines develop from RAW). Initial = photo's saved mode,
    // else current Prefs mode. Sheet-local choice (saved per photo on Develop).
    var effectiveMode by remember(photoKey) {
        mutableStateOf(if (saved != null) savedMode else Prefs.engineMode)
    }
    val modeMismatch = saved != null && savedMode != effectiveMode
    val simDefsInit = DigitalSimDefaults.forFilm(selected)
    fun <T> engPick(savedVal: T?, def: T): T = if (saved != null && !modeMismatch) savedVal ?: def else def
    // Single-open accordion: one card expanded at a time keeps the sheet calm and
    // focused on the controls being edited (Exposure opens first as the quick action).
    var openSection by remember { mutableStateOf<String?>("exposure") }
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
            EngineMode.SCANNER -> (selected.grainScaleDefault * 2.0f).coerceAtMost(3f)
            else -> selected.grainScaleDefault
        })
    }
    var bloomScale by remember { mutableStateOf(saved?.bloomScale ?: if (effectiveMode == EngineMode.SCANNER) 0.8f else 0f) }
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
            EngineMode.SCANNER -> (selected.grainSizeDefault * 2.8f).coerceAtMost(3f)
            else -> selected.grainSizeDefault
        })
    }
    var dirAmount by remember { mutableStateOf(engPick(saved?.dirAmount, 1f)) }
    var dirSpread by remember { mutableStateOf(engPick(saved?.dirSpread, 1f)) }
    var unsharpScale by remember { mutableStateOf(saved?.unsharpScale ?: 1f) }
    var bwCorrection by remember { mutableStateOf(saved?.bwCorrection ?: true) }
    var printGamma by remember { mutableStateOf(engPick(saved?.printGamma, selected.printGammaDefault)) }
    var printGammaR by remember { mutableStateOf(engPick(saved?.printGammaR, 1f)) }
    var printGammaG by remember { mutableStateOf(engPick(saved?.printGammaG, 1f)) }
    var printGammaB by remember { mutableStateOf(engPick(saved?.printGammaB, 1f)) }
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
    LaunchedEffect(selected.profileId, effectiveMode) {
        if (saved == null) {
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
            } else if (effectiveMode == EngineMode.SCANNER) {
                // Mode C scanner defaults (test-newscan): physics halation/grain
                // bases with scanner grain/blur/bloom boosts (mirror worker sentinels).
                halationScale = selected.halationScaleDefault
                grainScale = (selected.grainScaleDefault * 2.0f).coerceAtMost(3f)
                grainSize = (selected.grainSizeDefault * 2.8f).coerceAtMost(3f)
                scatterScale = selected.scatterScaleDefault
                printGamma = selected.printGammaDefault
                printGammaR = 1f
                printGammaG = 1f
                printGammaB = 1f
                scannerBlurUm = 6f
                bloomScale = 0.8f
                viewGlare = DEFAULT_VIEW_GLARE
                autoPrint = true
            } else {
                halationScale = selected.halationScaleDefault
                grainScale = selected.grainScaleDefault
                grainSize = selected.grainSizeDefault
                scatterScale = selected.scatterScaleDefault
                printGamma = selected.printGammaDefault
                printGammaR = 1f
                printGammaG = 1f
                printGammaB = 1f
                // Mode-differentiated resets (post-beta.87 audit fix #1):
                // without these, switching Scanner->Spektra kept bloom 0.8.
                // Conservative default restored after beta.90: size-3 grain
                // at 0um produced severe chroma speckle on all five test DNGs.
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
    val evAnnounced = when {
        ev > 0.01f -> "Exposure compensation, plus ${"%.1f".format(ev)}"
        ev < -0.01f -> "Exposure compensation, minus ${"%.1f".format(-ev)}"
        else -> "Exposure compensation, zero"
    }
    val evReset: () -> Unit = {
        if (ev != 0f) {
            ev = 0f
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
            if (openSection == "print" && picked.path != FilmPath.NEGATIVE_PRINT) openSection = "film"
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
        if (changes.isEmpty()) "Stock defaults" else changes.joinToString(" · ")

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val ctx = LocalContext.current
        // Scrim is a sibling *behind* the sheet, not a clickable parent: taps on
        // the scrollable sheet (the controls, the Develop button) can never fall
        // through to it and silently dismiss the sheet.
        Box(
            modifier = Modifier.matchParentSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable {
                    CrashReporter.diag(ctx, "sheet: scrim tap -> dismiss")
                    onDismiss()
                },
        )
        // Sheet card: fixed header (title + film picker), scrollable category cards,
        // pinned Develop button. The blocking clickable sits on this fixed wrapper so
        // every touch inside the card is consumed and never reaches the scrim.
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(maxHeight * 0.94f)  // beta.83: FIXED sheet height (was heightIn wrap-content: panel resized on every film swipe as card summaries/conditional rows changed height)
                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .background(Color(0xFF1C1C1E))
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                ) {},
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Box(
                    Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp, bottom = 2.dp)
                        .size(width = 36.dp, height = 4.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.3f)),
                )
                Text(
                    stringResource(R.string.redevelop_as),
                    fontFamily = FilmTokens.displayFont(), color = Color.White,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 6.dp), maxLines = 1, softWrap = false,
                )
                if (dngPath == null) {
                    Text(
                        stringResource(R.string.redevelop_unavailable), color = Muted55, style = FilmTokens.CaptionStyle,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp), maxLines = 2,
                    )
                    Box(modifier = Modifier.padding(bottom = bottomSystemInset() + 12.dp))
                } else {
                    if (modeMismatch) {
                        Text(
                            "Originally developed in ${when (savedMode) { EngineMode.DIGITAL_SIM -> "Digital"; EngineMode.SCANNER -> "Spektra Beta"; else -> "Spektra" }} — engine-specific sliders reset",
                            color = Muted55, style = FilmTokens.CaptionStyle,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp), maxLines = 2,
                        )
                    }
                    // beta.83: cross-mode re-develop toggle (same DNG, either engine)
                    Box(modifier = Modifier.padding(horizontal = 20.dp)) {
                        IosSegmented(
                            options = listOf("Spektra", "Digital", "Spektra Beta"),
                            selected = when (effectiveMode) {
                                EngineMode.DIGITAL_SIM -> 1
                                EngineMode.SCANNER -> 2
                                else -> 0
                            },
                            accent = accent,
                            reduceMotion = reduceMotion,
                            description = "Engine mode",
                        ) { idx ->
                            val target = when (idx) {
                                1 -> EngineMode.DIGITAL_SIM
                                2 -> EngineMode.SCANNER
                                else -> EngineMode.SPEKTRAFILM
                            }
                            if (target != effectiveMode) {
                                effectiveMode = target
                                // Scanner shares the Physics film list/packs: same stock.
                                if (target == EngineMode.DIGITAL_SIM) {
                                    selected = selected.counterpartForMode(true)
                                } else if (target == EngineMode.SPEKTRAFILM && selected.simOnly) {
                                    selected = selected.counterpartForMode(false)
                                }
                                paperIndex = 0
                            }
                        }
                    }
                    Text(
                        when (effectiveMode) {
                            EngineMode.DIGITAL_SIM -> "Digital film recipes: measured color LUT cores on a neutral digital base — no virtual negative."
                            EngineMode.SCANNER -> "Experimental scanner look: same physical negative and print as Spektra, finished like a film-scanner output — lifted flare shadows, coarser grain, bloom."
                            else -> "Physical film simulation: RAW exposes a virtual negative (measured film curves), then prints and scans — grain and halation formed in the negative."
                        },
                        color = Muted55, style = FilmTokens.CaptionStyle,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                    // Film picker stays pinned so changing stock never loses your place.
                    BoxWithConstraints(modifier = Modifier.fillMaxWidth().height(84.dp)) {
                        val sidePad = ((maxWidth - 220.dp) / 2).coerceAtLeast(16.dp)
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
                                modifier = Modifier.fillMaxSize().clickable { selected = f; scope.launch { pagerState.animateScrollToPage(page) } }
                                    .semantics { contentDescription = "Film ${f.displayLabel(effectiveMode == EngineMode.DIGITAL_SIM)}" },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Text(
                                    f.displayLabel(effectiveMode == EngineMode.DIGITAL_SIM), fontFamily = FilmTokens.displayFont(),
                                    color = lerp(Muted55, Color(f.accentArgb), t),
                                    fontSize = (17.0 + 6.0 * t).sp, maxLines = 1, softWrap = false,
                                )
                                Text("ISO ${f.iso}", style = FilmTokens.DataTextStyle, color = Muted55.copy(alpha = t),
                                    maxLines = 1, softWrap = false)
                            }
                        }
                    }
                    // Scrollable stack of category cards.
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp),
                    ) {
                        Spacer(Modifier.height(12.dp))

                        // ---- Exposure ----
                        RedevelopCard(
                            title = "Exposure",
                            summary = if (ev != 0f) evText else "Stock default",
                            expanded = openSection == "exposure",
                            hasChanges = ev != 0f,
                            accent = accent, reduceMotion = reduceMotion,
                            onToggle = { openSection = if (openSection == "exposure") null else "exposure" },
                        ) {
                            Row(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    stringResource(R.string.redevelop_exposure),
                                    style = FilmTokens.BodyStyle, color = Color.White, maxLines = 1, softWrap = false,
                                    modifier = Modifier.alignByBaseline(),
                                )
                                Spacer(Modifier.weight(1f))
                                Text(
                                    text = evText,
                                    style = FilmTokens.DataTextStyle,
                                    color = if (ev != 0f) accent else Muted55,
                                    maxLines = 1, softWrap = false,
                                    modifier = Modifier
                                        .alignByBaseline()
                                        .clickable(enabled = ev != 0f) { evReset() }
                                        .semantics { contentDescription = evResetDesc }
                                        .padding(vertical = 4.dp),
                                )
                            }
                            RedevelopEvSlider(
                                value = ev,
                                onValue = { ev = it },
                                accent = accent,
                                hapticsOn = Prefs.haptics,
                                description = evAnnounced,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                for (tick in listOf("-2", "0", "+2")) {
                                    Text(
                                        tick, style = FilmTokens.DataTextStyle.copy(fontSize = 10.sp),
                                        color = Muted55.copy(alpha = 0.7f), maxLines = 1, softWrap = false,
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))

                        // ---- Colour & rotation ----
                        RedevelopCard(
                            title = "Colour & rotation",
                            summary = "${if (gamutIndex == 1) "Display P3" else "sRGB"} · ${rotationLabels[rotationIndex.coerceIn(0, 4)]}",
                            expanded = openSection == "colour",
                            hasChanges = rotationIndex != 0,
                            accent = accent, reduceMotion = reduceMotion,
                            onToggle = { openSection = if (openSection == "colour") null else "colour" },
                        ) {
                            Text("Colour space", style = FilmTokens.BodyStyle, color = Color.White, maxLines = 1, softWrap = false)
                            Spacer(Modifier.height(8.dp))
                            IosSegmented(
                                options = listOf("sRGB", "Display P3"),
                                selected = gamutIndex,
                                accent = accent,
                                reduceMotion = reduceMotion,
                                description = "Colour space",
                            ) { gamutIndex = it.coerceIn(0, 1) }
                            if (effectiveMode == EngineMode.DIGITAL_SIM) {
                                Spacer(Modifier.height(14.dp))
                                Text("Dynamic range", style = FilmTokens.BodyStyle, color = Color.White, maxLines = 1, softWrap = false)
                                Spacer(Modifier.height(8.dp))
                                IosSegmented(
                                    options = listOf("DR100", "DR200", "DR400", "DR Auto"),
                                    selected = listOf(0, 200, 400, -1).indexOf(drMode).coerceAtLeast(0),
                                    accent = accent,
                                    reduceMotion = reduceMotion,
                                    description = "Dynamic range",
                                ) { val v = listOf(0, 200, 400, -1)[it.coerceIn(0, 3)]; drMode = v; Prefs.drMode = v }
                            }
                            Spacer(Modifier.height(14.dp))
                            Text("Rotation", style = FilmTokens.BodyStyle, color = Color.White, maxLines = 1, softWrap = false)
                            Spacer(Modifier.height(8.dp))
                            IosSegmented(
                                options = rotationLabels,
                                selected = rotationIndex,
                                accent = accent,
                                reduceMotion = reduceMotion,
                                description = "Rotation",
                            ) { rotationIndex = it.coerceIn(0, 4) }
                        }
                        Spacer(Modifier.height(10.dp))

                        // ---- Film ----
                        RedevelopCard(
                            title = "Film",
                            summary = summarize(filmChanges),
                            expanded = openSection == "film",
                            hasChanges = filmChanges.isNotEmpty(),
                            accent = accent, reduceMotion = reduceMotion,
                            onToggle = { openSection = if (openSection == "film") null else "film" },
                        ) {
                            RedevelopGroupLabel("Light & texture")
                            RedevelopLabelRow("Halation", "%.1f×".format(halationScale))
                            RedevelopScaleSlider(halationScale, { halationScale = it }, accent, Prefs.haptics, "Halation ${"%.1f".format(halationScale)} times", max = 4f)
                            RedevelopLabelRow("Grain", "%.1f×".format(grainScale))
                            RedevelopScaleSlider(grainScale, { grainScale = it }, accent, Prefs.haptics, "Grain ${"%.1f".format(grainScale)} times", max = 3f)
                            RedevelopLabelRow("Bloom", "%.1f×".format(bloomScale))
                            RedevelopScaleSlider(bloomScale, { bloomScale = it }, accent, Prefs.haptics, "Bloom ${"%.1f".format(bloomScale)} times")
                            RedevelopLabelRow("Chromatic aberration", "%.1f×".format(caScale))
                            RedevelopScaleSlider(caScale, { caScale = it }, accent, Prefs.haptics, "Chromatic aberration ${"%.1f".format(caScale)} times")
                            RedevelopGroupLabel("Chemistry")
                            // Dynamic per mode (beta.76): Scatter is Physics-only (Digital glow tail uses it internally at fixed weight).
                            if (effectiveMode == EngineMode.SPEKTRAFILM) {
                                RedevelopLabelRow("Scatter", "%.1f×".format(scatterScale))
                                RedevelopScaleSlider(scatterScale, { scatterScale = it }, accent, Prefs.haptics, "Scatter ${"%.1f".format(scatterScale)} times")
                            }
                            RedevelopLabelRow("Halation size", "%.2f×".format(halationSize))
                            RedevelopRangeSlider(halationSize, 0.25f, 3f, 55, { halationSize = it }, accent, Prefs.haptics, "Halation size ${"%.2f".format(halationSize)}")
                            RedevelopLabelRow(if (effectiveMode == EngineMode.DIGITAL_SIM) "Highlight tone" else "Highlight boost", "%.1f×".format(boostScale))
                            RedevelopScaleSlider(boostScale, { boostScale = it }, accent, Prefs.haptics, "Highlight boost ${"%.1f".format(boostScale)} times")
                            RedevelopLabelRow(if (effectiveMode == EngineMode.DIGITAL_SIM) "LUT amount" else "DIR couplers", "%.2f×".format(dirAmount))
                            RedevelopRangeSlider(dirAmount, 0f, 1f, 20, { dirAmount = it }, accent, Prefs.haptics, "DIR couplers ${"%.2f".format(dirAmount)}")
                            RedevelopLabelRow(if (effectiveMode == EngineMode.DIGITAL_SIM) "Color Chrome" else "DIR spread", "%.2f×".format(dirSpread))
                            RedevelopRangeSlider(dirSpread, 0.25f, 3f, 55, { dirSpread = it }, accent, Prefs.haptics, "DIR spread ${"%.2f".format(dirSpread)}")
                            RedevelopLabelRow("Grain size", "%.2f×".format(grainSize))
                            RedevelopRangeSlider(grainSize, 0.5f, 3f, 50, { grainSize = it }, accent, Prefs.haptics, "Grain size ${"%.2f".format(grainSize)}")
                        }
                        Spacer(Modifier.height(10.dp))

                        // ---- Print (negative stocks only; always in Digital Sim, beta.64) ----
                        if (selected.path == FilmPath.NEGATIVE_PRINT || effectiveMode == EngineMode.DIGITAL_SIM) {
                            RedevelopCard(
                                title = "Print",
                                summary = summarize(printChanges),
                                expanded = openSection == "print",
                                hasChanges = printChanges.isNotEmpty() || paperIndex != 0,
                                accent = accent, reduceMotion = reduceMotion,
                                onToggle = { openSection = if (openSection == "print") null else "print" },
                            ) {
                                val papers = selected.paperOptions()
                                if (papers.size > 1) {
                                    RedevelopGroupLabel("Paper")
                                    IosSegmented(
                                        options = papers.map { Film.paperLabel(it) },
                                        selected = paperIndex.coerceIn(0, papers.size - 1),
                                        accent = accent,
                                        reduceMotion = reduceMotion,
                                        description = "Paper",
                                    ) {
                                        CrashReporter.diag(ctx, "sheet: paper segment $it")
                                        paperIndex = it
                                    }
                                    Spacer(Modifier.height(6.dp))
                                }
                                RedevelopGroupLabel("Exposure & tone")
                                RedevelopLabelRow("Print exposure", when {
                                    printExpEv > 0.01f -> "EV +${"%.1f".format(printExpEv)}"
                                    printExpEv < -0.01f -> "EV ${"%.1f".format(printExpEv)}"
                                    else -> "EV 0.0"
                                })
                                RedevelopEvSlider(
                                    value = printExpEv,
                                    onValue = { printExpEv = it },
                                    accent = accent,
                                    hapticsOn = Prefs.haptics,
                                    description = "Print exposure ${"%.1f".format(printExpEv)} EV",
                                )
                                RedevelopToggleRow("Auto print exposure", autoPrint, accent, "Auto print exposure") { autoPrint = it }
                                RedevelopGroupLabel("Gamma")
                                RedevelopLabelRow("Print gamma", "%.2f×".format(printGamma))
                                RedevelopRangeSlider(printGamma, 0.5f, 1.5f, 100, { printGamma = it }, accent, Prefs.haptics, "Print gamma ${"%.2f".format(printGamma)}")
                                RedevelopLabelRow("Red gamma", "%.2f×".format(printGammaR))
                                RedevelopRangeSlider(printGammaR, 0.5f, 1.5f, 100, { printGammaR = it }, accent, Prefs.haptics, "Red gamma ${"%.2f".format(printGammaR)}")
                                RedevelopLabelRow("Green gamma", "%.2f×".format(printGammaG))
                                RedevelopRangeSlider(printGammaG, 0.5f, 1.5f, 100, { printGammaG = it }, accent, Prefs.haptics, "Green gamma ${"%.2f".format(printGammaG)}")
                                RedevelopLabelRow("Blue gamma", "%.2f×".format(printGammaB))
                                RedevelopRangeSlider(printGammaB, 0.5f, 1.5f, 100, { printGammaB = it }, accent, Prefs.haptics, "Blue gamma ${"%.2f".format(printGammaB)}")
                                RedevelopGroupLabel("Filtration")
                                RedevelopLabelRow("Magenta filtration", "${filtrationM.toInt()} CC")
                                RedevelopRangeSlider(filtrationM, -100f, 100f, 200, { filtrationM = it }, accent, Prefs.haptics, "Magenta filtration ${filtrationM.toInt()} CC")
                                RedevelopLabelRow("Yellow filtration", "${filtrationY.toInt()} CC")
                                RedevelopRangeSlider(filtrationY, -100f, 100f, 200, { filtrationY = it }, accent, Prefs.haptics, "Yellow filtration ${filtrationY.toInt()} CC")
                                RedevelopGroupLabel("Pre-flash")
                                RedevelopLabelRow("Preflash exposure", "%.2f".format(preflashExposure))
                                RedevelopRangeSlider(preflashExposure, 0f, 0.5f, 50, { preflashExposure = it }, accent, Prefs.haptics, "Preflash exposure ${"%.2f".format(preflashExposure)}")
                                RedevelopLabelRow("Preflash magenta", "${preflashM.toInt()} CC")
                                RedevelopRangeSlider(preflashM, -100f, 100f, 200, { preflashM = it }, accent, Prefs.haptics, "Preflash magenta ${preflashM.toInt()} CC")
                                RedevelopLabelRow("Preflash yellow", "${preflashY.toInt()} CC")
                                RedevelopRangeSlider(preflashY, -100f, 100f, 200, { preflashY = it }, accent, Prefs.haptics, "Preflash yellow ${preflashY.toInt()} CC")
                                RedevelopGroupLabel("Scan")
                                RedevelopLabelRow("Veiling glare", String.format(Locale.US, "%.1f%%", viewGlare * 100))
                                RedevelopRangeSlider(viewGlare, 0f, 0.02f, 20, { viewGlare = it }, accent, Prefs.haptics, String.format(Locale.US, "Veiling glare %.1f percent", viewGlare * 100))
                            }
                            Spacer(Modifier.height(10.dp))
                        }

                        // ---- Optics & scanner ----
                        RedevelopCard(
                            title = "Optics & scanner",
                            summary = summarize(opticsChanges),
                            expanded = openSection == "optics",
                            hasChanges = opticsChanges.isNotEmpty(),
                            accent = accent, reduceMotion = reduceMotion,
                            onToggle = { openSection = if (openSection == "optics") null else "optics" },
                        ) {
                            RedevelopGroupLabel("Lens & scanner")
                            RedevelopLabelRow("Lens blur", "${lensBlurUm.toInt()} µm")
                            RedevelopRangeSlider(lensBlurUm, 0f, 40f, 40, { lensBlurUm = it }, accent, Prefs.haptics, "Lens blur ${lensBlurUm.toInt()} micrometers")
                            RedevelopLabelRow("Scanner blur", "${scannerBlurUm.toInt()} µm")
                            RedevelopRangeSlider(scannerBlurUm, 0f, 40f, 40, { scannerBlurUm = it }, accent, Prefs.haptics, "Scanner blur ${scannerBlurUm.toInt()} micrometers")
                            RedevelopGroupLabel("Sharpening")
                            if (effectiveMode == EngineMode.DIGITAL_SIM) {
                                RedevelopLabelRow("Clarity", "%+.1f".format(claritySteps))
                                RedevelopRangeSlider(claritySteps, -5f, 5f, 50, { claritySteps = it }, accent, Prefs.haptics, "Clarity ${"%+.1f".format(claritySteps)}")
                                RedevelopLabelRow("Sharpening", "%.1f×".format(unsharpScale))
                                RedevelopScaleSlider(unsharpScale, { unsharpScale = it }, accent, Prefs.haptics, "Sharpening ${"%.1f".format(unsharpScale)} times")
                            } else {
                                RedevelopLabelRow("Unsharp mask", "%.1f×".format(unsharpScale))
                                RedevelopScaleSlider(unsharpScale, { unsharpScale = it }, accent, Prefs.haptics, "Unsharp mask ${"%.1f".format(unsharpScale)} times")
                            }
                            // Dynamic per mode (beta.76): B/W correction is Physics-only (verified Digital packs have bwEnabled=0).
                            if (effectiveMode == EngineMode.SPEKTRAFILM) {
                                RedevelopToggleRow("Scanner B/W correction", bwCorrection, accent, "Scanner B/W correction") { bwCorrection = it }
                            }
                        }
                        Spacer(Modifier.height(10.dp))

                        Spacer(Modifier.height(8.dp))
                    }
                    // Pinned primary action: always reachable without scrolling to the end.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 20.dp, end = 20.dp, top = 10.dp)
                            .padding(bottom = bottomSystemInset() + 12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                                .clickable {
                                    CrashReporter.diag(ctx, "sheet: Develop tap")
                                    val paperPid = selected.paperOptions().getOrNull(paperIndex) ?: selected.paperProfileId ?: ""
                                    // Remember every slider/value for this photo so if the
                                    // output is off, re-opening the sheet shows what was used.
                                    Prefs.saveRedevelopState(
                                        ctx, photoKey,
                                        Prefs.RedevelopState(
                                            filmProfileId = selected.profileId,
                                            ev = ev,
                                            gamut = gamutIndex,
                                            rotationIndex = rotationIndex,
                                            paperProfileId = paperPid,
                                            halationScale = halationScale,
                                            grainScale = grainScale,
                                            bloomScale = bloomScale,
                                            caScale = caScale,
                                            printExposureCompensationEv = printExpEv,
                                            autoPrintExposure = autoPrint,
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
                                            engineMode = effectiveMode.name,
                                            drMode = drMode,
                                            claritySteps = claritySteps,
                                        ),
                                    )
                                    onDevelop(
                                        selected, ev, gamutIndex,
                                        if (rotationIndex == 0) -1 else (rotationIndex - 1) * 90,
                                        RedevelopTweaks(
                                            halationScale = halationScale,
                                            grainScale = grainScale,
                                            bloomScale = bloomScale,
                                            caScale = caScale,
                                            printExposureCompensationEv = printExpEv,
                                            autoPrintExposure = autoPrint,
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
                                            paperProfileId = paperPid,
                                            engineMode = effectiveMode,
                                            drMode = drMode,
                                            claritySteps = claritySteps,
                                        ),
                                    )
                                }
                                .background(accent, RoundedCornerShape(50))
                                .semantics { contentDescription = developDesc },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(stringResource(R.string.develop), color = Color.Black, style = FilmTokens.BodyStyle,
                                maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }
}

/** Apple-style grouped card: rounded fill, tap header with title + value summary and
 *  a rotating disclosure chevron; the controls expand/collapse below the header. */
@Composable
private fun RedevelopCard(
    title: String,
    summary: String,
    expanded: Boolean,
    hasChanges: Boolean,
    accent: Color,
    reduceMotion: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val chevron by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = if (reduceMotion) tween(0) else spring(dampingRatio = 0.85f, stiffness = 500f),
        label = "redevelopCardChevron",
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (pressed) Color(0xFF3A3A3C) else Color(0xFF2C2C2E)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(interactionSource = interaction, indication = null, onClick = onToggle)
                .semantics { contentDescription = "$title, $summary" }
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = FilmTokens.BodyStyle, color = Color.White, maxLines = 1, softWrap = false)
                Text(
                    summary,
                    style = FilmTokens.CaptionStyle,
                    color = if (hasChanges) accent else Muted55,
                    maxLines = 1, softWrap = false,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Canvas(
                modifier = Modifier
                    .padding(start = 12.dp)
                    .size(16.dp)
                    .graphicsLayer { rotationZ = chevron },
            ) {
                val stroke = 1.8.dp.toPx()
                val w = size.width
                val h = size.height
                drawLine(Color(0xFF8E8E93), Offset(w * 0.18f, h * 0.4f), Offset(w * 0.5f, h * 0.7f), stroke, cap = StrokeCap.Round)
                drawLine(Color(0xFF8E8E93), Offset(w * 0.5f, h * 0.7f), Offset(w * 0.82f, h * 0.4f), stroke, cap = StrokeCap.Round)
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(
                animationSpec = if (reduceMotion) tween(0) else spring(dampingRatio = 0.9f, stiffness = 500f),
                expandFrom = Alignment.Top,
            ) + fadeIn(),
            exit = shrinkVertically(
                animationSpec = if (reduceMotion) tween(0) else spring(dampingRatio = 0.9f, stiffness = 500f),
                shrinkTowards = Alignment.Top,
            ) + fadeOut(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            ) {
                content()
            }
        }
    }
}

/** Small muted sub-group caption inside an Apple-style re-develop card. */
@Composable
private fun RedevelopGroupLabel(text: String) {
    Text(
        text, style = FilmTokens.CaptionStyle, color = Muted55,
        maxLines = 1, softWrap = false,
        modifier = Modifier.padding(top = 8.dp, bottom = 8.dp),
    )
}

/** Label + current value row above a re-develop slider. Label left, value right
 *  on the same baseline; the value uses tabular (tnum) digits so it never jitters
 *  while dragging. Row edges match the slider track edges (same column padding). */
@Composable
private fun RedevelopLabelRow(label: String, valueText: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            label, style = FilmTokens.BodyStyle, color = Color.White,
            maxLines = 1, softWrap = false, modifier = Modifier.alignByBaseline(),
        )
        Spacer(Modifier.weight(1f))
        Text(
            valueText, style = FilmTokens.DataTextStyle, color = Muted55,
            maxLines = 1, softWrap = false, modifier = Modifier.alignByBaseline(),
        )
    }
}

/** Label + iOS toggle row in the re-develop sheet. */
@Composable
private fun RedevelopToggleRow(label: String, checked: Boolean, accent: Color, description: String, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = FilmTokens.BodyStyle, color = Color.White, maxLines = 1, softWrap = false)
        com.filmcamera.ui.IosToggle(
            checked = checked, accent = accent,
            reduceMotion = rememberReduceMotionFromSettings(),
            description = description, onChange = onChange,
        )
    }
}

/** Generic quantised range slider for the re-develop sheet (any [min]..[max], [totalSteps] steps). */
@Composable
private fun RedevelopRangeSlider(
    value: Float,
    min: Float,
    max: Float,
    totalSteps: Int,
    onValue: (Float) -> Unit,
    accent: Color,
    hapticsOn: Boolean,
    description: String,
) {
    AppleSlider(
        value = value,
        valueRange = min..max,
        onValue = onValue,
        accent = accent,
        hapticsOn = hapticsOn,
        description = description,
        steps = totalSteps,
        reduceMotion = rememberReduceMotionFromSettings(),
    )
}

/** Unipolar 0..max scale slider (0.1 steps) for halation/grain amounts in the re-develop sheet. */
@Composable
private fun RedevelopScaleSlider(
    value: Float,
    onValue: (Float) -> Unit,
    accent: Color,
    hapticsOn: Boolean,
    description: String,
    max: Float = 2f,
) {
    AppleSlider(
        value = value,
        valueRange = 0f..max,
        onValue = onValue,
        accent = accent,
        hapticsOn = hapticsOn,
        description = description,
        steps = (max * 10f).toInt(),
        reduceMotion = rememberReduceMotionFromSettings(),
    )
}

/**
 * Apple-style bipolar EV slider for the re-develop sheet: ±2 EV in 1/3-stop
 * steps, accent fill from centre zero to the thumb, centre notch, 28dp thumb.
 */
@Composable
private fun RedevelopEvSlider(
    value: Float,
    onValue: (Float) -> Unit,
    accent: Color,
    hapticsOn: Boolean,
    description: String,
) {
    AppleSlider(
        value = value,
        valueRange = -2f..2f,
        onValue = onValue,
        accent = accent,
        hapticsOn = hapticsOn,
        description = description,
        steps = 12,
        bipolar = true,
        reduceMotion = rememberReduceMotionFromSettings(),
    )
}
