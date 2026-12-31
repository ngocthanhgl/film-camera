package com.filmcamera.ui.viewer

/**
 * Photo-oriented card layout for the manifest-driven Spektrafilm controls.
 * Pure path -> card routing so it can be unit tested without Android.
 */
internal object SpektraLayout {
    data class CardDef(
        val id: String,
        val tab: String,
        val title: String,
        val intro: String,
        val exact: Set<String> = emptySet(),
        val prefixes: List<String> = emptyList(),
        val printOnly: Boolean = false,
    )

    const val TAB_QUICK = "quick"
    const val TAB_LOOK = "look"
    const val TAB_PRINT = "print"
    const val TAB_SCAN = "scan"
    const val TAB_ADVANCED = "advanced"

    val TAB_ORDER = listOf(TAB_LOOK, TAB_PRINT, TAB_SCAN, TAB_ADVANCED)

    /** Paths rendered by the fixed Quick cards (Exposure, Colour & rotation). */
    val QUICK_PATHS = setOf(
        "camera.auto_exposure",
        "camera.exposure_compensation_ev",
        "camera.auto_exposure_method",
        "io.output_color_space",
    )

    /** Rendered by the dedicated Scan film toggle card. */
    const val SCAN_MODE_PATH = "io.scan_film"
    const val SCAN_MODE_CARD_ID = "scan-mode"
    const val PAPER_CARD_ID = "print-paper"

    val OTHER_CARD = CardDef(
        id = "adv-other",
        tab = TAB_ADVANCED,
        title = "Other",
        intro = "More settings. Leave these at their defaults unless you are experimenting.",
    )

    val cards: List<CardDef> = listOf(
        CardDef(
            id = "look-film", tab = TAB_LOOK, title = "Film",
            intro = "Basic film choices: film size and overall contrast.",
            exact = setOf("camera.film_format_mm", "film_render.density_curve_gamma"),
        ),
        CardDef(
            id = "look-grain", tab = TAB_LOOK, title = "Grain",
            intro = "Tiny specks in the photo: how strong they are and how big they look.",
            prefixes = listOf("film_render.grain."),
        ),
        CardDef(
            id = "look-halation", tab = TAB_LOOK, title = "Glow around highlights",
            intro = "Warm glow around bright areas, light spreading inside the film, and extra brightness in highlights.",
            prefixes = listOf("film_render.halation."),
        ),
        CardDef(
            id = "look-diffusion", tab = TAB_LOOK, title = "Soft glow filter",
            intro = "Adds the soft, dreamy glow of a mist filter when printing.",
            prefixes = listOf("enlarger.diffusion_filter."), printOnly = true,
        ),
        CardDef(
            id = "look-couplers", tab = TAB_LOOK, title = "Colour layers",
            intro = "How the red, green and blue layers affect each other, changing colour and contrast.",
            prefixes = listOf("film_render.dir_couplers."),
        ),
        CardDef(
            id = "print-exposure", tab = TAB_PRINT, title = "Print brightness",
            intro = "How bright the print is made, and whether it adjusts itself.",
            exact = setOf("enlarger.print_exposure_compensation", "enlarger.print_exposure", "enlarger.illuminant"),
            printOnly = true,
        ),
        CardDef(
            id = "print-filtration", tab = TAB_PRINT, title = "Print colours",
            intro = "Adds a little magenta or yellow to the print colours.",
            exact = setOf("enlarger.y_filter_shift", "enlarger.m_filter_shift"),
            printOnly = true,
        ),
        CardDef(
            id = "print-preflash", tab = TAB_PRINT, title = "Lifting dark shadows",
            intro = "A faint extra flash before printing that lifts shadows and softens contrast.",
            prefixes = listOf("enlarger.preflash_"),
            printOnly = true,
        ),
        CardDef(
            id = "print-chemistry", tab = TAB_PRINT, title = "Print contrast & colours",
            intro = "Adjusts the print's contrast and the strength of each colour.",
            prefixes = listOf("print_render.density_curves_morph."),
            printOnly = true,
        ),
        CardDef(
            id = "scan-glare", tab = TAB_SCAN, title = "Light leaking into shadows",
            intro = "Light spreading from the print into nearby dark areas, softening them.",
            prefixes = listOf("print_render.glare."), printOnly = true,
        ),
        CardDef(
            id = "scan-scanner", tab = TAB_SCAN, title = "Lens & scanner softness",
            intro = "Softness from the camera lens and scanner, plus final sharpening.",
            exact = setOf("camera.lens_blur_um"), prefixes = listOf("scanner."),
        ),
        CardDef(
            id = "scan-crop", tab = TAB_SCAN, title = "Crop & size",
            intro = "Cut the edges, or make the final photo larger or smaller.",
            exact = setOf("io.upscale_factor", "io.crop", "io.crop_center", "io.crop_size"),
        ),
        CardDef(
            id = "adv-spectral", tab = TAB_ADVANCED, title = "Hidden colours (advanced)",
            intro = "Guesses the full range of colours behind your photo. Leave at the default for normal photos.",
            prefixes = listOf("settings."),
        ),
        CardDef(
            id = "adv-gamut", tab = TAB_ADVANCED, title = "Keeping colours smooth",
            intro = "Gently pulls colours that are too strong back, so they don't turn harsh or clipped.",
            prefixes = listOf("io.input_gamut_compress.", "io.output_gamut_compress."),
        ),
        CardDef(
            id = "adv-channels", tab = TAB_ADVANCED, title = "Swapping colours (advanced)",
            intro = "Changes which layer uses which colour. Leave at the default for normal photos.",
            exact = setOf("film_channel_swap", "print_channel_swap"),
        ),
        CardDef(
            id = "adv-preview", tab = TAB_ADVANCED, title = "Preview",
            intro = "Whether the preview updates by itself while you adjust settings.",
            exact = setOf("workflow.auto_preview"),
        ),
    )

    /** Cards for one tab, hiding print-only cards when the print stage does not run. */
    fun cardsFor(tab: String, printActive: Boolean): List<CardDef> =
        cards.filter { it.tab == tab && (!it.printOnly || printActive) }

    /** Card id for a manifest path, or null when the Quick cards / Scan toggle own it or it is unknown. */
    fun cardIdFor(path: String): String? {
        if (path in QUICK_PATHS || path == SCAN_MODE_PATH) return null
        val exact = cards.firstOrNull { path in it.exact }
        if (exact != null) return exact.id
        return cards.firstOrNull { card -> card.prefixes.any { path.startsWith(it) } }?.id
    }
}
