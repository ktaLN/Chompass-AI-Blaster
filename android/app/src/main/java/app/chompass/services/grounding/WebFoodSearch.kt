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

    suspend fun search(query: String, limit: Int = 5): Outcome {
        val key = apiKey() ?: return Outcome(emptyList(), emptyList())
        if (query.isBlank()) return Outcome(emptyList(), emptyList())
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
                    if (!response.isSuccessful) {
                        return@withContext Outcome(emptyList(), emptyList(), unreachable = true)
                    }
                    val root = JSONObject(response.body?.string().orEmpty())
                    val results = root.optJSONArray("results") ?: return@withContext Outcome(emptyList(), emptyList())
                    val hits = mutableListOf<WebFoodHit>()
                    val snippets = mutableListOf<String>()
                    for (i in 0 until results.length()) {
                        val item = results.getJSONObject(i)
                        val title = item.optString("title").trim()
                        val url = item.optString("url").trim()
                        val content = item.optString("content").trim()
                        if (content.isEmpty()) continue
                        snippets += "$title — $url\n$content"
                        parsePer100g(content)?.let { parsed ->
                            hits += WebFoodHit(
                                title = title.ifEmpty { query },
                                url = url,
                                kcalPer100g = parsed.kcal,
                                proteinPer100g = parsed.protein,
                                carbsPer100g = parsed.carbs,
                                fatPer100g = parsed.fat,
                            )
                        }
                    }
                    Outcome(hits, snippets, unreachable = false)
                }
            } catch (e: Exception) {
                Outcome(emptyList(), emptyList(), unreachable = true)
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
        private val PROTEIN_AFTER = Regex("""(\d{1,3}(?:[.,]\d+)?)\s*g\s*(?:de\s+)?prote[íi]nas?""", RegexOption.IGNORE_CASE)
        private val PROTEIN_BEFORE = Regex("""prote[íi]nas?\D{0,14}(\d{1,3}(?:[.,]\d+)?)\s*g""", RegexOption.IGNORE_CASE)
        private val CARBS_AFTER = Regex("""(\d{1,3}(?:[.,]\d+)?)\s*g\s*(?:de\s+)?carboidratos?""", RegexOption.IGNORE_CASE)
        private val CARBS_BEFORE = Regex("""carboidratos?\D{0,14}(\d{1,3}(?:[.,]\d+)?)\s*g""", RegexOption.IGNORE_CASE)
        private val FAT_AFTER = Regex("""(\d{1,3}(?:[.,]\d+)?)\s*g\s*(?:de\s+)?gorduras?(?:\s+totais)?""", RegexOption.IGNORE_CASE)
        private val FAT_BEFORE = Regex("""gorduras?(?:\s+totais)?\D{0,14}(\d{1,3}(?:[.,]\d+)?)\s*g""", RegexOption.IGNORE_CASE)
        private val PER_100G = Regex("""100\s*g""", RegexOption.IGNORE_CASE)

        private fun num(match: MatchResult?): Double? =
            match?.groupValues?.get(1)?.replace(",", ".")?.toDoubleOrNull()

        private fun firstNum(vararg patterns: Regex, text: String): Double? {
            for (pattern in patterns) num(pattern.find(text))?.let { return it }
            return null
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