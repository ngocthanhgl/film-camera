package com.filmcamera.engine

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream

/**
 * User-imported official Fujifilm F-Log2 .cube LUTs (beta.62).
 *
 * Fujifilm's 3D LUTs are copyright Fujifilm Corporation with private-use
 * download terms: they must NEVER be bundled in the APK or committed to the
 * repo. The owner downloads the official zip themselves (fujifilm-x.com
 * LUT downloads) and imports it here; validated cubes are stored app-private
 * in files/imported_fuji/<TOKEN>.cube and consulted only by Digital Sim
 * (Mode B) at develop time (see engine.cpp imported-LUT mapping).
 *
 * Validation (reject malformed, never store): LUT_3D_SIZE 33, DOMAIN 0..1 if
 * present, exactly 33^3 data rows of 3 finite floats, neutral diagonal
 * (R=G=B rows) non-decreasing per channel (tolerance 0.002).
 */
object FujiLutImport {

    data class ImportResult(val imported: List<String>, val rejected: List<String>)

    fun dir(context: Context): File = File(context.filesDir, "imported_fuji")

    fun importedTokens(context: Context): List<String> =
        dir(context).listFiles()?.filter { it.name.endsWith(".cube") }
            ?.map { it.name.removeSuffix(".cube") }?.sorted() ?: emptyList()

    fun clear(context: Context): Int {
        val files = dir(context).listFiles()?.filter { it.name.endsWith(".cube") } ?: return 0
        files.forEach { it.delete() }
        return files.size
    }

    /** Token from an official entry name: FLog2_to_<TOKEN>_33grid_*.cube. */
    fun tokenForEntry(entryName: String): String? {
        val base = entryName.substringAfterLast('/').substringAfterLast('\\')
        val upper = base.uppercase()
        val marker = "FLOG2_TO_"
        val start = upper.indexOf(marker)
        if (start >= 0) {
            val rest = upper.substring(start + marker.length)
            val end = rest.indexOf("_33GRID")
            if (end > 0) return sanitizeToken(rest.substring(0, end))
        }
        if (upper.endsWith(".CUBE")) {
            return sanitizeToken(upper.removeSuffix(".CUBE"))
        }
        return null
    }

    private fun sanitizeToken(raw: String): String? {
        val t = raw.trim().trim('.').trim()
        if (t.isEmpty() || t.length > 40) return null
        if (!t.all { it.isLetterOrDigit() || it == '-' || it == '.' || it == '_' }) return null
        return t
    }

    /** Strict .cube validation for a 33-point LUT (see class doc). */
    fun validateCube33(text: String): Boolean {
        var sawSize = false
        var count = 0
        val diagPrev = floatArrayOf(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY)
        // Diagonal row indices in .cube file order (R fastest): k,k,k.
        val diagIndex = HashSet<Int>(33).apply {
            for (k in 0 until 33) add(((k * 33) + k) * 33 + k)
        }
        for (rawLine in text.lineSequence()) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val parts = line.split(Regex("\\s+"))
            when {
                parts[0].uppercase() == "LUT_3D_SIZE" -> {
                    if (parts.size < 2 || parts[1].toIntOrNull() != 33) return false
                    sawSize = true
                }
                parts[0].uppercase() == "DOMAIN_MIN" -> {
                    if (parts.size < 2 || (parts[1].toDoubleOrNull() ?: -1.0) != 0.0) return false
                }
                parts[0].uppercase() == "DOMAIN_MAX" -> {
                    if (parts.size < 2 || (parts[1].toDoubleOrNull() ?: -1.0) != 1.0) return false
                }
                parts[0].uppercase().startsWith("LUT_") ||
                    parts[0].uppercase().startsWith("TITLE") -> continue
                else -> {
                    if (!sawSize || parts.size != 3) return false
                    val v = FloatArray(3) { c ->
                        val f = parts[c].toFloatOrNull() ?: return false
                        if (!f.isFinite() || f < -1f || f > 2f) return false
                        f
                    }
                    if (count in diagIndex) {
                        for (c in 0 until 3) {
                            if (v[c] < diagPrev[c] - 0.002f) return false  // neutral ramp must not fall
                            diagPrev[c] = v[c]
                        }
                    }
                    count++
                }
            }
        }
        return sawSize && count == 33 * 33 * 33
    }

    suspend fun importFromUri(context: Context, uri: Uri): ImportResult =
        withContext(Dispatchers.IO) {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IllegalArgumentException("could not read picked file")
            if (bytes.size > 128 * 1024 * 1024) throw IllegalArgumentException("file too large")
            val imported = mutableListOf<String>()
            val rejected = mutableListOf<String>()
            val targetDir = dir(context).apply { mkdirs() }

            fun store(token: String?, cubeBytes: ByteArray, label: String) {
                val text = cubeBytes.toString(Charsets.UTF_8)
                if (token == null || !validateCube33(text)) {
                    rejected += label
                    return
                }
                val tmp = File(targetDir, "$token.cube.tmp")
                tmp.writeBytes(cubeBytes)
                val dest = File(targetDir, "$token.cube")
                if (!tmp.renameTo(dest)) {
                    dest.writeBytes(cubeBytes)  // same-dir rename should not fail; copy fallback
                    tmp.delete()
                }
                if (token !in imported) imported += token
            }

            val isZip = bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
            if (isZip) {
                ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && entry.name.lowercase().endsWith(".cube")) {
                            val name = entry.name
                            store(tokenForEntry(name), zip.readBytes(), name.substringAfterLast('/'))
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
            } else {
                // Single picked .cube file.
                val label = uri.lastPathSegment?.substringAfterLast(':') ?: "picked .cube"
                val token = tokenForEntry(label) ?: tokenForEntry("$label.cube")
                store(token, bytes, label)
            }
            ImportResult(imported.sorted(), rejected)
        }
}
