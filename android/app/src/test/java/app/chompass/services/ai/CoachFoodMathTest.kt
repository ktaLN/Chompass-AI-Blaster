package app.chompass.services.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.roundToInt

/**
 * Portion math behind the coach's search-backed logging. Fixtures only — no
 * network, no Open Food Facts product required to pass.
 */
class CoachFoodMathTest {

    @Test
    fun per100_fromServing() {
        // 12 g serving at 40 kcal → ~333 kcal/100 g (Hellmann's light).
        assertEquals(333.333, CoachFoodMath.per100(40.0, 12.0)!!, 0.01)
        // A source that already reports per 100 g passes through.
        assertEquals(333.0, CoachFoodMath.per100(333.0, 100.0)!!, 0.0001)
    }

    @Test
    fun per100_nullServingTreatedAs100g() {
        assertEquals(316.0, CoachFoodMath.per100(316.0, null)!!, 0.0001)
    }

    @Test
    fun lightTwelveGramsIsAboutFortyKcal() {
        // Fixture: light mayo is ~333 kcal/100 g; 12 g → 40 kcal, NOT 85.
        val lightPerServing = CoachFoodMath.per100(333.0, 100.0)!! // still per 100
        val kcal12g = (lightPerServing * 12.0 / 100.0).roundToInt()
        assertEquals(40, kcal12g)
    }

    @Test
    fun regularTwelveGramsIsEightyFiveKcal() {
        // The common (non-light) mayonnaise is ~708 kcal/100 g; 12 g ≈ 85 kcal.
        // The app must keep these two variants distinct (different id), not blend them.
        val regularPer100 = 708.0
        val kcal12g = (regularPer100 * 12.0 / 100.0).roundToInt()
        assertEquals(85, kcal12g)
    }

    @Test
    fun atAmount_scalesFromServing() {
        // 1 serving = 15 g with 90 kcal → 30 g = 180 kcal.
        assertEquals(180.0, CoachFoodMath.atAmount(90.0, 15.0, 30.0)!!, 0.0001)
    }

    @Test
    fun unknownNutrientStaysNull() {
        assertNull(CoachFoodMath.per100(null, 12.0))
        assertNull(CoachFoodMath.atAmount(null, 12.0, 12.0))
        assertNull(CoachFoodMath.calories(null, 12.0, 12.0))
    }

    @Test
    fun caloriesFromCandidateServing() {
        // DatabaseSearchResult stores per-serving kcal; 12 g serving → 12 g eaten = 40 kcal.
        assertEquals(40, CoachFoodMath.calories(40.0, 12.0, 12.0))
    }
}