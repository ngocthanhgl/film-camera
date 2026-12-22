package com.filmcamera.domain

/**
 * Film stocks (spec §1, §9, §11.6). Pure Kotlin: no Android/Compose imports so
 * this file compiles and tests on any JVM (see tools/run_core_tests.sh).
 * Accent colours are ARGB Longs in domain; UI maps them to Compose Color.
 *
 * Profile IDs verified against pinned spektrafilm tree
 * (pinned commit 3bb2c2d, spektrafilm profile JSON files) — see docs/VERIFY.md.
 */
enum class FilmPath { NEGATIVE_PRINT, POSITIVE_SCAN }

enum class Film(
    /** spektrafilm profile id (film layer). */
    val profileId: String,
    /** spektrafilm paper profile id; null for Path P (scan the film, spec §8.1). */
    val paperProfileId: String?,
    val label: String,
    /** Base stock speed. Classic Chrome has no ISO of its own; value = base stock (§9 M8 fit). */
    val iso: Int,
    /** Per-film UI accent, small marks only (spec §11.3). ARGB. */
    val accentArgb: Long,
    val path: FilmPath,
    /** Alternate print paper offered in re-develop (cine stocks only): the RA-4
     *  alternative to the default Vision 2383 cinema print film. */
    val altPaperProfileId: String? = null,
    /** Per-stock default halation amount multiplier (research: spektrafilm
     *  still/weak preset stocks bake 5.3x the strong-preset halation of every
     *  other stock; 0.5 derates that tier to a still-visible 2.7x, strong
     *  stocks keep the reference 1.0). Applied at capture enqueue and as the
     *  re-develop sheet initial value when no saved state exists. */
    val halationScaleDefault: Float = 1f,
    /** Per-stock default grain amount, from published real-film granularity
     *  (Kodak Print Grain Index / RMS: Ektar <25 finest, Portra 160 RMS 8.7,
     *  Portra 400 RMS 11.3, Gold 200 PGI 44 crunchier than Portra 400,
     *  Kodachrome/Provia/Ektachrome RMS 8-10 extremely fine, X-Tra 400 visibly
     *  grainy for 400). 0.5 = previous universal interim default. */
    val grainScaleDefault: Float = 0.5f,
    /** Per-stock default grain particle size multiplier (real granularity:
     *  finest emulsions Ektar/Kodachrome/Provia/Ektachrome <1, crunchy
     *  consumer stocks Gold/X-Tra >1). 1 = pack particle size. */
    val grainSizeDefault: Float = 1f,
    /** Per-stock default print gamma (paper-curve morph, Path N): soft
     *  portrait stocks <1, punchy stocks >1, slides/cine-print 1 (inert/neutral). */
    val printGammaDefault: Float = 1f,
    /** Per-stock default in-emulsion scatter multiplier (slides scatter less
     *  than negatives: tabular-grain E-6 design; Kodachrome near-full). */
    val scatterScaleDefault: Float = 1f,
) {
    PORTRA_400(
        profileId = "kodak_portra_400",
        paperProfileId = "kodak_portra_endura",
        label = "Portra 400",
        iso = 400,
        accentArgb = 0xFFE8A87CL,
        grainScaleDefault = 0.4f,
        path = FilmPath.NEGATIVE_PRINT,
        grainSizeDefault = 0.95f,
        printGammaDefault = 0.97f,
    ),
    GOLD_200(
        profileId = "kodak_gold_200",
        paperProfileId = "kodak_endura_premier",
        label = "Gold 200",
        iso = 200,
        accentArgb = 0xFFF2B134L,
        path = FilmPath.NEGATIVE_PRINT,
        grainSizeDefault = 1.25f,
        printGammaDefault = 1.06f,
        halationScaleDefault = 0.5f,
        grainScaleDefault = 0.65f,
    ),
    FUJI_C200(
        profileId = "fujifilm_c200",
        paperProfileId = "fujifilm_crystal_archive_typeii",
        label = "Fuji C200",
        iso = 200,
        accentArgb = 0xFF4FAE7BL,
        path = FilmPath.NEGATIVE_PRINT,
        grainSizeDefault = 1.0f,
        printGammaDefault = 1.05f,
        halationScaleDefault = 0.5f,
    ),
    /**
     * Imagined film (spec §9), baked from the Provia 100F profile as a positive
     * scan (Path P) — the M8 ΔE fit vs Fuji X pairs is still pending, so the
     * base-stock choice remains provisional pending hardware evidence.
     */
    CLASSIC_CHROME(
        profileId = "fujifilm_provia_100f",
        paperProfileId = null,
        label = "Classic Chrome",
        iso = 100,
        accentArgb = 0xFF8AA3ADL,
        grainScaleDefault = 0.3f,
        path = FilmPath.POSITIVE_SCAN,
        grainSizeDefault = 1.0f,
        scatterScaleDefault = 0.85f,
    ),
    // --- Added from the pinned spektrafilm tree (profile info.type/target_print verified
    // in data/profiles/*.json at the pin; see docs/VERIFY.md). Paper = target_print. ---
    EKTAR_100(
        profileId = "kodak_ektar_100",
        paperProfileId = "kodak_portra_endura",
        label = "Ektar 100",
        iso = 100,
        accentArgb = 0xFF5B8DEFL,
        grainScaleDefault = 0.25f,
        path = FilmPath.NEGATIVE_PRINT,
        grainSizeDefault = 0.65f,
        scatterScaleDefault = 0.6f,
        printGammaDefault = 1.12f,
    ),
    PORTRA_800(
        profileId = "kodak_portra_800",
        paperProfileId = "kodak_portra_endura",
        label = "Portra 800",
        iso = 800,
        accentArgb = 0xFFB07CC6L,
        grainScaleDefault = 0.65f,
        path = FilmPath.NEGATIVE_PRINT,
        grainSizeDefault = 1.2f,
        scatterScaleDefault = 1.25f,
        printGammaDefault = 0.97f,
    ),
    PRO_400H(
        profileId = "fujifilm_pro_400h",
        paperProfileId = "fujifilm_crystal_archive_typeii",
        label = "Pro 400H",
        iso = 400,
        accentArgb = 0xFF7FB5A8L,
        grainScaleDefault = 0.45f,
        path = FilmPath.NEGATIVE_PRINT,
        grainSizeDefault = 0.95f,
        printGammaDefault = 0.88f,
    ),
    VELVIA_100(
        profileId = "fujifilm_velvia_100",
        paperProfileId = null,
        label = "Velvia 100",
        iso = 100,
        accentArgb = 0xFF66BB6AL,
        grainScaleDefault = 0.35f,
        path = FilmPath.POSITIVE_SCAN,
        grainSizeDefault = 0.9f,
        scatterScaleDefault = 0.75f,
    ),
    KODACHROME_64(
        profileId = "kodak_kodachrome_64",
        paperProfileId = null,
        label = "Kodachrome 64",
        iso = 64,
        accentArgb = 0xFFE2574CL,
        path = FilmPath.POSITIVE_SCAN,
        grainSizeDefault = 1.1f,
        scatterScaleDefault = 0.95f,
        halationScaleDefault = 0.2f,
        grainScaleDefault = 0.2f,
    ),
    // --- Added round: the remaining filming stocks in the same pinned spektrafilm tree.
    // Paper = each profile's info.target_print (verified in data/profiles/*.json at the pin):
    // still negatives print on RA-4 paper; the cine stocks (Vision3, Verita) print onto
    // Kodak Vision 2383 print film; Ektachrome 100 is positive (Path P) like the slides above.
    // The bake/validate CI lines must use the same pairing — wrong print profile, wrong look. ---
    PORTRA_160(
        profileId = "kodak_portra_160",
        paperProfileId = "kodak_portra_endura",
        label = "Portra 160",
        iso = 160,
        accentArgb = 0xFFD8BFA3L,
        grainScaleDefault = 0.3f,
        path = FilmPath.NEGATIVE_PRINT,
        grainSizeDefault = 0.85f,
        scatterScaleDefault = 0.75f,
        printGammaDefault = 0.95f,
    ),
    XTRA_400(
        profileId = "fujifilm_xtra_400",
        paperProfileId = "fujifilm_crystal_archive_typeii",
        label = "X-Tra 400",
        iso = 400,
        accentArgb = 0xFF4A90D9L,
        path = FilmPath.NEGATIVE_PRINT,
        grainSizeDefault = 1.15f,
        printGammaDefault = 1.06f,
        halationScaleDefault = 0.5f,
        grainScaleDefault = 0.55f,
    ),
    ULTRAMAX_400(
        profileId = "kodak_ultramax_400",
        paperProfileId = "kodak_portra_endura",
        label = "Ultramax 400",
        iso = 400,
        accentArgb = 0xFFFF8A3DL,
        path = FilmPath.NEGATIVE_PRINT,
        grainSizeDefault = 1.3f,
        printGammaDefault = 1.08f,
        halationScaleDefault = 0.5f,
        grainScaleDefault = 0.7f,
    ),
    EKTACHROME_100(
        profileId = "kodak_ektachrome_100",
        paperProfileId = null,
        label = "Ektachrome 100",
        iso = 100,
        accentArgb = 0xFF7DD3FCL,
        grainScaleDefault = 0.3f,
        path = FilmPath.POSITIVE_SCAN,
        grainSizeDefault = 0.95f,
        scatterScaleDefault = 0.8f,
    ),
    VISION3_50D(
        profileId = "kodak_vision3_50d",
        paperProfileId = "kodak_2383",
        label = "Vision3 50D",
        iso = 50,
        accentArgb = 0xFF9FB6C3L,
        grainScaleDefault = 0.25f,
        path = FilmPath.NEGATIVE_PRINT,
        grainSizeDefault = 0.8f,
        scatterScaleDefault = 0.85f,
        altPaperProfileId = "kodak_portra_endura",
    ),
    VISION3_250D(
        profileId = "kodak_vision3_250d",
        paperProfileId = "kodak_2383",
        label = "Vision3 250D",
        iso = 250,
        accentArgb = 0xFF7FA6B8L,
        grainScaleDefault = 0.45f,
        path = FilmPath.NEGATIVE_PRINT,
        grainSizeDefault = 1.08f,
        scatterScaleDefault = 1.05f,
        altPaperProfileId = "kodak_portra_endura",
    ),
    VISION3_200T(
        profileId = "kodak_vision3_200t",
        paperProfileId = "kodak_2383",
        label = "Vision3 200T",
        iso = 200,
        accentArgb = 0xFFD9A05AL,
        grainScaleDefault = 0.4f,
        path = FilmPath.NEGATIVE_PRINT,
        grainSizeDefault = 1.0f,
        altPaperProfileId = "kodak_portra_endura",
    ),
    VISION3_500T(
        profileId = "kodak_vision3_500t",
        paperProfileId = "kodak_2383",
        label = "Vision3 500T",
        iso = 500,
        accentArgb = 0xFFE08A3CL,
        grainScaleDefault = 0.65f,
        path = FilmPath.NEGATIVE_PRINT,
        grainSizeDefault = 1.28f,
        scatterScaleDefault = 1.15f,
        altPaperProfileId = "kodak_portra_endura",
    ),
    VERITA_200D(
        profileId = "kodak_verita_200d",
        paperProfileId = "kodak_2383",
        label = "Verita 200D",
        iso = 200,
        accentArgb = 0xFFE4572EL,
        grainScaleDefault = 0.4f,
        path = FilmPath.NEGATIVE_PRINT,
        grainSizeDefault = 1.16f,
        altPaperProfileId = "kodak_portra_endura",
    );

    /** Edge-print label echoing film rebate markings (spec §11.3), e.g. "PORTRA 400 ▸ 14 ▸ 14A". */
    fun edgePrint(frameNumber: Int): String = "${label.uppercase(java.util.Locale.US)} ▸ $frameNumber ▸ ${frameNumber}A"

    /** Print papers offered for this stock in re-develop (default + optional alternate). */
    fun paperOptions(): List<String> = listOfNotNull(paperProfileId, altPaperProfileId)

    companion object {
        fun paperLabel(paperId: String?): String = when (paperId) {
            "kodak_2383" -> "2383 print film"
            "kodak_portra_endura" -> "Portra Endura"
            "kodak_endura_premier" -> "Endura Premier"
            "fujifilm_crystal_archive_typeii" -> "Crystal Archive"
            null -> "—"
            else -> paperId
        }
    }
}
