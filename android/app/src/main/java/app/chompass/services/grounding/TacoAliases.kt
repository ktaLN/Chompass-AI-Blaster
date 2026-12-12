package app.chompass.services.grounding

import java.text.Normalizer
import java.util.Locale

/**
 * Portuguese query shaping for the TACO index. TACO names are written as
 * "Arroz, tipo 1, cozido" — food base, then qualifiers, then preparation — and
 * Brazilian users type it in a different order ("arroz branco", "feijão
 * carioca"). Matching therefore runs on accent-folded tokens with a small alias
 * map for regional names and for "branco" (polished rice in TACO is "tipo 1/2").
 */
object TacoAliases {
    /** Words that carry no matching value in a food query. */
    private val STOPWORDS = setOf(
        "de", "da", "do", "das", "dos", "com", "sem", "e", "ou", "em",
        "um", "uma", "uns", "umas", "ao", "aos", "na", "no", "nas", "nos",
        "para", "por", "the", "of", "with", "and", "a", "o", "as", "os",
    )

    private val NUM = Regex("\\d+([.,]\\d+)?")

    /** Unit/quantity noise, same spirit as [QueryNormalizer]'s list. */
    private val UNIT_NOISE = setOf(
        "g", "grama", "gramas", "gram", "grams", "kg", "mg", "ml", "l", "litro",
        "litros", "colher", "colheres", "copo", "copos", "xicara", "xicaras",
        "fatia", "fatias", "porcao", "porcoes", "unidade", "unidades", "pote",
        "lata", "garrafa", "sache", "pacote", "aproximadamente", "cerca",
    )

    /**
     * Single-token aliases, accent-folded. Keys and values are lower-case and
     * already folded. Order matters only for test readability.
     */
    private val TOKEN_ALIASES: Map<String, String> = mapOf(
        "bolacha" to "biscoito",
        "aipim" to "mandioca",
        "macaxeira" to "mandioca",
        "mexerica" to "tangerina",
        "bergamota" to "tangerina",
        "kibe" to "quibe",
        "mucarela" to "mussarela",
        "moido" to "moida",
        // TACO stores `preparo` in the masculine ("cozido"), even for feminine
        // names ("Batata, inglesa, cozida"); fold the query the same way.
        "cozida" to "cozido",
        "crua" to "cru",
        "frita" to "frito",
        "assada" to "assado",
        "grelhada" to "grelhado",
        "refogada" to "refogado",
        "torrada" to "torrado",
        "enlatada" to "enlatado",
        "desidratada" to "desidratado",
        "defumada" to "defumado",
        "congelada" to "congelado",
        "industrializada" to "industrializado",
        "pronta" to "pronto",
    )

    /** Prep words TACO publishes in its `preparo` column. */
    val PREPARATIONS = setOf(
        "cru", "crua", "cozido", "cozida", "grelhado", "grelhada", "frito",
        "frita", "assado", "assada", "refogado", "refogada", "torrado",
        "torrada", "saute", "enlatado", "enlatada", "desidratado",
        "desidratada", "defumado", "defumada", "congelado", "congelada",
        "industrializado", "industrializada", "pronto", "pronta",
    )

    /** Fold accents and case so "pão" and "pao" match the same row. */
    fun fold(text: String): String {
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        val withoutMarks = buildString(decomposed.length) {
            for (ch in decomposed) {
                if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) append(ch)
            }
        }
        return withoutMarks.lowercase(Locale.ROOT)
    }

    /** Accent-folded tokens with stopwords/units removed and aliases applied. */
    fun tokenize(text: String): List<String> {
        val raw = fold(text)
            .map { if (it.isLetterOrDigit()) it else ' ' }
            .joinToString("")
            .split(Regex("\\s+"))
            .filter { it.length >= 2 && it !in STOPWORDS && it !in UNIT_NOISE && !NUM.matches(it) }
        val out = LinkedHashSet<String>()
        for (token in raw) {
            // Polished rice is "tipo 1"/"tipo 2" in TACO, but "branco" stays
            // literal for everything else ("Feijão, branco, cozido").
            val mapped = if (token == "branco" && "arroz" in raw) "tipo"
            else TOKEN_ALIASES[token] ?: token
            out += mapped
        }
        return out.toList()
    }

    /** True when [tokens] already name a preparation (cru, cozido, ...). */
    fun preparationOf(tokens: List<String>): String? =
        tokens.firstOrNull { it in PREPARATIONS }

    /**
     * Preparation a cooked-food query implies when the user did not say one.
     * Returning "cozido" only ranks cooked rows above raw ones; it never filters
     * raw rows out, so an explicit "cru" query still works.
     */
    fun impliedPreparation(tokens: List<String>): String? {
        val cooked = setOf("cozido", "cozida", "grelhado", "grelhada", "assado", "assada", "refogado", "refogada")
        return if (tokens.none { it in PREPARATIONS }) cooked.first() else null
    }
}