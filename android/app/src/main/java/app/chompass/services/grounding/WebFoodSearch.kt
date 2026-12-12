package app.chompass.services.grounding

import app.chompass.data.KeyStore
import app.chompass.data.PreferencesStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

private val DEFAULT_WEB_CLIENT: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(12, TimeUnit.SECONDS)
    .build()

/**
 * Last-resort web estimate for foods that no bundled table has (regional dishes,
 * restaurant plates). Calls Tavily's search endpoint with the key the user
 * pasted in Settings, and only promotes a page to a candidate when it states a
 * per-100 g energy value. Everything it returns is an *estimate with a source
 * URL* — never a label.
 */
class WebFoodSearch(
    private val prefs: PreferencesStore,
    private val keyStore: KeyStore,
    private val client: OkHttpClient = DEFAULT_WEB_CLIENT,
) {
    fun apiKey(): String? = keyStore.load(KEYSTORE_KEY)

    suspend fun isEnabled(): Boolean = prefs.webFoodSearchEnabled.first()

    /** Structured per-100 g candidates plus the raw snippets for the model. */
    data class Outcome(
        val hits: List<WebFoodHit>,
        val snippets: List<String>,
        val unreachable: Boolean = false,
    )

    /** One page's per-100 g values, kept with its URL. */
    data class WebSample(
        val url: String,
        val kcalPer100g: Double,
        val proteinPer100g: Double? = null,
        val carbsPer100g: Double? = null,
        val fatPer100g: Double? = null,
    )

    /**
     * Aggregated web lookup for an item no bundled table has. Runs a couple of
     * query variants, keeps every page that states per-100 g values (or a
     * portion whose weight is given), and returns the median with the spread
     * and the source list — the same shape a person produces from a handful of
     * nutrition pages.
     */
    data class Research(
        val query: String,
        val samples: List<WebSample>,
        val medianKcalPer100g: Double?,
        val medianProteinPer100g: Double?,
        val medianCarbsPer100g: Double?,
        val medianFatPer100g: Double?,
        val lowKcalPer100g: Double?,
        val highKcalPer100g: Double?,
        val snippets: List<String>,
        val unreachable: Boolean = false,
    )

    private data class RawItem(val title: String, val url: String, val content: String)

    /** In-memory LRU so the same question twice returns the same number. */
    private val researchCache = object : LinkedHashMap<String, Research>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Research>?): Boolean =
            size > 24
    }

    suspend fun search(query: String, limit: Int = 5): Outcome {
        val items = fetch(query, limit) ?: return Outcome(emptyList(), emptyList(), unreachable = true)
        val hits = mutableListOf<WebFoodHit>()
        val snippets = mutableListOf<String>()
        for (item in items) {
            snippets += "${item.title} — ${item.url}\n${item.content}"
            (parsePer100g(item.content) ?: parsePortionTo100g(item.content))?.let { parsed ->
                parsed.kcal?.let { kcal ->
                    hits += WebFoodHit(
                        title = item.title.ifEmpty { query },
                        url = item.url,
                        kcalPer100g = kcal,
                        proteinPer100g = parsed.protein,
                        carbsPer100g = parsed.carbs,
                        fatPer100g = parsed.fat,
                    )
                }
            }
        }
        return Outcome(hits, snippets, unreachable = false)
    }

    suspend fun research(query: String, limit: Int = 8): Research {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyResearch(trimmed)
        val cacheKey = trimmed.lowercase(java.util.Locale.ROOT)
        researchCache[cacheKey]?.let { return it }

        val samples = mutableListOf<WebSample>()
        val snippets = mutableListOf<String>()
        var unreachable = false
        for (variant in queryVariants(trimmed)) {
            val items = fetch(variant, limit)
            if (items == null) {
                unreachable = true
                continue
            }
            for (item in items) {
                val parsed = parsePer100g(item.content) ?: parsePortionTo100g(item.content)
                val kcal = parsed?.kcal
                if (kcal != null) {
                    samples += WebSample(
                        url = item.url,
                        kcalPer100g = kcal,
                        proteinPer100g = parsed.protein,
                        carbsPer100g = parsed.carbs,
                        fatPer100g = parsed.fat,
                    )
                }
                if (item.content.isNotEmpty()) snippets += "${item.title} — ${item.url}\n${item.content}"
            }
            // One variant that produced values is enough; the second costs a call.
            if (samples.isNotEmpty()) break
        }

        val distinct = samples.distinctBy { it.url }
        val kcals = distinct.map { it.kcalPer100g }
        val research = Research(
            query = trimmed,
            samples = distinct,
            medianKcalPer100g = median(kcals),
            medianProteinPer100g = median(distinct.mapNotNull { it.proteinPer100g }),
            medianCarbsPer100g = median(distinct.mapNotNull { it.carbsPer100g }),
            medianFatPer100g = median(distinct.mapNotNull { it.fatPer100g }),
            lowKcalPer100g = kcals.minOrNull(),
            highKcalPer100g = kcals.maxOrNull(),
            snippets = snippets.take(6),
            unreachable = unreachable && distinct.isEmpty(),
        )
        researchCache[cacheKey] = research
        return research
    }

    private fun emptyResearch(query: String) = Research(
        query = query,
        samples = emptyList(),
        medianKcalPer100g = null,
        medianProteinPer100g = null,
        medianCarbsPer100g = null,
        medianFatPer100g = null,
        lowKcalPer100g = null,
        highKcalPer100g = null,
        snippets = emptyList(),
    )

    /** Search variants a person would try, plain first. */
    internal fun queryVariants(query: String): List<String> = listOfNotNull(
        query,
        "$query calorias por 100 g",
        "valor nutricional $query tabela".takeIf { !query.contains("kcal", ignoreCase = true) },
    ).take(2)

    /** One Tavily call; null when the request failed (vs. an empty result list). */
    private suspend fun fetch(query: String, limit: Int): List<RawItem>? {
        val key = apiKey() ?: return emptyList()
        val body = JSONObject().apply {
            put("query", query)
            put("max_results", limit.coerceIn(1, 10))
            put("search_depth", "basic")
            put("include_answer", false)
            put("include_raw_content", false)
        }.toString()

        return withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(ENDPOINT)
                    .header("Authorization", "Bearer $key")
                    .post(body.toRequestBody(JSON))
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    val root = JSONObject(response.body?.string().orEmpty())
                    val results = root.optJSONArray("results") ?: return@withContext emptyList<RawItem>()
                    buildList {
                        for (i in 0 until results.length()) {
                            val item = results.getJSONObject(i)
                            val content = item.optString("content").trim()
                            if (content.isEmpty()) continue
                            add(
                                RawItem(
                                    title = item.optString("title").trim(),
                                    url = item.optString("url").trim(),
                                    content = content,
                                ),
                            )
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
    }

    companion object {
        const val KEYSTORE_KEY = "web_search_tavily_key"
        const val ENDPOINT = "https://api.tavily.com/search"

        private val JSON = "application/json; charset=utf-8".toMediaType()

        private val KCAL = Regex("""(\d{1,4}(?:[.,]\d+)?)\s*(?:kcal|calorias)""", RegexOption.IGNORE_CASE)
        // Portuguese puts the number before the nutrient ("2,5 g de proteína");
        // English puts the nutrient first ("protein 2.5 g"). Try both orders.
        private val PROTEIN_AFTER = Regex("""(\d{1,3}(?:[.,]\d+)?)\s*g\s*(?:de\s+)?(?:prote[íi]nas?|prot)\b""", RegexOption.IGNORE_CASE)
        private val PROTEIN_BEFORE = Regex("""(?:prote[íi]nas?|prot)\b\D{0,14}(\d{1,3}(?:[.,]\d+)?)\s*g""", RegexOption.IGNORE_CASE)
        private val CARBS_AFTER = Regex("""(\d{1,3}(?:[.,]\d+)?)\s*g\s*(?:de\s+)?(?:carboidratos?|carbs?|carb)\b""", RegexOption.IGNORE_CASE)
        private val CARBS_BEFORE = Regex("""(?:carboidratos?|carbs?|carb)\b\D{0,14}(\d{1,3}(?:[.,]\d+)?)\s*g""", RegexOption.IGNORE_CASE)
        private val FAT_AFTER = Regex("""(\d{1,3}(?:[.,]\d+)?)\s*g\s*(?:de\s+)?(?:gorduras?(?:\s+totais)?|gord)\b""", RegexOption.IGNORE_CASE)
        private val FAT_BEFORE = Regex("""(?:gorduras?(?:\s+totais)?|gord)\b\D{0,14}(\d{1,3}(?:[.,]\d+)?)\s*g""", RegexOption.IGNORE_CASE)
        private val PER_100G = Regex("""100\s*g""", RegexOption.IGNORE_CASE)

        private fun num(match: MatchResult?): Double? =
            match?.groupValues?.get(1)?.let(::strNum)

        private fun strNum(raw: String): Double? = raw.replace(",", ".").toDoubleOrNull()

        private fun firstNum(vararg patterns: Regex, text: String): Double? {
            for (pattern in patterns) num(pattern.find(text))?.let { return it }
            return null
        }

        private val PORTION_MARKER = Regex(
            """por[çc][ãa]o|porcao|unidade|fatia|peda[çc]o|sach[eê]|pacote|bola\b|colher""",
            RegexOption.IGNORE_CASE,
        )
        // "… (200 g) - Calorias: 343 kcal" and the reverse order.
        private val PORTION_GRAMS_THEN_KCAL = Regex(
            """(\d{1,3}(?:[.,]\d+)?)\s*g\b[^0-9]{0,24}?(\d{1,4}(?:[.,]\d+)?)\s*kcal""",
            RegexOption.IGNORE_CASE,
        )
        private val PORTION_KCAL_THEN_GRAMS = Regex(
            """(\d{1,4}(?:[.,]\d+)?)\s*kcal[^0-9]{0,24}?(\d{1,3}(?:[.,]\d+)?)\s*g\b""",
            RegexOption.IGNORE_CASE,
        )

        internal fun median(values: List<Double>): Double? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
        }

        /**
         * Per-100 g energy from a page that only gives a portion, e.g.
         * "Empadão de Frango por 1 porção (200 g) - Calorias: 343 kcal" → 171.
         * Macros stay null here: they are per portion too and scaling them by a
         * guessed basis is exactly what this class exists to avoid.
         */
        internal fun parsePortionTo100g(content: String): Parsed? {
            if (!PORTION_MARKER.containsMatchIn(content)) return null
            val gramsFirst = PORTION_GRAMS_THEN_KCAL.find(content)
            val kcalFirst = if (gramsFirst == null) PORTION_KCAL_THEN_GRAMS.find(content) else null
            val grams: Double
            val kcal: Double
            when {
                gramsFirst != null -> {
                    grams = strNum(gramsFirst.groupValues[1]) ?: return null
                    kcal = strNum(gramsFirst.groupValues[2]) ?: return null
                }
                kcalFirst != null -> {
                    kcal = strNum(kcalFirst.groupValues[1]) ?: return null
                    grams = strNum(kcalFirst.groupValues[2]) ?: return null
                }
                else -> return null
            }
            if (grams < 5.0 || grams > 600.0) return null
            val per100 = kcal * 100.0 / grams
            if (per100 < 20.0 || per100 > 900.0) return null
            return Parsed(kcal = per100)
        }

        internal data class Parsed(
            val kcal: Double? = null,
            val protein: Double? = null,
            val carbs: Double? = null,
            val fat: Double? = null,
        )

        /**
         * Extract a per-100 g row from page text. Returns null when the page
         * does not declare a 100 g basis or the energy is implausible, so a
         * "260 kcal per serving" blog line never becomes a candidate.
         */
        internal fun parsePer100g(content: String): Parsed? {
            if (!PER_100G.containsMatchIn(content)) return null
            val kcal = num(KCAL.find(content)) ?: return null
            if (kcal <= 0.0 || kcal > 900.0) return null
            return Parsed(
                kcal = kcal,
                protein = firstNum(PROTEIN_AFTER, PROTEIN_BEFORE, text = content),
                carbs = firstNum(CARBS_AFTER, CARBS_BEFORE, text = content),
                fat = firstNum(FAT_AFTER, FAT_BEFORE, text = content),
            )
        }
    }
}

/** One web page promoted to a per-100 g estimate; [url] is always kept. */
data class WebFoodHit(
    val title: String,
    val url: String,
    val kcalPer100g: Double?,
    val proteinPer100g: Double?,
    val carbsPer100g: Double?,
    val fatPer100g: Double?,
) {
    /** Opaque-but-stable candidate id (URL-derived), distinct from DB ids. */
    fun sourceId(): String = "web:" + url.hashCode().toUInt().toString(16)

    fun displayKcal(): Int = (kcalPer100g ?: 0.0).roundToInt()
}