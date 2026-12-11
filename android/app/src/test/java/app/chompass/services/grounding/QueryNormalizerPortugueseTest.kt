package app.chompass.services.grounding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueryNormalizerPortugueseTest {
    @Test
    fun translateToEnglish_mapsCommonFoods() {
        assertEquals("rice cooked", QueryNormalizer.translateToEnglish("arroz cozido"))
        assertEquals("beans", QueryNormalizer.translateToEnglish("feijão"))
        assertEquals("bread", QueryNormalizer.translateToEnglish("pão"))
    }

    @Test
    fun translateToEnglish_keepsUntranslatedBrandTokens() {
        assertEquals("mayonnaise hellmann s", QueryNormalizer.translateToEnglish("maionese Hellmann's"))
    }

    @Test
    fun translateToEnglish_returnsNullWhenNothingMatches() {
        assertNull(QueryNormalizer.translateToEnglish("Hellmann's light"))
    }
}