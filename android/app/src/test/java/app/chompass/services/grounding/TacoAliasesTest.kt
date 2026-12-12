package app.chompass.services.grounding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TacoAliasesTest {
    @Test
    fun fold_stripsAccentsAndCase() {
        assertEquals("pao de queijo", TacoAliases.fold("Pão de Queijo"))
        assertEquals("macarrao", TacoAliases.fold("Macarrão"))
    }

    @Test
    fun tokenize_dropsStopwordsAndMapsRegionalNames() {
        assertEquals(listOf("arroz", "tipo"), TacoAliases.tokenize("arroz branco"))
        assertEquals(listOf("feijao", "branco"), TacoAliases.tokenize("feijão branco"))
        assertEquals(listOf("mandioca"), TacoAliases.tokenize("aipim"))
        assertEquals(listOf("biscoito"), TacoAliases.tokenize("bolacha"))
        assertEquals(listOf("tangerina"), TacoAliases.tokenize("mexerica"))
        assertEquals(listOf("quibe"), TacoAliases.tokenize("kibe"))
    }

    @Test
    fun tokenize_dropsUnitsButKeepsPreparation() {
        assertEquals(listOf("arroz", "cozido"), TacoAliases.tokenize("100 g de arroz cozido"))
    }

    @Test
    fun preparationOf_findsExplicitPreparation() {
        assertEquals("cru", TacoAliases.preparationOf(TacoAliases.tokenize("arroz cru")))
        assertNull(TacoAliases.preparationOf(TacoAliases.tokenize("arroz")))
    }

    @Test
    fun impliedPreparation_defaultsToCookedWithoutOverridingExplicitRaw() {
        assertEquals("cozido", TacoAliases.impliedPreparation(TacoAliases.tokenize("arroz")))
        assertNull(TacoAliases.impliedPreparation(TacoAliases.tokenize("arroz cru")))
    }
}