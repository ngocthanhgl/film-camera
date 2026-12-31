package com.filmcamera.ui.viewer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.filmcamera.R
import com.filmcamera.data.Prefs
import com.filmcamera.domain.DigitalSimDefaults
import com.filmcamera.domain.Film
import com.filmcamera.domain.SpektraDevelop
import com.filmcamera.engine.DEFAULT_VIEW_GLARE
import com.filmcamera.engine.EngineMode
import com.filmcamera.engine.STAR_FILTER_OFF
import com.filmcamera.ui.rememberReduceMotionFromSettings

// ---------------------------------------------------------------------------
// Slider wrappers around AppleSlider (the one slider used in the sheet)
// ---------------------------------------------------------------------------

@Composable
internal fun RedevelopRangeSlider(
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

@Composable
internal fun RedevelopScaleSlider(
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

@Composable
internal fun RedevelopEvSlider(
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

/** Fixed-control slider row for the Digital-mode cards (label, value/reset, slider, optional ticks). */
@Composable
internal fun LegacySliderRow(
    label: String,
    value: Float,
    valueText: String,
    defaultValue: Float,
    defaultText: String,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    accent: Color,
    accentText: Color,
    reduceMotion: Boolean,
    description: String,
    showDivider: Boolean = true,
    bipolar: Boolean = false,
    ticks: List<String>? = null,
    onChange: (Float) -> Unit,
) {
    val changed = kotlin.math.abs(value - defaultValue) > 1e-4f
    SheetSliderBlock(
        label = label,
        valueText = valueText,
        changed = changed,
        accentText = accentText,
        defaultText = defaultText,
        onReset = { onChange(defaultValue) },
        showDivider = showDivider,
        ticks = ticks,
        slider = {
            AppleSlider(
                value = value,
                valueRange = range,
                onValue = onChange,
                accent = accent,
                hapticsOn = Prefs.haptics,
                description = description,
                steps = steps,
                bipolar = bipolar,
                reduceMotion = reduceMotion,
            )
        },
    )
}

// ---------------------------------------------------------------------------
// Spektrafilm parity data (manifest-driven, unchanged from v1.3.50)
// ---------------------------------------------------------------------------

internal data class SpektraSpecUi(
    val path: String,
    val section: String,
    val group: String,
    val label: String,
    val tooltip: String,
    val tier: String,
    val kind: String,
    val min: Double?,
    val max: Double?,
    val step: Double?,
    val decimals: Int?,
    val enum: List<String>,
    val components: List<String>,
    val negativeOnly: Boolean,
)

/** Display-only label cleanup: units, acronyms and a few readable words.
 *  Never changes the parameter path or stored value. */
internal fun humanizeSpektraLabel(raw: String): String {
    var s = raw.trim().replaceFirstChar { if (it.isLowerCase()) it.uppercaseChar() else it }
    s = s.replace(" um2", " µm²")
    s = s.replace(" um", " µm")
    s = s.replace(" rgb", " RGB")
    s = s.replace(" ev", " EV")
    s = s.replace("hanatos2025", "Hanatos 2025")
    return s
}

/** Display-only enum label humanizer (raw enum strings are still what we save/send). */
internal val spektraEnumDisplay: Map<String, String> = mapOf(
    "sRGB" to "sRGB",
    "center_weighted" to "Center weighted",
    "multi_zone" to "Multi-zone",
    "highlight_weighted" to "Highlight weighted",
    "glimmerglass" to "Glimmerglass",
    "black_pro_mist" to "Black Pro-Mist",
    "pro_mist" to "Pro-Mist",
    "cinebloom" to "CineBloom",
    "oklch" to "OKLCH",
    "aces_rgc" to "ACES RGC",
    "oklrab" to "OKLrAB",
    "jzazbz" to "Jzazbz",
    "cam16ucs" to "CAM16-UCS",
    "hanatos2025" to "Hanatos 2025",
    "mallett2019" to "Mallett 2019",
    "xy" to "xy",
)

internal fun humanizeSpektraEnum(raw: String): String =
    spektraEnumDisplay[raw] ?: raw.replace('_', ' ')
        .replaceFirstChar { if (it.isLowerCase()) it.uppercaseChar() else it }

internal fun loadSpektraManifestSpecs(context: android.content.Context): List<SpektraSpecUi> = runCatching {
    val txt = context.assets.open("spektra/develop_manifest.json").bufferedReader().use { it.readText() }
    val arr = org.json.JSONObject(txt).getJSONArray("parameters")
    buildList {
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            fun dOrNull(k: String): Double? = if (o.isNull(k)) null else o.optDouble(k).takeIf { it.isFinite() }
            fun listStr(k: String): List<String> {
                val a = o.optJSONArray(k) ?: return emptyList()
                return List(a.length()) { a.optString(it) }
            }
            add(
                SpektraSpecUi(
                    path = o.optString("path"),
                    section = o.optString("section"),
                    group = o.optString("group").replaceFirstChar { if (it.isLowerCase()) it.uppercaseChar() else it },
                    label = humanizeSpektraLabel(o.optString("label")),
                    tooltip = o.optString("tooltip"),
                    tier = o.optString("tier", "basic"),
                    kind = o.optString("kind"),
                    min = dOrNull("min"),
                    max = dOrNull("max"),
                    step = dOrNull("step"),
                    decimals = if (o.isNull("decimals")) null else o.optInt("decimals"),
                    enum = listStr("enum"),
                    components = listStr("components"),
                    negativeOnly = o.optBoolean("negativeOnly"),
                ),
            )
        }
    }
}.getOrDefault(emptyList())

/** Load (and cache) a pack's reference defaults.kv; empty when the pack is absent. */
internal fun loadSpektraPackDefaults(
    context: android.content.Context,
    film: Film,
    paperPid: String,
    cache: MutableMap<String, Map<String, String>>,
): Map<String, String> {
    val packId = if (paperPid.isBlank() || paperPid == film.paperProfileId) film.profileId
        else "${film.profileId}__$paperPid"
    return cache.getOrPut(packId) {
        runCatching {
            context.assets.open("packs/$packId/defaults.kv").bufferedReader().use { it.readText() }
        }.map { SpektraDevelop.parseKv(it) }.getOrDefault(emptyMap())
    }
}

/** Stock defaults for a film in the given engine mode (Reset all / sheet compare). */
internal fun stockRedevelopState(
    film: Film,
    mode: EngineMode,
    gamut: Int,
    drMode: Int,
): Prefs.RedevelopState {
    val base = Prefs.RedevelopState(
        filmProfileId = film.profileId,
        gamut = gamut.coerceIn(0, 1),
        rotationIndex = 0,
        paperProfileId = film.paperOptions().firstOrNull() ?: film.paperProfileId ?: "",
        starFilterType = STAR_FILTER_OFF,
        engineMode = mode.name,
        drMode = drMode,
    )
    return if (mode == EngineMode.DIGITAL_SIM) {
        val d = DigitalSimDefaults.forFilm(film)
        base.copy(
            halationScale = film.digitalHalationScaleEff,
            grainScale = d.grainScale,
            grainSize = d.grainSize,
            autoPrintExposure = false,
            scannerBlurUm = 0f,
            viewGlare = 0f,
        )
    } else {
        base.copy(
            halationScale = film.halationScaleDefault,
            grainScale = film.grainScaleDefault,
            grainSize = film.grainSizeDefault,
            scatterScale = film.scatterScaleDefault,
            printGamma = film.printGammaDefault,
            printGammaR = film.printGammaRDefault,
            printGammaG = film.printGammaGDefault,
            printGammaB = film.printGammaBDefault,
        )
    }
}

/** Translate a pre-parity saved sheet state into reference parameter values. */
internal fun applyLegacySavedToSpektra(values: MutableMap<String, String>, s: Prefs.RedevelopState) {
    fun num(k: String): Double? = values[k]?.toDoubleOrNull()
    fun set(k: String, v: Double) {
        if (values.containsKey(k)) values[k] = SpektraDevelop.formatNumber(v)
    }
    fun mul(k: String, f: Double) {
        num(k)?.let { set(k, it * f) }
    }
    set("camera.exposure_compensation_ev", s.ev.toDouble())
    mul("film_render.halation.halation_amount", s.halationScale.toDouble())
    num("film_render.halation.scatter_amount")?.let {
        set("film_render.halation.scatter_amount", minOf(1.0, it * s.scatterScale.toDouble()))
    }
    mul("film_render.halation.scatter_spatial_scale", s.halationSize.toDouble())
    mul("film_render.halation.halation_spatial_scale", s.halationSize.toDouble())
    num("film_render.halation.boost_ev")?.let { cur ->
        if (s.boostScale != 1.0f) {
            set("film_render.halation.boost_ev", Math.log(1.0 + (Math.pow(2.0, cur) - 1.0) * s.boostScale.toDouble()) / Math.log(2.0))
        }
    }
    mul("film_render.grain.particle_area_um2", s.grainScale.toDouble() * s.grainSize.toDouble() * s.grainSize.toDouble())
    set("film_render.dir_couplers.amount", s.dirAmount.toDouble())
    mul("film_render.dir_couplers.diffusion_size_um", s.dirSpread.toDouble())
    mul("film_render.dir_couplers.diffusion_tail_um", s.dirSpread.toDouble())
    set("camera.lens_blur_um", s.lensBlurUm.toDouble())
    set("enlarger.y_filter_shift", s.filtrationY.toDouble())
    set("enlarger.m_filter_shift", s.filtrationM.toDouble())
    set("enlarger.preflash_exposure", s.preflashExposure.toDouble())
    set("enlarger.preflash_m_filter_shift", s.preflashM.toDouble())
    set("enlarger.preflash_y_filter_shift", s.preflashY.toDouble())
    values["scanner.unsharp_mask"]?.let { cur ->
        val parts = SpektraDevelop.splitComponents(cur)
        if (parts.size >= 2) {
            val amt = parts[1].toDoubleOrNull() ?: return@let
            values["scanner.unsharp_mask"] = parts[0] + "," + SpektraDevelop.formatNumber(amt * s.unsharpScale.toDouble())
        }
    }
    if (s.printGamma != 1.0f || s.printGammaR != 1.0f || s.printGammaG != 1.0f || s.printGammaB != 1.0f) {
        values["print_render.density_curves_morph.active"] = "1"
        set("print_render.density_curves_morph.gamma_factor", s.printGamma.toDouble())
        set("print_render.density_curves_morph.gamma_factor_red", s.printGammaR.toDouble())
        set("print_render.density_curves_morph.gamma_factor_green", s.printGammaG.toDouble())
        set("print_render.density_curves_morph.gamma_factor_blue", s.printGammaB.toDouble())
    }
}

/** Shared range/step/formatting model for the manifest-driven numeric controls. */
internal class SpektraNumericModel(
    valueText: String,
    defaultText: String?,
    private val minValue: Double?,
    private val maxValue: Double?,
    stepValue: Double?,
    val isInt: Boolean,
) {
    val step: Double = (stepValue ?: if (isInt) 1.0 else 0.05).takeIf { it > 0.0 } ?: if (isInt) 1.0 else 0.05
    val def: Double = defaultText?.toDoubleOrNull() ?: valueText.toDoubleOrNull() ?: 0.0
    val cur: Double = valueText.toDoubleOrNull() ?: def
    val low: Double
    val high: Double

    init {
        var lo = minValue ?: if (def >= 0.0) 0.0 else def - maxOf(kotlin.math.abs(def), step * 10.0)
        var hi = maxValue ?: maxOf(def + step * 50.0, if (def > 0.0) def * 3.0 else step * 100.0, lo + step * 10.0)
        if (hi <= lo) hi = lo + step * 10.0
        lo = minOf(lo, cur)
        hi = maxOf(hi, cur)
        low = lo
        high = hi
    }

    fun format(v: Double): String {
        val snapped = kotlin.math.round(v / step) * step
        val clamped = when {
            minValue != null && snapped < minValue -> minValue
            maxValue != null && snapped > maxValue -> maxValue
            else -> snapped
        }
        return if (isInt) kotlin.math.round(clamped).toLong().toString() else SpektraDevelop.formatNumber(clamped)
    }

    val intervals: Int get() = ((high - low) / step).toInt()
}

// ---------------------------------------------------------------------------
// Guide content builders
// ---------------------------------------------------------------------------

private fun formatRawNumber(raw: String, isInt: Boolean): String {
    val d = raw.toDoubleOrNull() ?: return raw
    return if (isInt || d == kotlin.math.floor(d)) kotlin.math.round(d).toLong().toString() else raw
}

internal fun spektraDisplayValue(spec: SpektraSpecUi, raw: String?): String {
    if (raw == null) return "—"
    val suffix = ControlHelp.unitFor(spec.path)?.let { ControlHelp.suffixFor(it) } ?: ""
    return when (spec.kind) {
        "bool" -> if (SpektraDevelop.isBoolTrue(raw)) "On" else "Off"
        "enum" -> humanizeSpektraEnum(raw.ifBlank { spec.enum.firstOrNull().orEmpty() })
        "floatvec", "intvec" -> SpektraDevelop.splitComponents(raw)
            .joinToString(", ") { formatRawNumber(it, spec.kind == "intvec") } + suffix
        else -> formatRawNumber(raw, spec.kind == "int") + suffix
    }
}

internal fun spektraGuideEntries(
    specs: List<SpektraSpecUi>,
    values: Map<String, String>,
    defaults: Map<String, String>,
    sectionTitle: String,
): List<GuideEntry> = specs.map { spec ->
    val cur = values[spec.path] ?: defaults[spec.path]
    val def = defaults[spec.path]
    val defDisplay = spektraDisplayValue(spec, def)
    GuideEntry(
        label = spec.label,
        value = spektraDisplayValue(spec, cur),
        default = defDisplay,
        help = ControlHelp.helpFor(
            key = spec.path,
            tooltip = spec.tooltip,
            section = sectionTitle,
            group = spec.group,
            min = spec.min,
            max = spec.max,
            default = if (def != null) defDisplay else null,
        ),
    )
}

internal fun legacyGuideEntry(
    label: String,
    value: String,
    default: String,
    helpKey: String,
    section: String = "",
    group: String = "",
): GuideEntry = GuideEntry(
    label = label,
    value = value,
    default = default,
    help = ControlHelp.helpFor(helpKey, section = section.takeIf { it.isNotBlank() }, group = group.takeIf { it.isNotBlank() }, default = default),
)

// ---------------------------------------------------------------------------
// Manifest-driven Spektra controls (inset-grouped rows, sliders, menus)
// ---------------------------------------------------------------------------

/** Renders a flat list of specs, grouped by manifest group with headers only when useful. */
@Composable
private fun SpektraSpecList(
    specs: List<SpektraSpecUi>,
    values: Map<String, String>,
    defaults: Map<String, String>,
    accent: Color,
    accentText: Color,
    reduceMotion: Boolean,
    showGroupHeaders: Boolean,
    first: Boolean,
    headersAlreadyShown: Set<String>,
    onChange: (String, String) -> Unit,
) {
    val groups = LinkedHashMap<String, MutableList<SpektraSpecUi>>()
    for (spec in specs) groups.getOrPut(spec.group) { mutableListOf() }.add(spec)
    var firstGroup = first
    for ((groupName, groupSpecs) in groups) {
        val emitHeader = showGroupHeaders && groupName !in headersAlreadyShown
        if (emitHeader) SheetGroupHeader(groupName, first = firstGroup)
        for ((i, spec) in groupSpecs.withIndex()) {
            SpektraControl(
                spec = spec,
                value = values[spec.path] ?: defaults[spec.path] ?: "",
                defaultValue = defaults[spec.path],
                accent = accent,
                accentText = accentText,
                reduceMotion = reduceMotion,
                showDivider = !(firstGroup && i == 0),
                onChange = onChange,
            )
        }
        firstGroup = false
    }
}

/**
 * One Spektrafilm card: intro, basic controls up front, and advanced-tier controls
 * behind a "More options" disclosure. During search (autoExpandAdvanced) advanced
 * controls are shown immediately so hidden matches are visible.
 */
@Composable
internal fun SpektraCardControls(
    specs: List<SpektraSpecUi>,
    values: Map<String, String>,
    defaults: Map<String, String>,
    accent: Color,
    accentText: Color,
    reduceMotion: Boolean,
    autoExpandAdvanced: Boolean,
    intro: String? = null,
    footer: String? = null,
    onChange: (String, String) -> Unit,
) {
    if (intro != null) SheetIntro(intro)
    fun isBasic(spec: SpektraSpecUi): Boolean = spec.tier.isBlank() || spec.tier.equals("basic", ignoreCase = true)
    val basic = specs.filter(::isBasic)
    val advanced = specs.filterNot(::isBasic)
    val showHeaders = (basic + advanced).map { it.group }.distinct().size > 1
    val basicGroups = basic.map { it.group }.toSet()
    if (basic.isNotEmpty()) {
        SpektraSpecList(
            basic, values, defaults, accent, accentText, reduceMotion,
            showGroupHeaders = showHeaders, first = true, headersAlreadyShown = emptySet(), onChange = onChange,
        )
    }
    if (advanced.isNotEmpty()) {
        if (autoExpandAdvanced) {
            SpektraSpecList(
                advanced, values, defaults, accent, accentText, reduceMotion,
                showGroupHeaders = showHeaders, first = basic.isEmpty(), headersAlreadyShown = basicGroups, onChange = onChange,
            )
        } else {
            var moreOpen by remember { mutableStateOf(false) }
            SheetRow(
                label = stringResource(if (moreOpen) R.string.sheet_fewer_options else R.string.sheet_more_options),
                valueText = "",
                accentText = accentText,
                onClick = { moreOpen = !moreOpen },
                trailingChevron = true,
                chevronUp = moreOpen,
                showDivider = basic.isNotEmpty(),
            )
            if (moreOpen) {
                SpektraSpecList(
                    advanced, values, defaults, accent, accentText, reduceMotion,
                    showGroupHeaders = showHeaders, first = false, headersAlreadyShown = basicGroups, onChange = onChange,
                )
            }
        }
    }
    if (footer != null) SheetFooter(footer)
}

@Composable
internal fun SpektraControl(
    spec: SpektraSpecUi,
    value: String,
    defaultValue: String?,
    accent: Color,
    accentText: Color,
    reduceMotion: Boolean,
    showDivider: Boolean = true,
    onChange: (String, String) -> Unit,
) {
    val changed = defaultValue != null && value != defaultValue
    val unitSuffix = ControlHelp.unitFor(spec.path)?.let { ControlHelp.suffixFor(it) } ?: ""
    when (spec.kind) {
        "bool" -> {
            SheetToggleRow(
                label = spec.label,
                checked = SpektraDevelop.isBoolTrue(value),
                accent = accent,
                accentText = accentText,
                reduceMotion = reduceMotion,
                description = spec.label,
                changed = changed,
                showDivider = showDivider,
                onCheckedChange = { onChange(spec.path, if (it) "1" else "0") },
            )
        }
        "enum" -> {
            when {
                spec.enum.size > 2 -> {
                    var menuOpen by remember { mutableStateOf(false) }
                    val defDisplay = humanizeSpektraEnum(defaultValue ?: "")
                    val resetDesc = stringResource(R.string.sheet_reset_value, spec.label, defDisplay)
                    val items = spec.enum.map { option ->
                        IosMenuItem(
                            title = humanizeSpektraEnum(option),
                            checked = option == value,
                            onSelect = {
                                menuOpen = false
                                if (option != value) onChange(spec.path, option)
                            },
                        )
                    }
                    SheetMenu(
                        expanded = menuOpen,
                        onDismiss = { menuOpen = false },
                        items = items,
                        accent = accent,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        SheetRow(
                            label = spec.label,
                            valueText = humanizeSpektraEnum(value.ifBlank { spec.enum.first() }),
                            accentText = accentText,
                            changed = changed,
                            onClick = { menuOpen = true },
                            trailingChevron = true,
                            chevronUp = menuOpen,
                            showDivider = showDivider,
                            resetDescription = resetDesc,
                            onReset = if (changed && defaultValue != null) ({ onChange(spec.path, defaultValue) }) else null,
                        )
                    }
                }
                spec.enum.size <= 1 -> {
                    val defDisplay = humanizeSpektraEnum(defaultValue ?: "")
                    SheetRow(
                        label = spec.label,
                        valueText = humanizeSpektraEnum(value.ifBlank { spec.enum.firstOrNull().orEmpty() }),
                        accentText = accentText,
                        changed = changed,
                        showDivider = showDivider,
                        resetDescription = stringResource(R.string.sheet_reset_value, spec.label, defDisplay),
                        onReset = if (changed && defaultValue != null) ({ onChange(spec.path, defaultValue) }) else null,
                    )
                }
                else -> {
                    SheetSegmentedBlock(
                        label = spec.label,
                        options = spec.enum.map { humanizeSpektraEnum(it) },
                        selected = spec.enum.indexOf(value).coerceAtLeast(0),
                        accent = accent,
                        accentText = accentText,
                        reduceMotion = reduceMotion,
                        description = spec.label,
                        changed = changed,
                        showDivider = showDivider,
                        onSelect = { idx -> onChange(spec.path, spec.enum.getOrElse(idx) { value }) },
                    )
                }
            }
        }
        "floatvec", "intvec" -> {
            val parts = SpektraDevelop.splitComponents(value)
            val defParts = SpektraDevelop.splitComponents(defaultValue ?: value)
            val labels = if (spec.components.size == parts.size) spec.components
                else (0 until parts.size).map { "Component ${it + 1}" }
            for (i in parts.indices) {
                SpektraNumericBlock(
                    label = "${spec.label} · ${labels.getOrElse(i) { "" }}".trimEnd('·', ' '),
                    valueText = parts[i],
                    defaultText = defParts.getOrNull(i),
                    min = spec.min, max = spec.max, step = spec.step,
                    isInt = spec.kind == "intvec",
                    unitSuffix = unitSuffix,
                    accent = accent,
                    accentText = accentText,
                    reduceMotion = reduceMotion,
                    onChange = { newPart ->
                        val next = parts.toMutableList()
                        next[i] = newPart
                        onChange(spec.path, SpektraDevelop.joinComponents(next))
                    },
                )
            }
        }
        else -> {
            SpektraNumericBlock(
                label = spec.label,
                valueText = value,
                defaultText = defaultValue,
                min = spec.min, max = spec.max, step = spec.step,
                isInt = spec.kind == "int",
                unitSuffix = unitSuffix,
                accent = accent,
                accentText = accentText,
                reduceMotion = reduceMotion,
                onChange = { onChange(spec.path, it) },
            )
        }
    }
}

@Composable
private fun SpektraNumericBlock(
    label: String,
    valueText: String,
    defaultText: String?,
    min: Double?,
    max: Double?,
    step: Double?,
    isInt: Boolean,
    unitSuffix: String,
    accent: Color,
    accentText: Color,
    reduceMotion: Boolean,
    onChange: (String) -> Unit,
) {
    val model = SpektraNumericModel(valueText, defaultText, min, max, step, isInt)
    val changed = defaultText != null && valueText != defaultText
    val displayCur = model.format(model.cur) + unitSuffix
    val displayDef = model.format(model.def) + unitSuffix
    SheetSliderBlock(
        label = label,
        valueText = displayCur,
        changed = changed,
        accentText = accentText,
        defaultText = displayDef,
        onReset = { onChange(model.format(model.def)) },
        slider = {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SheetStepGlyph("−", "Decrease $label", accentText) {
                    onChange(model.format(model.cur - model.step))
                }
                AppleSlider(
                    value = model.cur.toFloat(),
                    valueRange = model.low.toFloat()..model.high.toFloat(),
                    onValue = { onChange(model.format(it.toDouble())) },
                    accent = accent,
                    hapticsOn = Prefs.haptics,
                    description = label,
                    modifier = Modifier.weight(1f),
                    steps = model.intervals.coerceIn(1, 100000),
                    reduceMotion = reduceMotion,
                )
                SheetStepGlyph("+", "Increase $label", accentText) {
                    onChange(model.format(model.cur + model.step))
                }
            }
        },
    )
}
