package app.chompass.services.ai

import android.app.Application
import app.chompass.data.PreferencesStore
import app.chompass.models.NutrientSourceKind
import app.chompass.services.grounding.DatabaseSearchResult
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Batch logging: one user turn that names several foods must keep every
 * proposal so the app can confirm them together ("100 g de arroz, 100 g de pão
 * e 100 g de chocolate" → three proposals, one card).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class CoachBatchProposalTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun hit(id: String, name: String, kcal: Double) = DatabaseSearchResult(
        sourceKind = NutrientSourceKind.TACO,
        sourceId = id,
        name = name,
        servingGrams = 100.0,
        caloriesPerServing = kcal,
        proteinPerServing = 2.0,
        carbsPerServing = 20.0,
        fatPerServing = 1.0,
    )

    private fun tools(cache: MutableMap<String, DatabaseSearchResult>) = CoachTools(
        weights = emptyList(),
        bodyFats = emptyList(),
        foods = emptyList(),
        foodAnalysisService = FoodAnalysisService(PreferencesStore(context), keyLookup = { "test-key" }),
        searchCache = cache,
    )

    @Test
    fun proposeLogFood_twice_keepsBothProposalsInOrder() = runBlocking {
        val cache = linkedMapOf(
            "TACO:3" to hit("3", "Arroz, tipo 1, cozido", 128.26),
            "TACO:53" to hit("53", "Pão, trigo, francês", 299.81),
        )
        val tool = tools(cache)

        val first = tool.execute(
            "propose_log_food",
            JSONObject().put("food_id", "TACO:3").put("quantity_grams", 100),
        )
        val second = tool.execute(
            "propose_log_food",
            JSONObject().put("food_id", "TACO:53").put("quantity_grams", 50),
        )

        assertEquals(true, JSONObject(first).optBoolean("proposed"))
        assertEquals(true, JSONObject(second).optBoolean("proposed"))
        assertEquals(2, tool.lastFoodProposals.size)
        assertEquals(
            listOf("Arroz, tipo 1, cozido", "Pão, trigo, francês"),
            tool.lastFoodProposals.map { it.name },
        )
        assertEquals(128, tool.lastFoodProposals[0].calories)
        assertEquals(150, tool.lastFoodProposals[1].calories)
        // lastProposal still points at the most recent one (weight/water compat).
        assertEquals("Pão, trigo, francês", (tool.lastProposal as CoachProposal.Food).entry.name)
    }

    @Test
    fun plausibleMatch_decidesWhenToResearchTheWeb() {
        val tool = tools(linkedMapOf())
        val unrelated = DatabaseSearchResult(
            sourceKind = NutrientSourceKind.USDA,
            sourceId = "1",
            name = "Bread, average",
            servingGrams = 100.0,
            caloriesPerServing = 264.0,
        )
        val plausible = DatabaseSearchResult(
            sourceKind = NutrientSourceKind.TACO,
            sourceId = "53",
            name = "Pão, trigo, francês",
            servingGrams = 100.0,
            caloriesPerServing = 299.8,
        )
        assertFalse(tool.hasPlausibleMatch(listOf(unrelated), "pão thaburral"))
        assertTrue(tool.hasPlausibleMatch(listOf(plausible), "pão thaburral"))
        assertFalse(tool.hasPlausibleMatch(emptyList(), "pão"))

        // Same secondary word ("frango"), different dish: the web must run.
        val empada = DatabaseSearchResult(
            sourceKind = NutrientSourceKind.TACO,
            sourceId = "389",
            name = "Empada de frango, pré-cozida, assada",
            servingGrams = 100.0,
            caloriesPerServing = 358.2,
        )
        val coxinha = DatabaseSearchResult(
            sourceKind = NutrientSourceKind.TACO,
            sourceId = "386",
            name = "Coxinha de frango, frita",
            servingGrams = 100.0,
            caloriesPerServing = 283.0,
        )
        assertFalse(tool.hasPlausibleMatch(listOf(empada, coxinha), "empadão de frango"))
        assertTrue(tool.hasPlausibleMatch(listOf(empada), "empada de frango"))
    }

    @Test
    fun proposeLogFood_mixedWithWeight_keepsFoodListIntact() = runBlocking {
        val cache = linkedMapOf("TACO:3" to hit("3", "Arroz, tipo 1, cozido", 128.26))
        val tool = tools(cache)

        tool.execute("propose_log_food", JSONObject().put("food_id", "TACO:3").put("quantity_grams", 100))
        tool.execute("propose_log_weight", JSONObject().put("weight_kg", 80.5))

        assertEquals(1, tool.lastFoodProposals.size)
        assertEquals("Arroz, tipo 1, cozido", tool.lastFoodProposals.single().name)
    }
}