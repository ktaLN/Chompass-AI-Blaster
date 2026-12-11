package app.chompass.services.grounding

import android.app.Application
import app.chompass.models.NutrientSourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.math.roundToInt

/**
 * Offline TACO lookup over the real bundled SQLite asset. Covers the case that
 * started this: "arroz branco" must resolve to cooked polished rice (~128 kcal)
 * and not to the raw grain (~358 kcal).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class TacoFoodIndexTest {
    private val context = RuntimeEnvironment.getApplication()
    private val index by lazy { TacoFoodIndex(context) }

    @Test
    fun search_arrozBrancoCozido_prefersCookedPolishedRice() {
        val hits = index.search("arroz branco cozido", limit = 5)
        assertTrue("expected TACO rice hits, got $hits", hits.isNotEmpty())
        val first = hits.first()
        assertTrue("expected a cooked rice first, got ${first.name}", first.name.contains("cozido"))
        assertTrue("expected polished rice, got ${first.name}", first.name.contains("tipo"))
        val kcal = first.calories ?: 0.0
        assertEquals(128.0, kcal, 12.0)
    }

    @Test
    fun search_arrozBranco_keepsRawGrainOutOfTopHits() {
        val hits = index.search("arroz branco", limit = 2)
        assertTrue(hits.isNotEmpty())
        assertTrue(
            "raw grain must not lead for a cooked-dish query: ${hits.map { it.name }}",
            hits.none { it.name.contains(", cru") },
        )
    }

    @Test
    fun search_paoFrances_matchesBread() {
        val hits = index.search("pão francês", limit = 3)
        assertTrue("expected bread, got $hits", hits.any { it.name.contains("Pão") })
        assertEquals("Pão, trigo, francês", hits.first().name)
    }

    @Test
    fun search_feijaoCarioca_matchesBeans() {
        val hits = index.search("feijão carioca", limit = 3)
        assertTrue("expected beans, got $hits", hits.any { it.name.contains("Feijão") })
    }

    @Test
    fun toFoodAnalysis_scalesAndTagsTacoProvenance() {
        val record = index.search("arroz branco cozido", limit = 1).first()
        val analysis = record.toFoodAnalysis(grams = 100.0, datasetVersion = index.version())

        assertEquals(record.calories!!.roundToInt(), analysis.calories)
        val grounding = analysis.grounding!!
        assertEquals(NutrientSourceKind.TACO, grounding.sourceKind)
        assertEquals("taco-4ed:${record.id}", grounding.identityEvidence)
        assertEquals(record.id.toString(), grounding.sourceId)
    }

    @Test
    fun getById_roundTripsARow() {
        val record = index.search("arroz branco cozido", limit = 1).first()
        val again = index.getById(record.id)
        assertEquals(record.name, again?.name)
    }
}