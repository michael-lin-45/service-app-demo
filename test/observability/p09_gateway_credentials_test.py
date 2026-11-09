import http.client
import importlib.util
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path


SOURCE = Path(__file__).resolve().parents[2] / "demo/mobile-bank-jiuwen-java/adapter/chat-gateway/gateway.py"
SPEC = importlib.util.spec_from_file_location("p09_gateway", SOURCE)
GATEWAY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(GATEWAY)
CALLER = "Bearer test-only-opaque-caller"


class GatewayCredentialsTest(unittest.TestCase):
    def serve(self, handler):
        server = HTTPServer(("127.0.0.1", 0), handler)
        thread = threading.Thread(target=server.serve_forever)
        thread.start()

        def close():
            server.shutdown()
            thread.join()
            server.server_close()

        self.addCleanup(close)
        return server.server_port

    def exchange(self, *, redirect=False, auth=CALLER):
        upstream_seen, redirected_seen = [], []

        class Sink(BaseHTTPRequestHandler):
            def do_GET(self):
                redirected_seen.append(self.headers.get("Authorization"))
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b"data: [DONE]\n\n")

        sink_port = self.serve(Sink)

        class Upstream(BaseHTTPRequestHandler):
            def do_POST(self):
                self.rfile.read(int(self.headers["Content-Length"]))
                upstream_seen.append(self.headers.get("Authorization"))
                if redirect:
                    self.send_response(302)
                    self.send_header("Location", f"http://127.0.0.1:{sink_port}/other")
                    self.end_headers()
                    return
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b"data: [DONE]\n\n")

        class Handler(GATEWAY.Handler):
            upstream = f"http://127.0.0.1:{self.serve(Upstream)}/query"

        connection = http.client.HTTPConnection("127.0.0.1", self.serve(Handler), timeout=5)
        self.addCleanup(connection.close)
        headers = {"Content-Type": "application/json"}
        if auth:
            headers["Authorization"] = auth
        connection.request("POST", "/api/bank/chat", body='{"message":"hello"}', headers=headers)
        return upstream_seen, redirected_seen, connection.getresponse().read()

    def test_forwards_caller_header_unchanged_to_configured_destination(self):
        first, second, _ = self.exchange()
        self.assertEqual([CALLER], first)
        self.assertEqual([], second)

    def test_does_not_invent_caller_credentials(self):
        first, second, _ = self.exchange(auth=None)
        self.assertEqual([None], first)
        self.assertEqual([], second)

    def test_redirect_does_not_send_caller_header_to_another_destination(self):
        first, second, body = self.exchange(redirect=True)
        self.assertEqual([CALLER], first)
        self.assertEqual([], second)
        self.assertIn(b'"ERROR"', body)
        self.assertNotIn(b'"COMPLETE"', body)


if __name__ == "__main__":
    unittest.main()
