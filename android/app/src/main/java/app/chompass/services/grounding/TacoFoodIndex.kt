package app.chompass.services.grounding

import android.content.Context
import android.database.Cursor
import app.chompass.models.FoodGroundingProvenance
import app.chompass.models.NutrientBasis
import app.chompass.models.NutrientSourceKind
import app.chompass.services.ai.FoodAnalysis
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Read-only lookup over the compact TACO SQLite asset
 * (`assets/taco/taco_foods.sqlite`, Tabela Brasileira de Composição de
 * Alimentos, 4ª ed., NEPA/UNICAMP). Ships in all build types and gives the
 * Brazilian dishes the USDA/Swiss tables lack (arroz, feijão, farofa, pão
 * francês, ...). Search folds accents and applies [TacoAliases].
 */
class TacoFoodIndex(
    context: Context,
    assetPath: String = ASSET_PATH,
) : OfflineFoodIndex(
    context = context,
    assetPath = assetPath,
    manifestAssetPath = MANIFEST_ASSET_PATH,
    dbFileName = DB_FILE_NAME,
) {
    fun getById(id: Long): TacoFoodRecord? {
        db.rawQuery(
            "SELECT * FROM foods WHERE id = ? LIMIT 1",
            arrayOf(id.toString()),
        ).use { c ->
            if (!c.moveToFirst()) return null
            return readRecord(c)
        }
    }

    fun search(query: String, limit: Int = 8): List<TacoFoodRecord> =
        searchScored(query, limit).map { it.first }

    internal fun searchScored(
        query: String,
        limit: Int = 8,
    ): List<Pair<TacoFoodRecord, Double>> {
        val tokens = TacoAliases.tokenize(query)
        if (tokens.isEmpty()) return emptyList()
        val implied = TacoAliases.impliedPreparation(tokens)
        val explicit = TacoAliases.preparationOf(tokens)

        return retrieve(tokens)
            .asSequence()
            .filter { it.calories != null && it.calories > 0.0 }
            .map { it to score(tokens, it, explicit, implied) }
            .filter { it.second > 0.0 }
            .sortedByDescending { it.second }
            .take(limit)
            .toList()
    }

    /** FTS first, then a multi-token LIKE sweep over the folded tokens column. */
    private fun retrieve(tokens: List<String>): List<TacoFoodRecord> {
        val rows = mutableListOf<TacoFoodRecord>()
        val seen = mutableSetOf<Long>()

        fun read(c: Cursor) {
            val id = c.getLong(c.getColumnIndexOrThrow("id"))
            if (seen.add(id)) rows += readRecord(c)
        }

        if (tokens.size > 1) {
            runCatching {
                db.rawQuery(
                    """
                    SELECT foods.* FROM foods_fts
                    JOIN foods ON foods.id = foods_fts.rowid
                    WHERE foods_fts MATCH ?
                    LIMIT 60
                    """.trimIndent(),
                    arrayOf(tokens.joinToString(" ")),
                ).use { c -> while (c.moveToNext()) read(c) }
            }
        }

        if (rows.size < 8) {
            val clauses = tokens.take(4).joinToString(" AND ") { "tokens LIKE ?" }
            val args = tokens.take(4).map { "%$it%" }
            db.rawQuery(
                "SELECT * FROM foods WHERE $clauses LIMIT 80",
                args.toTypedArray(),
            ).use { c -> while (c.moveToNext()) read(c) }
        }

        if (rows.isEmpty()) {
            // Last resort: the first token only, so "arroz branco parboilizado"
            // still shows rice candidates instead of nothing.
            val loose = "%${tokens.first()}%"
            db.rawQuery(
                "SELECT * FROM foods WHERE tokens LIKE ? LIMIT 60",
                arrayOf(loose),
            ).use { c -> while (c.moveToNext()) read(c) }
        }
        return rows
    }

    private fun readRecord(c: Cursor): TacoFoodRecord {
        fun d(col: String): Double? {
            val idx = c.getColumnIndex(col)
            if (idx < 0 || c.isNull(idx)) return null
            return c.getDouble(idx)
        }

        return TacoFoodRecord(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            name = c.getString(c.getColumnIndexOrThrow("name")),
            category = c.getString(c.getColumnIndex("category")),
            preparation = c.getString(c.getColumnIndex("preparation")),
            calories = d("calories"),
            protein = d("protein"),
            carbs = d("carbs"),
            fat = d("fat"),
            fiber = d("fiber"),
            saturatedFat = d("saturated_fat"),
            monounsaturatedFat = d("monounsaturated_fat"),
            polyunsaturatedFat = d("polyunsaturated_fat"),
            cholesterol = d("cholesterol"),
            sodium = d("sodium"),
            potassium = d("potassium"),
            calcium = d("calcium"),
            iron = d("iron"),
            magnesium = d("magnesium"),
            zinc = d("zinc"),
            vitaminA = d("vitamin_a"),
            vitaminC = d("vitamin_c"),
        )
    }

    companion object {
        const val ASSET_PATH = "taco/taco_foods.sqlite"
        const val MANIFEST_ASSET_PATH = "taco/taco_foods.manifest.json"
        private const val DB_FILE_NAME = "taco_foods.sqlite"

        /** True when the APK includes the offline index (main assets — all builds). */
        fun assetAvailable(context: Context, assetPath: String = ASSET_PATH): Boolean =
            OfflineFoodIndex.assetAvailable(context, assetPath)

        internal fun tokenize(text: String): List<String> = TacoAliases.tokenize(text)

        /**
         * Relevance for a TACO row. [explicitPreparation] is the preparation the
         * user typed; [impliedPreparation] is the cooked-by-default tie breaker.
         */
        internal fun score(
            queryTokens: List<String>,
            food: TacoFoodRecord,
            explicitPreparation: String?,
            impliedPreparation: String?,
        ): Double {
            if (queryTokens.isEmpty()) return 0.0
            val foldedName = TacoAliases.fold(food.name)
            val foodTokens = TacoAliases.tokenize(food.name).toSet()
            val joined = queryTokens.joinToString(" ")
            val headMatches = TacoAliases.tokenize(food.name).firstOrNull() == queryTokens.first()

            var score = 0.0
            // Only the food the query names earns the name-match bonus; a
            // derived product ("Torrada, pão francês") still matches on tokens.
            when {
                headMatches && foldedName == joined -> score += 10.0
                headMatches && foldedName.startsWith(joined) -> score += 6.0
                headMatches && foldedName.contains(joined) -> score += 3.5
            }
            val overlap = queryTokens.count { it in foodTokens }
            score += overlap * 1.5
            score += max(0.0, 2.0 - food.name.length / 80.0)
            // Prefer the food the query names over a derived product that merely
            // mentions it: "pão francês" should beat "Torrada, pão francês".
            if (!headMatches) score -= 0.75

            val prep = food.preparation?.let(TacoAliases::fold)
            if (explicitPreparation != null) {
                if (prep != null && prep.contains(explicitPreparation)) score += 2.0 else score -= 1.0
            } else if (impliedPreparation != null) {
                val cooked = prep != null &&
                    prep in setOf("cozido", "cozida", "grelhado", "grelhada", "assado", "assada", "refogado", "refogada")
                val raw = prep != null && prep.startsWith("cru")
                if (cooked) score += 1.0
                if (raw) score -= 1.5
            }
            return score
        }
    }
}

/**
 * One TACO row (per 100 g edible portion, NEPA/UNICAMP 4ª ed.).
 * Units follow Chompass: macros g, cholesterol/sodium/minerals mg, vitamin A µg
 * RAE, vitamin C mg.
 */
data class TacoFoodRecord(
    val id: Long,
    val name: String,
    val category: String? = null,
    val preparation: String? = null,
    val calories: Double? = null,
    val protein: Double? = null,
    val carbs: Double? = null,
    val fat: Double? = null,
    val fiber: Double? = null,
    val saturatedFat: Double? = null,
    val monounsaturatedFat: Double? = null,
    val polyunsaturatedFat: Double? = null,
    val cholesterol: Double? = null,
    val sodium: Double? = null,
    val potassium: Double? = null,
    val calcium: Double? = null,
    val iron: Double? = null,
    val magnesium: Double? = null,
    val zinc: Double? = null,
    val vitaminA: Double? = null,
    val vitaminC: Double? = null,
) {
    /** Scale per-100g nutrients to [grams] as a reviewable [FoodAnalysis]. */
    fun toFoodAnalysis(grams: Double, datasetVersion: String): FoodAnalysis {
        val per100 = FoodAnalysis(
            name = name,
            calories = (calories ?: 0.0).roundToInt(),
            protein = protein ?: 0.0,
            carbs = carbs ?: 0.0,
            fat = fat ?: 0.0,
            servingSizeGrams = 100.0,
            fiber = fiber,
            saturatedFat = saturatedFat,
            monounsaturatedFat = monounsaturatedFat,
            polyunsaturatedFat = polyunsaturatedFat,
            cholesterol = cholesterol,
            sodium = sodium,
            potassium = potassium,
            calcium = calcium,
            iron = iron,
            magnesium = magnesium,
            zinc = zinc,
            vitaminA = vitaminA,
            vitaminC = vitaminC,
            grounding = FoodGroundingProvenance(
                sourceKind = NutrientSourceKind.TACO,
                sourceId = id.toString(),
                sourceName = name,
                nutrientBasis = NutrientBasis.PER_100G,
                datasetVersion = datasetVersion,
                retrievedAtEpochMs = System.currentTimeMillis(),
                identityEvidence = "taco-4ed:$id",
            ),
        )
        return NutrientScaling.scaleAnalysis(per100, grams)
    }
}