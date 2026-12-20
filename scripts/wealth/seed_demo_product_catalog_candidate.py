#!/usr/bin/env python3
"""Create a private candidate DB with a versioned demo catalog, preserving its source DB."""

from __future__ import annotations

import argparse
from contextlib import closing
import hashlib
import json
import os
import sqlite3
import tempfile
from decimal import Decimal
from pathlib import Path
from typing import Any


PROJECT_ROOT = Path(__file__).resolve().parents[2]
SEED_PATH = PROJECT_ROOT / "demo/mobile-bank-spring-ai/src/main/resources/db/demo-product-catalog-2026-11-25-v1.json"
SCHEMA_PATH = PROJECT_ROOT / "demo/mobile-bank-spring-ai/src/main/resources/db/demo-product-catalog-v1.sql"
REQUIRED_SOURCE_TABLES = {"customer_account", "fund_product"}


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def quote_identifier(identifier: str) -> str:
    return '"' + identifier.replace('"', '""') + '"'


def normalize_value(value: Any) -> Any:
    if isinstance(value, bytes):
        return {"blob_hex": value.hex()}
    if isinstance(value, float):
        return {"float_hex": value.hex()}
    return value


def catalog_minimum_amount(value: str) -> Decimal:
    normalized = value.removesuffix("元").replace(",", "").strip()
    if normalized.endswith("万"):
        return Decimal(normalized.removesuffix("万")) * Decimal(10_000)
    if normalized.endswith("亿"):
        return Decimal(normalized.removesuffix("亿")) * Decimal(100_000_000)
    return Decimal(normalized)


def source_table_snapshot(connection: sqlite3.Connection) -> dict[str, dict[str, Any]]:
    tables = connection.execute(
        "SELECT name, sql FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name"
    ).fetchall()
    snapshot: dict[str, dict[str, Any]] = {}
    for table_name, schema_sql in tables:
        quoted_table = quote_identifier(table_name)
        columns = [row[1] for row in connection.execute(f"PRAGMA table_info({quoted_table})").fetchall()]
        order_by = ", ".join(quote_identifier(column) for column in columns)
        rows = connection.execute(f"SELECT * FROM {quoted_table} ORDER BY {order_by}").fetchall()
        serialized_rows = [[normalize_value(value) for value in row] for row in rows]
        payload = json.dumps(serialized_rows, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        snapshot[table_name] = {
            "schema": schema_sql,
            "row_count": len(rows),
            "sha256": hashlib.sha256(payload).hexdigest(),
        }
    return snapshot


def open_source_readonly(path: Path) -> sqlite3.Connection:
    connection = sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)
    connection.execute("PRAGMA query_only = ON")
    return connection


def load_seed() -> dict[str, Any]:
    seed = json.loads(SEED_PATH.read_text(encoding="utf-8"))
    if seed.get("catalogKey") != "DEMO" or not seed.get("catalogVersion"):
        raise ValueError("catalog seed must identify one versioned DEMO release")
    if len(seed.get("products", [])) != 49:
        raise ValueError("this seed version must contain exactly 49 products")
    codes = [product.get("code") for product in seed["products"]]
    names = [product.get("name") for product in seed["products"]]
    if any(not code or not name for code, name in zip(codes, names)):
        raise ValueError("catalog products must have non-empty codes and names")
    if len(set(codes)) != len(codes) or len(set(names)) != len(names):
        raise ValueError("catalog product codes and names must be unique")
    if not seed.get("sourceRevision") or len(seed.get("sourceCatalogSha256", "")) != 64:
        raise ValueError("catalog seed provenance is missing")
    return seed


def seed_catalog(connection: sqlite3.Connection, seed: dict[str, Any], source_database_sha256: str) -> None:
    connection.execute("PRAGMA foreign_keys = ON")
    existing = connection.execute(
        "SELECT name FROM sqlite_master WHERE type = 'table'"
        " AND name IN ('demo_product_catalog', 'demo_product_catalog_release')"
    ).fetchall()
    if existing:
        raise ValueError("source DB already contains demo catalog tables; refusing to replace them")

    connection.executescript(SCHEMA_PATH.read_text(encoding="utf-8"))
    seed_sha256 = sha256_file(SEED_PATH)
    connection.execute(
        "INSERT INTO demo_product_catalog_release"
        " (catalog_key, catalog_version, source_revision, source_catalog_sha256,"
        " source_database_sha256, seed_sha256, product_count, release_status)"
        " VALUES (?, ?, ?, ?, ?, ?, ?, 'ACTIVE')",
        (seed["catalogKey"], seed["catalogVersion"], seed["sourceRevision"],
         seed["sourceCatalogSha256"], source_database_sha256, seed_sha256, len(seed["products"])),
    )

    connection.executemany(
        "INSERT INTO demo_product_catalog"
        " (catalog_key, catalog_version, product_code, product_name, family, product_type, focus,"
        " risk_level, risk_label, yield_text, term, fee, min_invest, assets, unit_price, aliases_json)"
        " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            (seed["catalogKey"], seed["catalogVersion"], product["code"], product["name"],
             product["family"], product["type"], product["focus"], product["riskLevel"],
             product["riskLabel"], product["yieldText"], product["term"], product["fee"],
             product["minInvest"], product["assets"], product["unitPrice"],
             json.dumps(product["aliases"], ensure_ascii=False, separators=(",", ":")))
            for product in seed["products"]
        ],
    )
    connection.commit()


def verify_parity(source: sqlite3.Connection, candidate: sqlite3.Connection,
                  source_tables: dict[str, dict[str, Any]], seed: dict[str, Any]) -> dict[str, Any]:
    candidate_tables = source_table_snapshot(candidate)
    missing = sorted(set(source_tables) - set(candidate_tables))
    if missing:
        raise AssertionError(f"candidate lost source tables: {missing}")
    changed = [name for name, before in source_tables.items() if candidate_tables[name] != before]
    if changed:
        raise AssertionError(f"candidate changed original table schema/data: {changed}")

    missing_required = sorted(REQUIRED_SOURCE_TABLES - set(source_tables))
    if missing_required:
        raise AssertionError(f"source DB is missing required tables: {missing_required}")

    fund_rows = source.execute(
        "SELECT fund_code, fund_name, risk_level, fee_rate, min_amount FROM fund_product ORDER BY fund_code"
    ).fetchall()
    catalog_by_code = {product["code"]: product for product in seed["products"]}
    fund_codes = {row[0] for row in fund_rows}
    catalog_codes = set(catalog_by_code)
    overlap = fund_codes & catalog_codes
    db_only = fund_codes - catalog_codes
    catalog_only = catalog_codes - fund_codes
    if (len(catalog_codes), len(fund_codes), len(overlap), len(db_only), len(catalog_only)) != (49, 37, 37, 0, 12):
        raise AssertionError("expected 49 catalog / 37 fund rows / 37 overlap / 0 DB-only / 12 catalog-only")

    for code, name, risk_level, fee_rate, min_amount in fund_rows:
        product = catalog_by_code.get(code)
        if product is None:
            continue
        if product["name"] != name or product["riskLevel"] != risk_level:
            raise AssertionError(f"catalog identity/risk mismatch for shared code {code}")
        catalog_fee = Decimal(product["fee"].rstrip("%")) / Decimal(100)
        if Decimal(str(fee_rate)) != catalog_fee:
            raise AssertionError(f"catalog fee mismatch for shared code {code}")
        catalog_min = catalog_minimum_amount(product["minInvest"])
        if Decimal(str(min_amount)) != catalog_min:
            raise AssertionError(f"catalog minimum investment mismatch for shared code {code}")

    active_release = candidate.execute(
        "SELECT catalog_version, product_count FROM demo_product_catalog_release"
        " WHERE catalog_key = 'DEMO' AND release_status = 'ACTIVE'"
    ).fetchall()
    catalog_rows = candidate.execute(
        "SELECT COUNT(*) FROM demo_product_catalog WHERE catalog_key = ? AND catalog_version = ?",
        (seed["catalogKey"], seed["catalogVersion"]),
    ).fetchone()[0]
    if active_release != [(seed["catalogVersion"], 49)] or catalog_rows != 49:
        raise AssertionError("candidate release metadata and catalog row count do not match the seed")

    return {
        "sourceTablesConserved": sorted(source_tables),
        "customerAccountRows": source.execute("SELECT COUNT(*) FROM customer_account").fetchone()[0],
        "fundProductRows": len(fund_rows),
        "catalogRows": catalog_rows,
        "commonFundCodes": len(overlap),
        "fundDbOnlyCodes": len(db_only),
        "catalogOnlyCodes": sorted(catalog_only),
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-db", type=Path, required=True)
    parser.add_argument("--candidate-db", type=Path, required=True)
    args = parser.parse_args()

    source_path = args.source_db.resolve(strict=True)
    candidate_path = args.candidate_db.resolve()
    if not candidate_path.is_absolute() or source_path == candidate_path:
        raise ValueError("source and candidate must be distinct absolute paths")
    if candidate_path.exists():
        raise FileExistsError(f"candidate already exists; refusing to overwrite: {candidate_path}")
    if not SEED_PATH.is_file() or not SCHEMA_PATH.is_file():
        raise FileNotFoundError("versioned catalog seed/schema resource is missing")

    candidate_path.parent.mkdir(parents=True, exist_ok=True)
    source_database_sha256 = sha256_file(source_path)
    seed = load_seed()
    staging_path: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(prefix="a4-catalog-", suffix=".sqlite", dir=candidate_path.parent,
                                         delete=False) as staging:
            staging_path = Path(staging.name)

        with closing(open_source_readonly(source_path)) as source:
            source_tables = source_table_snapshot(source)
            backup_target = sqlite3.connect(staging_path)
            try:
                source.backup(backup_target)
            finally:
                backup_target.close()

        candidate = sqlite3.connect(staging_path)
        try:
            seed_catalog(candidate, seed, source_database_sha256)
            with closing(open_source_readonly(source_path)) as source:
                results = verify_parity(source, candidate, source_tables, seed)
            integrity = candidate.execute("PRAGMA integrity_check").fetchone()[0]
            if integrity != "ok":
                raise AssertionError(f"candidate SQLite integrity_check failed: {integrity}")
        finally:
            candidate.close()

        os.rename(staging_path, candidate_path)
        staging_path = None
        results.update({
            "candidate": str(candidate_path),
            "sourceDatabaseSha256": source_database_sha256,
            "candidateDatabaseSha256": sha256_file(candidate_path),
            "catalogVersion": seed["catalogVersion"],
            "catalogSourceRevision": seed["sourceRevision"],
            "catalogSourceSha256": seed["sourceCatalogSha256"],
            "seedSha256": sha256_file(SEED_PATH),
        })
        print(json.dumps(results, ensure_ascii=False, indent=2, sort_keys=True))
    finally:
        if staging_path is not None and staging_path.exists():
            staging_path.unlink()


if __name__ == "__main__":
    main()
