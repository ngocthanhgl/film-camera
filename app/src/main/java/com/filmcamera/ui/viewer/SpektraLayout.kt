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
        intro = "Additional engine settings.",
    )

    val cards: List<CardDef> = listOf(
        CardDef(
            id = "look-film", tab = TAB_LOOK, title = "Film",
            intro = "The film itself: image format and negative contrast (gamma).",
            exact = setOf("camera.film_format_mm", "film_render.density_curve_gamma"),
        ),
        CardDef(
            id = "look-grain", tab = TAB_LOOK, title = "Grain",
            intro = "Film grain: particle size and how the grain clumps.",
            prefixes = listOf("film_render.grain."),
        ),
        CardDef(
            id = "look-halation", tab = TAB_LOOK, title = "Halation & glow",
            intro = "Red glow around highlights, scatter in the emulsion, and highlight boost.",
            prefixes = listOf("film_render.halation."),
        ),
        CardDef(
            id = "look-diffusion", tab = TAB_LOOK, title = "Diffusion filter",
            intro = "Mist or diffusion filter in front of the enlarger lens: softer contrast and glow.",
            prefixes = listOf("enlarger.diffusion_filter."), printOnly = true,
        ),
        CardDef(
            id = "look-couplers", tab = TAB_LOOK, title = "Couplers",
            intro = "DIR couplers: how dyes inhibit neighbouring layers, changing colour and sharpness.",
            prefixes = listOf("film_render.dir_couplers."),
        ),
        CardDef(
            id = "print-exposure", tab = TAB_PRINT, title = "Print exposure",
            intro = "How long the paper is exposed and whether exposure is compensated automatically.",
            exact = setOf("enlarger.print_exposure_compensation", "enlarger.print_exposure", "enlarger.illuminant"),
            printOnly = true,
        ),
        CardDef(
            id = "print-filtration", tab = TAB_PRINT, title = "Print filtration",
            intro = "Yellow and magenta filters in the enlarger light path.",
            exact = setOf("enlarger.y_filter_shift", "enlarger.m_filter_shift"),
            printOnly = true,
        ),
        CardDef(
            id = "print-preflash", tab = TAB_PRINT, title = "Pre-flash",
            intro = "A short uniform flash before the main exposure to lift shadows.",
            prefixes = listOf("enlarger.preflash_"),
            printOnly = true,
        ),
        CardDef(
            id = "print-chemistry", tab = TAB_PRINT, title = "Print chemistry",
            intro = "Paper development: density-curve morphing and gamma balance.",
            prefixes = listOf("print_render.density_curves_morph."),
            printOnly = true,
        ),
        CardDef(
            id = "scan-glare", tab = TAB_SCAN, title = "Print glare",
            intro = "Glare and veiling flare from the enlarger and scanner optics.",
            prefixes = listOf("print_render.glare."), printOnly = true,
        ),
        CardDef(
            id = "scan-scanner", tab = TAB_SCAN, title = "Lens & scanner",
            intro = "Camera lens softness plus scanner focus, calibration and unsharp mask.",
            exact = setOf("camera.lens_blur_um"), prefixes = listOf("scanner."),
        ),
        CardDef(
            id = "scan-crop", tab = TAB_SCAN, title = "Crop & resize",
            intro = "Output resolution, crop window and centre.",
            exact = setOf("io.upscale_factor", "io.crop", "io.crop_center", "io.crop_size"),
        ),
        CardDef(
            id = "adv-spectral", tab = TAB_ADVANCED, title = "Spectral upsampling",
            intro = "How RGB pixels are converted to a spectrum for film simulation.",
            prefixes = listOf("settings."),
        ),
        CardDef(
            id = "adv-gamut", tab = TAB_ADVANCED, title = "Gamut compression",
            intro = "Compress out-of-gamut colours at input and output.",
            prefixes = listOf("io.input_gamut_compress.", "io.output_gamut_compress."),
        ),
        CardDef(
            id = "adv-channels", tab = TAB_ADVANCED, title = "Channel order",
            intro = "Film and print channel order.",
            exact = setOf("film_channel_swap", "print_channel_swap"),
        ),
        CardDef(
            id = "adv-preview", tab = TAB_ADVANCED, title = "Preview",
            intro = "Automatic preview rendering in the Develop sheet.",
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
