package app.chompass.services.ai

import kotlin.math.roundToInt

/**
 * Pure per-100 g math for the coach's food-search flow, kept out of the Android
 * plumbing so it is unit-testable on the JVM.
 *
 * A [app.chompass.services.grounding.DatabaseSearchResult] carries macros for a
 * "serving" of [servingGrams] grams. When that is unknown the source already
 * reported per 100 g (Swiss), so we fall back to 100.
 */
internal object CoachFoodMath {
    /** A per-serving value re-expressed per 100 g. Null stays null (unknown ≠ 0). */
    fun per100(perServing: Double?, servingGrams: Double?): Double? {
        val grams = servingGrams?.takeIf { it > 0 } ?: 100.0
        return perServing?.let { it * 100.0 / grams }
    }

    /** A per-serving value scaled to the grams actually eaten. */
    fun atAmount(perServing: Double?, servingGrams: Double?, eatenGrams: Double): Double? {
        val per100 = per100(perServing, servingGrams) ?: return null
        return per100 * eatenGrams / 100.0
    }

    /** Whole-calorie figure for [eatenGrams], or null when the source has none. */
    fun calories(perServingKcal: Double?, servingGrams: Double?, eatenGrams: Double): Int? =
        atAmount(perServingKcal, servingGrams, eatenGrams)?.roundToInt()
}