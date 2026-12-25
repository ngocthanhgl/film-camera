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
    /** Base stock speed. (CLASSIC_CHROME slot = Provia 100F box speed.) */
    val iso: Int,
    /** Per-film UI accent, small marks only (spec §11.3). ARGB. */
    val accentArgb: Long,
    val path: FilmPath,
    /** Alternate print paper offered in re-develop (cine stocks only): the RA-4
     *  alternative to the default Vision 2383 cinema print film. */
    val altPaperProfileId: String? = null,
    /** Digital-mode display name override (beta.80). Only CLASSIC_CHROME sets
     *  it: "Classic Chrome" is a Fuji X-Series digital simulation recipe, NOT
     *  a film stock - spektrafilm has no such profile. Physics label stays the
     *  real baked stock (Provia 100F); Digital lineup shows the recipe name. */
    val simLabel: String? = null,
    /** Per-stock default halation amount multiplier (research: spektrafilm
     *  still/weak preset stocks bake 5.3x the strong-preset halation of every
     *  other stock; 0.5 derates that tier to a still-visible 2.7x, strong
     *  stocks keep the reference 1.0). Applied at capture enqueue and as the
     *  re-develop sheet initial value when no saved state exists. */
    val halationScaleDefault: Float = 1f,  // beta.60: universal reference 1.0 (per-film derates removed; packs cook their own halation)
    /** Digital-mode (Mode B) halation default override; null = derive from
     *  halationScaleDefault (0 -> 0, else 1.0). GOLD_200 sets 2.0 (owner:
     *  Mode B form at 1.0 reads weak next to Mode A 3.0; Mode A default
     *  halationScaleDefault stays untouched). See VERIFY.md halation v6. */
    val digitalHalationScaleDefault: Float? = null,
    /** Per-stock default grain amount, from published real-film granularity
     *  (Kodak Print Grain Index / RMS: Ektar <25 finest, Portra 160 RMS 8.7,
     *  Portra 400 RMS 11.3, Gold 200 PGI 44 crunchier than Portra 400,
     *  Kodachrome/Provia/Ektachrome RMS 8-10 extremely fine, X-Tra 400 visibly
     *  grainy for 400). 0.5 = previous universal interim default. */
    val grainScaleDefault: Float = 1.0f,  // restored 0.5 -> 1.0 reference pack level after ablation (post-beta.87: shadow texture at 0.5 measured flat vs reference grain bands; at 1.0 bands rise modestly with no shadow-noise blowup on Raw1/Raw3/Raw5). Slider still per-photo, saved states respected.
    /** Per-stock default grain particle size multiplier (real granularity:
     *  finest emulsions Ektar/Kodachrome/Provia/Ektachrome <1, crunchy
     *  consumer stocks Gold/X-Tra >1). 1 = pack particle size. */
    val grainSizeDefault: Float = 3.0f,  // post-beta.88 loop: 1.0 -> 2.5 -> 3.0 coarser particles (own-DNG ablation: shadow bands into reference range at 3.0; Mode C multiplier compensates to keep its absolute ~2.8)
    /** Print gamma default (paper-curve morph, Path N). Universal 1.0: the
     *  reference print morph is inactive by default and negative slopes are
     *  near-equal across stocks (already baked); per-film values were tried
     *  in beta.44 and reverted in beta.47 as unsourced. Field retained so the
     *  sheet/worker wiring stays uniform. */
    val printGammaDefault: Float = 1.15f,  // post-beta.89 loop: 1.0 -> 1.15 (own-DNG ablation: saturation C*>40 3.9%->7.0% / 4.9%->8.2% toward real-film reference range; greens yellowing +1.7/+2.4 b* accepted trade-off)
    /** In-emulsion scatter default. Universal 1.0 = reference scatter_amount
     *  (identical for every film in spektrafilm; per-film deviations tried in
     *  beta.44 were unsourced and reverted in beta.47). */
    val scatterScaleDefault: Float = 1f,
    /** beta.73: Digital Sim (Mode B) verified-real-film gate. True only for
     *  stocks whose Mode B pack passed measured-patch + detailed-look A/B
     *  verification against real film prints (Gold 200 / Portra 400 first).
     *  Digital Sim pickers list only verified stocks; every stock remains
     *  available in Spektrafilm (Mode A). */
    val simVerified: Boolean = false,
    /** beta.82: Digital-only entries (bastibe measured-LUT sims with no
     *  spektrafilm film profile). Excluded from the Physics picker; their
     *  packs live in packs_sim only, never packs/. */
    val simOnly: Boolean = false,
) {
    PORTRA_400(
        profileId = "kodak_portra_400",
        paperProfileId = "kodak_portra_endura",
        label = "Portra 400",
        iso = 400,
        accentArgb = 0xFFE8A87CL,
        path = FilmPath.NEGATIVE_PRINT,
        // beta.82: removed from Digital lineup (owner: keep Classic Chrome + Velvia only; rest cherry-picked from bastibe)
    ),
    GOLD_200(
        profileId = "kodak_gold_200",
        paperProfileId = "kodak_portra_endura",  // beta.79: was kodak_endura_premier - reference target_print for Gold IS portra_endura (only pairing mismatch of 18); softest still-paper shoulder (0.41 vs 0.30 stops measured)
        label = "Gold 200",
        iso = 200,
        accentArgb = 0xFFF2B134L,
        path = FilmPath.NEGATIVE_PRINT,
        altPaperProfileId = "kodak_endura_premier",  // beta.79: former primary kept as re-develop alt (harder Premier shoulder)
        // beta.77: hidden in Digital (owner lineup = Portra/Superia/Classic);
        // beta.74 warp10 pack retired for this slot (rebaked from film-lab LUT below);
        // legacy saved Mode B states re-develop with the new core.
        // post-beta.83 (local): restored to Digital with PoLUT datasheet-cascade
        // cube core (TomPoczos/PoLUT Gold200_Classic_Normal @8172157, GPL-3.0;
        // owner directive: online extraction as reference, Mode A explicitly
        // NOT the reference; shipped grid vs PoLUT cascade dE00 mean 0.19).
        simVerified = true,
        // post-beta.83 local (owner: autoshot-first app, JPEG used as-is):
        // Mode A default halation scale 3.0x the calibrated pack coefficient
        // (0.174) -- at 1.0x the renormalized Mode A form measured ~half
        // Mode B v2's encoded edge effect (Raw1 max +59 vs +125 codes),
        // reading weak for a no-edit workflow; 2.0x approved, then owner
        // raised to 3.0x after direct A/B renders (Raw1 edge max +98 codes,
        // Raw4 overcast unchanged). Mode B default stays 1.0x (v2 engine
        // coefficient; worker/sheet resolve Digital sentinel mode-aware).
        // Slider still per-photo adjustable; see VERIFY.md.
        halationScaleDefault = 3.0f,
        digitalHalationScaleDefault = 2.0f,
    ),
    FUJI_C200(
        profileId = "fujifilm_c200",
        paperProfileId = "fujifilm_crystal_archive_typeii",
        label = "Fuji C200",
        iso = 200,
        accentArgb = 0xFF4FAE7BL,
        path = FilmPath.NEGATIVE_PRINT,
    ),
    /**
     * Fujifilm Provia 100F (spektrafilm fujifilm_provia_100f, positive scan
     * Path P) — the real stock this slot bakes. Labelled "Classic Chrome"
     * since spec §9 (imagined-film placeholder for a Fuji X digital recipe);
     * corrected beta.80: that recipe name is shown only as the Digital-mode
     * simLabel, Physics mode names the actual film.
     */
    CLASSIC_CHROME(
        profileId = "fujifilm_provia_100f",
        paperProfileId = null,
        label = "Provia 100F",
        iso = 100,
        accentArgb = 0xFF8AA3ADL,
        path = FilmPath.POSITIVE_SCAN,
        simLabel = "Classic Chrome",
        halationScaleDefault = 0f,  // beta.82 T5: no analog halation on bastibe digital cores
        simVerified = true,  // beta.78: pevaPipe gentle; washed documentary character is intended (owner visual approval)
    ),
    // --- Added from the pinned spektrafilm tree (profile info.type/target_print verified
    // in data/profiles/*.json at the pin; see docs/VERIFY.md). Paper = target_print. ---
    EKTAR_100(
        profileId = "kodak_ektar_100",
        paperProfileId = "kodak_portra_endura",
        label = "Ektar 100",
        iso = 100,
        accentArgb = 0xFF5B8DEFL,
        path = FilmPath.NEGATIVE_PRINT,
    ),
    PORTRA_800(
        profileId = "kodak_portra_800",
        paperProfileId = "kodak_portra_endura",
        label = "Portra 800",
        iso = 800,
        accentArgb = 0xFFB07CC6L,
        path = FilmPath.NEGATIVE_PRINT,
    ),
    PRO_400H(
        profileId = "fujifilm_pro_400h",
        paperProfileId = "fujifilm_crystal_archive_typeii",
        label = "Pro 400H",
        iso = 400,
        accentArgb = 0xFF7FB5A8L,
        path = FilmPath.NEGATIVE_PRINT,
    ),
    VELVIA_100(
        profileId = "fujifilm_velvia_100",
        paperProfileId = null,
        label = "Velvia 100",
        iso = 100,
        accentArgb = 0xFF66BB6AL,
        path = FilmPath.POSITIVE_SCAN,
        halationScaleDefault = 0f,  // beta.82 T5
        simVerified = true,  // beta.82: bastibe velvia measured LUT core (beta.81); Digital lineup kept slot
    ),
    // --- Digital-only bastibe measured-LUT sims (beta.82, owner cherry-pick).
    // No spektrafilm film profile exists for these sims; packs_sim only. ---
    BASTIBE_PROVIA(
        profileId = "bastibe_provia",
        paperProfileId = null,
        label = "Provia",
        iso = 100,
        accentArgb = 0xFF5B8C5AL,
        halationScaleDefault = 0f,  // beta.82 T5
        path = FilmPath.POSITIVE_SCAN,
        simVerified = true,
        simOnly = true,
    ),
    BASTIBE_ASTIA(
        profileId = "bastibe_astia",
        paperProfileId = null,
        label = "Astia",
        iso = 100,
        accentArgb = 0xFFC98A9AL,
        halationScaleDefault = 0f,  // beta.82 T5
        path = FilmPath.POSITIVE_SCAN,
        simVerified = true,
        simOnly = true,
    ),
    BASTIBE_PRONEGHI(
        profileId = "bastibe_proneg_hi",
        paperProfileId = null,
        label = "Pro Neg Hi",
        iso = 400,
        accentArgb = 0xFFD9A05BL,
        halationScaleDefault = 0f,  // beta.82 T5
        path = FilmPath.NEGATIVE_PRINT,
        simVerified = true,
        simOnly = true,
    ),
    BASTIBE_PRONEGSTD(
        profileId = "bastibe_proneg_std",
        paperProfileId = null,
        label = "Pro Neg Std",
        iso = 400,
        accentArgb = 0xFFB9C4ADL,
        halationScaleDefault = 0f,  // beta.82 T5
        path = FilmPath.NEGATIVE_PRINT,
        simVerified = true,
        simOnly = true,
    ),
    KODACHROME_64(
        profileId = "kodak_kodachrome_64",
        paperProfileId = null,
        label = "Kodachrome 64",
        iso = 64,
        accentArgb = 0xFFE2574CL,
        path = FilmPath.POSITIVE_SCAN,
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
        path = FilmPath.NEGATIVE_PRINT,
    ),
    XTRA_400(
        profileId = "fujifilm_xtra_400",
        paperProfileId = "fujifilm_crystal_archive_typeii",
        label = "X-Tra 400",
        iso = 400,
        accentArgb = 0xFF4A90D9L,
        path = FilmPath.NEGATIVE_PRINT,
        // beta.82: removed from Digital lineup (owner: keep Classic Chrome + Velvia only; rest cherry-picked from bastibe)
    ),
    ULTRAMAX_400(
        profileId = "kodak_ultramax_400",
        paperProfileId = "kodak_portra_endura",
        label = "Ultramax 400",
        iso = 400,
        accentArgb = 0xFFFF8A3DL,
        path = FilmPath.NEGATIVE_PRINT,
    ),
    EKTACHROME_100(
        profileId = "kodak_ektachrome_100",
        paperProfileId = null,
        label = "Ektachrome 100",
        iso = 100,
        accentArgb = 0xFF7DD3FCL,
        path = FilmPath.POSITIVE_SCAN,
    ),
    VISION3_50D(
        profileId = "kodak_vision3_50d",
        paperProfileId = "kodak_2383",
        label = "Vision3 50D",
        iso = 50,
        accentArgb = 0xFF9FB6C3L,
        path = FilmPath.NEGATIVE_PRINT,
        altPaperProfileId = "kodak_portra_endura",
    ),
    VISION3_250D(
        profileId = "kodak_vision3_250d",
        paperProfileId = "kodak_2383",
        label = "Vision3 250D",
        iso = 250,
        accentArgb = 0xFF7FA6B8L,
        path = FilmPath.NEGATIVE_PRINT,
        altPaperProfileId = "kodak_portra_endura",
    ),
    VISION3_200T(
        profileId = "kodak_vision3_200t",
        paperProfileId = "kodak_2383",
        label = "Vision3 200T",
        iso = 200,
        accentArgb = 0xFFD9A05AL,
        path = FilmPath.NEGATIVE_PRINT,
        altPaperProfileId = "kodak_portra_endura",
    ),
    VISION3_500T(
        profileId = "kodak_vision3_500t",
        paperProfileId = "kodak_2383",
        label = "Vision3 500T",
        iso = 500,
        accentArgb = 0xFFE08A3CL,
        path = FilmPath.NEGATIVE_PRINT,
        altPaperProfileId = "kodak_portra_endura",
    ),
    VERITA_200D(
        profileId = "kodak_verita_200d",
        paperProfileId = "kodak_2383",
        label = "Verita 200D",
        iso = 200,
        accentArgb = 0xFFE4572EL,
        path = FilmPath.NEGATIVE_PRINT,
        altPaperProfileId = "kodak_portra_endura",
    );

    /** Edge-print label echoing film rebate markings (spec §11.3), e.g. "PORTRA 400 ▸ 14 ▸ 14A". */
    fun edgePrint(frameNumber: Int): String = "${label.uppercase(java.util.Locale.US)} ▸ $frameNumber ▸ ${frameNumber}A"

    /** Print papers offered for this stock in re-develop (default + optional alternate). */
    fun paperOptions(): List<String> = listOfNotNull(paperProfileId, altPaperProfileId)

    /** Effective Digital-mode halation default (see digitalHalationScaleDefault). */
    val digitalHalationScaleEff: Float
        get() = digitalHalationScaleDefault ?: if (halationScaleDefault == 0f) 0f else 1f

    /** Name shown in pickers for the given engine mode (beta.80: only the
     *  Provia slot differs - "Classic Chrome" recipe name in Digital). */
    fun displayLabel(digitalSim: Boolean): String = if (digitalSim) simLabel ?: label else label

    /** beta.83: nearest equivalent stock in the other engine mode, for
     *  cross-mode re-develop (same DNG). Self when visible in target mode. */
    fun counterpartForMode(digital: Boolean): Film = if (digital) when (this) {
        CLASSIC_CHROME, VELVIA_100 -> this
        PORTRA_400, PRO_400H -> BASTIBE_PRONEGHI
        PORTRA_160 -> BASTIBE_PRONEGSTD
        FUJI_C200, EKTACHROME_100 -> BASTIBE_ASTIA
        else -> visibleFilms(true).firstOrNull() ?: this
    } else when (this) {
        BASTIBE_PROVIA -> CLASSIC_CHROME
        BASTIBE_ASTIA -> EKTACHROME_100
        BASTIBE_PRONEGHI -> PORTRA_400
        BASTIBE_PRONEGSTD -> PORTRA_160
        else -> if (simOnly) PORTRA_400 else this
    }

    companion object {
        /** Stocks selectable in the given engine mode (beta.73: Digital Sim
         *  lists only simVerified stocks; Spektrafilm lists all). */
        fun visibleFilms(digitalSim: Boolean): List<Film> =
            if (digitalSim) entries.filter { it.simVerified } else entries.filter { !it.simOnly }

        /** Match a stored display label (EXIF/sidecar/roll meta) back to a
         *  stock, either mode's name - old photos labelled "Classic Chrome"
         *  resolve to the Provia slot via its simLabel (beta.80). */
        fun fromLabel(s: String?): Film? =
            if (s == null) null else entries.firstOrNull { it.label == s || it.simLabel == s }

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
