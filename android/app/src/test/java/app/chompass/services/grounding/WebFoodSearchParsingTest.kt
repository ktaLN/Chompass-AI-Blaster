package app.chompass.services.grounding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WebFoodSearchParsingTest {
    @Test
    fun parsePer100g_extractsEnergyAndMacrosFromATablePage() {
        val text = "Arroz branco cozido: 128 kcal por 100 g, 2,5 g de proteína, " +
            "28 g de carboidratos e 0,2 g de gorduras totais."
        val parsed = WebFoodSearch.parsePer100g(text)
        assertNotNull(parsed)
        assertEquals(128.0, parsed!!.kcal!!, 0.001)
        assertEquals(2.5, parsed.protein!!, 0.001)
        assertEquals(28.0, parsed.carbs!!, 0.001)
        assertEquals(0.2, parsed.fat!!, 0.001)
    }

    @Test
    fun parsePer100g_rejectsPerServingText() {
        val text = "Uma porção de 200 g tem 320 kcal, 12 g de proteína e 40 g de carboidratos."
        assertNull(WebFoodSearch.parsePer100g(text))
    }

    @Test
    fun parsePer100g_rejectsImplausibleEnergy() {
        val text = "100 g de tempero: 1200 kcal e 2 g de proteína."
        assertNull(WebFoodSearch.parsePer100g(text))
    }

    @Test
    fun parsePer100g_readsFatSecretTableAbbreviations() {
        val text = "Empadão de Frango (caseiro) por 100g - Calorias: 251kcal | " +
            "Gord: 12,70g | Carbs: 13,20g | Prot: 17,40g"
        val parsed = WebFoodSearch.parsePer100g(text)!!
        assertEquals(251.0, parsed.kcal!!, 0.001)
        assertEquals(12.7, parsed.fat!!, 0.001)
        assertEquals(13.2, parsed.carbs!!, 0.001)
        assertEquals(17.4, parsed.protein!!, 0.001)
    }

    @Test
    fun parsePortionTo100g_convertsAPortionLine() {
        val text = "Empadão de Frango por 1 porção (200g) - Calorias: 343kcal | Gord: 18,60g"
        val parsed = WebFoodSearch.parsePortionTo100g(text)
        assertEquals(171.5, parsed!!.kcal!!, 0.5)
    }

    @Test
    fun parsePortionTo100g_needsAPortionMarker() {
        val text = "300g de massa com 400kcal"
        assertNull(WebFoodSearch.parsePortionTo100g(text))
    }

    @Test
    fun median_usesTheMiddleOfTheSample() {
        val values = listOf(171.0, 176.0, 200.0, 202.0, 251.0, 287.0, 297.0)
        assertEquals(202.0, WebFoodSearch.median(values)!!, 0.001)
        assertEquals(188.0, WebFoodSearch.median(listOf(176.0, 200.0))!!, 0.001)
        assertNull(WebFoodSearch.median(emptyList()))
    }

    @Test
    fun queryVariants_arePlainThenNutrition() {
        assertEquals(
            listOf("empadão de frango", "empadão de frango calorias por 100 g"),
            WebFoodSearch.queryVariants("empadão de frango"),
        )
    }

    @Test
    fun fromWebResearch_keepsTheMedianTheRangeAndEverySource() {
        val research = WebFoodSearch.Research(
            query = "empadão de frango",
            samples = listOf(
                WebFoodSearch.WebSample("https://a.example/empadao", 251.0, 17.4, 13.2, 12.7),
                WebFoodSearch.WebSample("https://b.example/empadao", 297.0),
            ),
            medianKcalPer100g = 274.0,
            medianProteinPer100g = 17.4,
            medianCarbsPer100g = 13.2,
            medianFatPer100g = 12.7,
            lowKcalPer100g = 251.0,
            highKcalPer100g = 297.0,
            snippets = emptyList(),
        )
        val result = DatabaseSearchResult.fromWebResearch(research)!!
        assertEquals(app.chompass.models.NutrientSourceKind.MODEL_ESTIMATE, result.sourceKind)
        assertEquals(274.0, result.caloriesPerServing!!, 0.001)
        assertEquals("https://a.example/empadao", result.sourceUrl)
        assertEquals(2, result.sourceUrls.size)
        assertEquals(2, result.sampleCount)
        assertEquals(251.0, result.rangeLowPer100g!!, 0.001)
        assertEquals(297.0, result.rangeHighPer100g!!, 0.001)
    }

    @Test
    fun sourceId_isStableAndDistinctFromDatabaseIds() {
        val a = WebFoodHit("Arroz", "https://example.com/arroz", 128.0, null, null, null)
        val b = WebFoodHit("Arroz", "https://example.com/arroz", 130.0, null, null, null)
        assertEquals(a.sourceId(), b.sourceId())
        assertEquals(true, a.sourceId().startsWith("web:"))
    }
}