"""FE-04: real HTTP metadata comes from deployment, never a client-selected system."""
from __future__ import annotations

import contextlib
import http.server
import json
from pathlib import Path
import sys
import threading
import unittest
import urllib.error
import urllib.request

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'demo' /
                       'mobile-bank-jiuwen-java' / 'adapter' / 'chat-gateway'))
from gateway import Handler


@contextlib.contextmanager
def gateway_server(system_key):
    class QuietHandler(Handler):
        def log_message(self, *_):
            pass
    QuietHandler.system_key = system_key
    server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), QuietHandler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield 'http://127.0.0.1:' + str(server.server_port)
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=3)


class RuntimeInfoTest(unittest.TestCase):
    def get(self, base, path='/api/bank/runtime-info', headers=None):
        request = urllib.request.Request(base + path, headers=headers or {})
        try:
            response = urllib.request.urlopen(request, timeout=3)
        except urllib.error.HTTPError as exc:
            response = exc
        with response:
            return response.status, response.headers, json.load(response)

    def test_returns_configured_deployment_key_not_query_or_header(self):
        with gateway_server('mobile-bank-jiuwen-java') as base:
            status, headers, data = self.get(base,
                '/api/bank/runtime-info?system_key=attacker', {'X-System-Key': 'attacker'})
        self.assertEqual(200, status)
        self.assertEqual({'system_key': 'mobile-bank-jiuwen-java'}, data)
        self.assertEqual('no-store', headers.get('Cache-Control'))

    def test_missing_deployment_key_is_explicitly_unconfirmed(self):
        with gateway_server(None) as base:
            status, _, data = self.get(base)
        self.assertEqual(200, status)
        self.assertEqual({'system_key': None}, data)

    def test_unknown_or_malformed_deployment_key_is_not_a_business_identity(self):
        for value in ('UNKNOWN', 'unknown', '', ' ', '../other', 'system with spaces', 'x' * 129):
            with self.subTest(value=value), gateway_server(value) as base:
                status, _, data = self.get(base)
                self.assertEqual(200, status)
                self.assertIsNone(data['system_key'])

    def test_runtime_info_route_does_not_match_unrelated_suffix(self):
        with gateway_server('mobile-bank-jiuwen-java') as base:
            status, _, _ = self.get(base, '/api/bank/runtime-info/other')
        self.assertEqual(404, status)

    def test_existing_health_route_is_unchanged(self):
        with gateway_server(None) as base:
            status, _, data = self.get(base, '/healthz')
        self.assertEqual(200, status)
        self.assertEqual({'status': 'OK'}, data)

    def test_sse_declares_utf8_for_chinese_safe_error_text(self):
        with gateway_server('mobile-bank-jiuwen-java') as base:
            request = urllib.request.Request(base + '/api/bank/chat?sessionId=charset-fixture',
                                             data=b'{}', headers={'Content-Type': 'application/json'})
            with urllib.request.urlopen(request, timeout=3) as response:
                charset = response.headers.get_content_charset()
                text = response.read().decode('utf-8')
        self.assertEqual('utf-8', charset)
        self.assertIn('服务暂时不可用', text)


if __name__ == '__main__':
    unittest.main()
