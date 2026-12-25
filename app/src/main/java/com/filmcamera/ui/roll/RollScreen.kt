package com.filmcamera.ui.roll

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Canvas
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.itemsIndexed
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.filmcamera.R
import com.filmcamera.data.Prefs
import com.filmcamera.domain.Film
import com.filmcamera.ui.IosTopBar
import com.filmcamera.ui.Muted55
import com.filmcamera.ui.glass
import com.filmcamera.ui.lastFilmAccent
import com.filmcamera.ui.theme.FilmTokens
import com.filmcamera.ui.theme.bottomSystemInset
import com.filmcamera.ui.theme.topSystemInset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PhotoItem(
    val uri: Uri,
    val dateAddedMs: Long,
    val filmLabel: String?,
    /** Stored image width/height in px (0 = unknown -> 4:3 placeholder aspect). */
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    /** Effective focal length in mm from EXIF (0 = unknown). */
    val focalMm: Int = 0,
    /** Engine mode label from EXIF description segment 4 (null = legacy photo). */
    val modeLabel: String? = null,
)

/** One in-flight develop job (running or queued). One Roll loading tile is shown per job. */
data class PendingJobUi(
    /** WorkInfo id — stable tile identity across recompositions. */
    val id: String,
    /** Global frame number from the worker input, shown on the tile. */
    val frame: Int,
    /** This job's own real progress 0..1 (0 while queued behind the running job). */
    val progress: Float,
    val running: Boolean,
    /** True for Viewer re-develop jobs (tile shows the re-develop glyph). */
    val isRedevelop: Boolean = false,
    /** Non-null for in-place re-develop jobs: the photo already has a Roll tile,
     *  so no extra pending tile is shown; the existing tile refreshes on finish. */
    val targetUri: String? = null,
)

fun parseFilmLabel(description: String?): String? =
    description?.split(Regex("[·?|]"))?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }

/** Engine mode label from EXIF description segment 4 (post-beta.85 writes). */
fun parseModeLabel(description: String?): String? {
    val seg = description?.split(Regex("[·?|]"))?.getOrNull(4)?.trim()
    return seg?.takeIf { it == "Spektra" || it == "Digital" || it == "Spektra Beta" }
}

/** Effective focal length (mm) from EXIF FocalLength rational, falling back to LensModel digits. */
private fun parseFocalMm(exif: androidx.exifinterface.media.ExifInterface): Int {
    val rat = exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_FOCAL_LENGTH)
    if (!rat.isNullOrBlank()) {
        val parts = rat.split('/')
        val num = parts.getOrNull(0)?.toDoubleOrNull()
        val den = parts.getOrNull(1)?.toDoubleOrNull() ?: 1.0
        if (num != null && den > 0) return kotlin.math.round(num / den).toInt()
        if (num != null) return kotlin.math.round(num).toInt()
    }
    val lm = exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_LENS_MODEL) ?: return 0
    return Regex("[0-9]+").find(lm)?.value?.toIntOrNull() ?: 0
}

fun queryPhotos(context: android.content.Context): List<PhotoItem> {
    return runCatching { queryPhotosInner(context) }.getOrDefault(emptyList())
}

private fun queryPhotosInner(context: android.content.Context): List<PhotoItem> {
    val projection = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.DATE_ADDED,
        MediaStore.Images.Media.WIDTH,
        MediaStore.Images.Media.HEIGHT,
        MediaStore.Images.Media.DISPLAY_NAME,
    )
    val uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    val out = mutableListOf<PhotoItem>()
    context.contentResolver.query(
        uri, projection,
        "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Images.Media.MIME_TYPE} IN (?, ?) AND ${MediaStore.Images.Media.DISPLAY_NAME} NOT LIKE ?",
        arrayOf("%DCIM/FilmCamera%", "image/jpeg", "image/png", "%.dng"),
        "${MediaStore.Images.Media.DATE_ADDED} DESC",
    )?.use { cur ->
        val idCol = cur.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
        val dateCol = cur.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
        val wCol = cur.getColumnIndex(MediaStore.Images.Media.WIDTH)
        val hCol = cur.getColumnIndex(MediaStore.Images.Media.HEIGHT)
        val nameCol = cur.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
        while (cur.moveToNext()) {
            // Belt-and-braces: exported DNGs share DCIM/FilmCamera since beta.38
            // (Images collection); the Roll shows JPEGs only.
            if (nameCol >= 0 && cur.getString(nameCol)?.endsWith(".dng", ignoreCase = true) == true) continue
            val id = cur.getLong(idCol)
            val itemUri = Uri.withAppendedPath(uri, id.toString())
            var film: String? = null
            var modeLabel: String? = null
            var focalMm = 0
            var exifW = 0
            var exifH = 0
            runCatching {
                context.contentResolver.openInputStream(itemUri)?.use { input ->
                    val exif = androidx.exifinterface.media.ExifInterface(input)
                    val desc = exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_IMAGE_DESCRIPTION)
                    film = parseFilmLabel(desc)
                    modeLabel = parseModeLabel(desc)
                    focalMm = parseFocalMm(exif)
                    exifW = exif.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_IMAGE_WIDTH, 0)
                    exifH = exif.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_IMAGE_LENGTH, 0)
                    if (exifW <= 0) exifW = exif.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_PIXEL_X_DIMENSION, 0)
                    if (exifH <= 0) exifH = exif.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_PIXEL_Y_DIMENSION, 0)
                }
            }
            val mediaW = if (wCol >= 0) cur.getInt(wCol) else 0
            val mediaH = if (hCol >= 0) cur.getInt(hCol) else 0
            out += PhotoItem(
                itemUri, cur.getLong(dateCol) * 1000L, film,
                widthPx = if (mediaW > 0) mediaW else exifW,
                heightPx = if (mediaH > 0) mediaH else exifH,
                focalMm = focalMm,
                modeLabel = modeLabel,
            )
        }
    }
    return out
}

fun latestThumbUri(context: android.content.Context): Uri? =
    queryPhotos(context).firstOrNull()?.uri

@Composable
fun loadThumbnail(uri: Uri, w: Int = 480, h: Int = 480, refreshKey: Int = 0): Bitmap? {
    val context = LocalContext.current
    val state by produceState<Bitmap?>(initialValue = null, uri, w, h, refreshKey) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    context.contentResolver.loadThumbnail(uri, Size(w, h), null)
                } else {
                    // Pre-29 fallback: sampled decode of the full image.
                    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    context.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
                    var sample = 1
                    while (bounds.outWidth / sample > w * 2 || bounds.outHeight / sample > h * 2) sample *= 2
                    val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                    context.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) }
                }
            }.getOrNull()
        }
    }
    return state
}

/** S3 Roll — iOS style: centred title, roll headers, VSCO-style masonry in true aspect
 *  ratios with a slim film-colour bar (film + focal length) under each photo, selection bar. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RollScreen(
    onBack: () -> Unit,
    onOpenViewer: (List<Uri>, Int) -> Unit,
    onShoot: () -> Unit,
    pendingJobs: List<PendingJobUi> = emptyList(),
    gridState: LazyStaggeredGridState = rememberLazyStaggeredGridState(),
    failedJobs: List<Prefs.FailedJob> = emptyList(),
    onRetryFailed: (Prefs.FailedJob) -> Unit = {},
    onDismissFailed: (Prefs.FailedJob) -> Unit = {},
) {
    val developingCount = pendingJobs.size
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val accent = lastFilmAccent()
    var reloadTick by remember { mutableStateOf(0) }
    var prevDeveloping by remember { mutableStateOf(0) }
    LaunchedEffect(developingCount) {
        // Any decrease means a job finished (or failed): reload so its tile is replaced
        // by the developed photo immediately, not only when the whole queue drains.
        if (prevDeveloping > 0 && developingCount < prevDeveloping) reloadTick++
        prevDeveloping = developingCount
    }
    // Photos deleted in another app while Roll was open must not linger as ghosts.
    var resumedOnce by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (resumedOnce) reloadTick++ else resumedOnce = true
    }
    // null = first load in flight (distinct from a genuinely empty roll).
    val photosState by produceState<List<PhotoItem>?>(initialValue = null, reloadTick) {
        value = withContext(Dispatchers.IO) { queryPhotos(context) }
    }
    val photos = photosState.orEmpty()
    var selected by remember { mutableStateOf<Set<Uri>>(emptySet()) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    // System back clears selection first; only a second back leaves the roll.
    BackHandler(enabled = selected.isNotEmpty()) { selected = emptySet() }
    val backDesc = stringResource(R.string.back_action)
    val backToCameraDesc = stringResource(R.string.back_to_camera)
    val shareDesc = stringResource(R.string.share)
    val deleteDesc = stringResource(R.string.delete)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(FilmTokens.Bg)
            .padding(top = topSystemInset()),
    ) {
        IosTopBar(onBack = onBack, backDescription = backDesc) {
            Text(stringResource(R.string.roll_title), fontFamily = FilmTokens.displayFont(), color = Color.White, fontSize = 28.sp)
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (photosState == null && developingCount == 0 && failedJobs.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = accent, modifier = Modifier.size(34.dp))
                }
            } else if (photos.isEmpty() && developingCount == 0 && failedJobs.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(stringResource(R.string.roll_empty), color = Muted55, maxLines = 2)
                    Box(
                        modifier = Modifier.padding(top = 16.dp).height(48.dp)
                            .glass(androidx.compose.foundation.shape.RoundedCornerShape(50))
                            .clickable { onShoot() }
                            .semantics { contentDescription = backToCameraDesc }
                            .padding(horizontal = 20.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(stringResource(R.string.back_to_camera), color = accent, style = FilmTokens.BodyStyle,
                            maxLines = 1, softWrap = false)
                    }
                }
            } else {
                val allUris = photos.map { it.uri }
                LazyVerticalStaggeredGrid(
                    columns = StaggeredGridCells.Fixed(2),
                    state = gridState,
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalItemSpacing = 14.dp,
                    contentPadding = PaddingValues(
                        start = 14.dp, end = 14.dp, top = 4.dp,
                        bottom = if (selected.isNotEmpty()) 88.dp else 4.dp,
                    ),
                ) {
                    if (failedJobs.isNotEmpty()) {
                        // Failed develops keep their tile with Retry/Dismiss — a failure
                        // must never look like a finished job.
                        itemsIndexed(failedJobs, key = { _, job -> job.jobKey }) { _, job ->
                            Column(
                                modifier = Modifier.aspectRatio(0.75f)
                                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                                    .background(FilmTokens.SurfaceHigh)
                                    .padding(12.dp)
                                    .semantics { contentDescription = "Failed to develop photo ${job.frame}: ${job.error}" },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Text("Failed", color = FilmTokens.Error, style = FilmTokens.BodyStyle, maxLines = 1)
                                Text(
                                    job.error, color = Muted55, fontSize = 11.sp, maxLines = 2,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                                Row(modifier = Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    Text(
                                        "Retry", color = accent, style = FilmTokens.BodyStyle,
                                        modifier = Modifier.clickable { onRetryFailed(job) }.padding(8.dp),
                                    )
                                    Text(
                                        "Dismiss", color = Muted55, style = FilmTokens.BodyStyle,
                                        modifier = Modifier.clickable { onDismissFailed(job) }.padding(8.dp),
                                    )
                                }
                            }
                        }
                    }
                    if (pendingJobs.isNotEmpty()) {
                        // One tile per queued/running job (oldest first), each with its own
                        // progress: the running job shows real progress, queued jobs sit at 0.
                        // In-place re-develop jobs target an existing photo tile (hidden here).
                        val visiblePending = pendingJobs.filter { it.targetUri.isNullOrEmpty() }
                        itemsIndexed(visiblePending, key = { _, job -> job.id }) { _, job ->
                            Box(
                                modifier = Modifier.aspectRatio(0.75f)
                                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                                    .background(FilmTokens.SurfaceHigh)
                                    .semantics { contentDescription = "Developing photo ${job.frame}" },
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(
                                    progress = { job.progress.coerceIn(0f, 1f) },
                                    modifier = Modifier.size(34.dp), color = accent, strokeWidth = 2.dp,
                                )
                                if (job.frame > 0) {
                                    Text(
                                        text = "${job.frame}",
                                        style = FilmTokens.DataTextStyle,
                                        color = Color.White,
                                        modifier = Modifier.align(Alignment.BottomStart).padding(6.dp),
                                    )
                                }
                                if (job.isRedevelop) {
                                    com.filmcamera.ui.AppIcon(
                                        com.filmcamera.ui.AppIcons.Redevelop, Muted55,
                                        Modifier.align(Alignment.TopEnd).padding(6.dp).size(14.dp),
                                    )
                                }
                            }
                        }
                    }
                        itemsIndexed(photos, key = { _, p -> p.uri.toString() }) { index, photo ->
                            val bmp = loadThumbnail(photo.uri, 800, 800, reloadTick)
                            val isSel = photo.uri in selected
                            val filmEntry = remember(photo.filmLabel) {
                                Film.fromLabel(photo.filmLabel)
                            }
                            val barColor = filmEntry?.let { Color(it.accentArgb) } ?: Color(0xFF123C3A)
                            val itemAspect = if (photo.widthPx > 0 && photo.heightPx > 0)
                                photo.widthPx.toFloat() / photo.heightPx.toFloat() else 0.75f
                            Box(
                                modifier = Modifier.aspectRatio(itemAspect)
                                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                                    .combinedClickable(
                                        onClick = {
                                            if (selected.isNotEmpty()) {
                                                selected = if (isSel) selected - photo.uri else selected + photo.uri
                                            } else {
                                                val idx = allUris.indexOf(photo.uri).coerceAtLeast(0)
                                                onOpenViewer(allUris, idx)
                                            }
                                        },
                                        onLongClick = {
                                            if (runCatching { Prefs.haptics }.getOrDefault(true)) {
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            }
                                            selected = selected + photo.uri
                                        },
                                    )
                                    .semantics {
                                        contentDescription = "Photo ${index + 1}, ${photo.filmLabel ?: "Film Camera"}" +
                                            (photo.modeLabel?.let { ", $it" } ?: "") +
                                            if (photo.focalMm > 0) ", ${photo.focalMm}mm" else ""
                                        this.selected = isSel
                                    },
                            ) {
                                if (bmp != null) {
                                    Image(
                                        bitmap = bmp.asImageBitmap(), contentDescription = null,
                                        modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                                    )
                                } else {
                                    Box(Modifier.fillMaxSize().background(FilmTokens.SurfaceHigh))
                                }
                                // Slim film bar: solid film colour strip with the stock name
                                // and shooting focal length in white handwriting (Caveat).
                                Row(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .fillMaxWidth()
                                        .height(26.dp)
                                        .background(barColor)
                                        .padding(horizontal = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = photo.filmLabel ?: "Film Camera",
                                        fontFamily = FilmTokens.displayFont(),
                                        fontSize = 14.sp,
                                        color = Color.White,
                                        maxLines = 1, softWrap = false,
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (photo.modeLabel != null) {
                                            Text(
                                                text = photo.modeLabel,
                                                fontFamily = FilmTokens.displayFont(),
                                                fontSize = 14.sp,
                                                color = Color.White,
                                                maxLines = 1, softWrap = false,
                                            )
                                            if (photo.focalMm > 0) Spacer(Modifier.width(8.dp))
                                        }
                                        if (photo.focalMm > 0) {
                                            Text(
                                                text = "${photo.focalMm}mm",
                                                fontFamily = FilmTokens.displayFont(),
                                                fontSize = 14.sp,
                                                color = Color.White,
                                                maxLines = 1, softWrap = false,
                                            )
                                        }
                                    }
                                }
                                if (isSel) {
                                    Box(
                                        modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
                                            .size(24.dp)
                                            .background(accent, androidx.compose.foundation.shape.CircleShape),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        com.filmcamera.ui.AppIcon(
                                            com.filmcamera.ui.AppIcons.Check, Color.Black, Modifier.size(14.dp),
                                        )
                                    }
                                }
                            }
                        }
                }
            }

            if (showDeleteConfirm) {
                AlertDialog(
                    onDismissRequest = { showDeleteConfirm = false },
                    title = { Text(stringResource(R.string.delete)) },
                    text = { Text("Delete ${selected.size} photo${if (selected.size == 1) "" else "s"}? The original RAWs are kept.") },
                    confirmButton = {
                        TextButton(onClick = {
                            showDeleteConfirm = false
                            val toDelete = selected
                            selected = emptySet()
                            scope.launch(Dispatchers.IO) {
                                toDelete.forEach {
                                    context.contentResolver.delete(it, null, null)
                                    Prefs.removeRedevelopState(context, it.toString())
                                }
                                reloadTick++
                            }
                        }) { Text(stringResource(R.string.delete), color = FilmTokens.Error) }
                    },
                    dismissButton = {
                        TextButton(onClick = { showDeleteConfirm = false }) {
                            Text(stringResource(R.string.cancel))
                        }
                    },
                )
            }

            if (selected.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(bottom = bottomSystemInset() + 12.dp)
                        .glass(androidx.compose.foundation.shape.RoundedCornerShape(24.dp))
                        .height(64.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SelectionAction(stringResource(R.string.share), accent, Modifier.weight(1f)) {
                        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                            type = "image/*"
                            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(selected))
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(intent, null))
                    }
                    SelectionAction("${stringResource(R.string.delete)} (${selected.size})", FilmTokens.Error, Modifier.weight(1f)) {
                        showDeleteConfirm = true
                    }
                }
            } else {
                Box(modifier = Modifier.padding(bottom = bottomSystemInset()))
            }
        }
    }
}

@Composable
private fun SelectionAction(label: String, color: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier.height(48.dp).clickable(onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = color, style = FilmTokens.BodyStyle, maxLines = 1, softWrap = false)
    }
}
