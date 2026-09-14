import importlib.util
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts" / "seed" / "periodic_quarter_seed.py"


def load_script():
    spec = importlib.util.spec_from_file_location(SCRIPT.stem, SCRIPT)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load {SCRIPT}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class PeriodicQuarterSeedContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.seed = load_script()

    def test_four_batches_cover_business_and_ui_cases_without_overlap(self):
        business = [f"B{i:02d}" for i in range(35)]
        ui = [f"UI-{i:02d}" for i in range(18)]
        business_batches = self.seed.split_batches(business, 4)
        ui_batches = self.seed.split_batches(ui, 4)

        self.assertEqual([9, 9, 9, 8], [len(batch) for batch in business_batches])
        self.assertEqual([5, 5, 4, 4], [len(batch) for batch in ui_batches])
        self.assertEqual(business, [item for batch in business_batches for item in batch])
        self.assertEqual(ui, [item for batch in ui_batches for item in batch])

    def test_state_advances_only_after_both_seed_phases_succeed(self):
        with tempfile.TemporaryDirectory() as temp:
            state_path = Path(temp) / "state.json"
            state = self.seed.load_state(state_path, 4)
            self.assertEqual({"next_batch": 0, "cycle": 0, "run_number": 0}, state)

            args = self.seed.PeriodicArgs(
                base_url="http://agent",
                events_url="http://obs",
                users=1,
                channel="app",
                delay=0,
                event_delay=0,
                timeout=5,
                event_timeout=5,
                prefix="scheduled",
                skip_health=True,
                sse=False,
                no_feedback=True,
                no_handoff=True,
            )
            with patch.object(self.seed, "run_phase", side_effect=[0, 7]) as run_phase:
                code = self.seed.execute_batch(args, state_path, batch_count=4)
            self.assertEqual(7, code)
            self.assertFalse(state_path.exists())
            self.assertEqual(2, run_phase.call_count)

            with patch.object(self.seed, "run_phase", return_value=0) as run_phase:
                code = self.seed.execute_batch(args, state_path, batch_count=4)
            self.assertEqual(0, code)
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertEqual({"next_batch": 1, "cycle": 0, "run_number": 1}, saved)
            first_commands = [call.args[0] for call in run_phase.call_args_list]
            self.assertNotEqual(first_commands[0][first_commands[0].index("--user-id") + 1], "")
            self.assertIn("--ids", first_commands[0])
            self.assertIn("--ids", first_commands[1])

    def test_four_successful_invocations_cycle_and_change_user_and_prefix(self):
        with tempfile.TemporaryDirectory() as temp:
            state_path = Path(temp) / "state.json"
            args = self.seed.PeriodicArgs(
                base_url="http://agent",
                events_url="http://obs",
                users=1,
                channel="app",
                delay=0,
                event_delay=0,
                timeout=5,
                event_timeout=5,
                prefix=None,
                skip_health=True,
                sse=False,
                no_feedback=True,
                no_handoff=True,
            )
            commands = []
            with patch.object(self.seed, "run_phase", side_effect=lambda command: commands.append(command) or 0):
                for _ in range(4):
                    self.assertEqual(0, self.seed.execute_batch(args, state_path, batch_count=4))
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertEqual({"next_batch": 0, "cycle": 1, "run_number": 4}, saved)
            users = [command[command.index("--user-id") + 1] for command in commands[::2]]
            prefixes = [command[command.index("--prefix") + 1] for command in commands[::2]]
            self.assertEqual(4, len(set(users)))
            self.assertEqual(4, len(set(prefixes)))


if __name__ == "__main__":
    unittest.main()
