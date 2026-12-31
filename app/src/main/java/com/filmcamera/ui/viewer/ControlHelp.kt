package com.filmcamera.ui.viewer

/**
 * Plain-language help catalog and contrast math for the Develop sheet.
 * Written for everyday photographers: short sentences, visible results,
 * and almost no film-lab or colour-science jargon.
 * No Android/Compose imports so it runs in the JVM core tests.
 */

data class HelpEntry(val oneLine: String, val unit: String? = null, val reviewed: Boolean = true)

object ControlHelp {
    val sectionIntros: Map<String, String> = mapOf(
        "camera" to "Brightness and softness before the film look is applied.",
        "film" to "How the pretend film builds grain, glow and colour.",
        "print" to "Turning the pretend film into a photo print.",
        "scan" to "The final steps that turn the print into your photo file.",
        "spectral" to "Advanced colour handling. Leave these at their defaults for normal photos.",
        "output" to "How the final photo is saved and shown.",
        "workflow" to "How the preview behaves while you edit.",
        "advanced" to "Rarely needed settings. Leave these at their defaults unless you are experimenting.",
        "exposure" to "Make the photo brighter or darker.",
        "engine" to "Choose how the final photo is made.",
        "colour" to "How colours are saved, and which way up the photo faces.",
        "look" to "The main things that give a photo its film character.",
        "optics" to "Softness and crispness from lenses and scanning.",
    )

    /** Curated plain-language one-liners keyed by manifest parameter path. */
    val byPath: Map<String, HelpEntry> = mapOf(
        // Colour layers affecting each other.
        "film_render.dir_couplers.active" to HelpEntry("Turns on the effect where colour layers affect each other. Leave on for normal photos."),
        "film_render.dir_couplers.amount" to HelpEntry("How strongly the colour layers affect each other, overall.", "×"),
        "film_render.dir_couplers.inhibition_samelayer" to HelpEntry("How much each colour affects its own layer. Changes contrast.", "×"),
        "film_render.dir_couplers.inhibition_interlayer" to HelpEntry("How much each colour affects the other colours. Changes colour richness.", "×"),
        "film_render.dir_couplers.gamma_samelayer_rgb" to HelpEntry("Contrast for red, green and blue, each on its own."),
        "film_render.dir_couplers.gamma_interlayer_r_to_gb" to HelpEntry("How much red affects green and blue."),
        "film_render.dir_couplers.gamma_interlayer_g_to_rb" to HelpEntry("How much green affects red and blue."),
        "film_render.dir_couplers.gamma_interlayer_b_to_rg" to HelpEntry("How much blue affects red and green."),
        "film_render.dir_couplers.diffusion_size_um" to HelpEntry("How far the colour effect spreads to nearby areas. Bigger means softer colour edges.", "µm"),
        "film_render.dir_couplers.diffusion_tail_um" to HelpEntry("How far the faint outer spread of the colour effect reaches.", "µm"),
        "film_render.dir_couplers.diffusion_tail_weight" to HelpEntry("How much of the colour effect uses the wide, faint spread instead of the close spread."),
        // Glow and light spreading in the film.
        "film_render.halation.active" to HelpEntry("Turns on the glow and light spreading around bright areas."),
        "film_render.halation.scatter_amount" to HelpEntry("How much light spreads softly inside the film.", "×"),
        "film_render.halation.scatter_spatial_scale" to HelpEntry("How wide that soft spread is around bright areas.", "×"),
        "film_render.halation.halation_amount" to HelpEntry("Strength of the warm glow around bright lights and edges.", "×"),
        "film_render.halation.halation_spatial_scale" to HelpEntry("How wide the warm glow spreads.", "×"),
        "film_render.halation.boost_ev" to HelpEntry("Extra brightness added to the brightest areas before the glow. More can make lights bloom more.", "EV"),
        "film_render.halation.protect_ev" to HelpEntry("How bright an area must be before the extra brightness starts. Lower means more areas are affected.", "EV"),
        "film_render.halation.boost_range" to HelpEntry("How quickly the extra brightness grows as areas get brighter."),
        "film_render.halation.scatter_core_um" to HelpEntry("Close-range softness: how much fine detail is softened right around bright edges.", "µm"),
        "film_render.halation.scatter_tail_um" to HelpEntry("Wide, faint softness reaching farther from bright areas.", "µm"),
        "film_render.halation.scatter_tail_weight" to HelpEntry("Balance between close softness and wide softness. Higher means more wide spread."),
        "film_render.halation.halation_strength" to HelpEntry("Warm glow strength for red, green and blue. Red is usually strongest."),
        "film_render.halation.halation_first_sigma_um" to HelpEntry("Size of the main warm glow around bright areas.", "µm"),
        "film_render.halation.halation_n_bounces" to HelpEntry("How many fading layers make up the glow. Usually 2 or 3 look natural."),
        "film_render.halation.halation_bounce_decay" to HelpEntry("How quickly each fading glow layer becomes weaker."),
        "film_render.halation.halation_renormalize" to HelpEntry("Keeps overall brightness steady when the glow is added, instead of making everything brighter."),
        // Grain.
        "film_render.grain.active" to HelpEntry("Turns film grain (tiny specks) on or off."),
        "film_render.grain.sublayers_active" to HelpEntry("Uses separate grain for each film layer, for a more natural grain look."),
        "film_render.grain.particle_area_um2" to HelpEntry("Size of the tiny grain specks. Bigger specks look coarser.", "µm²"),
        "film_render.grain.particle_scale" to HelpEntry("Grain speck size for each colour. Bigger means coarser grain in that colour."),
        "film_render.grain.particle_scale_layers" to HelpEntry("How grain is shared between the film's inner layers."),
        "film_render.grain.density_min" to HelpEntry("The faintest grain that still shows in clean, dark areas."),
        "film_render.grain.uniformity" to HelpEntry("How even the grain is. Values close to 1 look smoother and more even."),
        "film_render.grain.blur" to HelpEntry("Softens the grain specks a little. Higher means smoother, less sharp grain."),
        "film_render.grain.blur_dye_clouds_um" to HelpEntry("Softens the coloured clouds that form the grain.", "µm"),
        "film_render.grain.micro_structure" to HelpEntry("Very fine clumping of the grain, only visible when zoomed far in. Leave at default."),
        // Light spreading from the finished print.
        "print_render.glare.active" to HelpEntry("Turns on light spreading from the finished print into nearby dark areas."),
        "print_render.glare.percent" to HelpEntry("How much of that spreading light there is. More lifts and softens the shadows.", "%"),
        "print_render.glare.roughness" to HelpEntry("How uneven that spreading light looks. Higher means patchier."),
        "print_render.glare.blur" to HelpEntry("How soft and spread out that light is. Higher means smoother and wider."),
        // Print contrast and colours.
        "print_render.density_curves_morph.active" to HelpEntry("Turns on custom adjustment of the print's contrast and colours."),
        "print_render.density_curves_morph.gamma_factor" to HelpEntry("Overall print contrast. Higher is punchier; lower is softer.", "×"),
        "print_render.density_curves_morph.gamma_factor_fast" to HelpEntry("Contrast in the most sensitive part of the paper. Affects shadows most.", "×"),
        "print_render.density_curves_morph.gamma_factor_slow" to HelpEntry("Contrast in the least sensitive part of the paper. Affects highlights most.", "×"),
        "print_render.density_curves_morph.gamma_factor_red" to HelpEntry("Contrast of the red in the print.", "×"),
        "print_render.density_curves_morph.gamma_factor_green" to HelpEntry("Contrast of the green in the print.", "×"),
        "print_render.density_curves_morph.gamma_factor_blue" to HelpEntry("Contrast of the blue in the print.", "×"),
        "print_render.density_curves_morph.developer_exhaustion" to HelpEntry("Softens the print's tones, like tired developing fluid. 0 is normal; higher is gentler."),
        // Faint flash before printing.
        "enlarger.preflash_exposure" to HelpEntry("A faint extra flash before printing. Lifts shadows and softens contrast. 0 is off."),
        "enlarger.preflash_y_filter_shift" to HelpEntry("How much yellow is added by that faint flash.", "CC"),
        "enlarger.preflash_m_filter_shift" to HelpEntry("How much magenta (pink) is added by that faint flash.", "CC"),
        // Camera starting points.
        "camera.film_format_mm" to HelpEntry("Size of the film photo. Bigger formats usually mean finer grain.", "mm"),
        "camera.lens_blur_um" to HelpEntry("Softness from the camera lens. 0 is sharp; higher looks blurrier, as if through a soft lens.", "µm"),
        "camera.auto_exposure_method" to HelpEntry("How the app chooses the starting brightness from the whole photo. Leave at default unless the brightness looks wrong."),
        "camera.auto_exposure" to HelpEntry("Automatically picks a good starting brightness. Turn off to keep the brightness you set yourself."),
        "camera.exposure_compensation_ev" to HelpEntry("Makes the developed photo brighter (+) or darker (−) without changing your original photo.", "EV"),
        // Soft-glow filter on the camera.
        "camera.diffusion_filter.active" to HelpEntry("Turns on a soft-glow filter in front of the camera."),
        "camera.diffusion_filter.filter_family" to HelpEntry("Style of soft glow. Black Pro-Mist keeps deeper blacks; Pro-Mist is dreamier; Glimmerglass is subtle; CineBloom spreads widest."),
        "camera.diffusion_filter.strength" to HelpEntry("How strong the soft glow is."),
        "camera.diffusion_filter.spatial_scale" to HelpEntry("How wide the glow spreads.", "×"),
        "camera.diffusion_filter.halo_warmth" to HelpEntry("Makes the outer glow warmer (more yellow-orange) or cooler. 0 uses the filter style's normal look."),
        "camera.diffusion_filter.core_intensity" to HelpEntry("Fine-tune: how much of the glow stays close to bright areas.", "×"),
        "camera.diffusion_filter.core_size" to HelpEntry("Fine-tune: how wide the close-in glow is.", "×"),
        "camera.diffusion_filter.halo_intensity" to HelpEntry("Fine-tune: how much glow sits in the middle distance around bright areas.", "×"),
        "camera.diffusion_filter.halo_size" to HelpEntry("Fine-tune: how wide that middle glow is.", "×"),
        "camera.diffusion_filter.bloom_intensity" to HelpEntry("Fine-tune: how much glow reaches far into the scene.", "×"),
        "camera.diffusion_filter.bloom_size" to HelpEntry("Fine-tune: how wide the far-reaching glow is.", "×"),
        // Soft-glow filter in the enlarger.
        "enlarger.diffusion_filter.active" to HelpEntry("Turns on a soft-glow filter during printing."),
        "enlarger.diffusion_filter.filter_family" to HelpEntry("Style of soft glow. Black Pro-Mist keeps deeper blacks; Pro-Mist is dreamier; Glimmerglass is subtle; CineBloom spreads widest."),
        "enlarger.diffusion_filter.strength" to HelpEntry("How strong the soft glow is."),
        "enlarger.diffusion_filter.spatial_scale" to HelpEntry("How wide the glow spreads.", "×"),
        "enlarger.diffusion_filter.halo_warmth" to HelpEntry("Makes the outer glow warmer (more yellow-orange) or cooler. 0 uses the filter style's normal look."),
        "enlarger.diffusion_filter.core_intensity" to HelpEntry("Fine-tune: how much of the glow stays close to bright areas.", "×"),
        "enlarger.diffusion_filter.core_size" to HelpEntry("Fine-tune: how wide the close-in glow is.", "×"),
        "enlarger.diffusion_filter.halo_intensity" to HelpEntry("Fine-tune: how much glow sits in the middle distance around bright areas.", "×"),
        "enlarger.diffusion_filter.halo_size" to HelpEntry("Fine-tune: how wide that middle glow is.", "×"),
        "enlarger.diffusion_filter.bloom_intensity" to HelpEntry("Fine-tune: how much glow reaches far into the scene.", "×"),
        "enlarger.diffusion_filter.bloom_size" to HelpEntry("Fine-tune: how wide the far-reaching glow is.", "×"),
        // Scanning the finished print.
        "scanner.lens_blur" to HelpEntry("Softness of the scanner. Higher means a blurrier scan."),
        "scanner.white_correction" to HelpEntry("Automatically fixes the brightest area so whites look clean."),
        "scanner.white_level" to HelpEntry("Target brightness for the brightest area when the fix above is on. Near 1 is brightest."),
        "scanner.black_correction" to HelpEntry("Automatically fixes the darkest area so blacks look deep."),
        "scanner.black_level" to HelpEntry("Target brightness for the darkest area. Near 0 is blackest."),
        "scanner.unsharp_mask" to HelpEntry("Final sharpening. The two numbers are how wide the sharpening is and how strong it is."),
        // Keeping colours believable and smooth.
        "io.input_gamut_compress.active" to HelpEntry("Gently pulls very unusual colours back into a believable range before the film look is applied."),
        "io.input_gamut_compress.algorithm" to HelpEntry("How those colours are pulled back. Leave at default for normal photos."),
        "io.input_gamut_compress.knee" to HelpEntry("How gently that pull-back happens. Leave at default."),
        "io.output_gamut_compress.algorithm" to HelpEntry("How colours that are too strong for the screen are softened instead of being cut off harshly. Leave at default."),
        "io.output_gamut_compress.knee" to HelpEntry("How gently too-strong colours are softened. Leave at default."),
        // Reading the original photo (fixed for camera photos).
        "io.input_color_space" to HelpEntry("How your original photo's colours are read. Fixed for camera photos."),
        "io.input_cctf_decoding" to HelpEntry("Turns the saved brightness values back into real light values. Fixed for camera photos."),
        // Cutting and enlarging the final photo.
        "io.upscale_factor" to HelpEntry("Makes the final photo larger. Bigger file, but no extra detail.", "×"),
        "io.crop" to HelpEntry("Cuts the photo down to a smaller area."),
        "io.crop_center" to HelpEntry("Where the cut-out area is centred. 0.5, 0.5 is the middle."),
        "io.crop_size" to HelpEntry("How large the cut-out area is, compared with the longest side of the photo."),
        // Advanced colour guessing. Keep at defaults for normal photos.
        "settings.rgb_to_raw_method" to HelpEntry("Advanced colour method. Leave at default."),
        "settings.apply_hanatos2025_adaptation_window" to HelpEntry("Advanced colour helper. Leave at default."),
        "settings.apply_hanatos2025_adaptation_surface" to HelpEntry("Advanced colour helper. Leave at default."),
        "settings.spectral_gaussian_blur" to HelpEntry("Softens the guessed colours a little. Leave at 0 for normal photos."),
        // Swapping colours (advanced).
        "film_channel_swap" to HelpEntry("Advanced: swaps which colour appears in each channel of the film. Leave at default."),
        "print_channel_swap" to HelpEntry("Advanced: swaps colours in the print. Leave at default."),
        // Overall film contrast.
        "film_render.density_curve_gamma" to HelpEntry("Overall film contrast. Below 1 is softer; above 1 is punchier.", "×"),
        // Film and paper choices.
        "selection.film_stock" to HelpEntry("The film whose look is being made."),
        "selection.print_paper" to HelpEntry("The photo paper used to make the final print."),
        // Printing light and brightness.
        "enlarger.illuminant" to HelpEntry("Kind of light used for printing. Leave at default unless the print colours look wrong."),
        "enlarger.print_exposure_compensation" to HelpEntry("Automatically adjusts print brightness to match your exposure change."),
        "enlarger.print_exposure" to HelpEntry("How long the paper is exposed to light. More means a brighter print.", "×"),
        // Print colour balance.
        "enlarger.y_filter_shift" to HelpEntry("Adds yellow to the print. Small steps change the colour balance.", "CC"),
        "enlarger.m_filter_shift" to HelpEntry("Adds magenta (pink) to the print. Small steps change the colour balance.", "CC"),
        // Saving the final photo.
        "io.output_color_space" to HelpEntry("How colours are saved. sRGB suits most screens and sharing; Display P3 can show richer colours on newer screens."),
        "workflow.auto_preview" to HelpEntry("Shows an updated preview automatically after you move a control. The final photo is always full quality."),
        "io.scan_film" to HelpEntry("Shows the pretend film negative as the final photo, instead of making a print from it."),
    )

    /** Digital-mode controls and trust explanations, keyed by stable legacy ids. */
    val legacy: Map<String, HelpEntry> = mapOf(
        "trust.engine_spektra" to HelpEntry("Builds a pretend film negative from your original photo, then makes a print from it — like a real film photo, usually slower."),
        "trust.engine_digital" to HelpEntry("Applies a ready-made film look directly. No pretend negative, so it is usually faster."),
        "trust.preview" to HelpEntry("You see a smaller, faster version while editing. Tap Develop for the full-quality final photo."),
        "trust.auto_preview" to HelpEntry("When on, the preview refreshes by itself after each change. Final photos are always full quality."),
        "trust.develop" to HelpEntry("Makes the final full-quality photo from your original photo and saves it as a new photo. Nothing is saved until you tap it."),
        "trust.look" to HelpEntry("Keep a favourite set of adjustments and reuse it on another photo, or start again from the usual values."),
        "trust.copy" to HelpEntry("Saves your current adjustments so you can use them on another photo. The photo's rotation is not copied."),
        "trust.paste" to HelpEntry("Applies the saved adjustments to this photo. Nothing is saved as a photo until you tap Develop."),
        "trust.reset" to HelpEntry("Puts every adjustment back to its usual starting values. Your chosen film stays the same, and rotation goes back to automatic."),
        "legacy.exposure" to HelpEntry("Makes the developed photo brighter (+) or darker (−).", "EV"),
        "legacy.colour_space" to HelpEntry("How colours are saved. sRGB is best for sharing; Display P3 can look richer on newer screens."),
        "legacy.dynamic_range" to HelpEntry("Helps keep detail in bright skies and dark shadows. Auto chooses for you."),
        "legacy.rotation" to HelpEntry("Turns the final photo. Auto uses the way the phone was held when you took it."),
        "legacy.paper" to HelpEntry("The kind of photo paper the print is made on."),
        "legacy.halation" to HelpEntry("Warm glow around bright lights and shiny edges. Higher means stronger glow.", "×"),
        "legacy.grain" to HelpEntry("Amount of tiny film specks. Higher means a grainier photo.", "×"),
        "legacy.bloom" to HelpEntry("Soft glow spreading from the brightest areas.", "×"),
        "legacy.ca" to HelpEntry("Rainbow-like colour edges on high-contrast edges, like through an old lens.", "×"),
        "legacy.scatter" to HelpEntry("Soft spreading of light inside the film. Higher means dreamier and less sharp.", "×"),
        "legacy.halation_size" to HelpEntry("How wide the warm glow spreads around bright areas.", "×"),
        "legacy.highlight_tone" to HelpEntry("How bright areas roll off smoothly. Higher means gentler highlights.", "×"),
        "legacy.highlight_boost" to HelpEntry("Extra brightness in the brightest areas before the glow forms.", "×"),
        "legacy.lut_amount" to HelpEntry("How much of the ready-made film look is applied. 1× is full strength.", "×"),
        "legacy.dir_couplers" to HelpEntry("How strongly the colour layers affect each other. Changes colour richness and contrast.", "×"),
        "legacy.color_chrome" to HelpEntry("Makes strong colours look deeper and less washed out.", "×"),
        "legacy.dir_spread" to HelpEntry("How far the colour effect spreads to nearby areas.", "×"),
        "legacy.grain_size" to HelpEntry("Size of the tiny grain specks. Bigger specks look coarser.", "×"),
        "legacy.print_exposure" to HelpEntry("Makes the print brighter (+) or darker (−).", "EV"),
        "legacy.auto_print" to HelpEntry("Lets the app choose a good print brightness for you."),
        "legacy.print_gamma" to HelpEntry("Overall print contrast. Higher is punchier; lower is softer.", "×"),
        "legacy.print_gamma_r" to HelpEntry("Contrast of the red in the print.", "×"),
        "legacy.print_gamma_g" to HelpEntry("Contrast of the green in the print.", "×"),
        "legacy.print_gamma_b" to HelpEntry("Contrast of the blue in the print.", "×"),
        "legacy.filtration_m" to HelpEntry("Adds magenta (pink) to the print. Small steps change the colour balance.", "CC"),
        "legacy.filtration_y" to HelpEntry("Adds yellow to the print. Small steps change the colour balance.", "CC"),
        "legacy.preflash_exposure" to HelpEntry("A faint flash before printing that lifts shadows. 0 is off."),
        "legacy.preflash_m" to HelpEntry("Colour added by that faint flash: magenta (pink).", "CC"),
        "legacy.preflash_y" to HelpEntry("Colour added by that faint flash: yellow.", "CC"),
        "legacy.view_glare" to HelpEntry("Light leaking from bright areas into dark areas, lifting shadows. Higher means hazier.", "%"),
        "legacy.lens_blur" to HelpEntry("Softness as if through a soft camera lens. 0 is sharp.", "µm"),
        "legacy.scanner_blur" to HelpEntry("Softness from scanning the print. 0 is sharp.", "µm"),
        "legacy.clarity" to HelpEntry("Midtone punch. Positive means crisper and more contrasty; negative means softer."),
        "legacy.sharpening" to HelpEntry("Makes edges crisper.", "×"),
        "legacy.unsharp_mask" to HelpEntry("Makes edges crisper.", "×"),
        "legacy.bw_correction" to HelpEntry("Fixes the black-and-white points so whites are clean and blacks are deep."),
    )

    /** Display unit for a control id, or null when the value already carries its unit. */
    fun unitFor(key: String): String? = byPath[key]?.unit ?: legacy[key]?.unit

    fun entryFor(key: String): HelpEntry? = byPath[key] ?: legacy[key]

    fun sectionIntro(section: String?): String? = sectionIntros[section?.lowercase()]

    /**
     * Curated plain-language line when one exists. The raw reference tooltip is
     * deliberately never shown: it is written for specialists. Unknown controls
     * get a short, honest plain-language fallback instead.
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
        return metadataFallback(key, section, group, min, max, default)
    }

    /** Cleans markup from a reference tooltip. Kept for tests/tools; not shown in the sheet. */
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
        val intro = sectionIntro(section)
        val parts = mutableListOf<String>()
        when {
            intro != null -> parts += intro
            !group.isNullOrBlank() -> parts += "Changes the ${group.lowercase()} part of the photo."
            else -> parts += "Changes how this part of the photo looks."
        }
        parts += "Leave at the default unless you want a different look."
        formatRange(key, min, max)?.let { parts += "Usual range: $it." }
        if (!default.isNullOrBlank()) parts += "Usual starting value: $default."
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
