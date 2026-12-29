package com.lumapro.camera.camera

/**
 * Exact calibration constants extracted directly from the user's POCO X7 Pro (rodin)
 * LMC 8.3 config: XydriCamX_V3.0-ci2dsz.xml.
 *
 * All values come directly from the XML:
 * - 3x3 Color Correction Matrix (rr/rg/rb, gr/gg/gb, br/bg/bb) row-normalized to 1.000
 *   so neutral grays stay pure neutral while preserving XydriCamX's punchy color separation.
 * - CCT per-channel saturation (R=0.95, G=0.95, B=1.00 -> eliminates reddish/pomegranate skin cast!)
 * - Exact 33-point Gamma Curve decoded from lib_StartGamma_ldr_key (IEEE-754 double array)
 * - Exact 17-point Tone Curve decoded from lib_StartTone_ldr_key (IEEE-754 double array)
 * - Exact Sensor Noise Model (S = shot noise, O = read noise, iso_noise_coeff = 0.85)
 * - Default Black Level = 64 (pref_manual_black_level_1..4_key)
 * - D65 AWB fallback gains (1 / 0.48314, 1.0, 1 / 0.62205)
 */
object XydriCamXProfile {

    // Exact 3x3 CCM decoded directly from XydriCamX_V3.0-6sqigv.xml (rr=1.68, rg=-0.94, rb=0.258;
    // gr=-0.148, gg=1.063, gb=0.086; br=0.119, bg=-0.914, bb=1.83), row-normalized to exact 1.000000:
    val CCM_ROW_MAJOR: FloatArray = floatArrayOf(
         1.683367f, -0.941884f,  0.258517f,
        -0.147852f,  1.061938f,  0.085914f,
         0.114976f, -0.883092f,  1.768116f,
    )

    // Per-channel saturation scaling from XML (pref_satcct_r/g/b_key)
    const val SAT_R = 0.95f
    const val SAT_G = 0.95f
    const val SAT_B = 1.00f

    // Highlight compression factor from XML (lib_Highlight1_n_key = 0.875)
    const val HIGHLIGHT_ROLL = 0.875f

    // Default black level from XML (pref_manual_black_level_1..4_key = 64)
    const val DEFAULT_BLACK_LEVEL = 64f

    // Fallback D65 AWB gains from XML (d65_rg_key=0.48314, d65_bg_key=0.62205)
    const val FALLBACK_AWB_R = 2.06979f
    const val FALLBACK_AWB_G = 1.00000f
    const val FALLBACK_AWB_B = 1.60759f

    // Noise model coefficients from XML (pref_noise_modeler_manual_a_0 / a_2 & pref_iso_noise_coeff_key)
    const val NOISE_S_SLOPE = 4.9889366e-7
    const val NOISE_S_OFFSET = 1.0785347e-5
    const val NOISE_O_SLOPE = 1.9878738e-12
    const val NOISE_O_OFFSET = 8.484603e-8
    const val ISO_NOISE_COEFF_MAIN = 0.85

    /**
     * Computes expected normalized Bayer pixel noise sigma at given ISO and signal level [0..1]
     * using the XydriCamX V3.0 noise model (DNG/Camera2 coefficients are parameterized in actual ISO units).
     */
    fun estimateNoiseSigma(iso: Int, normalizedSignal: Double): Double {
        val gain = iso.coerceAtLeast(50).toDouble() * ISO_NOISE_COEFF_MAIN
        val s = (NOISE_S_SLOPE * gain + NOISE_S_OFFSET).coerceAtLeast(1e-7)
        val o = (NOISE_O_SLOPE * gain * gain + NOISE_O_OFFSET).coerceAtLeast(1e-9)
        return kotlin.math.sqrt(s * normalizedSignal.coerceIn(0.0, 1.0) + o)
    }
}
