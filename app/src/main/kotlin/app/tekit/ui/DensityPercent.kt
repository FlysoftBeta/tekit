package app.tekit.ui

import kotlin.math.roundToInt

/**
 * The pure part of the display-density UI: the adjustable percentage range, the target dpi for one
 * percentage and the percentage the current density represents.
 */
object DensityPercent {
    const val MIN: Int = 70
    const val MAX: Int = 150
    const val DEFAULT: Int = 100

    /** Keeps a selected percentage inside the range the buttons offer. */
    fun clamp(percent: Int): Int = percent.coerceIn(MIN, MAX)

    /**
     * The density to request for [percent] of [baseline]. The result is rounded to the nearest dpi;
     * the percentage is clamped first, so 100 is the identity and the result never leaves
     * [MIN]..[MAX] percent of the baseline.
     */
    fun targetDensity(baseline: Int, percent: Int): Int {
        require(baseline > 0) { "baseline density must be positive but is $baseline" }
        return (baseline * clamp(percent) / 100.0).roundToInt()
    }

    /**
     * The percentage [density] represents of [baseline], rounded and kept inside [MIN]..[MAX] so a
     * density the UI did not set cannot push the selection out of the button range.
     */
    fun percentOf(baseline: Int, density: Int): Int {
        if (baseline <= 0 || density <= 0) return DEFAULT
        return clamp((density * 100.0 / baseline).roundToInt())
    }
}
