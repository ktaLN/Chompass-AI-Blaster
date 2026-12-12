# Assistant food tools (Android)

The coach answers food questions through the app's own tool registry, not by
estimating macros in its head. Three tools matter:

- `search_food_app` — read-only. Searches Open Food Facts (live) plus the
  bundled USDA, Swiss and TACO indexes and returns per-100 g candidates with
  `source` (`app_db`, `off_search`). When no bundled table matches the food, it
  also researches the web and returns one `web_estimate` candidate: the median
  of every page that stated per-100 g values, with `kcal_per_100g_range`,
  `source_urls` and `sample_count`.
- `create_custom_food` — proposes a custom food from label data the user gave.
  Nothing is saved until the user confirms the review card.
- `propose_log_food` — takes the picked `food_id` + `quantity_grams` and does
  the arithmetic in the app from the candidate's per-100 g values. Call it once
  per food; several calls in one turn become one confirmation card.

## Sources and trust order

1. The user's own history and saved foods.
2. Open Food Facts barcode / label data — authoritative for packaged products.
3. Offline tables: USDA, Swiss, TACO (Brazilian dishes).
4. Web estimate (Tavily) — only when every database returned nothing. The
   result carries the page URL and is always shown as an estimate.

The model never computes macros for a food that exists in a database, and never
picks between near-identical variants (Hellmann's regular vs light) on its own.

## TACO notes

TACO names are written base-first ("Arroz, tipo 1, cozido"). `TacoAliases` folds
accents, drops stopwords, maps regional names (`aipim` → `mandioca`) and
`branco` → `tipo`, and ranks cooked preparations above raw ones when the query
does not specify. Raw and cooked rows stay available; the user picks.

## Settings

Settings → Food & Entry → Search food databases: one toggle per source, plus the
Tavily API key field. The key is stored in the app's encrypted KeyStore. The web
leg is skipped when the toggle is off or the key is empty.