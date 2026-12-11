#!/usr/bin/env python3
"""Build a compact TACO (Brazilian food composition table) SQLite index.

TACO — Tabela Brasileira de Composição de Alimentos, 4ª edição revisada e
ampliada (NEPA/UNICAMP, 2011), 597 foods, per 100 g edible portion. Chompass
imports the community-maintained CSV/JSON mirror of the official table
(brolesi/taco) pinned to a commit, merges the fatty-acid table by food number,
and writes:

  android/app/src/main/assets/taco/taco_foods.sqlite
  android/app/src/main/assets/taco/taco_foods.manifest.json

Usage (from repo root):
  uv run python scripts/build_taco_food_index.py
  uv run python scripts/build_taco_food_index.py --csv-dir build/taco

Raw downloads land under build/taco/ (gitignored). The compiled table itself is
derived data; cite NEPA/UNICAMP when redistributing.
"""

from __future__ import annotations

import argparse
import csv
import sqlite3
import unicodedata
from pathlib import Path
from urllib.request import urlopen

from _food_index_common import (
    create_schema,
    rebuild_fts,
    set_meta,
    tokenize,
    write_manifest,
)

REPO = Path(__file__).resolve().parents[1]
OUT_DIR = REPO / "android" / "app" / "src" / "main" / "assets" / "taco"
CACHE_DIR = REPO / "build" / "taco"

DATASET_VERSION = "taco-4ed-2011-2026-12"
SOURCE_LABEL = "TACO — Tabela Brasileira de Composição de Alimentos, 4ª ed. (NEPA/UNICAMP, 2011)"
SOURCE_URL = "https://nepa.unicamp.br/publicacoes/tabela-taco-pdf"

# Pinned mirror commit. Update the SHA together with re-running the builder.
MIRROR_COMMIT = "ed37fe8b224be49467f7648c7bc84dca9590685c"
MIRROR_BASE = f"https://raw.githubusercontent.com/brolesi/taco/{MIRROR_COMMIT}/data/processed/taco"
FILES = {
    "composicao": "taco_composicao.csv",
    "graxos": "taco_acidos_graxos.csv",
}

# Nutrients published by TACO that Chompass stores (all per 100 g). Energy is
# stored in kcal; everything else in the unit FoodAnalysis expects.
NUTRIENT_COLUMNS = [
    "calories",
    "protein",
    "carbs",
    "fat",
    "fiber",
    "saturated_fat",
    "monounsaturated_fat",
    "polyunsaturated_fat",
    "cholesterol",
    "sodium",
    "potassium",
    "calcium",
    "iron",
    "magnesium",
    "zinc",
    "vitamin_a",
    "vitamin_c",
]

# TACO encodes "trace" as 1e-05 (and similar). Below this, treat as zero.
TRACE_EPS = 1e-4


def fold(text: str) -> str:
    """Accent-fold and lower-case, mirroring Kotlin's TacoAliases.fold."""
    decomposed = unicodedata.normalize("NFD", text)
    return "".join(
        ch for ch in decomposed if unicodedata.category(ch) != "Mn"
    ).lower()


def parse_num(raw: str | None) -> float | None:
    """Parse a TACO cell. Blank/'-' = not measured (None), trace = 0.0."""
    if raw is None:
        return None
    text = raw.strip().replace(",", ".")
    if text in ("", "-"):
        return None
    try:
        value = float(text)
    except ValueError:
        return None
    return 0.0 if abs(value) < TRACE_EPS else value


def ensure_files(csv_dir: Path) -> dict[str, Path]:
    csv_dir.mkdir(parents=True, exist_ok=True)
    paths: dict[str, Path] = {}
    for key, name in FILES.items():
        path = csv_dir / name
        if not path.exists() or path.stat().st_size == 0:
            url = f"{MIRROR_BASE}/{name}"
            with urlopen(url, timeout=60) as resp:
                path.write_bytes(resp.read())
        paths[key] = path
    return paths


def load_fatty_acids(path: Path) -> dict[int, dict[str, float | None]]:
    out: dict[int, dict[str, float | None]] = {}
    with path.open(newline="", encoding="utf-8-sig") as fh:
        for row in csv.DictReader(fh):
            number = int(row["numero_alimento"])
            out[number] = {
                "saturated_fat": parse_num(row.get("saturados_g")),
                "monounsaturated_fat": parse_num(row.get("monoinsaturados_g")),
                "polyunsaturated_fat": parse_num(row.get("poliinsaturados_g")),
            }
    return out


def vitamin_a(row: dict[str, str]) -> float | None:
    """Prefer RAE, then RE, then retinol (TACO publishes all three)."""
    for column in ("RAE_mcg", "RE_mcg", "retinol_mcg"):
        value = parse_num(row.get(column))
        if value is not None:
            return value
    return None


def load_foods(composicao: Path, graxos: Path) -> list[dict]:
    fatty = load_fatty_acids(graxos)
    foods: list[dict] = []
    with composicao.open(newline="", encoding="utf-8-sig") as fh:
        for row in csv.DictReader(fh):
            number = int(row["numero_alimento"])
            name = row["descricao"].strip()
            grams = fatty.get(number, {})
            foods.append(
                {
                    "id": number,
                    "name": name,
                    "category": (row.get("categoria") or "").strip() or None,
                    "base": (row.get("base") or "").strip() or None,
                    "preparation": (row.get("preparo") or "").strip() or None,
                    "qualifiers": (row.get("qualificadores") or "").strip() or None,
                    "tokens": tokenize(
                        fold(
                            " ".join(
                                part
                                for part in (
                                    name,
                                    row.get("categoria"),
                                    row.get("base"),
                                    row.get("preparo"),
                                    row.get("qualificadores"),
                                )
                                if part
                            )
                        )
                    ),
                    "calories": parse_num(row.get("energia_kcal")),
                    "protein": parse_num(row.get("proteina_g")),
                    "carbs": parse_num(row.get("carboidrato_g")),
                    "fat": parse_num(row.get("lipideos_g")),
                    "fiber": parse_num(row.get("fibra_g")),
                    "cholesterol": parse_num(row.get("colesterol_mg")),
                    "sodium": parse_num(row.get("sodio_mg")),
                    "potassium": parse_num(row.get("potassio_mg")),
                    "calcium": parse_num(row.get("calcio_mg")),
                    "iron": parse_num(row.get("ferro_mg")),
                    "magnesium": parse_num(row.get("magnesio_mg")),
                    "zinc": parse_num(row.get("zinco_mg")),
                    "vitamin_c": parse_num(row.get("vitamina_c_mg")),
                    "vitamin_a": vitamin_a(row),
                    **grams,
                }
            )
    return foods


def build(foods: list[dict], out_dir: Path) -> tuple[Path, Path]:
    out_dir.mkdir(parents=True, exist_ok=True)
    db_path = out_dir / "taco_foods.sqlite"
    if db_path.exists():
        db_path.unlink()

    conn = sqlite3.connect(db_path)
    try:
        create_schema(
            conn,
            nutrient_columns=NUTRIENT_COLUMNS,
            fixed_columns=[
                "id INTEGER PRIMARY KEY",
                "name TEXT NOT NULL",
                "category TEXT",
                "base TEXT",
                "preparation TEXT",
                "qualifiers TEXT",
                "tokens TEXT NOT NULL",
            ],
            fts_columns=["name", "tokens"],
            fts_rowid="id",
        )
        placeholders = ", ".join("?" for _ in range(7 + len(NUTRIENT_COLUMNS)))
        conn.executemany(
            f"""
            INSERT INTO foods(
              id, name, category, base, preparation, qualifiers, tokens,
              {", ".join(NUTRIENT_COLUMNS)}
            ) VALUES ({placeholders})
            """,
            [
                (
                    food["id"],
                    food["name"],
                    food["category"],
                    food["base"],
                    food["preparation"],
                    food["qualifiers"],
                    food["tokens"],
                    *[food.get(column) for column in NUTRIENT_COLUMNS],
                )
                for food in foods
            ],
        )
        set_meta(conn, "dataset_version", DATASET_VERSION)
        set_meta(conn, "source", SOURCE_LABEL)
        set_meta(conn, "source_url", SOURCE_URL)
        set_meta(conn, "mirror_commit", MIRROR_COMMIT)
        set_meta(conn, "food_count", str(len(foods)))
        rebuild_fts(conn)
        conn.commit()
    finally:
        conn.close()

    manifest = write_manifest(
        db_path,
        {
            "dataset_version": DATASET_VERSION,
            "food_count": len(foods),
            "lang": "pt-BR",
            "source": SOURCE_LABEL,
            "source_url": SOURCE_URL,
            "mirror_commit": MIRROR_COMMIT,
        },
    )
    return db_path, manifest


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--csv-dir",
        type=Path,
        default=CACHE_DIR,
        help="Where the downloaded CSVs are cached (default: build/taco).",
    )
    parser.add_argument(
        "--out-dir",
        type=Path,
        default=OUT_DIR,
        help="Output directory for the SQLite asset (default: android assets).",
    )
    args = parser.parse_args()

    paths = ensure_files(args.csv_dir)
    foods = load_foods(paths["composicao"], paths["graxos"])
    if not foods:
        raise SystemExit("no TACO rows parsed")
    db_path, manifest = build(foods, args.out_dir)
    missing_kcal = sum(1 for food in foods if food["calories"] is None)
    print(f"  foods: {len(foods)} (missing kcal: {missing_kcal})")
    print(f"  wrote {db_path} ({db_path.stat().st_size} bytes)")
    print(f"  wrote {manifest}")


if __name__ == "__main__":
    main()