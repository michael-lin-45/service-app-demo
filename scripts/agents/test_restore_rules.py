import json
from pathlib import Path
import tempfile
import unittest
import restore_rules as rest
import rules_gen as gen

class RestoreTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name) / "project"
        self.audit = Path(self.tmp.name) / "audit"
        self.root.mkdir()
        (self.audit / "blobs").mkdir(parents=True)
        self.old = b"old rule"
        self.new = b"new rule"
        self.blob = "blobs/old.snapshot"
        (self.audit / self.blob).write_bytes(self.old)
        (self.root / "existing.md").write_bytes(self.new)
        (self.root / "created.md").write_bytes(self.new)
        self.records = [{"relative": "existing.md", "before_sha256": gen.digest(self.old), "before_blob": self.blob, "after_sha256": gen.digest(self.new)}, {"relative": "created.md", "before_sha256": None, "before_blob": None, "after_sha256": gen.digest(self.new)}]
        self.receipt = self.audit / "DEPLOYMENT.json"
        self.save()

    def save(self):
        self.receipt.write_text(json.dumps({"targets": [{"root": str(self.root), "records": self.records}]}), encoding="utf-8")

    def test_restores_original_bytes_and_removes_only_created_file(self):
        self.assertEqual(rest.restore(self.receipt), 2)
        self.assertEqual((self.root / "existing.md").read_bytes(), self.old)
        self.assertFalse((self.root / "created.md").exists())

    def test_manual_change_prevents_all_restore_writes(self):
        (self.root / "created.md").write_bytes(b"manual")
        with self.assertRaises(RuntimeError):
            rest.restore(self.receipt)
        self.assertEqual((self.root / "existing.md").read_bytes(), self.new)

    def test_backup_tampering_is_rejected(self):
        (self.audit / self.blob).write_bytes(b"tampered")
        with self.assertRaises(RuntimeError):
            rest.restore(self.receipt)
        self.assertEqual((self.root / "existing.md").read_bytes(), self.new)

    def test_target_escape_is_rejected(self):
        self.records[0]["relative"] = "../outside"
        self.save()
        with self.assertRaises(ValueError):
            rest.prepare(self.receipt)
