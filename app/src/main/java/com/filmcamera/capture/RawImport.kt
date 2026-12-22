package com.filmcamera.capture

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Import an existing RAW file (DNG/TIFF) into the app-private DNG store so it
 * develops through the exact same pipeline as a captured frame — the way to
 * test whether a look problem comes from our pipeline or from the phone's
 * sensor/AE. Supported: DNG/TIFF (uncompressed or Deflate, 8/16-bit — the
 * native engine's documented limits). Other camera RAW formats (CR2/CR3/NEF/
 * ARW/RAF/…) are rejected honestly: the engine has no mosaic parser for them.
 */
object RawImport {
    class Imported(val file: File, val frame: Int, val rotationCw: Int)

    /** EXIF orientation (1-8) to clockwise display rotation, mirrors ignored. */
    fun orientationToCw(orientation: Int): Int = when (orientation) {
        3, 4 -> 180
        6, 5 -> 90
        8, 7 -> 270
        else -> 0
    }

    suspend fun importDng(context: Context, uri: Uri): Imported = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "dng/imported").apply { mkdirs() }
        var frame = com.filmcamera.data.Prefs.nextFrame(context).coerceAtLeast(1)
        fun nameFor(ext: String) = "frame_" + "%04d".format(Locale.US, frame) + ext
        var dest = File(dir, nameFor(".dng"))
        while (dest.exists()) {
            frame++
            dest = File(dir, nameFor(".dng"))
        }
        if (!dest.createNewFile()) {
            frame++
            dest = File(dir, nameFor(".dng"))
            dest.createNewFile()
        }
        val sidecar = File(dir, nameFor(".json"))
        try {
            // Persistable grant: some OEM file managers only honour the read
            // grant for the launching activity's lifetime / first reader.
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            com.filmcamera.diagnostics.CrashReporter.diag(context, "import: start uri=$uri")
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Cannot open selected file")
            input.use { ins ->
                // SAF streams may short-read: fill the 4-byte header fully.
                val head = ByteArray(4)
                var n = 0
                while (n < 4) {
                    val r = ins.read(head, n, 4 - n)
                    if (r < 0) break
                    n += r
                }
                val isTIFF = n == 4 && ((head[0] == 0x49.toByte() && head[1] == 0x49.toByte() && head[2] == 0x2A.toByte() && head[3] == 0x00.toByte()) ||
                    (head[0] == 0x4D.toByte() && head[1] == 0x4D.toByte() && head[2] == 0x00.toByte() && head[3] == 0x2A.toByte()))
                if (!isTIFF) {
                    throw IllegalArgumentException(
                        "Not a DNG/TIFF file. This app develops DNG only " +
                            "(CR2/CR3/NEF/ARW/RAF and similar vendor RAW are not supported)."
                    )
                }
                dest.outputStream().use { out ->
                    out.write(head)
                    ins.copyTo(out)
                }
            }
            if (dest.length() < 1024L) throw IOException("File too small to be a RAW photo")
            com.filmcamera.diagnostics.CrashReporter.diag(context, "import: copied ${dest.length()} bytes -> ${dest.name}")
            val rotationCw = readOrientationCw(dest)
            val filmId = runCatching { com.filmcamera.data.Prefs.lastFilmId }.getOrDefault("kodak_portra_400")
            // Sidecar mirrors the capture contract. Imported frames have no AE
            // bias/metering to restore: appliedAeBiasEv=0 (no x1.23 restore),
            // evCompensationEv=0, sensorRotation=0 + rotation=EXIF CW so the
            // re-develop rotation math lands on the DNG's own orientation.
            sidecar.writeText(
                """
                {"film":"$filmId","frame":$frame,"lens":"IMPORT",
                 "appliedAeBiasEv":0.0,
                 "evCompensationEv":0.0,"meteringBiasEv":0.0,"zoom":1.0,
                 "zoomRatio":1.0,"lensMm":0,"sensorRotation":0,
                 "lensShading":0,
                 "timestampEpochMs":${System.currentTimeMillis()},"rotation":$rotationCw}
                """.trimIndent()
            )
            runCatching { com.filmcamera.data.Prefs.setNextFrame(context, frame + 1) }
            Imported(dest, frame, rotationCw)
        } catch (e: Exception) {
            dest.delete()
            sidecar.delete()
            throw e
        }
    }

    /** Minimal TIFF IFD0 Orientation (tag 274) reader for rotation mapping. */
    private fun readOrientationCw(file: File): Int {
        return runCatching {
            file.inputStream().use { ins ->
                val header = ByteArray(8)
                if (ins.read(header) < 8) return@runCatching 0
                val le = header[0] == 0x49.toByte()
                fun u16(b: ByteArray, o: Int) =
                    if (le) (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
                    else ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
                fun u32(b: ByteArray, o: Int) =
                    if (le) (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
                        ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
                    else ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
                        ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
                val ifdOff = u32(header, 4)
                if (ifdOff <= 0 || ifdOff > 1_000_000) return@runCatching 0
                ins.skip((ifdOff - 8).toLong())
                val countBytes = ByteArray(2)
                if (ins.read(countBytes) < 2) return@runCatching 0
                val count = u16(countBytes, 0)
                val entry = ByteArray(12)
                repeat(count) {
                    if (ins.read(entry) < 12) return@runCatching 0
                    val tag = u16(entry, 0)
                    if (tag == 274) return@runCatching orientationToCw(u16(entry, 8))
                }
                0
            }
        }.getOrDefault(0)
    }
}
