import importlib.util
import contextlib
import io
import sqlite3
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
INIT_DB = ROOT / "scripts" / "wealth" / "db" / "init_db.py"


def load_init_db():
    spec = importlib.util.spec_from_file_location("wealth_init_db", INIT_DB)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load {INIT_DB}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class WealthProductSeedTest(unittest.TestCase):
    def test_wanlibao_stable_variant_is_seeded_with_ten_thousand_minimum(self):
        module = load_init_db()
        with tempfile.TemporaryDirectory(dir=ROOT / "tmp" / "test") as temp_dir:
            database = Path(temp_dir) / "customer_risk.db"
            with contextlib.redirect_stdout(io.StringIO()):
                module.init_db(database)
            with contextlib.closing(sqlite3.connect(database)) as connection:
                row = connection.execute(
                    "SELECT fund_code, min_amount, is_on_sale FROM fund_product WHERE fund_code = ?",
                    ("WLB-WJ",),
                ).fetchone()

        self.assertEqual(("WLB-WJ", 10000.0, 1), row)

    def test_zhaozhaoying_is_seeded_as_purchasable_product(self):
        module = load_init_db()
        with tempfile.TemporaryDirectory(dir=ROOT / "tmp" / "test") as temp_dir:
            database = Path(temp_dir) / "customer_risk.db"
            with contextlib.redirect_stdout(io.StringIO()):
                module.init_db(database)
            with contextlib.closing(sqlite3.connect(database)) as connection:
                row = connection.execute(
                    "SELECT fund_code, fund_name, is_on_sale FROM fund_product WHERE fund_name = ?",
                    ("朝朝盈",),
                ).fetchone()

        self.assertEqual(("ZZY", "朝朝盈", 1), row)


if __name__ == "__main__":
    unittest.main()
