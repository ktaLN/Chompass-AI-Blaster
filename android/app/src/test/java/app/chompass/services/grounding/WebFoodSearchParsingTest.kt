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
    fun sourceId_isStableAndDistinctFromDatabaseIds() {
        val a = WebFoodHit("Arroz", "https://example.com/arroz", 128.0, null, null, null)
        val b = WebFoodHit("Arroz", "https://example.com/arroz", 130.0, null, null, null)
        assertEquals(a.sourceId(), b.sourceId())
        assertEquals(true, a.sourceId().startsWith("web:"))
    }
}