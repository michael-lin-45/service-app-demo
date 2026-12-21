"""Deployment helpers must not contact an implicit destination."""
import importlib.util
import os
from pathlib import Path
import unittest
from unittest.mock import patch


class DeploymentDestinationTest(unittest.TestCase):
    def setUp(self):
        env = patch.dict(os.environ, {"OBS_SSH_BIN": "ssh", "OBS_SCP_BIN": "scp"})
        env.start()
        self.addCleanup(env.stop)
        os.environ.pop("OBS_HOST", None)
        path = Path(__file__).resolve().parents[2] / "scripts/deploy/srv.py"
        spec = importlib.util.spec_from_file_location("srv", path)
        self.srv = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.srv)

    @patch("subprocess.run")
    def test_missing_or_invalid_host_stops_before_process_creation(self, run):
        for value in (None, "", "   ", "-option", "two hosts"):
            with self.subTest(value=value):
                if value is not None:
                    os.environ["OBS_HOST"] = value
                with self.assertRaisesRegex(ValueError, "OBS_HOST"):
                    self.srv.ssh("true")
                with self.assertRaisesRegex(ValueError, "OBS_HOST"):
                    self.srv.scp_upload("file", "/tmp/file")
        run.assert_not_called()

    @patch("subprocess.run")
    def test_both_helpers_use_explicit_destination(self, run):
        os.environ["OBS_HOST"] = "operator@host.invalid"
        self.srv.ssh("true")
        self.assertEqual(run.call_args.args[0][-2:], ["operator@host.invalid", "true"])
        self.srv.scp_upload("file", "/tmp/file")
        self.assertEqual(run.call_args.args[0][-2:], ["file", "operator@host.invalid:/tmp/file"])


if __name__ == "__main__":
    unittest.main()
