"""Create and verify a new SQLite Outbox seal, including committed WAL contents.

The source is opened read-only. An existing destination directory is never reused.
The manifest contains counts and digests, never event bodies or credentials.
"""
import argparse
from contextlib import closing
import hashlib
import json
from pathlib import Path
import sqlite3
import sys

TABLES = ("session_event_outbox", "session_event_sequence")


def table_evidence(db):
    if db.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
        raise ValueError("SQLITE_INTEGRITY_FAILED")
    evidence = {}
    for table in TABLES:
        schema = db.execute("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", (table,)).fetchone()
        if schema is None:
            raise ValueError("OUTBOX_TABLE_MISSING")
        # Table names come exclusively from the fixed allowlist above.
        rows = db.execute('SELECT * FROM "' + table + '"').fetchall()
        encoded = sorted(json.dumps(row, ensure_ascii=False, separators=(",", ":"),
                                    default=lambda value: {"blob_hex": value.hex()}) for row in rows)
        digest = hashlib.sha256()
        for row in encoded:
            data = row.encode("utf-8")
            digest.update(len(data).to_bytes(8, "big"))
            digest.update(data)
        objects = [dict(type=kind, name=name, sql=sql) for kind, name, sql in db.execute(
            "SELECT type,name,sql FROM sqlite_master WHERE tbl_name=? "
            "AND type IN ('table','index','trigger') ORDER BY type,name", (table,)).fetchall()]
        indexes = []
        for index in db.execute('PRAGMA index_list("' + table + '")').fetchall():
            # Index names originate in the database; quote identifiers even for an owned seal.
            quoted_name = '"' + index[1].replace('"', '""') + '"'
            indexes.append({"properties": list(index), "columns": [list(row) for row in
                            db.execute('PRAGMA index_xinfo(' + quoted_name + ')').fetchall()]})
        indexes.sort(key=lambda row: row['properties'][1])
        evidence[table] = {"rows": len(rows), "rows_sha256": digest.hexdigest(),
                           "schema_sha256": hashlib.sha256(schema[0].encode("utf-8")).hexdigest(),
                           "columns": [list(row) for row in db.execute('PRAGMA table_xinfo("' + table + '")')],
                           "foreign_keys": [list(row) for row in db.execute('PRAGMA foreign_key_list("' + table + '")')],
                           "indexes": indexes, "schema_objects": objects}
    return evidence


def seal(source, destination):
    source = source.resolve(strict=True)
    destination = destination.resolve()
    # A create-only directory is the ownership boundary, including on failures.
    destination.mkdir(parents=False, exist_ok=False)
    database = destination / "root-outbox.db"
    with closing(sqlite3.connect(source.as_uri() + "?mode=ro", uri=True, timeout=10)) as original:
        original.execute("BEGIN")
        expected = table_evidence(original)
        with closing(sqlite3.connect(database)) as backup:
            original.backup(backup)
        original.rollback()
    # Reopen independently: a successful backup call or quick_check alone is insufficient.
    with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as reopened:
        actual = table_evidence(reopened)
    if actual != expected:
        raise ValueError("OUTBOX_BACKUP_MISMATCH")
    manifest = {"version": 2, "tables": actual,
                "database_sha256": hashlib.sha256(database.read_bytes()).hexdigest()}
    with (destination / "backup-manifest.json").open("x", encoding="utf-8") as output:
        json.dump(manifest, output, ensure_ascii=False, indent=2)
    return manifest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", required=True, type=Path)
    parser.add_argument("--destination-directory", required=True, type=Path)
    args = parser.parse_args()
    try:
        manifest = seal(args.source, args.destination_directory)
    except (OSError, ValueError, sqlite3.Error) as error:
        print("BACKUP_REJECTED type=" + type(error).__name__, file=sys.stderr)
        return 1
    print(json.dumps({"backup": "VERIFIED", "tables": manifest["tables"]}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
