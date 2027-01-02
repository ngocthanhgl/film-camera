package com.filmcamera.data

import android.content.Context
import android.content.SharedPreferences
import com.filmcamera.domain.Exposure
import com.filmcamera.engine.DEFAULT_STAR_FILTER_TYPE
import com.filmcamera.engine.DEFAULT_VIEW_GLARE
import org.json.JSONObject
import java.io.File

/** App settings + roll bookkeeping (spec §11.4 S5, §10 keep-DNG, §11.4 frame numbers). */
object Prefs {
    private const val NAME = "film_camera"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    var keepDng: Boolean
        get() = prefsCached.keepDng
        set(v) { prefsCached.keepDng = v }

    // Lightweight cached accessor (avoids repeated getSharedPreferences in composition).
    @Volatile
    private lateinit var prefsCached: PrefsImpl
    private class PrefsImpl(val sp: SharedPreferences) {
        // Every getter is type-corruption-safe: a stored value of the wrong type
        // (downgrade/backup/manual edit) must fall back to the default, never throw
        // ClassCastException on the startup path.
        var keepDng: Boolean
            get() = runCatching { sp.getBoolean("keep_dng", false) }.getOrDefault(false)
            // commit(): the choice must be on disk before the next shutter press, not
            // only in this process's memory.
            set(v) { sp.edit().putBoolean("keep_dng", v).commit() }
        var gamut: Int  // 0=sRGB, 1=Display P3
            get() = runCatching { sp.getInt("gamut", 0) }.getOrDefault(0).coerceIn(0, 1)
            set(v) = sp.edit().putInt("gamut", v.coerceIn(0, 1)).apply()
        // Dual-engine mode (beta.61), session-independent: never cleared by clearSessionState.
        var engineMode: com.filmcamera.engine.EngineMode
            get() = runCatching {
                com.filmcamera.engine.EngineMode.valueOf(sp.getString("engine_mode", "SPEKTRAFILM") ?: "SPEKTRAFILM")
            }.getOrDefault(com.filmcamera.engine.EngineMode.SPEKTRAFILM)
            set(v) = sp.edit().putString("engine_mode", v.name).apply()
        // Fuji DR mode (beta.82 T2; Digital capture+develop): 0=DR100/off, 200, 400, -1=DR Auto.
        var drMode: Int
            get() = runCatching { sp.getInt("dr_mode", 0) }.getOrDefault(0)
            set(v) = sp.edit().putInt("dr_mode", v).apply()
        var haptics: Boolean
            get() = runCatching { sp.getBoolean("haptics", true) }.getOrDefault(true)
            set(v) = sp.edit().putBoolean("haptics", v).apply()
        var exportDng: Boolean
            get() = runCatching { sp.getBoolean("export_dng", false) }.getOrDefault(false)
            set(v) = sp.edit().putBoolean("export_dng", v).apply()
        var exportDebugBundle: Boolean
            get() = runCatching { sp.getBoolean("export_debug_bundle", false) }.getOrDefault(false)
            set(v) = sp.edit().putBoolean("export_debug_bundle", v).apply()
        // HDR bracket capture (post-beta.85 local): 3-frame -2/0/+2 EV burst
        // merged to one DNG before develop. Off (default) = single frame.
        var hdrBracket: Boolean
            get() = runCatching { sp.getBoolean("hdr_bracket", false) }.getOrDefault(false)
            set(v) = sp.edit().putBoolean("hdr_bracket", v).apply()
        var grid: String
            get() = runCatching { sp.getString("grid", "OFF") }.getOrNull() ?: "OFF"
            set(v) = sp.edit().putString("grid", v).apply()
        var lastFilm: String
            get() = runCatching { sp.getString("last_film", "kodak_portra_400") }.getOrNull() ?: "kodak_portra_400"
            set(v) = sp.edit().putString("last_film", v).apply()
        var compareHintShown: Boolean
            get() = runCatching { sp.getBoolean("compare_hint_shown", false) }.getOrDefault(false)
            set(v) = sp.edit().putBoolean("compare_hint_shown", v).apply()
        var onboardingSeen: Boolean
            get() = runCatching { sp.getBoolean("onboarding_seen", false) }.getOrDefault(false)
            set(v) = sp.edit().putBoolean("onboarding_seen", v).apply()
        var cameraHintSeen: Boolean
            get() = runCatching { sp.getBoolean("camera_hint_seen", false) }.getOrDefault(false)
            set(v) = sp.edit().putBoolean("camera_hint_seen", v).apply()
        var nextFrame: Int
            get() = runCatching { sp.getInt("next_frame", 1) }.getOrDefault(1).coerceAtLeast(1)
            // commit(): a frame number must be durable before the next shot. With apply() a
            // killed/restarted process could hand out the same number again (v0.5.6 exports
            // contained three different shots all named FC_Pro400H_31).
            set(v) { sp.edit().putInt("next_frame", v).commit() }
        // Save State (opt-in): when on, session choices (film via lastFilm, EV, lens, zoom)
        // are persisted continuously and restored on next launch. Always persisted itself.
        var saveState: Boolean
            get() = runCatching { sp.getBoolean("save_state", true) }.getOrDefault(true)
            set(v) = sp.edit().putBoolean("save_state", v).apply()
        var shutterVolumeKey: String
            // Volume up is the shutter by default, like the iPhone camera; users who
            // explicitly picked Off keep that persisted choice.
            get() = runCatching { sp.getString("shutter_volume_key", "VOLUME_UP") }.getOrNull() ?: "VOLUME_UP"
            set(v) = sp.edit().putString("shutter_volume_key", v).apply()
        var sessionEv: Float
            get() = runCatching { sp.getFloat("session_ev", 0f) }.getOrDefault(0f)
            set(v) = sp.edit().putFloat("session_ev", if (v.isFinite()) v else 0f).apply()
        var sessionLens: String
            get() = runCatching { sp.getString("session_lens", "MAIN") }.getOrNull() ?: "MAIN"
            set(v) = sp.edit().putString("session_lens", v).apply()
        var sessionZoom: Float
            get() = runCatching { sp.getFloat("session_zoom", 1f) }.getOrDefault(1f)
            set(v) = sp.edit().putFloat("session_zoom", if (v.isFinite()) v else 1f).apply()
    }

    @Synchronized
    fun init(context: Context) {
        if (!::prefsCached.isInitialized) prefsCached = PrefsImpl(prefs(context))
    }

    var gamut: Int
        get() = prefsCached.gamut
        set(v) { prefsCached.gamut = v }
    var engineMode: com.filmcamera.engine.EngineMode
        get() = prefsCached.engineMode
        set(v) { prefsCached.engineMode = v }
    var drMode: Int
        get() = prefsCached.drMode
        set(v) { prefsCached.drMode = v }
    var haptics: Boolean
        get() = prefsCached.haptics
        set(v) { prefsCached.haptics = v }
    var exportDng: Boolean
        get() = prefsCached.exportDng
        set(v) { prefsCached.exportDng = v }
    var exportDebugBundle: Boolean
        get() = prefsCached.exportDebugBundle
        set(v) { prefsCached.exportDebugBundle = v }
    var hdrBracket: Boolean
        get() = prefsCached.hdrBracket
        set(v) { prefsCached.hdrBracket = v }
    var grid: String
        get() = prefsCached.grid
        set(v) { prefsCached.grid = v }

    var lastFilmId: String
        get() = prefsCached.lastFilm
        set(v) { prefsCached.lastFilm = v }
    var compareHintShown: Boolean
        get() = prefsCached.compareHintShown
        set(v) { prefsCached.compareHintShown = v }
    var onboardingSeen: Boolean
        get() = prefsCached.onboardingSeen
        set(v) { prefsCached.onboardingSeen = v }
    var cameraHintSeen: Boolean
        get() = prefsCached.cameraHintSeen
        set(v) { prefsCached.cameraHintSeen = v }

    var saveState: Boolean
        get() = prefsCached.saveState
        set(v) { prefsCached.saveState = v }
    var shutterVolumeKey: String
        get() = prefsCached.shutterVolumeKey
        set(v) { prefsCached.shutterVolumeKey = v }
    var sessionEv: Float
        get() = prefsCached.sessionEv
        set(v) { prefsCached.sessionEv = v }
    var sessionLens: String
        get() = prefsCached.sessionLens
        set(v) { prefsCached.sessionLens = v }
    var sessionZoom: Float
        get() = prefsCached.sessionZoom
        set(v) { prefsCached.sessionZoom = v }

    /** Reset saved session choices (called when Save State is switched off). */
    fun clearSessionState() {
        sessionEv = 0f
        sessionLens = "MAIN"
        sessionZoom = 1f
        lastFilmId = "kodak_portra_400"
    }

    @Synchronized
    fun nextFrame(context: Context): Int {
        init(context)
        val f = prefsCached.nextFrame
        prefsCached.nextFrame = f + 1
        return f
    }

    /** Write back the next free frame after DngCapture advanced past an occupied file,
     *  so the counter never lags the actual files (which caused JPEG name collisions). */
    @Synchronized
    fun setNextFrame(context: Context, value: Int) {
        init(context)
        prefsCached.nextFrame = value.coerceAtLeast(1)
    }

    /**
     * mediaStore uri string -> kept DNG path (enables Viewer re-develop, spec §11.4 S4).
     *
     * Backed by a plain JSON file in app storage rather than a SharedPreferences
     * entry: the develop worker writes the mapping from its WorkManager execution
     * context, and SharedPreferences caches its whole XML in memory per process, so a
     * new entry could stay invisible to the Viewer until the app was restarted (new
     * photo "not keeping RAW" until reopen). Reading a file that is replaced
     * atomically via rename is always fresh, whichever context/process wrote it.
     * The legacy "dng_map" SharedPreferences entry is still read as a fallback for
     * photos developed before this change.
     */
    private const val DNG_INDEX_FILE = "dng_index.json"
    private const val LEGACY_DNG_MAP_KEY = "dng_map"

    private fun dngIndexFile(context: Context): File =
        File(context.applicationContext.filesDir, DNG_INDEX_FILE)

    private fun readDngIndex(context: Context): JSONObject {
        val f = dngIndexFile(context)
        val fromFile = runCatching {
            if (f.exists() && f.length() > 0) JSONObject(f.readText()) else null
        }.getOrNull()
        if (fromFile != null) return fromFile
        // Legacy map from builds that stored the index in SharedPreferences.
        return runCatching {
            JSONObject(prefs(context).getString(LEGACY_DNG_MAP_KEY, "{}") ?: "{}")
        }.getOrNull() ?: JSONObject()
    }

    private fun writeDngIndex(context: Context, map: JSONObject) {
        val f = dngIndexFile(context)
        val tmp = File(f.parentFile, "$DNG_INDEX_FILE.tmp")
        tmp.writeText(map.toString())
        if (!tmp.renameTo(f)) {
            // renameTo does not replace an existing target on every filesystem.
            f.writeText(map.toString())
            tmp.delete()
        }
    }

    @Synchronized
    fun putDngForUri(context: Context, uri: String, dngPath: String) {
        val map = readDngIndex(context)
        map.put(uri, dngPath)
        writeDngIndex(context, map)
    }

    @Synchronized
    fun dngForUri(context: Context, uri: String): String? {
        val map = readDngIndex(context)
        return map.optString(uri).takeIf { it.isNotEmpty() }
    }

    /** Forget a uri's DNG mapping (photo deleted) so the map cannot grow without bound. */
    @Synchronized
    fun removeDngForUri(context: Context, uri: String) {
        val map = readDngIndex(context)
        if (!map.has(uri)) return
        map.remove(uri)
        writeDngIndex(context, map)
    }

    /** A failed develop job, persisted so Roll can offer Retry after the worker dies. */
    data class FailedJob(
        val jobKey: String,
        val dngPath: String,
        val filmProfileId: String,
        val frame: Int,
        val error: String,
        val gamut: Int,
        val keepDng: Boolean,
        val appliedBiasEv: Float,
        val exportDng: Boolean,
        val exportDebugBundle: Boolean = false,
        val filmEv: Float,
        val rotationCw: Int,
        val isRedevelop: Boolean,
        val sceneEv: Float,
        val halationScale: Float,
        val grainScale: Float,
        val bloomScale: Float,
        val caScale: Float,
        // Wave 1-3 re-develop tweaks (defaults = stock behaviour for legacy records):
        val printExposureCompensationEv: Float = 0f,
        val autoPrintExposure: Boolean = true,
        val scatterScale: Float = 1f,
        val halationSize: Float = 1f,
        val boostScale: Float = 1f,
        val grainSize: Float = 1f,
        val dirAmount: Float = 1f,
        val dirSpread: Float = 1f,
        val unsharpScale: Float = 1f,
        val claritySteps: Float = 0f,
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
        val starFilterType: Int = DEFAULT_STAR_FILTER_TYPE,
        val paperProfileId: String = "",
        /** MediaStore photo to overwrite in place (blank = legacy/new photo). */
        val targetUri: String = "",
        val png16: Boolean = false,
        /** Dual-engine mode name (beta.61; legacy records default SPEKTRAFILM). */
        val engineMode: String = "SPEKTRAFILM",
        /** Spektrafilm parity overrides ("path=value" diff lines; "" = reference defaults). */
        val spektraOverrides: String = "",
    )

    /** Saved re-develop sheet state for one photo (so re-opening shows what produced it). */
    data class RedevelopState(
        val filmProfileId: String = "",
        val ev: Float = 0f,
        val gamut: Int = 0,
        val rotationIndex: Int = 0,
        val paperProfileId: String = "",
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
        val claritySteps: Float = 0f,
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
        val starFilterType: Int = DEFAULT_STAR_FILTER_TYPE,
        /** Dual-engine mode name the photo was developed in (beta.61; legacy = SPEKTRAFILM). */
        val engineMode: String = "SPEKTRAFILM",
        /** Fuji DR mode chosen for this photo (beta.82 T2): 0/200/400/-1 auto. */
        val drMode: Int = 0,
        /** Spektrafilm parity overrides ("path=value" diff lines; "" = reference defaults). */
        val spektraOverrides: String = "",
    )

    private const val REDEVELOP_STATE_PREFIX = "redevelop_state:"
    private const val COPIED_LOOK_KEY = "copied_look"

    private fun encodeRedevelopState(s: RedevelopState): JSONObject = JSONObject().apply {
        put("filmProfileId", s.filmProfileId)
        put("ev", s.ev.toDouble()); put("gamut", s.gamut); put("rotationIndex", s.rotationIndex)
        put("paperProfileId", s.paperProfileId)
        put("halationScale", s.halationScale.toDouble()); put("grainScale", s.grainScale.toDouble())
        put("bloomScale", s.bloomScale.toDouble()); put("caScale", s.caScale.toDouble())
        put("printExposureCompensationEv", s.printExposureCompensationEv.toDouble())
        put("autoPrintExposure", s.autoPrintExposure)
        put("scatterScale", s.scatterScale.toDouble()); put("halationSize", s.halationSize.toDouble())
        put("boostScale", s.boostScale.toDouble()); put("grainSize", s.grainSize.toDouble())
        put("dirAmount", s.dirAmount.toDouble()); put("dirSpread", s.dirSpread.toDouble())
        put("unsharpScale", s.unsharpScale.toDouble()); put("bwCorrection", s.bwCorrection)
        put("printGamma", s.printGamma.toDouble()); put("printGammaR", s.printGammaR.toDouble())
        put("printGammaG", s.printGammaG.toDouble()); put("printGammaB", s.printGammaB.toDouble())
        put("lensBlurUm", s.lensBlurUm.toDouble()); put("scannerBlurUm", s.scannerBlurUm.toDouble())
        put("viewGlare", s.viewGlare.toDouble()); put("preflashExposure", s.preflashExposure.toDouble())
        put("preflashM", s.preflashM.toDouble()); put("preflashY", s.preflashY.toDouble())
        put("filtrationM", s.filtrationM.toDouble()); put("filtrationY", s.filtrationY.toDouble())
        put("diffusionStrength", s.diffusionStrength.toDouble()); put("diffusionFamily", s.diffusionFamily)
        put("diffusionSize", s.diffusionSize.toDouble()); put("diffusionWarmth", s.diffusionWarmth.toDouble())
        put("starFilterType", s.starFilterType.coerceIn(0, 3))
        put("engineMode", s.engineMode)
        put("drMode", s.drMode)
        put("claritySteps", s.claritySteps.toDouble())
        put("spektraOverrides", s.spektraOverrides)
    }

    private fun decodeRedevelopState(o: JSONObject): RedevelopState = RedevelopState(
        filmProfileId = o.optString("filmProfileId", ""),
        ev = o.optDouble("ev", 0.0).toFloat(),
        gamut = o.optInt("gamut", 0).coerceIn(0, 1),
        rotationIndex = o.optInt("rotationIndex", 0).coerceIn(0, 4),
        paperProfileId = o.optString("paperProfileId", ""),
        halationScale = o.optDouble("halationScale", 1.0).toFloat(),
        grainScale = o.optDouble("grainScale", 0.5).toFloat(),
        bloomScale = o.optDouble("bloomScale", 0.0).toFloat(),
        caScale = o.optDouble("caScale", 0.0).toFloat(),
        printExposureCompensationEv = o.optDouble("printExposureCompensationEv", 0.0).toFloat(),
        autoPrintExposure = o.optBoolean("autoPrintExposure", true),
        scatterScale = o.optDouble("scatterScale", 1.0).toFloat(),
        halationSize = o.optDouble("halationSize", 1.0).toFloat(),
        boostScale = o.optDouble("boostScale", 1.0).toFloat(),
        grainSize = o.optDouble("grainSize", 1.0).toFloat(),
        dirAmount = o.optDouble("dirAmount", 1.0).toFloat(),
        dirSpread = o.optDouble("dirSpread", 1.0).toFloat(),
        unsharpScale = o.optDouble("unsharpScale", 1.0).toFloat(),
        bwCorrection = o.optBoolean("bwCorrection", true),
        printGamma = o.optDouble("printGamma", 1.0).toFloat(),
        printGammaR = o.optDouble("printGammaR", 1.0).toFloat(),
        printGammaG = o.optDouble("printGammaG", 1.0).toFloat(),
        printGammaB = o.optDouble("printGammaB", 1.0).toFloat(),
        lensBlurUm = o.optDouble("lensBlurUm", 0.0).toFloat(),
        scannerBlurUm = o.optDouble("scannerBlurUm", 6.0).toFloat(),
        viewGlare = o.optDouble("viewGlare", DEFAULT_VIEW_GLARE.toDouble()).toFloat(),
        preflashExposure = o.optDouble("preflashExposure", 0.0).toFloat(),
        preflashM = o.optDouble("preflashM", 0.0).toFloat(),
        preflashY = o.optDouble("preflashY", 0.0).toFloat(),
        filtrationM = o.optDouble("filtrationM", 0.0).toFloat(),
        filtrationY = o.optDouble("filtrationY", 0.0).toFloat(),
        diffusionStrength = o.optDouble("diffusionStrength", 0.0).toFloat(),
        diffusionFamily = o.optInt("diffusionFamily", 0),
        diffusionSize = o.optDouble("diffusionSize", 1.0).toFloat(),
        diffusionWarmth = o.optDouble("diffusionWarmth", 0.0).toFloat(),
        // Legacy saved states predate the star filter: default to the new
        // automatic look (8-point) unless an explicit choice was saved.
        starFilterType = o.optInt("starFilterType", DEFAULT_STAR_FILTER_TYPE).coerceIn(0, 3),
        engineMode = o.optString("engineMode", "SPEKTRAFILM"),
        drMode = o.optInt("drMode", 0),
        claritySteps = if (o.has("claritySteps")) o.optDouble("claritySteps", 0.0).toFloat()
            else (o.optDouble("unsharpScale", 1.0).toFloat() - 1f) * 5f,
        spektraOverrides = o.optString("spektraOverrides", ""),
    )

    @Synchronized
    fun saveRedevelopState(context: Context, photoUri: String, s: RedevelopState) {
        prefs(context).edit().putString(REDEVELOP_STATE_PREFIX + photoUri, encodeRedevelopState(s).toString()).commit()
    }

    @Synchronized
    fun redevelopState(context: Context, photoUri: String): RedevelopState? {
        val raw = runCatching { prefs(context).getString(REDEVELOP_STATE_PREFIX + photoUri, null) }.getOrNull()
            ?: return null
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return decodeRedevelopState(o)
    }

    /** One-slot "Copy look" clipboard, persisted across app restarts. */
    @Synchronized
    fun saveCopiedLook(context: Context, s: RedevelopState) {
        prefs(context).edit().putString(COPIED_LOOK_KEY, encodeRedevelopState(s).toString()).commit()
    }

    @Synchronized
    fun copiedLook(context: Context): RedevelopState? {
        val raw = runCatching { prefs(context).getString(COPIED_LOOK_KEY, null) }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return null
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val state = decodeRedevelopState(o)
        return state.takeIf { it.filmProfileId.isNotBlank() }
    }

    @Synchronized
    fun removeRedevelopState(context: Context, photoUri: String) {
        prefs(context).edit().remove(REDEVELOP_STATE_PREFIX + photoUri).apply()
    }

    private const val FAILED_KEY = "failed_jobs"

    @Synchronized
    fun failedJobs(context: Context): List<FailedJob> {
        val sp = prefs(context)
        val arr = runCatching { org.json.JSONArray(sp.getString(FAILED_KEY, "[]") ?: "[]") }.getOrNull() ?: return emptyList()
        val out = mutableListOf<FailedJob>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out += FailedJob(
                jobKey = o.optString("jobKey"),
                dngPath = o.optString("dngPath"),
                filmProfileId = o.optString("filmProfileId"),
                frame = o.optInt("frame", 1),
                error = o.optString("error", "failed"),
                gamut = o.optInt("gamut", 0),
                keepDng = o.optBoolean("keepDng", true),
                appliedBiasEv = o.optDouble("appliedBiasEv", Exposure.AE_BIAS_EV.toDouble()).toFloat(),
                exportDng = o.optBoolean("exportDng", false),
                exportDebugBundle = o.optBoolean("exportDebugBundle", false),
                filmEv = o.optDouble("filmEv", 0.0).toFloat(),
                rotationCw = o.optInt("rotationCw", -1),
                isRedevelop = o.optBoolean("isRedevelop", false),
                sceneEv = o.optDouble("sceneEv", 0.0).toFloat(),
                halationScale = o.optDouble("halationScale", 1.0).toFloat(),
                grainScale = o.optDouble("grainScale", 0.5).toFloat(),
                bloomScale = o.optDouble("bloomScale", 0.0).toFloat(),
                caScale = o.optDouble("caScale", 0.0).toFloat(),
                printExposureCompensationEv = o.optDouble("printExposureCompensationEv", 0.0).toFloat(),
                autoPrintExposure = o.optBoolean("autoPrintExposure", true),
                scatterScale = o.optDouble("scatterScale", 1.0).toFloat(),
                halationSize = o.optDouble("halationSize", 1.0).toFloat(),
                boostScale = o.optDouble("boostScale", 1.0).toFloat(),
                grainSize = o.optDouble("grainSize", 1.0).toFloat(),
                dirAmount = o.optDouble("dirAmount", 1.0).toFloat(),
                dirSpread = o.optDouble("dirSpread", 1.0).toFloat(),
                unsharpScale = o.optDouble("unsharpScale", 1.0).toFloat(),
                claritySteps = if (o.has("claritySteps")) o.optDouble("claritySteps", 0.0).toFloat() else (o.optDouble("unsharpScale", 1.0).toFloat() - 1f) * 5f,
                bwCorrection = o.optBoolean("bwCorrection", true),
                printGamma = o.optDouble("printGamma", 1.0).toFloat(),
                printGammaR = o.optDouble("printGammaR", 1.0).toFloat(),
                printGammaG = o.optDouble("printGammaG", 1.0).toFloat(),
                printGammaB = o.optDouble("printGammaB", 1.0).toFloat(),
                lensBlurUm = o.optDouble("lensBlurUm", 0.0).toFloat(),
                scannerBlurUm = o.optDouble("scannerBlurUm", 6.0).toFloat(),
                viewGlare = o.optDouble("viewGlare", DEFAULT_VIEW_GLARE.toDouble()).toFloat(),
                preflashExposure = o.optDouble("preflashExposure", 0.0).toFloat(),
                preflashM = o.optDouble("preflashM", 0.0).toFloat(),
                preflashY = o.optDouble("preflashY", 0.0).toFloat(),
                filtrationM = o.optDouble("filtrationM", 0.0).toFloat(),
                filtrationY = o.optDouble("filtrationY", 0.0).toFloat(),
                diffusionStrength = o.optDouble("diffusionStrength", 0.0).toFloat(),
                diffusionFamily = o.optInt("diffusionFamily", 0),
                diffusionSize = o.optDouble("diffusionSize", 1.0).toFloat(),
                diffusionWarmth = o.optDouble("diffusionWarmth", 0.0).toFloat(),
                starFilterType = o.optInt("starFilterType", DEFAULT_STAR_FILTER_TYPE).coerceIn(0, 3),
                paperProfileId = o.optString("paperProfileId", ""),
                targetUri = o.optString("targetUri", ""),
                png16 = o.optBoolean("png16", false),
                engineMode = o.optString("engineMode", "SPEKTRAFILM"),
                spektraOverrides = o.optString("spektraOverrides", ""),
            )
        }
        return out.filter { it.dngPath.isNotEmpty() && it.filmProfileId.isNotEmpty() }
    }

    @Synchronized
    fun addFailedJob(context: Context, job: FailedJob) {
        val sp = prefs(context)
        val arr = runCatching { org.json.JSONArray(sp.getString(FAILED_KEY, "[]") ?: "[]") }.getOrDefault(org.json.JSONArray())
        val kept = org.json.JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("jobKey") != job.jobKey) kept.put(o)
        }
        kept.put(
            JSONObject().apply {
                put("jobKey", job.jobKey); put("dngPath", job.dngPath); put("filmProfileId", job.filmProfileId)
                put("frame", job.frame); put("error", job.error); put("gamut", job.gamut)
                put("keepDng", job.keepDng); put("appliedBiasEv", job.appliedBiasEv.toDouble())
                put("exportDng", job.exportDng); put("filmEv", job.filmEv.toDouble())
                put("exportDebugBundle", job.exportDebugBundle)
                put("rotationCw", job.rotationCw); put("isRedevelop", job.isRedevelop)
                put("sceneEv", job.sceneEv.toDouble()); put("halationScale", job.halationScale.toDouble())
                put("grainScale", job.grainScale.toDouble()); put("bloomScale", job.bloomScale.toDouble())
                put("caScale", job.caScale.toDouble())
                put("printExposureCompensationEv", job.printExposureCompensationEv.toDouble())
                put("autoPrintExposure", job.autoPrintExposure)
                put("scatterScale", job.scatterScale.toDouble()); put("halationSize", job.halationSize.toDouble())
                put("boostScale", job.boostScale.toDouble()); put("grainSize", job.grainSize.toFloat().toDouble())
                put("dirAmount", job.dirAmount.toDouble()); put("dirSpread", job.dirSpread.toDouble())
                put("unsharpScale", job.unsharpScale.toDouble()); put("claritySteps", job.claritySteps.toDouble()); put("bwCorrection", job.bwCorrection)
                put("printGamma", job.printGamma.toDouble()); put("printGammaR", job.printGammaR.toDouble())
                put("printGammaG", job.printGammaG.toDouble()); put("printGammaB", job.printGammaB.toDouble())
                put("lensBlurUm", job.lensBlurUm.toDouble()); put("scannerBlurUm", job.scannerBlurUm.toDouble())
                put("viewGlare", job.viewGlare.toDouble()); put("preflashExposure", job.preflashExposure.toDouble())
                put("preflashM", job.preflashM.toDouble()); put("preflashY", job.preflashY.toDouble())
                put("filtrationM", job.filtrationM.toDouble()); put("filtrationY", job.filtrationY.toDouble())
                put("diffusionStrength", job.diffusionStrength.toDouble()); put("diffusionFamily", job.diffusionFamily)
                put("diffusionSize", job.diffusionSize.toDouble()); put("diffusionWarmth", job.diffusionWarmth.toDouble())
                put("starFilterType", job.starFilterType.coerceIn(0, 3))
                put("paperProfileId", job.paperProfileId)
                put("targetUri", job.targetUri); put("png16", job.png16); put("engineMode", job.engineMode)
                put("spektraOverrides", job.spektraOverrides)
            }
        )
        sp.edit().putString(FAILED_KEY, kept.toString()).commit()
    }

    @Synchronized
    fun removeFailedJob(context: Context, jobKey: String) {
        val sp = prefs(context)
        val arr = runCatching { org.json.JSONArray(sp.getString(FAILED_KEY, "[]") ?: "[]") }.getOrNull() ?: return
        val kept = org.json.JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("jobKey") != jobKey) kept.put(o)
        }
        sp.edit().putString(FAILED_KEY, kept.toString()).commit()
    }
}
