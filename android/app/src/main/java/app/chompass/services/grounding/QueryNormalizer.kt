package app.chompass.services.grounding

import java.util.Locale

/**
 * Shared pre-retrieval query normalization for USDA / history search.
 * Keep in sync with `docs/benchmarks/food_accuracy/query_normalize.py`.
 */
object QueryNormalizer {
    private val SYNONYMS = mapOf(
        "yoghurt" to "yogurt",
        "yoghourt" to "yogurt",
        "brezel" to "pretzel",
        "laugenbrezel" to "pretzel",
        "aubergine" to "eggplant",
        "courgette" to "zucchini",
        "mince" to "ground",
        "minced" to "ground",
        "capsicum" to "pepper",
        "coriander" to "cilantro",
        "biscuit" to "cookie",
        "chips" to "fries",
        "prawn" to "shrimp",
        "prawns" to "shrimp",
    )

    private val UNIT_NOISE = setOf(
        "g", "gram", "grams", "kg", "mg", "ml", "l", "liter", "litre",
        "oz", "ounce", "ounces", "lb", "pound", "pounds",
        "cup", "cups", "tbsp", "tablespoon", "tablespoons",
        "tsp", "teaspoon", "teaspoons", "slice", "slices",
        "piece", "pieces", "serving", "servings",
        "large", "medium", "small", "can", "cans", "bottle",
        "glass", "glasses", "scoop", "scoops", "bar", "bars",
        "half", "quarter", "approx", "approximately", "about",
    )

    private val NUM = Regex("^\\d+([./]\\d+)?$")

    fun tokenize(text: String): List<String> =
        text.lowercase(Locale.US)
            .map { if (it.isLetterOrDigit()) it else ' ' }
            .joinToString("")
            .split(Regex("\\s+"))
            .filter { it.length >= 2 }

    fun normalizeTokens(
        text: String,
        stripUnits: Boolean = true,
        applySynonyms: Boolean = true,
    ): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in tokenize(text)) {
            if (stripUnits && (NUM.matches(raw) || raw in UNIT_NOISE)) continue
            val tok = if (applySynonyms) SYNONYMS[raw] ?: raw else raw
            out += tok
        }
        return out.toList()
    }

    fun normalizeQuery(text: String): String =
        normalizeTokens(text).joinToString(" ")

    /** Strip quantity/unit noise from a brand+name+preparation search string. */
    fun searchQuery(vararg parts: String?): String =
        normalizeQuery(parts.filterNotNull().joinToString(" "))

    /**
     * Portuguese → English token map used as an *extra* query for the
     * English/German offline tables. The primary query keeps the original
     * language (TACO matches in pt-BR); this translation is only a second shot
     * for "arroz branco" when USDA/Swiss returned nothing.
     */
    private val PT_EN: Map<String, String> = mapOf(
        "arroz" to "rice", "feijao" to "beans", "pao" to "bread",
        "branco" to "white", "integral" to "whole",
        "leite" to "milk", "queijo" to "cheese", "ovo" to "egg",
        "frango" to "chicken", "carne" to "meat", "peixe" to "fish",
        "porco" to "pork", "bovina" to "beef", "suina" to "pork",
        "banana" to "banana", "maca" to "apple", "laranja" to "orange",
        "uva" to "grape", "manga" to "mango", "abacaxi" to "pineapple",
        "morango" to "strawberry", "melancia" to "watermelon",
        "batata" to "potato", "tomate" to "tomato", "cebola" to "onion",
        "alho" to "garlic", "cenoura" to "carrot", "brocolis" to "broccoli",
        "couve" to "kale", "alface" to "lettuce", "abobora" to "pumpkin",
        "abobrinha" to "zucchini", "pepino" to "cucumber", "pimentao" to "pepper",
        "mandioca" to "cassava", "batata-doce" to "sweet potato",
        "farinha" to "flour", "acucar" to "sugar", "sal" to "salt",
        "azeite" to "olive oil", "oleo" to "oil", "manteiga" to "butter",
        "margarina" to "margarine", "iogurte" to "yogurt", "aveia" to "oats",
        "maionese" to "mayonnaise",
        "milho" to "corn", "trigo" to "wheat", "massa" to "pasta",
        "macarrao" to "pasta", "bolo" to "cake", "biscoito" to "cookie",
        "chocolate" to "chocolate", "cafe" to "coffee", "suco" to "juice",
        "refrigerante" to "soda", "cerveja" to "beer", "vinho" to "wine",
        "mel" to "honey", "amendoim" to "peanut", "castanha" to "nut",
        "noz" to "walnut", "semente" to "seed", "peito" to "breast",
        "coxa" to "thigh", "file" to "fillet", "moida" to "ground",
        "cru" to "raw", "cozido" to "cooked", "cozida" to "cooked",
        "frito" to "fried", "frita" to "fried", "assado" to "roasted",
        "grelhado" to "grilled", "refogado" to "sauteed",
        "desnatado" to "skim", "sem" to "without",
        "com" to "with", "light" to "light",
    )

    /** Accent-fold helper (kept local so this file has no package deps). */
    private fun fold(text: String): String {
        val decomposed = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
        return buildString(decomposed.length) {
            for (ch in decomposed) {
                if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) append(ch)
            }
        }.lowercase(Locale.US)
    }

    /**
     * Translate a Portuguese query into English tokens for USDASwiss, keeping
     * unknown tokens (brands) verbatim. Returns null when nothing translated,
     * so callers skip a redundant query.
     */
    fun translateToEnglish(text: String): String? {
        var translated = false
        val out = mutableListOf<String>()
        for (token in fold(text).split(Regex("[^\\p{L}\\p{N}]+"))) {
            if (token.isBlank()) continue
            val mapped = PT_EN[token]
            if (mapped != null && mapped != token) {
                translated = true
                out += mapped
            } else {
                out += token
            }
        }
        if (!translated) return null
        return out.joinToString(" ")
    }
}
