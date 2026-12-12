package app.chompass.services.ai

import app.chompass.models.BodyFatEntry
import app.chompass.models.FoodEntry
import app.chompass.models.FoodGroundingProvenance
import app.chompass.models.FoodSource
import app.chompass.models.MealType
import app.chompass.models.NutrientBasis
import app.chompass.models.NutrientSourceKind
import app.chompass.models.WaterEntry
import app.chompass.models.WeightEntry
import app.chompass.services.grounding.DatabaseSearchResult
import app.chompass.services.grounding.FoodDatabaseSearch
import app.chompass.services.grounding.QueryNormalizer
import app.chompass.services.grounding.TacoAliases
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import app.chompass.models.UnitFormat
import kotlin.math.roundToInt

/**
 * A write action the coach LLM proposed via a `propose_log_*` tool call, held
 * for user confirmation — [CoachTools] never persists anything itself.
 */
sealed class CoachProposal {
    data class Food(val entry: FoodEntry) : CoachProposal()
    data class Weight(val entry: WeightEntry) : CoachProposal()
    data class Water(val entry: WaterEntry) : CoachProposal()
}

/**
 * On-demand data accessor for Coach. Replaces the old "dump everything into the
 * system prompt" pattern: instead of stuffing the prompt with the last N weights
 * + N body fats + N days of food, we expose a small tool kit that the LLM can
 * call when it actually needs older / specific data.
 *
 * Three provider formats (Gemini / Anthropic Messages / OpenAI-compatible) each
 * have a slightly different tool schema shape — built per-format inside
 * ChatService — but the executor side (turning a name + args into a JSON result)
 * lives here.
 *
 * Date format on the API: ISO yyyy-MM-dd. Each list-returning tool caps results
 * at 365 entries to bound any single tool result's size.
 */
class CoachTools(
    private val weights: List<WeightEntry>,
    private val bodyFats: List<BodyFatEntry>,
    private val foods: List<FoodEntry>,
    private val foodAnalysisService: FoodAnalysisService,
    /** App food search (OFF + offline USDA/Swiss). Null in tests that don't wire it. */
    private val foodSearch: FoodDatabaseSearch? = null,
    /**
     * Candidate cache shared across turns (owned by ChatService). A pick made
     * after the search must still resolve, so this outlives one sendMessage.
     */
    private val searchCache: MutableMap<String, DatabaseSearchResult> = LinkedHashMap(),
) {
    /** Set by the most recent `propose_log_*` call in the current turn, if any.
     *  Weight/water keep one per turn; food is accumulated in [lastFoodProposals]. */
    var lastProposal: CoachProposal? = null
        private set

    /**
     * Every food proposed in this turn, in call order. A turn that names several
     * foods ("100 g de arroz, 100 g de pão e 100 g de chocolate") yields one
     * entry here per `propose_log_food`, and the UI confirms them together.
     * Weight/water keep using [lastProposal] (one per turn).
     */
    val lastFoodProposals: MutableList<FoodEntry> = mutableListOf()

    /**
     * Candidates returned by the last `search_food_app` call, keyed by the
     * opaque `id` handed to the model. `propose_log_food` resolves a pick back
     * to a real row here. The full response is kept too, so an identical
     * search later in the session is free and keeps the web note/snippets.
     */
    private var lastSearchQuery: String? = null
    private var lastSearchResponse: String? = null

    suspend fun execute(name: String, args: JSONObject): String = when (name) {
        "get_data_summary" -> getDataSummary()
        "get_weight_history" -> getWeightHistory(args)
        "get_body_fat_history" -> getBodyFatHistory(args)
        "get_calorie_totals" -> getCalorieTotals(args)
        "get_food_entries" -> getFoodEntries(args)
        "search_food_app" -> searchFoodApp(args)
        "create_custom_food" -> createCustomFood(args)
        "propose_log_food" -> proposeLogFood(args)
        "propose_log_weight" -> proposeLogWeight(args)
        "propose_log_water" -> proposeLogWater(args)
        else -> jsonError("Unknown tool: $name. Available tools: ${TOOL_NAMES.joinToString(", ")}")
    }

    // MARK: - Tool implementations

    private fun getDataSummary(): String {
        val weightDates = weights.map { it.date }.sorted()
        val bodyFatDates = bodyFats.map { it.date }.sorted()
        val foodDates = foods.map { it.timestamp }.sorted()
        val payload = JSONObject().apply {
            put("weights", JSONObject().apply {
                put("count", weights.size)
                put("first_date", weightDates.firstOrNull()?.let { iso(it) } ?: JSONObject.NULL)
                put("last_date", weightDates.lastOrNull()?.let { iso(it) } ?: JSONObject.NULL)
            })
            put("body_fats", JSONObject().apply {
                put("count", bodyFats.size)
                put("first_date", bodyFatDates.firstOrNull()?.let { iso(it) } ?: JSONObject.NULL)
                put("last_date", bodyFatDates.lastOrNull()?.let { iso(it) } ?: JSONObject.NULL)
            })
            put("foods", JSONObject().apply {
                put("count", foods.size)
                put("first_date", foodDates.firstOrNull()?.let { iso(it) } ?: JSONObject.NULL)
                put("last_date", foodDates.lastOrNull()?.let { iso(it) } ?: JSONObject.NULL)
            })
        }
        return payload.toString()
    }

    private fun getWeightHistory(args: JSONObject): String {
        val (from, to) = parseRange(args)
        val limit = args.optInt("limit", 0).takeIf { it > 0 }?.coerceAtMost(365) ?: 365
        val filtered = weights
            .filter { it.date in from..to }
            .sortedBy { it.date }
            .take(limit)
        val arr = JSONArray()
        for (e in filtered) {
            arr.put(JSONObject().apply {
                put("date", iso(e.date))
                put("kg", round1(e.weightKg))
                put("lbs", round1(UnitFormat.kgToLbs(e.weightKg)))
            })
        }
        return JSONObject().apply {
            put("from", iso(from))
            put("to", iso(to))
            put("count", filtered.size)
            put("weights", arr)
        }.toString()
    }

    private fun getBodyFatHistory(args: JSONObject): String {
        val (from, to) = parseRange(args)
        val limit = args.optInt("limit", 0).takeIf { it > 0 }?.coerceAtMost(365) ?: 365
        val filtered = bodyFats
            .filter { it.date in from..to }
            .sortedBy { it.date }
            .take(limit)
        val arr = JSONArray()
        for (e in filtered) {
            arr.put(JSONObject().apply {
                put("date", iso(e.date))
                put("percent", kotlin.math.round(e.bodyFatFraction * 1000.0) / 10.0)
            })
        }
        return JSONObject().apply {
            put("from", iso(from))
            put("to", iso(to))
            put("count", filtered.size)
            put("body_fats", arr)
        }.toString()
    }

    private fun getCalorieTotals(args: JSONObject): String {
        val (from, to) = parseRange(args)
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val daily = sortedMapOf<String, Int>()
        for (food in foods) {
            if (food.timestamp !in from..to) continue
            val day = ISO_FMT.format(food.timestamp.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant())
            daily[day] = (daily[day] ?: 0) + food.calories
        }
        val arr = JSONArray()
        for ((day, kcal) in daily) {
            arr.put(JSONObject().apply { put("date", day); put("kcal", kcal) })
        }
        val complete = daily.filterKeys { runCatching { LocalDate.parse(it) }.getOrNull()?.let { d -> d < today } == true }
        val avg = if (complete.isEmpty()) JSONObject.NULL else complete.values.sum() / complete.size
        return JSONObject().apply {
            put("from", iso(from))
            put("to", iso(to))
            put("days_with_data", daily.size)
            put("average_kcal_logged_days", avg)
            put("totals", arr)
        }.toString()
    }

    private fun getFoodEntries(args: JSONObject): String {
        val (from, to) = parseRange(args)
        val limit = args.optInt("limit", 0).takeIf { it > 0 }?.coerceAtMost(365) ?: 200
        val filtered = foods
            .filter { it.timestamp in from..to }
            .sortedBy { it.timestamp }
            .take(limit)
        val arr = JSONArray()
        for (f in filtered) {
            arr.put(JSONObject().apply {
                put("date", iso(f.timestamp))
                put("name", f.name)
                put("kcal", f.calories)
                put("protein_g", f.protein)
                put("carbs_g", f.carbs)
                put("fat_g", f.fat)
                put("meal_type", mealTypeName(f.mealType))
                put("source", sourceName(f.source))
                putDoubleIfPresent("serving_size_g", f.servingSizeGrams)
                putDoubleIfPresent("sugar_g", f.sugar)
                putDoubleIfPresent("added_sugar_g", f.addedSugar)
                putDoubleIfPresent("fiber_g", f.fiber)
                putDoubleIfPresent("saturated_fat_g", f.saturatedFat)
                putDoubleIfPresent("monounsaturated_fat_g", f.monounsaturatedFat)
                putDoubleIfPresent("polyunsaturated_fat_g", f.polyunsaturatedFat)
                putDoubleIfPresent("cholesterol_mg", f.cholesterol)
                putDoubleIfPresent("sodium_mg", f.sodium)
                putDoubleIfPresent("potassium_mg", f.potassium)
                putDoubleIfPresent("trans_fat_g", f.transFat)
                putDoubleIfPresent("calcium_mg", f.calcium)
                putDoubleIfPresent("iron_mg", f.iron)
                putDoubleIfPresent("magnesium_mg", f.magnesium)
                putDoubleIfPresent("zinc_mg", f.zinc)
                putDoubleIfPresent("vitamin_a_mcg", f.vitaminA)
                putDoubleIfPresent("vitamin_c_mg", f.vitaminC)
                putDoubleIfPresent("vitamin_d_mcg", f.vitaminD)
                putDoubleIfPresent("vitamin_b12_mcg", f.vitaminB12)
                putDoubleIfPresent("vitamin_e_mg", f.vitaminE)
                putDoubleIfPresent("vitamin_k_mcg", f.vitaminK)
                putDoubleIfPresent("folate_mcg", f.folate)
                putDoubleIfPresent("omega_3_g", f.omega3)
                putDoubleIfPresent("caffeine_mg", f.caffeine)
            })
        }
        return JSONObject().apply {
            put("from", iso(from))
            put("to", iso(to))
            put("count", filtered.size)
            put("foods", arr)
        }.toString()
    }

    // MARK: - Food database search (read-only)

    /**
     * Search the app's food databases (Open Food Facts live + bundled USDA,
     * Swiss and TACO offline indexes) and return normalized *per-100 g*
     * candidates. When no row names the requested food, research the web and
     * add a single `web_estimate` candidate (median + range + sources).
     * The model must present these and let the user pick; it must never invent
     * macros for an item that exists here. Returns an empty list (not an error)
     * when nothing matches, so the model can offer a custom food instead.
     */
    private suspend fun searchFoodApp(args: JSONObject): String {
        val query = args.optString("query").trim()
        if (query.isEmpty()) return jsonError("search_food_app requires a non-empty 'query'.")
        val limit = args.optInt("limit", 8).coerceIn(1, 20)
        val search = foodSearch
            ?: return JSONObject().put("query", query).put("candidates", JSONArray()).toString()

        // Reuse the previous result for an identical query in the same session.
        if (query == lastSearchQuery) lastSearchResponse?.let { return it }

        val results = try {
            search.search(
                query = query,
                sources = setOf(
                    FoodDatabaseSearch.Source.OPEN_FOOD_FACTS,
                    FoodDatabaseSearch.Source.USDA,
                    FoodDatabaseSearch.Source.SWISS,
                    FoodDatabaseSearch.Source.TACO,
                ),
                limit = limit,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return JSONObject().put("query", query).put("candidates", JSONArray())
                .put("error", "Food search failed: ${e.localizedMessage ?: "unreachable"}")
                .toString()
        }

        // Keep only rows that name the food the user asked for. A result that
        // only shares "frango" (coxinha, empada for an empadão) is a different
        // dish; the web research below is the honest source for it.
        var webSnippets: List<String> = emptyList()
        var webNote: String? = null
        val candidates = results.filter { matchesQueryHead(it, query) }.toMutableList()
        if (candidates.isEmpty()) {
            val research = try {
                search.researchWeb(query, limit = 8)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (research != null && research.samples.isNotEmpty()) {
                webSnippets = research.snippets
                DatabaseSearchResult.fromWebResearch(research)?.let { candidates.add(0, it) }
                webNote = "No bundled database matched. The candidate with source \"web_estimate\" is the median of " +
                    "${research.samples.size} web page(s), range " +
                    "${research.lowKcalPer100g?.roundToInt()}–${research.highKcalPer100g?.roundToInt()} kcal/100 g. " +
                    "Present it as an estimate, state the range and cite the source_urls; never as label data."
            } else if (research != null) {
                webNote = if (research.unreachable) {
                    "The web lookup failed (network error or invalid Tavily key). Do not invent macros: say the " +
                        "lookup is unavailable right now and offer create_custom_food with the label values."
                } else {
                    "No bundled database or web source matched. Do not invent macros: say the item has no " +
                        "reliable source and offer create_custom_food with the user's label values."
                }
            } else {
                webNote = "No bundled database matched, and web research is off or has no Tavily key. Do not invent " +
                    "macros: say there is no reliable source for this item and offer create_custom_food with the " +
                    "label values the user provides."
            }
        }

        val arr = JSONArray()
        for (r in candidates) {
            val id = candidateId(r)
            searchCache[id] = r
            arr.put(candidateJson(id, r))
        }
        val payload = JSONObject().put("query", query).put("candidates", arr).apply {
            if (webSnippets.isNotEmpty()) put("web_snippets", JSONArray(webSnippets))
            if (webNote != null) put("note", webNote)
        }.toString()
        lastSearchQuery = query
        lastSearchResponse = payload
        return payload
    }

    /** Opaque but stable id: source kind + source id, so a pick survives a turn. */
    private fun candidateId(r: DatabaseSearchResult): String = "${r.sourceKind.name}:${r.sourceId}"

    /** Per-100 g view of a search hit. Unknown nutrients are null, never 0. */
    private fun candidateJson(id: String, r: DatabaseSearchResult): JSONObject {
        val grams = r.servingGrams?.takeIf { it > 0 }
        fun per100(v: Double?): Any = v?.let { grams?.let { g -> it * 100.0 / g } } ?: JSONObject.NULL
        return JSONObject().apply {
            put("id", id)
            put("name", r.name)
            put("brand", r.brand ?: JSONObject.NULL)
            put("serving_description", if (grams != null) "${formatGrams(grams)} g" else JSONObject.NULL)
            put("serving_grams", grams ?: JSONObject.NULL)
            put("kcal_per_100g", per100(r.caloriesPerServing))
            put("protein_per_100g", per100(r.proteinPerServing))
            put("carbs_per_100g", per100(r.carbsPerServing))
            put("fat_per_100g", per100(r.fatPerServing))
            put("source", if (r.sourceUrl != null) "web_estimate" else sourceLabel(r.sourceKind))
            if (r.sourceUrl != null) put("source_url", r.sourceUrl)
            if (r.sourceUrls.size > 1) put("source_urls", JSONArray(r.sourceUrls))
            if (r.sampleCount > 0) put("sample_count", r.sampleCount)
            if (r.rangeLowPer100g != null && r.rangeHighPer100g != null) {
                put(
                    "kcal_per_100g_range",
                    "${r.rangeLowPer100g.roundToInt()}–${r.rangeHighPer100g.roundToInt()}",
                )
                put("estimated", true)
            }
        }
    }

    /**
     * True when the *head* of the query (its first meaningful token: "empadão"
     * in "empadão de frango") appears in at least one result name. A result that
     * only shares a secondary word ("frango" → "Coxinha de frango") is not a
     * match: the web fallback should run instead of handing the model a
     * different dish.
     */
    internal fun hasPlausibleMatch(results: List<DatabaseSearchResult>, query: String): Boolean =
        results.any { matchesQueryHead(it, query) }

    private fun matchesQueryHead(result: DatabaseSearchResult, query: String): Boolean {
        val queryTokens = (
            TacoAliases.tokenize(query) + QueryNormalizer.normalizeTokens(query)
            ).toSet()
        if (queryTokens.isEmpty()) return true
        val head = queryTokens.first()
        val nameTokens = (
            TacoAliases.tokenize(result.name) + QueryNormalizer.normalizeTokens(result.name) +
                (result.brand?.let {
                    TacoAliases.tokenize(it) + QueryNormalizer.normalizeTokens(it)
                } ?: emptyList())
            ).toSet()
        return head in nameTokens
    }

    private fun sourceLabel(kind: NutrientSourceKind): String = when (kind) {
        NutrientSourceKind.OPEN_FOOD_FACTS -> "off_search"
        NutrientSourceKind.USDA, NutrientSourceKind.SWISS, NutrientSourceKind.TACO -> "app_db"
        NutrientSourceKind.HISTORY -> "history"
        NutrientSourceKind.NUTRITION_LABEL -> "label"
        NutrientSourceKind.MODEL_ESTIMATE -> "estimated"
    }

    private fun formatGrams(g: Double): String =
        if (g == g.roundToInt().toDouble()) g.roundToInt().toString()
        else String.format(java.util.Locale.US, "%.1f", g)

    // MARK: - Write-proposal tools (never persist directly — see [CoachProposal])

    /**
     * Propose logging a food. Two paths:
     *  - `food_id` + `quantity_grams`: resolve the candidate the user picked and
     *    compute kcal/macros *in the app* from its per-100 g values. Never the
     *    model's arithmetic for a food that exists in the databases.
     *  - `description` (legacy): model estimate, explicitly marked as estimated.
     *    Kept only so callers hitting the old shape still work.
     */
    private suspend fun proposeLogFood(args: JSONObject): String {
        val mealType = args.optString("meal_type").takeIf { it.isNotBlank() }?.let(::parseMealType)
            ?: MealType.currentMealId
        val foodId = args.optString("food_id").takeIf { it.isNotBlank() }

        if (foodId != null) {
            val result = searchCache[foodId]
                ?: return jsonError(
                    "Unknown food_id '$foodId'. Call search_food_app first and use one of its ids."
                )
            val grams = optDouble(args, "quantity_grams")?.takeIf { it > 0 }
                ?: result.servingGrams?.takeIf {
                    it > 0 && result.sourceKind != NutrientSourceKind.MODEL_ESTIMATE
                }
                ?: return jsonError(
                    "propose_log_food with a food_id needs 'quantity_grams' (grams eaten) when the item has no labeled serving."
                )
            val entry = entryFromCandidate(result, grams, mealType)
            lastProposal = CoachProposal.Food(entry)
            lastFoodProposals += entry
            return proposalJson(
                entry,
                estimated = result.sourceKind == NutrientSourceKind.MODEL_ESTIMATE,
                sourceUrl = result.sourceUrl,
            )
        }

        val description = args.optString("description").takeIf { it.isNotBlank() }
            ?: return jsonError("propose_log_food requires either a 'food_id' or a 'description'.")
        val analysis = try {
            foodAnalysisService.analyzeText(description)
        } catch (e: Throwable) {
            return jsonError("Could not estimate nutrition for '$description': ${e.localizedMessage ?: "analysis failed"}")
        }
        val entry = analysis.toFoodEntry(source = FoodSource.TEXT_INPUT, mealType = mealType)
            .copy(
                grounding = FoodGroundingProvenance(
                    sourceKind = NutrientSourceKind.MODEL_ESTIMATE,
                    sourceName = analysis.name,
                    nutrientBasis = NutrientBasis.ABSOLUTE,
                )
            )
        lastProposal = CoachProposal.Food(entry)
        lastFoodProposals += entry
        return proposalJson(entry, estimated = true)
    }

    /** Compute a checkable entry from a picked search hit, scaled to [grams]. */
    private fun entryFromCandidate(
        result: DatabaseSearchResult,
        grams: Double,
        mealType: String,
    ): FoodEntry {
        // DatabaseSearchResult stores per-serving macros with servingGrams; when
        // servingGrams is null the source already reported per-100 g (Swiss).
        val basisGrams = result.servingGrams
        val calories = CoachFoodMath.calories(result.caloriesPerServing, basisGrams, grams) ?: 0
        val estimated = result.sourceKind == NutrientSourceKind.MODEL_ESTIMATE
        return FoodEntry(
            name = if (result.brand != null) "${result.name} (${result.brand})" else result.name,
            calories = calories,
            protein = CoachFoodMath.atAmount(result.proteinPerServing, basisGrams, grams) ?: 0.0,
            carbs = CoachFoodMath.atAmount(result.carbsPerServing, basisGrams, grams) ?: 0.0,
            fat = CoachFoodMath.atAmount(result.fatPerServing, basisGrams, grams) ?: 0.0,
            source = FoodSource.SEARCH,
            mealType = mealType,
            servingSizeGrams = grams,
            grounding = FoodGroundingProvenance(
                sourceKind = result.sourceKind,
                sourceId = result.sourceId,
                sourceName = result.name,
                nutrientBasis = NutrientBasis.PER_100G,
                datasetVersion = result.datasetVersion,
                retrievedAtEpochMs = System.currentTimeMillis(),
                identityConfirmed = !estimated,
                portionConfirmed = !estimated,
                identityEvidence = result.sourceUrl,
            ),
        )
    }

    private fun proposalJson(
        entry: FoodEntry,
        estimated: Boolean,
        sourceUrl: String? = null,
    ): String = JSONObject().apply {
        put("proposed", true)
        put("kind", "food")
        put("name", entry.name)
        put("calories", entry.calories)
        put("protein_g", entry.protein)
        put("carbs_g", entry.carbs)
        put("fat_g", entry.fat)
        put("serving_grams", entry.servingSizeGrams ?: JSONObject.NULL)
        put("meal_type", mealTypeName(entry.mealType))
        put("source", entry.grounding?.let { sourceLabel(it.sourceKind) } ?: "estimated")
        put("estimated", estimated)
        if (sourceUrl != null) put("source_url", sourceUrl)
    }.toString()

    /**
     * Build a custom food from label data the user typed/provided and propose it
     * for confirmation — nothing is saved here. This does NOT log it; the user
     * still confirms the review card. When the user has no label data the model
     * passes `estimated = true`, and the entry is marked as an estimate.
     */
    private suspend fun createCustomFood(args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return jsonError("create_custom_food requires a non-empty 'name'.")
        val mealType = args.optString("meal_type").takeIf { it.isNotBlank() }?.let(::parseMealType)
            ?: MealType.currentMealId
        val estimated = args.optBoolean("estimated", false)
        val servingGrams = optDouble(args, "serving_grams")?.takeIf { it > 0 } ?: 100.0
        val kcal100 = optDouble(args, "kcal_per_100g")
            ?: return jsonError("create_custom_food requires 'kcal_per_100g'.")
        val protein100 = optDouble(args, "protein_per_100g") ?: 0.0
        val carbs100 = optDouble(args, "carbs_per_100g") ?: 0.0
        val fat100 = optDouble(args, "fat_per_100g") ?: 0.0
        val scale = servingGrams / 100.0
        val entry = FoodEntry(
            name = name,
            calories = (kcal100 * scale).roundToInt(),
            protein = protein100 * scale,
            carbs = carbs100 * scale,
            fat = fat100 * scale,
            source = if (estimated) FoodSource.TEXT_INPUT else FoodSource.NUTRITION_LABEL,
            mealType = mealType,
            servingSizeGrams = servingGrams,
            grounding = FoodGroundingProvenance(
                sourceKind = if (estimated) NutrientSourceKind.MODEL_ESTIMATE else NutrientSourceKind.NUTRITION_LABEL,
                sourceName = name,
                nutrientBasis = NutrientBasis.PER_100G,
                identityConfirmed = !estimated,
                portionConfirmed = !estimated,
            ),
        )
        lastProposal = CoachProposal.Food(entry)
        lastFoodProposals += entry
        return proposalJson(entry, estimated = estimated)
    }

    private fun proposeLogWeight(args: JSONObject): String {
        val kg = optDouble(args, "weight_kg")?.takeIf { it > 0 }
            ?: return jsonError("propose_log_weight requires a positive 'weight_kg'.")
        val entry = WeightEntry(weightKg = kg)
        lastProposal = CoachProposal.Weight(entry)
        return JSONObject().apply {
            put("proposed", true)
            put("kind", "weight")
            put("weight_kg", round1(kg))
        }.toString()
    }

    private fun proposeLogWater(args: JSONObject): String {
        val ml = args.optInt("milliliters", -1).takeIf { it > 0 }
            ?: return jsonError("propose_log_water requires a positive integer 'milliliters'.")
        val entry = WaterEntry(milliliters = ml)
        lastProposal = CoachProposal.Water(entry)
        return JSONObject().apply {
            put("proposed", true)
            put("kind", "water")
            put("milliliters", ml)
        }.toString()
    }

    private fun parseMealType(raw: String): String =
        MealType.fromId(raw)?.id ?: MealType.OTHER.id

    private fun optDouble(json: JSONObject, key: String): Double? {
        if (!json.has(key) || json.isNull(key)) return null
        return when (val value = json.opt(key)) {
            is Number -> value.toDouble()
            is String -> value.toDoubleOrNull()
            else -> null
        }?.takeUnless { it.isNaN() || it.isInfinite() }
    }

    // MARK: - Helpers

    /** Generous defaults: missing `from` falls back to 30 days before `to`,
     *  missing `to` falls back to now. End-of-day inclusive on `to`. */
    private fun parseRange(args: JSONObject): Pair<Instant, Instant> {
        val zone = ZoneId.systemDefault()
        val to = args.optString("to").takeIf { it.isNotBlank() }?.let { parseDate(it) } ?: Instant.now()
        val toEnd = to.atZone(zone).toLocalDate().atTime(23, 59, 59).atZone(zone).toInstant()
        val from = args.optString("from").takeIf { it.isNotBlank() }?.let { parseDate(it) }
            ?: to.minusSeconds(30 * 86_400L)
        val fromStart = from.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant()
        return fromStart to toEnd
    }

    private fun round1(v: Double): Double = Math.round(v * 10) / 10.0

    private fun jsonError(message: String): String =
        JSONObject().apply { put("error", message) }.toString()

    private fun JSONObject.putDoubleIfPresent(key: String, value: Double?) {
        if (value != null) put(key, value)
    }

    private fun sourceName(source: FoodSource): String = when (source) {
        FoodSource.SNAP_FOOD -> "snapFood"
        FoodSource.NUTRITION_LABEL -> "nutritionLabel"
        FoodSource.BARCODE -> "barcode"
        FoodSource.TEXT_INPUT -> "textInput"
        FoodSource.MANUAL -> "manual"
        FoodSource.SEARCH -> "search"
        FoodSource.GROUNDED -> "grounded"
    }

    private fun mealTypeName(mealType: String): String = mealType

    private fun iso(instant: Instant): String =
        ISO_FMT.format(instant.atZone(ZoneId.systemDefault()).toLocalDate().atStartOfDay(ZoneId.systemDefault()).toInstant())

    private fun parseDate(s: String): Instant? = runCatching {
        LocalDate.parse(s, DateTimeFormatter.ISO_LOCAL_DATE)
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant()
    }.getOrNull()

    companion object {
        val TOOL_NAMES = listOf(
            "get_data_summary",
            "get_weight_history",
            "get_body_fat_history",
            "get_calorie_totals",
            "get_food_entries",
            "search_food_app",
            "create_custom_food",
            "propose_log_food",
            "propose_log_weight",
            "propose_log_water"
        )

        val TOOL_DESCRIPTIONS: Map<String, String> = mapOf(
            "get_data_summary" to "Get a quick summary of the user's available data: total counts and earliest/latest dates for weights, body-fat readings, and food entries. Call this first when the user asks anything about their history range or data spanning more than 14 days.",
            "get_weight_history" to "Fetch weight entries between two dates (inclusive). Returns date + weight (kg + lbs). Use this when the user asks about specific past dates or weight trends older than the last 10 entries.",
            "get_body_fat_history" to "Fetch body-fat readings between two dates (inclusive). Returns date + percent. Use when the user asks about body composition trends older than the last 10 readings.",
            "get_calorie_totals" to "Daily calorie totals (sum of all logged foods per day) between two dates. Returns totals[], days_with_data, and average_kcal_logged_days (mean of complete days with food; ignores today and empty days). Use for intake patterns or a full-history analysis.",
            "get_food_entries" to "Individual logged food items (name + calories + macros) between two dates. Use when the user asks about specific meals, what they ate on a given date, or wants macro breakdowns rather than just kcal totals.",
            "propose_log_food" to "Propose logging a food entry. Preferred path: call search_food_app first, let the user pick a candidate, then call this with that candidate's 'food_id' and 'quantity_grams' (grams eaten). The app computes calories and macros from the item's per-100g values. Do NOT put your own numbers in that case. Only fall back to a plain 'description' estimate when the user explicitly wants an estimate or nothing is found; such entries are marked as estimates. This does NOT save anything: a review card the user must confirm is shown.",
            "search_food_app" to "Search the app's own food databases (Open Food Facts live, plus bundled USDA and Swiss offline indexes) by name or brand. Returns candidates with id, name, brand, serving, and per-100g kcal/protein/carbs/fat plus source. Use this before logging any branded or packaged food so the user picks the real item (e.g. \"Hellmann's light\" vs regular). Never invent macros for a food that appears here. An empty candidate list means nothing matched, so offer a custom food instead.",
            "create_custom_food" to "Create a custom food from label data the user provides (kcal/protein/carbs/fat per 100g) and propose it for confirmation. Nothing is saved until the user confirms. Set 'estimated' to true only when the user has no label data; such a food is marked as an estimate and must never be presented as a label value.",
            "propose_log_weight" to "Propose logging a body weight entry in kilograms. This does NOT save it. The user must confirm in the app. Call this when the user tells you their current weight and asks you to log it (e.g. \"log my weight, I'm 82.3kg today\"). Convert to kilograms first if the user gave pounds.",
            "propose_log_water" to "Propose logging a water intake entry in milliliters. This does NOT save it. The user must confirm in the app. Call this when the user asks you to log water/hydration (e.g. \"log 500ml of water\"). Convert to milliliters first if the user gave another unit."
        )

        private val ISO_FMT: DateTimeFormatter = DateTimeFormatter
            .ofPattern("yyyy-MM-dd")
            .withZone(ZoneId.systemDefault())
    }
}
