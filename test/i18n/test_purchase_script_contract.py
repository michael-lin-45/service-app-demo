"""Real subprocess/SQLite contract coverage. Does not replace Graph/model/UI acceptance."""
import contextlib
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest
from datetime import datetime, timezone

ROOT = Path(__file__).resolve().parents[2]
WEALTH = ROOT / "scripts" / "wealth"
ARTIFACT_ROOT = ROOT / "tmp" / "test" / "i18n" / ("purchase-script-" + datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ"))
SOURCE_FILES = ["db_helper.py", "db/init_db.py", "FUND_PURCHASE/fund_purchase.py"]


class PurchaseScriptContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        ARTIFACT_ROOT.mkdir(parents=True, exist_ok=False)
        cls.source_hashes = {name: hashlib.sha256((WEALTH / name).read_bytes()).hexdigest() for name in SOURCE_FILES}
        (ARTIFACT_ROOT / "source.json").write_text(json.dumps({
            "layer": "real-script-subprocess-and-sqlite; NOT full Graph, LLM, or browser acceptance",
            "source_root": str(WEALTH), "sha256": cls.source_hashes,
        }, indent=2), encoding="utf-8")

    def setUp(self):
        self.evidence = ARTIFACT_ROOT / self._testMethodName
        self.evidence.mkdir()
        self.sandbox = self.evidence / "sandbox"
        self.wealth = self.sandbox / "scripts" / "wealth"
        for name in SOURCE_FILES:
            destination = self.wealth / name
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(WEALTH / name, destination)
            self.assertEqual(self.source_hashes[name], hashlib.sha256(destination.read_bytes()).hexdigest())
        spec = importlib.util.spec_from_file_location("isolated_wealth_init", self.wealth / "db/init_db.py")
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        with contextlib.redirect_stdout(io.StringIO()):
            module.init_db(self.wealth / "db/customer_risk.db")
        self.calls = 0

    def action(self, action, *, expected_error=None, **kwargs):
        argv = [sys.executable, "-X", "utf8", str(self.wealth / "FUND_PURCHASE/fund_purchase.py"), "--action", action]
        for key, value in kwargs.items():
            argv += ["--" + key.replace("_", "-"), str(value)]
        started = datetime.now(timezone.utc).isoformat()
        tick = time.perf_counter()
        result = subprocess.run(argv, cwd=self.sandbox, env={**os.environ, "PYTHONUTF8": "1", "PYTHONIOENCODING": "utf-8"},
                                capture_output=True, text=True, encoding="utf-8", timeout=30)
        self.calls += 1
        record = {"argv": argv, "cwd": str(self.sandbox), "started_utc": started,
                  "finished_utc": datetime.now(timezone.utc).isoformat(), "elapsed_seconds": time.perf_counter() - tick,
                  "native_exit": result.returncode, "stdout": result.stdout, "stderr": result.stderr}
        (self.evidence / ("%02d-%s.json" % (self.calls, action))).write_text(json.dumps(record, ensure_ascii=False, indent=2), encoding="utf-8")
        self.assertEqual(0, result.returncode, result.stderr)
        payload = json.loads(result.stdout)
        if expected_error:
            self.assertIs(payload.get("success"), False, payload)
            self.assertEqual(expected_error, payload["error"]["code"])
            self.assertNotIn("orderId", payload.get("data", {}))
            return payload
        self.assertIs(payload.get("success"), True, payload)
        self.assertIsNone(payload.get("error"), payload)
        return payload

    def test_explicit_code_wins_over_conflicting_display_name(self):
        result = self.action("resolve_fund", fund_code="519066", fund_name="华夏现金宝货币基金")
        self.assertEqual(1, result["data"]["matches"])
        self.assertEqual("519066", result["stateUpdates"]["fundPurchase.fundCode"])
        self.assertEqual("汇添富蓝筹稳健混合", result["stateUpdates"]["fundPurchase.fundName"])

    def test_unknown_explicit_code_does_not_fall_back_to_a_valid_name(self):
        result = self.action("resolve_fund", fund_code="999999", fund_name="汇添富蓝筹稳健混合")
        self.assertEqual(0, result["data"]["matches"])
        self.assertNotIn("fundPurchase.fundCode", result["stateUpdates"])

    def test_demo_card_amounts_need_no_risk_tables_or_scores(self):
        with contextlib.closing(sqlite3.connect(self.wealth / "db/customer_risk.db")) as db:
            db.executescript("DROP TABLE customer_risk_assessment; DROP TABLE suitability_rule;")
        customer = self.action("get_demo_customer", customer_id="沈砚")
        self.assertNotIn("riskAssessmentStatus", customer["data"])
        self.assertTrue(all(customer["data"][k] for k in ("kycPassed", "amlPassed", "agreementsSigned")))
        fund = self.action("resolve_fund", fund_name="稳利宝稳健版")
        code = fund["stateUpdates"]["fundPurchase.fundCode"]
        self.assertEqual("WLB-WJ", code)
        sale = self.action("get_sale_facts", fund_code=code)
        self.assertTrue(sale["data"]["isOnSale"])
        self.assertEqual(10000, sale["data"]["minAmount"])
        for amount in (10000, 20000, 9900):
            with self.subTest(amount=amount):
                preview = self.action("assembly_build", customer_id="沈砚", fund_code=code,
                                      amount=str(amount), account_id="ACC_SHEN_01")
                self.assertIs(preview["data"]["passed"], amount >= 10000)
                self.assertEqual("fundPurchase.previewRef" in preview["stateUpdates"], amount >= 10000)

    def test_actual_risk_eligibility_preview_and_native_acceptance_have_fixed_oracles(self):
        with contextlib.closing(sqlite3.connect(self.wealth / "db/customer_risk.db")) as connection:
            self.assertEqual((2.3456, 0.0012, 100.0, "CNY"), connection.execute(
                "SELECT nav,fee_rate,min_amount,currency FROM fund_product WHERE fund_code='519066'").fetchone())
            self.assertEqual(85300.50, connection.execute(
                "SELECT balance FROM customer_account WHERE account_id='ACC_SHEN_01'").fetchone()[0])
        initial = self.action("get_prerequisites", customer_id="沈砚")
        self.assertEqual("missing", initial["stateUpdates"]["fundPurchase.riskAssessmentStatus"])
        risk = self.action("calculate_risk_score", customer_id="沈砚", age_range="30-45",
                           income_stability="稳定", investment_exp="3年以上", loss_tolerance="10%-20%")
        self.assertEqual(12, risk["data"]["riskScore"])
        self.assertEqual("平衡", risk["data"]["riskLevel"])
        eligible = self.action("eligibility_batch", customer_id="沈砚", fund_code="519066")
        self.assertEqual("matched", eligible["stateUpdates"]["fundPurchase.suitabilityResult"])
        for locale, name in [("zh-CN", "汇添富蓝筹稳健混合"), ("en-US", "China Universal Blue-chip Steady Blend")]:
            with self.subTest(locale=locale):
                resolved = self.action("resolve_fund", fund_code="519066", fund_name=name)
                self.assertEqual("519066", resolved["stateUpdates"]["fundPurchase.fundCode"])
                preview = self.action("assembly_build", customer_id="沈砚", fund_code="519066", amount="10000", account_id="ACC_SHEN_01")
                self.assertIs(preview["data"]["passed"], True)
                state = preview["stateUpdates"]
                self.assertEqual(10000, state["fundPurchase.amount"])
                self.assertEqual(12, state["fundPurchase.subscriptionFee"])
                self.assertEqual(0.0012, state["fundPurchase.subscriptionRate"])
                self.assertIn("4263.3", state["fundPurchase.previewContent"])
                self.assertIn("2.3456", state["fundPurchase.previewContent"])
                confirmed = self.action("verify_confirm", confirmed="true")
                self.assertIs(confirmed["data"]["confirmed"], True)
                auth = self.action("perform_auth", customer_id="沈砚")
                self.action("submit", customer_id="沈砚", confirmation_id=confirmed["data"]["confirmationId"],
                            auth_id=auth["data"]["authId"], expected_error="SUBMIT_BINDING_INVALID")
                ref = state["fundPurchase.previewRef"]
                submitted = self.action("submit", customer_id="沈砚", confirmation_id=ref,
                                        auth_id=auth["data"]["authId"], idempotency_key=ref,
                                        account_id=state["fundPurchase.debitAccount"])
                self.assertEqual("ACC_SHEN_01", submitted["data"]["accountId"])
                self.assertEqual("ACCEPTED", submitted["data"]["orderStatus"])
                status = self.action("get_order_status", order_id=submitted["data"]["orderId"])
                self.assertEqual("ACCEPTED", status["data"]["status"])
        # Native scripts simulate acceptance; this does not claim a real debit or a Graph confirmation decision.

    def test_native_assembly_rejects_below_minimum_without_a_preview(self):
        result = self.action("assembly_build", customer_id="沈砚", fund_code="519066", amount="50", account_id="ACC_SHEN_01")
        self.assertIs(result["data"]["passed"], False)
        self.assertTrue(result["data"]["reasons"])
        self.assertNotIn("fundPurchase.previewRef", result["stateUpdates"])

    @classmethod
    def tearDownClass(cls):
        for name, expected in cls.source_hashes.items():
            if hashlib.sha256((WEALTH / name).read_bytes()).hexdigest() != expected:
                raise AssertionError("Source changed during verification: " + name)


if __name__ == "__main__":
    print("EVIDENCE_ROOT=" + str(ARTIFACT_ROOT), flush=True)
    unittest.main(verbosity=2)
