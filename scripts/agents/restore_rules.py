#!/usr/bin/env python3
"""Check or explicitly restore managed r2 files to the recorded r1 baseline."""
import argparse
import json
from pathlib import Path
import sys
import rules_gen as gen

def prepare(receipt_path):
    receipt_path = Path(receipt_path).resolve()
    audit = receipt_path.parent
    receipt = json.loads(receipt_path.read_text(encoding="utf-8"))
    operations = []
    for target in receipt["targets"]:
        root = Path(target["root"]).resolve()
        if len(root.parts) < 2:
            raise ValueError("Refuse drive/filesystem root")
        for record in target["records"]:
            destination = gen.safe(root, record["relative"])
            if gen.current(destination) != record["after_sha256"]:
                raise RuntimeError("Changed since deployment: " + str(destination))
            data = None
            if record["before_sha256"] is not None:
                blob = (audit / record["before_blob"]).resolve()
                if not blob.is_relative_to(audit):
                    raise ValueError("Backup escapes audit directory")
                data = blob.read_bytes()
                if gen.digest(data) != record["before_sha256"]:
                    raise RuntimeError("Backup hash mismatch: " + str(blob))
            operations.append((root, record, data))
    return operations

def restore(receipt_path):
    operations = prepare(receipt_path)
    for root, record, data in operations:
        destination = gen.safe(root, record["relative"])
        if data is not None:
            gen.apply({record["relative"]: data}, root, {record["relative"]: record["after_sha256"]})
        elif destination.exists():
            if gen.current(destination) != record["after_sha256"]:
                raise RuntimeError("Concurrent change: " + str(destination))
            destination.unlink()
    return len(operations)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--receipt", type=Path, required=True)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check", action="store_true")
    mode.add_argument("--restore", action="store_true")
    args = parser.parse_args()
    try:
        count = restore(args.receipt) if args.restore else len(prepare(args.receipt))
        print(("RESTORE" if args.restore else "RESTORE_CHECK") + " PASS files=" + str(count))
        return 0
    except (OSError, ValueError, RuntimeError, KeyError) as error:
        print("ERROR " + str(error), file=sys.stderr)
        return 2

if __name__ == "__main__":
    sys.exit(main())
