package com.filmcamera.work

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.filmcamera.diagnostics.CrashReporter
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.DataInputStream
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Encoded-RGB temp file (FCIMG1 from native) -> JPEG in DCIM/FilmCamera via
 * MediaStore (spec §10). EXIF: description carries film/engine/pack hash;
 * full XMP writing is deferred (androidx ExifInterface XMP support is partial).
 */
object MediaSaver {

    /**
     * Delete any existing MediaStore row with this display name (in the same relative
     * path when we can filter by it). Retried/rerun jobs publish under deterministic
     * names; without this the provider auto-renames the copy to "… (1)" and the
     * JPEG↔RAW name pairing breaks, or the insert fails outright on strict OEMs.
     */
    private fun deleteExisting(context: Context, collection: Uri, displayName: String, relativePath: String) {
        runCatching {
            val projection = arrayOf(MediaStore.MediaColumns._ID)
            val (selection, args) = if (Build.VERSION.SDK_INT >= 29) {
                (MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?") to
                    arrayOf(displayName, relativePath)
            } else {
                (MediaStore.MediaColumns.DISPLAY_NAME + "=?") to arrayOf(displayName)
            }
            context.contentResolver.query(collection, projection, selection, args, null)?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val ids = mutableListOf<Long>()
                while (c.moveToNext()) ids += c.getLong(idCol)
                ids.forEach { id ->
                    runCatching {
                        context.contentResolver.delete(Uri.withAppendedPath(collection, id.toString()), null, null)
                    }
                }
            }
        }
    }

    data class RgbImage(val w: Int, val h: Int, val rgb: ByteArray)

    fun readRgbFile(file: File): RgbImage {
        DataInputStream(FileInputStream(file)).use { input ->
            val magic = ByteArray(6)
            input.readFully(magic)
            require(String(magic, Charsets.US_ASCII) == "FCIMG1") { "bad magic in encoded image" }
            val w = input.readInt().let { java.lang.Integer.reverseBytes(it) }
            val h = input.readInt().let { java.lang.Integer.reverseBytes(it) }
            val rgb = ByteArray(w * h * 3)
            input.readFully(rgb)
            return RgbImage(w, h, rgb)
        }
    }

    fun toBitmap(img: RgbImage): Bitmap {
        val bmp = Bitmap.createBitmap(img.w, img.h, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(img.w * img.h)
        for (i in pixels.indices) {
            val r = img.rgb[i * 3].toInt() and 0xFF
            val g = img.rgb[i * 3 + 1].toInt() and 0xFF
            val b = img.rgb[i * 3 + 2].toInt() and 0xFF
            pixels[i] = Color.rgb(r, g, b)
        }
        bmp.setPixels(pixels, 0, img.w, 0, 0, img.w, img.h)
        return bmp
    }

    /**
     * Copy a DNG or JSON diagnostic file into DCIM/FilmCamera.
     * Diagnostic JSON must be associated with its published JPEG.
     */
    fun saveRawCopy(context: Context, src: File, displayName: String, relatedUri: Uri? = null): String {
        val relPath = Environment.DIRECTORY_DCIM + "/FilmCamera"
        val errors = mutableListOf<String>()
        val isDng = displayName.endsWith(".dng", true)
        if (!isDng) {
            require(displayName.endsWith(".json", true)) { "Unsupported export file type: $displayName" }
            val jpegUri = relatedUri ?: error("JPEG URI is required before exporting diagnostic JSON")
            return saveDiagnosticSidecars(
                context,
                listOf(DiagnosticSidecar(src, displayName)),
                jpegUri,
            ).single()
        }
        val mimeTries = listOf("image/x-adobe-dng", "application/octet-stream")
        for ((idx, mimeTry) in mimeTries.withIndex()) {
            var pendingUri: Uri? = null
            try {
                deleteExisting(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, displayName, relPath)
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeTry)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                    if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("Images insert returned null")
                pendingUri = uri
                context.contentResolver.openOutputStream(uri, "w")?.use { out ->
                    src.inputStream().use { it.copyTo(out) }
                } ?: error("Images openOutputStream null")
                if (Build.VERSION.SDK_INT >= 29) {
                    values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    val rows = context.contentResolver.update(uri, values, null, null)
                    check(rows > 0) { "Images pending-clear updated 0 rows" }
                }
                return "images:$uri"
            } catch (e: Exception) {
                errors += "images[$idx]:${e.javaClass.simpleName}:${e.message}"
                pendingUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            }
        }
        // A2) MediaStore Files -> DCIM/FilmCamera
        var pendingUri: Uri? = null
        try {
            val mime = "application/octet-stream"
            deleteExisting(context, MediaStore.Files.getContentUri("external"), displayName, relPath)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Files.getContentUri("external"), values)
                ?: error("Files insert returned null")
            pendingUri = uri
            context.contentResolver.openOutputStream(uri, "w")?.use { out ->
                src.inputStream().use { it.copyTo(out) }
            } ?: error("Files openOutputStream null")
            if (Build.VERSION.SDK_INT >= 29) {
                values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                val rows = context.contentResolver.update(uri, values, null, null)
                check(rows > 0) { "Files pending-clear updated 0 rows" }
            }
            return "files:$uri"
        } catch (e: Exception) {
            errors += "files:${e.javaClass.simpleName}:${e.message}"
            pendingUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
        }
        // C) Direct file path (may be blocked by scoped storage on modern Android; last resort)
        try {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "FilmCamera")
            dir.mkdirs()
            val dest = File(dir, displayName)
            val tmpDest = File(dir, "$displayName.tmp")
            try {
                src.copyTo(tmpDest, overwrite = true)
                if (!tmpDest.renameTo(dest)) {
                    src.copyTo(dest, overwrite = true)
                    tmpDest.delete()
                }
            } catch (e: Exception) {
                tmpDest.delete()
                throw e
            }
            return "direct:${dest.absolutePath}"
        } catch (e: Exception) { errors += "direct:${e.javaClass.simpleName}:${e.message}" }
        error("RAW export failed all strategies: " + errors.joinToString(" | "))
    }

    internal fun saveDiagnosticSidecars(
        context: Context,
        sidecars: List<DiagnosticSidecar>,
        jpegUri: Uri,
    ): List<String> {
        val targets = diagnosticSidecarTargets(Build.VERSION.SDK_INT)
        val receipts = DiagnosticSidecarBatch.publish(
            sidecars = sidecars,
            targets = targets,
            publishOne = { target, sidecar ->
                val mime = "application/json"
                CrashReporter.diag(
                    context,
                    "sidecar: attempt file=${sidecar.displayName} collection=${target.collection} mime=$mime relativePath=${target.relativePath ?: "(direct)"} relatedUri=${if (target.relatedToJpeg) jpegUri else "(none)"}",
                )
                publishDiagnosticSidecar(context, target, sidecar, jpegUri, mime)
            },
            rollback = { receipt ->
                receipt.file?.let {
                    check(it.delete() || !it.exists()) { "Could not remove partial ${it.absolutePath}" }
                }
                receipt.uri?.let {
                    val rows = context.contentResolver.delete(it, null, null)
                    check(rows > 0) { "Provider removed 0 rows for partial $it" }
                }
            },
            onFailure = { target, sidecar, error ->
                val summary = exceptionSummary(error)
                val detail =
                    "sidecar: failed file=${sidecar.displayName} collection=${target.collection} mime=application/json relativePath=${target.relativePath ?: "(direct)"} relatedUri=${if (target.relatedToJpeg) jpegUri else "(none)"} error=$summary"
                CrashReporter.diag(context, detail)
                Log.e("MediaSaver", detail, error)
            },
        )
        return receipts.map { it.description }
    }

    private data class SidecarReceipt(
        val description: String,
        val uri: Uri? = null,
        val file: File? = null,
    )

    private fun publishDiagnosticSidecar(
        context: Context,
        target: DiagnosticSidecarTarget,
        sidecar: DiagnosticSidecar,
        jpegUri: Uri,
        mime: String,
    ): SidecarReceipt {
        if (target.collection == "direct") {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                "FilmCamera",
            )
            check(dir.exists() || dir.mkdirs()) { "Could not create ${dir.absolutePath}" }
            val destination = File(dir, sidecar.displayName)
            val temporary = File(dir, "${sidecar.displayName}.tmp")
            try {
                sidecar.source.copyTo(temporary, overwrite = true)
                if (!temporary.renameTo(destination)) {
                    sidecar.source.copyTo(destination, overwrite = true)
                    temporary.delete()
                }
            } catch (e: Exception) {
                temporary.delete()
                throw e
            }
            return SidecarReceipt("${target.label}:${destination.absolutePath}", file = destination)
        }

        val collection = when (target.collection) {
            "files" -> MediaStore.Files.getContentUri("external")
            "downloads" -> if (Build.VERSION.SDK_INT >= 29) {
                MediaStore.Downloads.EXTERNAL_CONTENT_URI
            } else {
                error("Downloads collection requires Android 10 or newer")
            }
            else -> error("Unknown diagnostic export collection ${target.collection}")
        }
        val relativePath = target.relativePath ?: error("Relative path missing for ${target.collection}")
        deleteExisting(context, collection, sidecar.displayName, relativePath)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, sidecar.displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = if (target.relatedToJpeg && Build.VERSION.SDK_INT >= 30) {
            val extras = Bundle().apply {
                putParcelable(MediaStore.QUERY_ARG_RELATED_URI, jpegUri)
            }
            context.contentResolver.insert(collection, values, extras)
        } else {
            context.contentResolver.insert(collection, values)
        } ?: error("${target.collection} insert returned null")
        try {
            context.contentResolver.openOutputStream(uri, "w")?.use { out ->
                sidecar.source.inputStream().use { it.copyTo(out) }
            } ?: error("${target.collection} openOutputStream returned null")
            if (Build.VERSION.SDK_INT >= 29) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                val rows = context.contentResolver.update(uri, values, null, null)
                check(rows > 0) { "${target.collection} pending-clear updated $rows rows" }
            }
        } catch (e: Exception) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            throw e
        }
        return SidecarReceipt("${target.label}:$uri", uri = uri)
    }

    private fun exceptionSummary(error: Exception): String =
        generateSequence(error as Throwable?) { it.cause }
            .map { "${it.javaClass.name}:${it.message ?: "(no message)"}" }
            .joinToString(" caused by ")

    fun saveJpeg(
        context: Context,
        rgbFile: File,
        displayName: String,
        filmLabel: String,
        engineVersion: String,
        dataPackHash: String,
        epochMs: Long,
        lensMm: Int = 0,
        zoomRatio: Float = 1f,
        evCompensationEv: Float = 0f,
        jpegQuality: Int = 95,
        replaceUri: Uri? = null,
        // True when rgbFile is already a final JPEG (native libjpeg-turbo
        // encode, beta.51 C4b): stage-copy it instead of FCIMG1+Skia.
        preEncoded: Boolean = false,
        // Engine mode label (Spektra/Digital) appended as EXIF
        // description segment 4 for the Roll badge; null = omit (legacy).
        modeLabel: String? = null,
        // Output gamut of the native JPEG (0 = sRGB, 1 = Display P3). When a
        // pre-encoded Display P3 JPEG is saved, embed the asset ICC profile as
        // APP2 so viewers interpret the P3 pixels correctly; sRGB stays untagged.
        gamut: Int = 0,
    ): Uri {
        // Encode + tag in a real temp file, THEN copy into MediaStore. The previous
        // implementation tagged the JPEG through a ContentResolver "rw" file descriptor
        // and swallowed the exception, so on devices whose provider returns a read-only
        // fd every saved photo ended up with NO EXIF at all — which broke Roll grouping
        // (film label lives in ImageDescription), the viewer's metadata card and any
        // external tooling. File-based ExifInterface.saveAttributes() is reliable.
        val staged = File(context.cacheDir, "exif_${System.nanoTime()}.jpg")
        val outW: Int
        val outH: Int
        try {
            if (preEncoded) {
                staged.outputStream().use { out -> rgbFile.inputStream().use { it.copyTo(out) } }
                val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(staged.absolutePath, opts)
                check(opts.outWidth > 0 && opts.outHeight > 0) { "encoded JPEG bounds unreadable" }
                outW = opts.outWidth
                outH = opts.outHeight
            } else {
                val img = readRgbFile(rgbFile)
                val bmp = toBitmap(img)
                outW = bmp.width
                outH = bmp.height
                try {
                    staged.outputStream().use { out ->
                        check(bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)) { "JPEG encode failed" }
                    }
                } finally {
                    bmp.recycle()
                }
            }
            val stamp = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(epochMs))
            val exif = ExifInterface(staged.absolutePath)
            // Provenance string is parsed by RollScreen/ViewerScreen:
            // film(1) · engineVersion(2) · pack(3) · modeLabel(4, optional).
            val description = "FilmCamera · $filmLabel · $engineVersion · pack ${dataPackHash.take(16)}" +
                (modeLabel?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
            exif.setAttribute(
                ExifInterface.TAG_IMAGE_DESCRIPTION,
                description,
            )
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, stamp)
            exif.setAttribute(ExifInterface.TAG_DATETIME, stamp)
            exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, stamp)
            exif.setAttribute(ExifInterface.TAG_MAKE, "FilmCamera")
            exif.setAttribute(ExifInterface.TAG_MODEL, "FilmCamera")
            exif.setAttribute(ExifInterface.TAG_SOFTWARE, engineVersion)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            if (lensMm > 0) {
                val effMm = kotlin.math.round(lensMm * zoomRatio).toInt().coerceAtLeast(1)
                exif.setAttribute(ExifInterface.TAG_LENS_MAKE, "FilmCamera")
                exif.setAttribute(ExifInterface.TAG_LENS_MODEL, "${lensMm}mm")
                exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "$effMm/1")
            }
            val evNum = kotlin.math.round(evCompensationEv * 100f).toInt()
            exif.setAttribute("ExposureBiasValue", "$evNum/100")
            exif.saveAttributes()

            // Display P3 output: ExifInterface does not carry the ICC profile, so
            // inject APP2 ICC_PROFILE after EXIF is written. Only final native
            // JPEGs in P3 get a profile; sRGB output intentionally stays untagged.
            if (preEncoded && gamut == 1) {
                val original = staged.readBytes()
                val icc = context.assets.open("display_p3.icc").use { it.readBytes() }
                val tagged = com.filmcamera.domain.JpegIcc.inject(original, icc)
                if (tagged !== original) staged.writeBytes(tagged)
            }

            // In-place re-develop: overwrite the current photo's bytes through its
            // existing MediaStore row (same URI, same DATE_ADDED -> no duplicate in
            // Roll). Update DATE_MODIFIED/WIDTH/HEIGHT so cached thumbnails and Roll
            // aspect ratios refresh. Never falls back to inserting a second row.
            if (replaceUri != null) {
                try {
                    context.contentResolver.openOutputStream(replaceUri, "wt")?.use { out ->
                        staged.inputStream().use { it.copyTo(out) }
                    } ?: error("cannot open existing photo for overwrite")
                    val patch = ContentValues().apply {
                        // Current time (not the capture epoch) so MediaStore's
                        // thumbnail/generation cache invalidates on every re-develop.
                        put(MediaStore.Images.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000)
                        put(MediaStore.Images.Media.WIDTH, outW)
                        put(MediaStore.Images.Media.HEIGHT, outH)
                    }
                    runCatching { context.contentResolver.update(replaceUri, patch, null, null) }
                    return replaceUri
                } catch (e: Exception) {
                    error("in-place update failed: ${e.javaClass.simpleName}: ${e.message}")
                }
            }

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/FilmCamera")
                put(MediaStore.Images.Media.DATE_TAKEN, epochMs)
                if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            // Idempotent reruns: drop a previous copy under the same deterministic name
            // (a job killed after publishing but before recording success re-runs).
            deleteExisting(
                context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, displayName,
                Environment.DIRECTORY_DCIM + "/FilmCamera",
            )
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore insert failed")
            try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    staged.inputStream().use { it.copyTo(out) }
                } ?: error("cannot open MediaStore output")
            } catch (e: Exception) {
                try {
                    context.contentResolver.delete(uri, null, null)
                } catch (ignored: Exception) {
                    // Best-effort cleanup of the pending row; the original error wins.
                }
                throw e
            }
            if (Build.VERSION.SDK_INT >= 29) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                val rows = context.contentResolver.update(uri, values, null, null)
                if (rows <= 0) {
                    runCatching { context.contentResolver.delete(uri, null, null) }
                    error("JPEG pending-clear updated 0 rows")
                }
            }
            return uri
        } finally {
            staged.delete()
        }
    }
}
