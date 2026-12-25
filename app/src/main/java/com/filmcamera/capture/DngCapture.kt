package com.filmcamera.capture

import android.content.Context
import com.filmcamera.domain.Film
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * RAW capture → DNG in app-private storage (spec §5 DNG contract, §6).
 * DNG is kept by default so frames can be re-developed (§10, §11.4 S4).
 *
 * Metadata (§6.2): captures come from the direct Camera2 controller, which requests
 * STATISTICS_LENS_SHADING_MAP_MODE_ON plus a supported non-OFF SHADING_MODE and
 * writes the resulting STATISTICS_LENS_SHADING_CORRECTION_MAP to a binary sidecar
 * (`frame_####.lsm`, next to the DNG); `dng.cpp` applies it to the RAW plane.
 * Sidecar JSON records what the DNG does not surface (lens, applied AE bias, film,
 * EV comp, effective zoom, sensor rotation, whether an `.lsm` map is present).
 */
data class CaptureSidecar(
    val filmProfileId: String,
    val appliedAeBiasEv: Float,
    val evCompensationEv: Float,
    val zoom: Float,
    val timestampEpochMs: Long,
    /** Device tilt at capture (0/90/180/270, motion sensors). */
    val rotation: Int,
    /** SENSOR_ORIENTATION of the capturing camera (deg). */
    val sensorRotation: Int = 90,
    /** Selected lens (MAIN/ULTRA_WIDE/TELE) — proves which pill the shot came from. */
    val lens: String = "MAIN",
    /** Actual CameraX zoom ratio on the live session (lens base × pinch). */
    val zoomRatio: Float = 1f,
    /** Frame number actually written (unique even if the prefs counter collided). */
    val frame: Int = 0,
    /** Effective focal length of the capturing lens segment (mm), 0 if unknown. */
    val lensMm: Int = 0,
)

/** DNG file plus the frame number actually used (may advance past a colliding number). */
data class RawCapture(
    val file: File,
    val frame: Int,
    val meteringBiasEv: Float = 0f,
    val meteringFail: String = "",
    val meteringP999: Float = 0f,
    val meteringBiasPlan: Float = 0f,
    /** beta.82 T2: DR capture gain (+n EV) recorded at capture. */
    val drGainEv: Float = 0f,
)

object DngCapture {

    suspend fun takeRaw(
        context: Context,
        capture: suspend (File) -> RawCaptureOutcome,
        film: Film,
        appliedAeBiasEv: Float,
        evCompensationEv: Float,
        zoom: Float,
        frameNumber: Int,
        rotation: Int,
        sensorRotation: Int = 90,
        lens: String = "MAIN",
        zoomRatio: Float = 1f,
        lensMm: Int = 0,
        /** HDR bracket (post-beta.85 local): EV offsets per frame (e.g.
         *  [-2,0,2]); null = legacy single-frame capture. */
        bracketEv: List<Float>? = null,
        captureBracket: (suspend (List<File>, List<Float>) -> BracketCaptureOutcome)? = null,
    ): RawCapture {
        // App-private DNG store: files/dng/<filmId>/frame_####.dng (+ sidecar).
        // Never overwrite an existing frame: the prefs counter has produced the same number
        // for consecutive shots (three exported sets all named FC_Pro400H_31 in v0.5.6),
        // which replaced earlier DNGs before their develop jobs read them. Advance to the
        // first free number and report it back so the develop/output name matches the file.
        val dir = File(context.filesDir, "dng/${film.profileId}").apply { mkdirs() }
        var frame = frameNumber.coerceAtLeast(1)
        fun nameFor(ext: String) = "frame_" + "%04d".format(java.util.Locale.US, frame) + ext
        var dng = File(dir, nameFor(".dng"))
        while (dng.exists()) {
            frame++
            dng = File(dir, nameFor(".dng"))
        }
        // Reserve the file NOW: a second capture selecting in parallel must not pick
        // the same frame and overwrite this shot when its write lands seconds later.
        if (!dng.createNewFile()) {
            // Lost a race anyway: advance once more (bounded loop above handles normal cases).
            frame++
            dng = File(dir, nameFor(".dng"))
            dng.createNewFile()
        }
        val sidecar = File(dir, nameFor(".json"))
        val lsm = File(dir, nameFor(".lsm"))
        runCatching { lsm.delete() }
        var hdrGains: List<Float> = emptyList()
        var hdrCaptureMs = 0L
        var hdrMergeMs = 0L
        val outcome: RawCaptureOutcome = if (bracketEv != null && captureBracket != null) {
            // HDR bracket path (post-beta.85 local): capture burst frames to
            // temp files, merge into the reserved frame file (template =
            // chosen reference frame), delete temps. Any failure degrades
            // to the reference frame alone, then to a legacy single capture.
            val bFiles = bracketEv.indices.map { i ->
                File(dir, "frame_" + "%04d".format(frame) + "_b$i.dng").apply { if (exists()) delete() }
            }
            val bRes = runCatching { captureBracket(bFiles, bracketEv) }.getOrNull()
            val okIdx = bRes?.let { r ->
                r.outcomes.indices.filter { r.outcomes[it].ok && bFiles[it].exists() && bFiles[it].length() > 0 }
            } ?: emptyList()
            if (bRes != null && bRes.ok && okIdx.isNotEmpty()) {
                val wantRef = bracketEv.indexOf(0f).let { if (it < 0) 0 else it }
                val chosenPos = okIdx.indexOf(wantRef).let { if (it < 0) 0 else it }
                val chosen = okIdx[chosenPos]
                val gains = okIdx.map { bRes.gainEv[it] - bRes.gainEv[chosen] }
                hdrCaptureMs = bRes.captureMs
                try {
                    val bytes = okIdx.map { bFiles[it].readBytes() }
                    val m0 = System.nanoTime()
                    dng.outputStream().use { out -> HdrMerge.merge(bytes, gains, chosenPos, out) }
                    hdrMergeMs = (System.nanoTime() - m0) / 1_000_000
                    hdrGains = gains
                } catch (e: Exception) {
                    bFiles[chosen].copyTo(dng, overwrite = true)
                }
                val refLsm = File(dir, bFiles[chosen].nameWithoutExtension + ".lsm")
                if (refLsm.exists()) runCatching { refLsm.copyTo(lsm, overwrite = true) }
                bFiles.forEach {
                    it.delete()
                    File(dir, it.nameWithoutExtension + ".lsm").delete()
                }
                bRes.outcomes[chosen]
            } else {
                bFiles.forEach {
                    it.delete()
                    File(dir, it.nameWithoutExtension + ".lsm").delete()
                }
                try {
                    capture(dng)
                } catch (e: Exception) {
                    dng.delete(); sidecar.delete(); lsm.delete()
                    throw e
                }
            }
        } else {
            try {
                capture(dng)
            } catch (e: Exception) {
                dng.delete(); sidecar.delete(); lsm.delete()
                throw e
            }
        }
        if (!outcome.ok) {
            // Never leave a partial/orphaned DNG occupying the frame number.
            dng.delete(); sidecar.delete(); lsm.delete()
            throw java.io.IOException("RAW capture failed")
        }
        // Sidecar (best-effort; DNG itself is the contract).
        runCatching {
            sidecar.writeText(
                """
                {"film":"${film.profileId}","frame":$frame,"lens":"$lens",
                 "appliedAeBiasEv":$appliedAeBiasEv,
                 "evCompensationEv":$evCompensationEv,"zoom":$zoom,
                 "zoomRatio":$zoomRatio,"lensMm":$lensMm,"sensorRotation":$sensorRotation,
                 "lensShading":${if (lsm.exists()) 1 else 0},
                 "meteringBiasEv":${outcome.meteringBiasEv},"meteringManual":${if (outcome.manual) 1 else 0},
                 "meteringFail":"${outcome.meteringFail.replace("\"", "'")}","meteringP999":${outcome.meteringP999},"meteringBiasPlan":${outcome.meteringBiasPlan},"drGainEv":${outcome.drGainEv},"hdrBracket":${if (hdrGains.isNotEmpty()) 1 else 0},"hdrGainsEv":[${hdrGains.joinToString(",")}],"hdrCaptureMs":$hdrCaptureMs,"hdrMergeMs":$hdrMergeMs,
                 "noiseProfile":[${outcome.noiseProfile.joinToString(",") { "[${it.first},${it.second}]" }}],"noiseSensitivity":${outcome.noiseSensitivity},
                 "timestampEpochMs":${System.currentTimeMillis()},"rotation":$rotation}
                """.trimIndent()
            )
        }
        return RawCapture(dng, frame, outcome.meteringBiasEv, outcome.meteringFail, outcome.meteringP999, outcome.meteringBiasPlan, outcome.drGainEv)
    }
}
