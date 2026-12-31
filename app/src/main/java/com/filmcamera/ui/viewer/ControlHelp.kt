package com.filmcamera.ui.viewer

/**
 * Pure-Kotlin help catalog and contrast math for the Develop sheet.
 * No Android/Compose imports so it runs in the JVM core tests.
 */

data class HelpEntry(val oneLine: String, val unit: String? = null, val reviewed: Boolean = true)

object ControlHelp {
    val sectionIntros: Map<String, String> = mapOf(
        "camera" to "Camera-stage optics and exposure applied to the RAW negative.",
        "film" to "How the virtual film negative forms grain and halation.",
        "print" to "How the virtual negative is enlarged onto photographic paper.",
        "scan" to "How the finished print is digitized, including scanner softness.",
        "spectral" to "How the simulation handles light spectrum and colour.",
        "output" to "Colour space and encoding of the developed file.",
        "workflow" to "How the sheet previews and applies changes.",
        "advanced" to "Fine-grained parameters for unusual setups.",
        "exposure" to "Brighten or darken the re-developed photo without changing capture data.",
        "engine" to "Choose which simulation renders this photo from the RAW capture.",
        "colour" to "Output colour space and rotation of the finished image.",
        "look" to "Film character controls: halation, grain, bloom and chemistry.",
        "optics" to "Lens blur, scanner softness and output sharpening.",
    )

    /** Curated one-liners keyed by manifest parameter path. */
    val byPath: Map<String, HelpEntry> = mapOf(
        "camera.exposure_compensation_ev" to HelpEntry("Exposure compensation applied while developing.", "EV"),
        "camera.lens_blur_um" to HelpEntry("Softness from the taking lens, as a blur diameter at the sensor.", "µm"),
        "film_render.halation.halation_amount" to HelpEntry("Strength of the red glow from light bleeding between emulsion layers.", "×"),
        "film_render.halation.scatter_amount" to HelpEntry("Strength of the wide, low-contrast halation tail around highlights.", "×"),
        "film_render.halation.halation_spatial_scale" to HelpEntry("Spatial size of the halation glow around highlights.", "×"),
        "film_render.halation.scatter_spatial_scale" to HelpEntry("Spatial size of the scatter tail around highlights.", "×"),
        "film_render.halation.boost_ev" to HelpEntry("Highlight boost applied before halation; higher values make highlights glow more.", "EV"),
        "film_render.grain.particle_area_um2" to HelpEntry("Area of a grain particle; larger particles mean coarser grain.", "µm²"),
        "film_render.dir_couplers.amount" to HelpEntry("Strength of the inhibitor couplers that shape colour between layers.", "×"),
        "film_render.dir_couplers.diffusion_size_um" to HelpEntry("Size of the colour-effect diffusion between layers.", "µm", reviewed = false),
        "film_render.dir_couplers.diffusion_tail_um" to HelpEntry("Reach of the colour-effect diffusion between layers.", "µm", reviewed = false),
        "enlarger.m_filter_shift" to HelpEntry("Magenta filter pack shift in colour-correction units.", "CC"),
        "enlarger.y_filter_shift" to HelpEntry("Yellow filter pack shift in colour-correction units.", "CC"),
        "enlarger.preflash_exposure" to HelpEntry("Pre-flash exposure, used to tame print contrast."),
        "enlarger.preflash_m_filter_shift" to HelpEntry("Magenta pre-flash filter shift in colour-correction units.", "CC"),
        "enlarger.preflash_y_filter_shift" to HelpEntry("Yellow pre-flash filter shift in colour-correction units.", "CC"),
        "scanner.unsharp_mask" to HelpEntry("Output sharpening amount and radius.", reviewed = false),
        "print_render.density_curves_morph.active" to HelpEntry("Enables custom print density curves.", reviewed = false),
        "print_render.density_curves_morph.gamma_factor" to HelpEntry("Contrast of the print density curve.", "×", reviewed = false),
        "print_render.density_curves_morph.gamma_factor_red" to HelpEntry("Red-channel contrast of the print density curve.", "×", reviewed = false),
        "print_render.density_curves_morph.gamma_factor_green" to HelpEntry("Green-channel contrast of the print density curve.", "×", reviewed = false),
        "print_render.density_curves_morph.gamma_factor_blue" to HelpEntry("Blue-channel contrast of the print density curve.", "×", reviewed = false),
        "workflow.auto_preview" to HelpEntry("Renders a small preview automatically after each change."),
        "io.output_color_space" to HelpEntry("Colour space of the developed file."),
        "io.scan_film" to HelpEntry("Skips the print stage and outputs the developed film directly.", reviewed = false),
    )

    /** Digital-mode controls and trust explanations, keyed by stable legacy ids. */
    val legacy: Map<String, HelpEntry> = mapOf(
        "trust.engine_spektra" to HelpEntry("Physical film simulation: RAW exposes a virtual negative, then prints and scans."),
        "trust.engine_digital" to HelpEntry("Digital film recipes: measured LUT colour on a neutral digital base, no virtual negative."),
        "trust.preview" to HelpEntry("Preview is a fast 18% scale render with grain, glow, diffusion, glare and blur turned off. Develop applies the full pipeline."),
        "trust.auto_preview" to HelpEntry("With Auto preview on, the sheet renders a small preview after each change. Develop always renders full resolution."),
        "trust.develop" to HelpEntry("Develop runs the full-resolution pipeline on the original RAW and saves a new photo. Nothing is saved until you tap it."),
        "trust.look" to HelpEntry("Copy the current look, paste it onto this photo, or reset everything except film and engine."),
        "trust.copy" to HelpEntry("Copies the current sheet settings, including unsaved edits. Rotation is not copied."),
        "trust.paste" to HelpEntry("Applies the copied look's film, engine and settings, keeping this photo's rotation. Nothing is developed until you tap Develop."),
        "trust.reset" to HelpEntry("Resets all adjustments to stock defaults for the current film and engine. Film and engine stay; rotation returns to Auto."),
        "legacy.exposure" to HelpEntry("Exposure compensation applied while developing, in 1/3-stop steps.", "EV"),
        "legacy.colour_space" to HelpEntry("Output colour space of the developed file."),
        "legacy.dynamic_range" to HelpEntry("Dynamic-range priority used by the Digital mode tone curve."),
        "legacy.rotation" to HelpEntry("Rotation applied to the re-developed photo. Auto follows the capture orientation."),
        "legacy.paper" to HelpEntry("Virtual photographic paper used for the print stage."),
        "legacy.halation" to HelpEntry("Strength of the red glow from light bleeding between emulsion layers.", "×"),
        "legacy.grain" to HelpEntry("Overall amount of film grain in the developed image.", "×"),
        "legacy.bloom" to HelpEntry("Soft glow around bright highlights.", "×"),
        "legacy.ca" to HelpEntry("Red/cyan colour fringing at high-contrast edges.", "×"),
        "legacy.scatter" to HelpEntry("Strength of the wide, low-contrast halation tail around highlights.", "×"),
        "legacy.halation_size" to HelpEntry("Spatial size of halation and scatter around highlights.", "×"),
        "legacy.highlight_tone" to HelpEntry("Scales how strongly highlights roll off in Digital mode.", "×"),
        "legacy.highlight_boost" to HelpEntry("Scales how strongly highlights glow before halation.", "×"),
        "legacy.lut_amount" to HelpEntry("How much of the film colour LUT is mixed in; 1× is the full recipe.", "×"),
        "legacy.dir_couplers" to HelpEntry("Strength of the inhibitor couplers that shape colour between layers.", "×"),
        "legacy.color_chrome" to HelpEntry("Strength of the colour-chrome effect between layers.", "×"),
        "legacy.dir_spread" to HelpEntry("Spread of the colour effect between layers.", "×"),
        "legacy.grain_size" to HelpEntry("Size of individual grain particles.", "×"),
        "legacy.print_exposure" to HelpEntry("Exposure of the print stage, in 1/3-stop steps.", "EV"),
        "legacy.auto_print" to HelpEntry("Lets the print stage expose automatically instead of using a fixed exposure."),
        "legacy.print_gamma" to HelpEntry("Contrast of the print; higher values are more contrasty.", "×"),
        "legacy.print_gamma_r" to HelpEntry("Red-channel contrast of the print.", "×"),
        "legacy.print_gamma_g" to HelpEntry("Green-channel contrast of the print.", "×"),
        "legacy.print_gamma_b" to HelpEntry("Blue-channel contrast of the print.", "×"),
        "legacy.filtration_m" to HelpEntry("Magenta filter pack shift in colour-correction units.", "CC"),
        "legacy.filtration_y" to HelpEntry("Yellow filter pack shift in colour-correction units.", "CC"),
        "legacy.preflash_exposure" to HelpEntry("Pre-flash exposure, used to tame print contrast."),
        "legacy.preflash_m" to HelpEntry("Magenta pre-flash filter shift in colour-correction units.", "CC"),
        "legacy.preflash_y" to HelpEntry("Yellow pre-flash filter shift in colour-correction units.", "CC"),
        "legacy.view_glare" to HelpEntry("Scanner veiling glare: light that spreads from bright areas into dark ones.", "%"),
        "legacy.lens_blur" to HelpEntry("Softness from the taking lens, as a blur diameter at the sensor.", "µm"),
        "legacy.scanner_blur" to HelpEntry("Softness added by the scanner or camera-scan optics.", "µm"),
        "legacy.clarity" to HelpEntry("Midtone local contrast; positive adds punch, negative softens.", "%"),
        "legacy.sharpening" to HelpEntry("Output sharpening strength.", "×"),
        "legacy.unsharp_mask" to HelpEntry("Output sharpening strength.", "×"),
        "legacy.bw_correction" to HelpEntry("Compensates black-and-white stocks for the scanner's colour response."),
    )

    /** Display unit for a control id, or null when the value already carries its unit. */
    fun unitFor(key: String): String? = byPath[key]?.unit ?: legacy[key]?.unit

    fun entryFor(key: String): HelpEntry? = byPath[key] ?: legacy[key]

    fun sectionIntro(section: String?): String? = sectionIntros[section?.lowercase()]

    /**
     * Curated one-liner, else the cleaned manifest tooltip (at most two sentences),
     * else an honest metadata fallback. Never returns the raw key or a blank string.
     */
    fun helpFor(
        key: String,
        tooltip: String? = null,
        section: String? = null,
        group: String? = null,
        min: Double? = null,
        max: Double? = null,
        default: String? = null,
    ): String {
        entryFor(key)?.let { return it.oneLine }
        cleanTooltip(tooltip)?.let { return it }
        return metadataFallback(key, section, group, min, max, default)
    }

    fun cleanTooltip(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val stripped = raw
            .replace(Regex("[`*_#]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (stripped.length < 20) return null
        val sentences = stripped.split(Regex("(?<=[.!?])\\s+")).filter { it.isNotBlank() }
        val joined = sentences.take(2).joinToString(" ").trim()
        if (joined.length < 20) return null
        return joined
    }

    fun metadataFallback(
        key: String,
        section: String? = null,
        group: String? = null,
        min: Double? = null,
        max: Double? = null,
        default: String? = null,
    ): String {
        val parts = mutableListOf<String>()
        val where = listOfNotNull(
            section?.takeIf { it.isNotBlank() },
            group?.takeIf { it.isNotBlank() },
        ).joinToString(" › ")
        if (where.isNotEmpty()) parts += "Part of $where."
        formatRange(key, min, max)?.let { parts += "Range $it." }
        if (!default.isNullOrBlank()) parts += "Default $default."
        if (parts.isEmpty()) parts += "No description written yet."
        return parts.joinToString(" ")
    }

    fun formatRange(key: String, min: Double?, max: Double?): String? {
        val unit = unitFor(key)?.let { suffixFor(it) } ?: ""
        return when {
            min != null && max != null -> "${trimNumber(min)}–${trimNumber(max)}$unit"
            min != null -> "from ${trimNumber(min)}$unit"
            max != null -> "up to ${trimNumber(max)}$unit"
            else -> null
        }
    }

    /** Units that read as separate words get a leading space; symbols do not. */
    fun suffixFor(unit: String): String = when (unit) {
        "×", "%", "µm", "µm²" -> unit
        "CC" -> " $unit"
        else -> " $unit"
    }

    private fun trimNumber(v: Double): String {
        val rounded = Math.round(v * 1000.0) / 1000.0
        return if (rounded == Math.floor(rounded) && !rounded.isInfinite()) {
            rounded.toLong().toString()
        } else {
            rounded.toString().trimEnd('0').trimEnd('.')
        }
    }
}

// ---------------------------------------------------------------------------
// WCAG contrast + readable accent (pure ARGB Int math)
// ---------------------------------------------------------------------------

private fun linearChannel(c: Int): Double {
    val s = c.coerceIn(0, 255) / 255.0
    return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
}

fun relativeLuminanceArgb(argb: Int): Double {
    val r = (argb shr 16) and 0xFF
    val g = (argb shr 8) and 0xFF
    val b = argb and 0xFF
    return 0.2126 * linearChannel(r) + 0.7152 * linearChannel(g) + 0.0722 * linearChannel(b)
}

fun contrastRatioArgb(fgArgb: Int, bgArgb: Int): Double {
    val l1 = relativeLuminanceArgb(fgArgb)
    val l2 = relativeLuminanceArgb(bgArgb)
    val hi = maxOf(l1, l2)
    val lo = minOf(l1, l2)
    return (hi + 0.05) / (lo + 0.05)
}

/** Returns [accentArgb] when it reaches WCAG AA (4.5:1) on [surfaceArgb]; otherwise
 *  blends it in 5% steps toward white (dark surfaces) or black (light surfaces)
 *  until it does, falling back to that extreme. */
fun readableAccentArgb(accentArgb: Int, surfaceArgb: Int): Int {
    if (contrastRatioArgb(accentArgb, surfaceArgb) >= 4.5) return accentArgb or (0xFF shl 24)
    val target = if (relativeLuminanceArgb(surfaceArgb) > 0.5) 0 else 255
    val extreme = (0xFF shl 24) or (target shl 16) or (target shl 8) or target
    val r = (accentArgb shr 16) and 0xFF
    val g = (accentArgb shr 8) and 0xFF
    val b = accentArgb and 0xFF
    for (step in 1..20) {
        val f = step * 0.05
        val nr = Math.round(r + (target - r) * f).toInt().coerceIn(0, 255)
        val ng = Math.round(g + (target - g) * f).toInt().coerceIn(0, 255)
        val nb = Math.round(b + (target - b) * f).toInt().coerceIn(0, 255)
        val candidate = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
        if (contrastRatioArgb(candidate, surfaceArgb) >= 4.5) return candidate
    }
    return extreme
}
