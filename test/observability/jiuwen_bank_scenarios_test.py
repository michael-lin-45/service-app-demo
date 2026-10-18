"""The shared driver must exercise actual HTTP, keep identity server-owned and reject false success."""
import importlib.util
import json
import pathlib
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SPEC = importlib.util.spec_from_file_location('bank_scenarios', pathlib.Path(__file__).with_name('jiuwen_bank_scenarios.py'))
driver = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(driver)


class SharedScenarioTest(unittest.TestCase):
    def test_duplicate_terminal_is_a_failure_even_when_complete_is_present(self):
        with self.assertRaisesRegex(AssertionError, 'exactly one terminal'):
            driver.assert_step([{'type': 'COMPLETE'}, {'type': 'ERROR'}], {'terminal': 'COMPLETE'})

    def test_error_or_empty_reply_cannot_pass_a_balance_step(self):
        for events in ([{'type': 'ERROR'}], [{'type': 'COMPLETE'}]):
            with self.assertRaises(AssertionError):
                driver.assert_step(events, {'terminal': 'COMPLETE', 'minContentChunks': 1})

    def test_ambiguity_requires_real_multiple_candidates(self):
        with self.assertRaises(AssertionError):
            driver.assert_step([{'type': 'DISAMBIGUATION', 'candidateIntents': ['only-one']}],
                               {'terminal': 'DISAMBIGUATION', 'minCandidates': 2})

    def test_same_manifest_drives_both_http_targets_without_client_identity(self):
        captured = []

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                captured.append((self.path, json.loads(self.rfile.read(int(self.headers['Content-Length']))), self.headers.get('Accept')))
                self.send_response(200)
                self.send_header('Content-Type', 'text/event-stream')
                self.end_headers()
                self.wfile.write(b'data: {"type":"CHUNK","content":"balance returned"}\r\n\r\ndata: {"type":"COMPLETE"}\r\n\r\n')

        server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            manifest = pathlib.Path(__file__).parents[2] / 'demo/mobile-bank-jiuwen-java/scenarios/bank-e2e.json'
            with tempfile.TemporaryDirectory() as directory:
                proofs = [driver.run(manifest, 'balance-read', 'http://127.0.0.1:' + str(server.server_port),
                                     system, pathlib.Path(directory) / system)
                          for system in ('mbank-demo', 'mobile-bank-jiuwen-java')]
            self.assertEqual(proofs[0]['manifestSha256'], proofs[1]['manifestSha256'])
            self.assertTrue(all(proof['pass'] for proof in proofs))
            self.assertEqual([row[1]['message'] for row in captured], ['查我的余额', '查我的余额'])
            for _, body, accept in captured:
                self.assertEqual(set(body), {'message', 'userId', 'turnId'})
                self.assertEqual(accept, 'text/event-stream')
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    def test_duplicate_scenario_ids_are_rejected_before_any_request(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / 'duplicate.json'
            path.write_text(json.dumps({'schemaVersion': 1, 'scenarios': [{'id': 'x'}, {'id': 'x'}]}), encoding='utf-8')
            with self.assertRaises(ValueError):
                driver.load_manifest(path)


if __name__ == '__main__':
    unittest.main()
