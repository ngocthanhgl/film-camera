package com.filmcamera.capture

import java.io.OutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * HDR bracket merge (post-beta.85 local, toggle-gated): aligns bracket frames
 * by translation and merges them into the reference frame's DNG template
 * (strip data replaced), so the merged file keeps the normal DNG contract
 * the develop pipeline consumes. Supports only this app's own DNG layout:
 * uncompressed (compression=1), 16-bit containers, 1 sample/pixel, row
 * strips, 2x2 CFA — anything else throws and the caller falls back to the
 * reference frame alone. Pure JVM (java.io only) so it unit-tests off-device.
 *
 * Merge math: per photosite, samples are exposure-normalized by the actual
 * frame gains (from CaptureResult exposure products) and combined with
 * Debevec-style triangle weights in the pre-gain domain; samples at/above
 * white level in a frame get zero weight there (clipped in that frame).
 */
object HdrMerge {

    class DngInfo(
        val width: Int,
        val height: Int,
        val whiteLevel: Int,
        /** Per-CFA-phase black levels, raster order over the 2x2 tile (4) or scalar (1). */
        val blackLevels: DoubleArray,
        val stripOffsets: LongArray,
        val stripByteCounts: IntArray,
        val rowsPerStrip: Int,
        val littleEndian: Boolean,
    )

    private fun u16(b: ByteArray, off: Int, le: Boolean): Int {
        val a = b[off].toInt() and 0xFF
        val c = b[off + 1].toInt() and 0xFF
        return if (le) a or (c shl 8) else (a shl 8) or c
    }

    private fun u32(b: ByteArray, off: Int, le: Boolean): Long {
        val v = IntArray(4) { b[off + it].toInt() and 0xFF }
        return if (le) {
            (v[0].toLong()) or (v[1].toLong() shl 8) or (v[2].toLong() shl 16) or (v[3].toLong() shl 24)
        } else {
            (v[0].toLong() shl 24) or (v[1].toLong() shl 16) or (v[2].toLong() shl 8) or v[3].toLong()
        }
    }

    /** Tag values as Longs (RATIONAL/SRATIONAL decoded to Double via [ratios]). */
    private class Ifd(val le: Boolean) {
        val longs = HashMap<Int, LongArray>()
        val ratios = HashMap<Int, DoubleArray>()
    }

    private fun parseIfd(b: ByteArray, le: Boolean): Ifd {
        val ifd = Ifd(le)
        val off = u32(b, 4, le).toInt()
        require(off in 0 until b.size - 2) { "IFD offset out of range" }
        val n = u16(b, off, le)
        fun typeSize(t: Int) = when (t) {
            1, 2, 6, 7 -> 1
            3, 8 -> 2
            4, 9, 11 -> 4
            5, 10, 12 -> 8
            else -> 1
        }
        for (i in 0 until n) {
            val e = off + 2 + i * 12
            if (e + 12 > b.size) break
            val tag = u16(b, e, le)
            val type = u16(b, e + 2, le)
            val cnt = u32(b, e + 4, le).toInt()
            val sz = typeSize(type) * cnt
            val voff = if (sz <= 4) e + 8 else u32(b, e + 8, le).toInt()
            if (voff < 0 || voff + sz > b.size) continue
            when (type) {
                1, 6, 7 -> ifd.longs[tag] = LongArray(cnt) { b[voff + it].toLong() }
                3, 8 -> ifd.longs[tag] = LongArray(cnt) { u16(b, voff + it * 2, le).toLong() }
                4, 9 -> ifd.longs[tag] = LongArray(cnt) { u32(b, voff + it * 4, le) }
                5 -> ifd.ratios[tag] = DoubleArray(cnt) {
                    val num = u32(b, voff + it * 8, le).toDouble()
                    val den = u32(b, voff + it * 8 + 4, le).toDouble()
                    if (den != 0.0) num / den else 0.0
                }
                10 -> ifd.ratios[tag] = DoubleArray(cnt) {
                    val num = u32(b, voff + it * 8, le).let { if (it >= 0x80000000L) it - 0x100000000L else it }.toDouble()
                    val den = u32(b, voff + it * 8 + 4, le).let { if (it >= 0x80000000L) it - 0x100000000L else it }.toDouble()
                    if (den != 0.0) num / den else 0.0
                }
            }
        }
        return ifd
    }

    fun parse(b: ByteArray): DngInfo {
        require(b.size >= 8) { "not a TIFF/DNG" }
        val le = when {
            b[0] == 0x49.toByte() && b[1] == 0x49.toByte() -> true
            b[0] == 0x4D.toByte() && b[1] == 0x4D.toByte() -> false
            else -> throw IllegalArgumentException("bad TIFF byte order")
        }
        val ifd = parseIfd(b, le)
        fun one(tag: Int, def: Long = -1): Long = ifd.longs[tag]?.firstOrNull() ?: def
        val w = one(256).toInt()
        val h = one(257).toInt()
        require(w > 0 && h > 0) { "bad dimensions" }
        require(one(258) == 16L) { "bits != 16 unsupported" }
        require(one(259, 1) == 1L) { "compression != 1 unsupported" }
        require(one(277, 1) == 1L) { "samples/pixel != 1 unsupported" }
        val rep = ifd.longs[33421]
        require(rep == null || (rep.size >= 2 && rep[0] == 2L && rep[1] == 2L)) { "CFA repeat != 2x2 unsupported" }
        val white = one(50717, 65535).toInt()
        val black = ifd.ratios[50714]?.takeIf { it.isNotEmpty() }
            ?: ifd.longs[50714]?.let { DoubleArray(it.size) { v -> it[v].toDouble() } }
            ?: doubleArrayOf(0.0)
        val stripOffsets = ifd.longs[273] ?: throw IllegalArgumentException("no strips")
        val stripCounts = ifd.longs[279] ?: LongArray(stripOffsets.size) { (w * 2).toLong() }
        val rps = one(278, h.toLong()).toInt().coerceAtLeast(1)
        return DngInfo(
            width = w, height = h, whiteLevel = white,
            blackLevels = black,
            stripOffsets = stripOffsets,
            stripByteCounts = IntArray(stripCounts.size) { stripCounts[it].toInt() },
            rowsPerStrip = rps,
            littleEndian = le,
        )
    }

    private fun blackAt(info: DngInfo, x: Int, y: Int): Double {
        val bl = info.blackLevels
        return if (bl.size == 1) bl[0] else bl[((y and 1) * 2 + (x and 1)).coerceAtMost(bl.lastIndex)]
    }

    /** Load mosaic as unsigned samples packed in ShortArray (read with `and 0xFFFF`). */
    fun loadMosaic(b: ByteArray, info: DngInfo): ShortArray {
        val out = ShortArray(info.width * info.height)
        var stripStartRow = 0
        for (s in info.stripOffsets.indices) {
            val rows = minOf(info.rowsPerStrip, info.height - stripStartRow)
            if (rows <= 0) break
            var pos = info.stripOffsets[s].toInt()
            val need = rows * info.width * 2
            require(pos >= 0 && pos + need <= b.size) { "strip $s out of range" }
            val base = stripStartRow * info.width
            if (info.littleEndian) {
                for (i in 0 until rows * info.width) {
                    out[base + i] = ((b[pos].toInt() and 0xFF) or ((b[pos + 1].toInt() and 0xFF) shl 8)).toShort()
                    pos += 2
                }
            } else {
                for (i in 0 until rows * info.width) {
                    out[base + i] = (((b[pos].toInt() and 0xFF) shl 8) or (b[pos + 1].toInt() and 0xFF)).toShort()
                    pos += 2
                }
            }
            stripStartRow += rows
        }
        return out
    }

    private fun normPlane(m: ShortArray, info: DngInfo, factor: Int): FloatArray {
        val pw = info.width / factor
        val ph = info.height / factor
        val plane = FloatArray(pw * ph)
        val range = (info.whiteLevel - 0).toDouble()
        for (py in 0 until ph) {
            for (px in 0 until pw) {
                var acc = 0.0
                for (fy in 0 until factor) {
                    val y = py * factor + fy
                    for (fx in 0 until factor) {
                        val x = px * factor + fx
                        val v = (m[y * info.width + x].toInt() and 0xFFFF).toDouble()
                        val blk = blackAt(info, x, y)
                        acc += ((v - blk) / (info.whiteLevel - blk)).coerceIn(0.0, 1.0)
                    }
                }
                plane[py * pw + px] = (acc / (factor * factor)).toFloat()
            }
        }
        return plane
    }

    /** Translation of [other] relative to [ref] in full-res pixels (dx, dy):
     *  other[y+dy, x+dx] aligns with ref[y, x]. Coarse-to-fine SSD search. */
    fun estimateShift(ref: ShortArray, other: ShortArray, info: DngInfo): IntArray {
        val f = 4
        val rp = normPlane(ref, info, f)
        val op = normPlane(other, info, f)
        val pw = info.width / f
        val ph = info.height / f
        fun ssd(a: FloatArray, b: FloatArray, w: Int, h: Int, dx: Int, dy: Int, crop: Int): Double {
            var acc = 0.0
            var cnt = 0
            val y0 = crop; val y1 = h - crop
            val x0 = crop; val x1 = w - crop
            for (y in y0 until y1) {
                val by = y + dy
                if (by < 0 || by >= h) continue
                for (x in x0 until x1) {
                    val bx = x + dx
                    if (bx < 0 || bx >= w) continue
                    val d = (a[y * w + x] - b[by * w + bx]).toDouble()
                    acc += d * d
                    cnt++
                }
            }
            return if (cnt > 0) acc / cnt else Double.MAX_VALUE
        }
        var bestDx = 0; var bestDy = 0; var best = Double.MAX_VALUE
        for (dy in -6..6) for (dx in -6..6) {
            val v = ssd(rp, op, pw, ph, dx, dy, crop = 10)
            if (v < best) { best = v; bestDx = dx; bestDy = dy }
        }
        // Refine at full res on a center crop.
        var bx = bestDx * f; var by = bestDy * f
        var bestF = Double.MAX_VALUE
        val cropX = (info.width - 1200).coerceAtLeast(0) / 2
        val cropY = (info.height - 1200).coerceAtLeast(0) / 2
        val cw = minOf(1200, info.width - cropX)
        val ch = minOf(1200, info.height - cropY)
        fun ssdFull(dx: Int, dy: Int): Double {
            var acc = 0.0; var cnt = 0
            val white = info.whiteLevel.toDouble()
            for (y in cropY until cropY + ch) {
                val oy = y + dy
                if (oy < 0 || oy >= info.height) continue
                for (x in cropX until cropX + cw) {
                    val ox = x + dx
                    if (ox < 0 || ox >= info.width) continue
                    val rv = ((ref[y * info.width + x].toInt() and 0xFFFF).toDouble() - blackAt(info, x, y)) / (white - blackAt(info, x, y))
                    val ov = ((other[oy * info.width + ox].toInt() and 0xFFFF).toDouble() - blackAt(info, ox, oy)) / (white - blackAt(info, ox, oy))
                    val d = rv.coerceIn(0.0, 1.0) - ov.coerceIn(0.0, 1.0)
                    acc += d * d; cnt++
                }
            }
            return if (cnt > 0) acc / cnt else Double.MAX_VALUE
        }
        for (dy in by - 4..by + 4) for (dx in bx - 4..bx + 4) {
            val v = ssdFull(dx, dy)
            if (v < bestF) { bestF = v; bx = dx; by = dy }
        }
        return intArrayOf(bx, by)
    }

    /**
     * Merge [frames] (DNG bytes, identical geometry) with per-frame EV gains
     * relative to frames[[refIndex]] into [out] (template = reference bytes
     * with strip data replaced by the merged mosaic).
     */
    fun merge(frames: List<ByteArray>, gainEv: List<Float>, refIndex: Int, out: OutputStream) {
        require(frames.size == gainEv.size && frames.isNotEmpty()) { "frames/gains mismatch" }
        require(refIndex in frames.indices) { "bad refIndex" }
        val infos = frames.map { parse(it) }
        val refInfo = infos[refIndex]
        for ((i, inf) in infos.withIndex()) {
            require(inf.width == refInfo.width && inf.height == refInfo.height) { "frame $i geometry mismatch" }
        }
        val mosaics = frames.mapIndexed { i, b -> loadMosaic(b, infos[i]) }
        val shifts = frames.indices.map { i ->
            if (i == refIndex) intArrayOf(0, 0) else estimateShift(mosaics[refIndex], mosaics[i], refInfo)
        }
        val gains = DoubleArray(frames.size) { Math.pow(2.0, gainEv[it].toDouble()) }
        val w = refInfo.width; val h = refInfo.height
        val merged = ShortArray(w * h)
        // Per-frame per-phase black + inverse range tables (hot loop stays
        // allocation-free; rows are independent so chunking is exact).
        val blkTab = Array(frames.size) { fi ->
            val bl = infos[fi].blackLevels
            DoubleArray(4) { ph -> if (bl.size == 1) bl[0] else bl[minOf(ph, bl.lastIndex)] }
        }
        val invTab = Array(frames.size) { fi ->
            val wh = infos[fi].whiteLevel.toDouble()
            DoubleArray(4) { ph -> 1.0 / (wh - blkTab[fi][ph]) }
        }
        val whiteRef = refInfo.whiteLevel.toDouble()
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
        try {
            val chunkRows = maxOf(1, h / (threads * 4))
            val futures = mutableListOf<java.util.concurrent.Future<*>>()
            var y0 = 0
            while (y0 < h) {
                val ys = y0
                val ye = minOf(h, y0 + chunkRows)
                futures += pool.submit {
                    for (y in ys until ye) {
                        for (x in 0 until w) {
                            var sumW = 0.0
                            var sum = 0.0
                            val phRef = (y and 1) * 2 + (x and 1)
                            val blkRef = blkTab[refIndex][phRef]
                            for (i in frames.indices) {
                                val sx = x + shifts[i][0]
                                val sy = y + shifts[i][1]
                                if (sx < 0 || sx >= w || sy < 0 || sy >= h) continue
                                val raw = (mosaics[i][sy * w + sx].toInt() and 0xFFFF).toDouble()
                                if (raw >= infos[i].whiteLevel * 0.999) continue // clipped in this frame
                                val ph = (sy and 1) * 2 + (sx and 1)
                                val zc = ((raw - blkTab[i][ph]) * invTab[i][ph]).coerceIn(0.0, 1.0)
                                val wt = zc * (1.0 - zc)
                                if (wt <= 0.0) continue
                                sumW += wt
                                sum += wt * (zc / gains[i])
                            }
                            val norm = if (sumW > 0.0) sum / sumW else {
                                val rv = (mosaics[refIndex][y * w + x].toInt() and 0xFFFF).toDouble()
                                ((rv - blkRef) * invTab[refIndex][phRef]).coerceIn(0.0, 1.0)
                            }
                            val v = (blkRef + norm * (whiteRef - blkRef)).roundToInt().coerceIn(0, 65535)
                            merged[y * w + x] = v.toShort()
                        }
                    }
                }
                y0 = ye
            }
            futures.forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        // Write template with replaced strips.
        val template = frames[refIndex].copyOf()
        var row = 0
        for (s in refInfo.stripOffsets.indices) {
            val rows = minOf(refInfo.rowsPerStrip, h - row)
            if (rows <= 0) break
            val need = rows * w * 2
            require(refInfo.stripByteCounts[s] >= need) { "strip $s too small in template" }
            var pos = refInfo.stripOffsets[s].toInt()
            val base = row * w
            if (refInfo.littleEndian) {
                for (i in 0 until rows * w) {
                    val v = merged[base + i].toInt() and 0xFFFF
                    template[pos] = (v and 0xFF).toByte()
                    template[pos + 1] = ((v shr 8) and 0xFF).toByte()
                    pos += 2
                }
            } else {
                for (i in 0 until rows * w) {
                    val v = merged[base + i].toInt() and 0xFFFF
                    template[pos] = ((v shr 8) and 0xFF).toByte()
                    template[pos + 1] = (v and 0xFF).toByte()
                    pos += 2
                }
            }
            row += rows
        }
        out.write(template)
        out.flush()
    }
}
