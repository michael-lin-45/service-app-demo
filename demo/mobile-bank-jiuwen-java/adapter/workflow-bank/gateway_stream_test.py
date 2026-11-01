"""Real HTTP controls for progressive SSE relay and bounded upstream timeouts."""
import threading
import unittest
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from gateway import GatewayHandler


class GatewayStreamTest(unittest.TestCase):
    def setUp(self):
        self.release = threading.Event()
        release = self.release

        class Upstream(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                self.rfile.read(int(self.headers.get('Content-Length', 0)))
                if self.path.endswith('?slow'):
                    release.wait(2)
                    return
                self.send_response(200)
                self.send_header('Content-Type', 'text/event-stream')
                self.end_headers()
                self.wfile.write(b'data: first\n\n')
                self.wfile.flush()
                release.wait(2)
                self.wfile.write(b'data: second\n\n')
                self.wfile.flush()

        self.upstream = ThreadingHTTPServer(('127.0.0.1', 0), Upstream)

        class Proxy(GatewayHandler):
            upstream = 'http://127.0.0.1:' + str(self.upstream.server_port)
            upstream_timeout = 0.2

        self.proxy = ThreadingHTTPServer(('127.0.0.1', 0), Proxy)
        for server in (self.upstream, self.proxy):
            threading.Thread(target=server.serve_forever, daemon=True).start()

    def tearDown(self):
        self.release.set()
        for server in (self.proxy, self.upstream):
            server.shutdown()
            server.server_close()

    def request(self, suffix=''):
        return urllib.request.Request(
            'http://127.0.0.1:' + str(self.proxy.server_port)
            + '/api/jiuwen/workflow-bank/chat' + suffix,
            data=b'{}', headers={'Content-Type': 'application/json'})

    def test_first_event_arrives_before_upstream_finishes(self):
        with urllib.request.urlopen(self.request(), timeout=1) as response:
            self.assertEqual('text/event-stream', response.headers.get_content_type())
            self.assertEqual(b'data: first\n', response.readline())
            self.assertFalse(self.release.is_set())
            self.release.set()
            self.assertEqual(b'\ndata: second\n\n', response.read())

    def test_upstream_header_timeout_is_controlled_504(self):
        with self.assertRaises(urllib.error.HTTPError) as caught:
            urllib.request.urlopen(self.request('?slow'), timeout=1)
        self.assertEqual(504, caught.exception.code)
        self.assertIn(b'UPSTREAM_TIMEOUT', caught.exception.read())

    def test_timeout_after_headers_is_transport_error_not_business_completion(self):
        with urllib.request.urlopen(self.request(), timeout=1) as response:
            payload = response.read()
            self.assertIn(b'data: first', payload)
            self.assertIn(b'UPSTREAM_TIMEOUT', payload)
            self.assertNotIn(b'COMPLETE', payload)
            self.assertNotIn(b'HTTP/1.1 504', payload)

    def test_default_timeout_covers_agent_budget(self):
        self.assertGreater(GatewayHandler.upstream_timeout, 180)


if __name__ == '__main__':
    unittest.main()
