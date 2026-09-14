import importlib.util
import subprocess
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[2]
SEED_DIR = ROOT / "scripts" / "seed"


def load_script(name: str):
    path = SEED_DIR / name
    spec = importlib.util.spec_from_file_location(path.stem, path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class FullUiSeedContractTest(unittest.TestCase):
    def test_business_seed_keeps_35_cases_and_repeats_handoff_in_one_session(self):
        business_seed = load_script("business_seed.py")
        by_id = {case[0]: case for case in business_seed.CASES}

        self.assertEqual(35, len(business_seed.CASES))
        self.assertEqual(
            ["人工", "你好", "转人工", "转客服", "转人工客服", "人工客服"],
            by_id["H01"][4],
        )
        self.assertEqual(58, sum(len(case[4]) for case in business_seed.CASES))

    def test_business_seed_keeps_all_required_business_scene_families(self):
        business_seed = load_script("business_seed.py")
        by_id = {case[0]: case for case in business_seed.CASES}
        required = {
            "理财咨询": ("W04", "WEALTH_RECOMMEND"),
            "理财购买": ("W10", "WEALTH_PURCHASE"),
            "理财产品解读": ("W06", "WEALTH_INTERPRET"),
            "转账": ("T01", "TRANSFER"),
            "余额查询": ("B04", "BILL_ACCOUNT_QUERY"),
            "转人工": ("H01", "CHAT"),
            "闲聊": ("C02", "CHAT"),
            "多意图": ("R02", "ORCHESTRATION"),
        }
        for scene, (case_id, intent) in required.items():
            self.assertIn(case_id, by_id, scene)
            self.assertIn(intent, by_id[case_id][3], scene)

    def test_client_event_seed_has_correlated_latest_ui_journeys(self):
        client_seed = load_script("client_event_seed.py")
        by_id = {case[0]: case for case in client_seed.CASES}
        expected_ids = {
            "SUG-UI",
            "CARD-OPEN",
            "FLOW-ACCEPT",
            "FLOW-SUCCESS",
            "FLOW-FAIL",
            "QLT-MIX",
        }
        self.assertTrue(expected_ids.issubset(by_id), expected_ids - set(by_id))

        required = {
            "mbank_result_card_impression": {
                "turnId", "searchId", "cardId", "exposureId", "cardType", "position",
            },
            "mbank_result_card_click": {
                "turnId", "searchId", "cardId", "exposureId", "cardType", "actionType",
            },
            "mbank_business_flow_started": {
                "turnId", "searchId", "cardId", "flowId", "businessType",
            },
            "mbank_business_flow_completed": {
                "turnId", "searchId", "cardId", "flowId", "businessType", "result",
            },
        }
        seen = set()
        for case_id in expected_ids:
            for event_type, extra in by_id[case_id][3]:
                if event_type not in required:
                    continue
                seen.add(event_type)
                self.assertTrue(required[event_type].issubset(extra or {}), (case_id, event_type, extra))
        self.assertEqual(set(required), seen)

        accepted = [
            extra
            for event_type, extra in by_id["FLOW-ACCEPT"][3]
            if event_type == "mbank_business_flow_completed"
        ]
        success = [
            extra
            for event_type, extra in by_id["FLOW-SUCCESS"][3]
            if event_type == "mbank_business_flow_completed"
        ]
        self.assertEqual(["ACCEPTED"], [event["result"] for event in accepted])
        self.assertEqual(["SUCCESS"], [event["result"] for event in success])

        failed_types = [event_type for event_type, _ in by_id["FLOW-FAIL"][3]]
        self.assertIn("mbank_result_card_click", failed_types)
        self.assertIn("mbank_turn_outcome", failed_types)
        self.assertNotIn("mbank_business_flow_started", failed_types)
        self.assertNotIn("mbank_business_flow_completed", failed_types)

    def test_full_seed_dry_run_executes_business_then_ui_event_phase(self):
        script = SEED_DIR / "full_e2e_seed.py"
        self.assertTrue(script.is_file(), f"missing full seed entry: {script}")

        result = subprocess.run(
            [sys.executable, str(script), "--dry-run", "--prefix", "contract-seed"],
            cwd=ROOT,
            capture_output=True,
            text=True,
            encoding="utf-8",
            timeout=30,
        )
        output = result.stdout + result.stderr
        self.assertEqual(0, result.returncode, output)
        self.assertLess(output.index("[1/2] business seed"), output.index("[2/2] ui event seed"))
        self.assertIn("35 个用例 / 共 58 轮对话", output)
        self.assertIn("SUG-UI", output)
        self.assertIn("FLOW-ACCEPT", output)

    def test_full_seed_stops_after_first_failed_phase(self):
        script = SEED_DIR / "full_e2e_seed.py"
        self.assertTrue(script.is_file(), f"missing full seed entry: {script}")
        full_seed = load_script("full_e2e_seed.py")
        commands = [["python", "business"], ["python", "ui"]]
        with patch.object(
            full_seed.subprocess,
            "run",
            side_effect=[SimpleNamespace(returncode=7), SimpleNamespace(returncode=0)],
        ) as run:
            code = full_seed.run_commands(commands, ROOT)

        self.assertEqual(7, code)
        self.assertEqual(1, run.call_count)

    def test_answer_feedback_does_not_wait_for_session_projection(self):
        business_seed = load_script("business_seed.py")
        with patch.object(
            business_seed,
            "wait_session",
            side_effect=AssertionError("answer-level feedback must not wait for session"),
        ), patch.object(business_seed, "http_json", return_value={"code": 0, "message": "ok"}):
            ok, detail = business_seed.submit_feedback(
                "http://127.0.0.1:9090",
                "seed-session",
                "satisfied",
                timeout=1,
                retries=1,
                message_id="turn-1",
            )

        self.assertTrue(ok)
        self.assertEqual("ok", detail)

    @unittest.skipUnless(sys.platform.startswith("win"), "PowerShell entry is Windows-only")
    def test_full_ui_e2e_plan_only_is_side_effect_free_and_resolves_commands(self):
        script = ROOT / "scripts" / "run-full-ui-e2e.ps1"
        self.assertTrue(script.is_file(), f"missing full E2E runner: {script}")
        mobile_ui = ROOT.parent / "mobile-ai-bank-ui"
        result = subprocess.run(
            [
                "powershell",
                "-NoProfile",
                "-ExecutionPolicy", "Bypass",
                "-File", str(script),
                "-PlanOnly",
                "-MobileUiPath", str(mobile_ui),
            ],
            cwd=ROOT,
            capture_output=True,
            text=True,
            encoding="utf-8",
            timeout=30,
        )
        output = result.stdout + result.stderr
        self.assertEqual(0, result.returncode, output)
        self.assertIn("[PLAN] mobile UI", output)
        self.assertIn("full_e2e_seed.py", output)
        self.assertIn("playwright test", output)
        self.assertIn("PlanOnly: no process started", output)


if __name__ == "__main__":
    unittest.main()
