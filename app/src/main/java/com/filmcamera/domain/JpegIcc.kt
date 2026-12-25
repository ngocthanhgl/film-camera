package com.filmcamera.domain

import java.io.ByteArrayOutputStream

/**
 * Pure-Kotlin ICC profile embedding for JPEG output (APP2 `ICC_PROFILE`).
 *
 * Native develop already converts pixels to the selected output gamut, but the
 * JPEG carried no color profile: Display P3 pixels were read as sRGB by viewers
 * (desaturated / shifted reds and greens). This helper inserts the generated
 * Display P3 ICC asset as one or more APP2 segments after the leading APP0/APP1
 * segments and before SOS, without re-encoding the JPEG. Existing ICC profiles
 * are left untouched so the operation is idempotent.
 */
object JpegIcc {
    /** ICC.1 signature carried at the start of every APP2 ICC payload. */
    private val ICC_SIGNATURE = byteArrayOf(
        0x49, 0x43, 0x43, 0x5F, 0x50, 0x52, 0x4F, 0x46, 0x49, 0x4C, 0x45, 0x00,
    )

    /** Max ICC bytes per APP2 segment: 65533 payload - 12 signature - 2 sequence/count. */
    const val MAX_CHUNK = 65519

    private fun u8(b: Byte): Int = b.toInt() and 0xFF

    private fun hasSignature(bytes: ByteArray, offset: Int): Boolean {
        if (offset < 0 || offset + ICC_SIGNATURE.size > bytes.size) return false
        for (i in ICC_SIGNATURE.indices) {
            if (bytes[offset + i] != ICC_SIGNATURE[i]) return false
        }
        return true
    }

    /**
     * Returns a copy of [jpeg] with [icc] embedded as APP2 ICC segments.
     *
     * @throws IllegalArgumentException if [jpeg] is not a well-formed JPEG header
     *   or [icc] is empty / too large for the 255-segment ICC limit.
     */
    fun inject(jpeg: ByteArray, icc: ByteArray): ByteArray {
        require(jpeg.size >= 4 && u8(jpeg[0]) == 0xFF && u8(jpeg[1]) == 0xD8) {
            "not a JPEG (missing SOI)"
        }
        require(icc.isNotEmpty()) { "ICC profile is empty" }
        require(icc.size <= 255 * MAX_CHUNK) { "ICC profile exceeds 255 APP2 segments" }

        // Walk header segments up to SOS: detect an existing ICC profile and
        // pick the insertion point just after contiguous leading APP0/APP1.
        var p = 2
        var insertAt = 2
        var leading = true
        var alreadyTagged = false
        while (p + 1 < jpeg.size) {
            if (u8(jpeg[p]) != 0xFF) throw IllegalArgumentException("JPEG marker expected at $p")
            var q = p + 1
            while (q < jpeg.size && u8(jpeg[q]) == 0xFF) q++
            if (q >= jpeg.size) break
            val marker = u8(jpeg[q])
            if (marker == 0x00 || marker == 0xD8) {
                throw IllegalArgumentException("unexpected JPEG marker 0x${marker.toString(16)} at $q")
            }
            if (marker == 0xD9) break // EOI before SOS: malformed but nothing to scan
            if (marker == 0x01 || marker in 0xD0..0xD7) {
                // Standalone markers carry no length field.
                leading = false
                p = q + 1
                continue
            }
            if (q + 2 >= jpeg.size) throw IllegalArgumentException("truncated JPEG segment length")
            val len = (u8(jpeg[q + 1]) shl 8) or u8(jpeg[q + 2])
            if (len < 2) throw IllegalArgumentException("invalid JPEG segment length $len")
            val segEnd = q + 1 + len
            if (segEnd > jpeg.size) throw IllegalArgumentException("truncated JPEG segment at $p")
            if (marker == 0xDA) break // SOS: header ended
            if (marker == 0xE2) {
                val payloadStart = q + 3
                val payloadLen = len - 2
                if (payloadLen >= ICC_SIGNATURE.size + 2 && hasSignature(jpeg, payloadStart)) {
                    alreadyTagged = true
                }
            }
            if (leading && (marker == 0xE0 || marker == 0xE1)) {
                p = segEnd
                insertAt = p
                continue
            }
            leading = false
            p = segEnd
        }
        if (alreadyTagged) return jpeg

        val segments = (icc.size + MAX_CHUNK - 1) / MAX_CHUNK
        val out = ByteArrayOutputStream(jpeg.size + icc.size + segments * (2 + 2 + 14))
        out.write(jpeg, 0, insertAt)
        var offset = 0
        var seq = 1
        while (offset < icc.size) {
            val n = minOf(MAX_CHUNK, icc.size - offset)
            val length = 2 + ICC_SIGNATURE.size + 2 + n
            out.write(0xFF)
            out.write(0xE2)
            out.write((length ushr 8) and 0xFF)
            out.write(length and 0xFF)
            out.write(ICC_SIGNATURE)
            out.write(seq)
            out.write(segments)
            out.write(icc, offset, n)
            offset += n
            seq++
        }
        out.write(jpeg, insertAt, jpeg.size - insertAt)
        return out.toByteArray()
    }
}
