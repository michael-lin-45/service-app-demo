"""Real loopback controls for the opt-in workflow identity routes."""

import http.client
import socket
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from gateway import BASE, GatewayHandler


class GatewayIdentityTest(unittest.TestCase):
    def serve(self, handler):
        server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()

        def stop():
            server.shutdown()
            worker.join(timeout=5)
            server.server_close()

        self.addCleanup(stop)
        return server.server_port

    def setUp(self):
        self.upstream_seen = seen = []
        self.redirect_seen = redirects = []
        self.status = 201
        self.credential = "Bearer component-only-caller"

        class RedirectSink(BaseHTTPRequestHandler):
            def do_GET(self):
                redirects.append(self.headers.get("Authorization"))
                self.send_response(200)
                self.end_headers()

            do_POST = do_GET

        sink = self.serve(RedirectSink)
        test = self

        class Upstream(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
                seen.append((self.path, self.headers.get("Authorization"), body))
                self.send_response(test.status)
                if test.status == 307:
                    self.send_header("Location", f"http://127.0.0.1:{sink}/unexpected")
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(b'{"owner":"upstream"}')

        port = self.serve(Upstream)

        class Handler(GatewayHandler):
            upstream = f"http://127.0.0.1:{port}"
            identity_routes = True

        class Disabled(Handler):
            identity_routes = False

        self.gateway = self.serve(Handler)
        self.disabled_gateway = self.serve(Disabled)
        self.body = b'{"creationRequest": "same-reference"}'

    def request_head(self, path, credentials, framing):
        headers = [("Host", "127.0.0.1"), ("Content-Type", "application/json"),
                   *framing, *(("Authorization", value) for value in credentials)]
        return (f"POST {path} HTTP/1.1\r\n"
                + "".join(f"{name}: {value}\r\n" for name, value in headers)
                + "\r\n").encode("ascii")

    def post(self, path, credentials=(), port=None, framing=None, truncated=False):
        if framing is None:
            framing = [("Content-Length", str(len(self.body)))]
        with socket.create_connection(("127.0.0.1", port or self.gateway), timeout=5) as stream:
            stream.sendall(self.request_head(path, credentials, framing) + self.body)
            if truncated:
                stream.shutdown(socket.SHUT_WR)
            with http.client.HTTPResponse(stream) as response:
                response.begin()
                return response.status, response.read()

    def test_creation_body_and_authorization_are_exact_for_new_and_replayed(self):
        path = f"{BASE}/sessions"
        self.assertEqual((201, b'{"owner":"upstream"}'), self.post(path, [self.credential]))
        self.status = 200
        self.assertEqual((200, b'{"owner":"upstream"}'), self.post(path, [self.credential]))
        self.assertEqual([(path, self.credential, self.body)] * 2, self.upstream_seen)

    def test_missing_or_ambiguous_identity_never_calls_owner(self):
        for path in (f"{BASE}/sessions", f"{BASE}/chat?sessionId=example"):
            for headers in ([], [self.credential, self.credential]):
                with self.subTest(path=path, headers=len(headers)):
                    self.assertEqual(401, self.post(path, headers)[0])
        self.assertEqual([], self.upstream_seen)

    def test_creation_query_and_disabled_route_never_call_owner(self):
        self.assertEqual(400, self.post(f"{BASE}/sessions?sessionId=client", [self.credential])[0])
        self.assertEqual(404, self.post(f"{BASE}/sessions", [self.credential], self.disabled_gateway)[0])
        self.assertEqual([], self.upstream_seen)

    def test_owner_denials_are_relayed_with_original_status(self):
        path = f"{BASE}/chat?sessionId=example"
        for status in (401, 403):
            self.status = status
            self.assertEqual((status, b'{"owner":"upstream"}'), self.post(path, [self.credential]))
        self.assertEqual([(path, self.credential, self.body)] * 2, self.upstream_seen)

    def test_ambiguous_framing_is_rejected_before_any_upstream_request(self):
        length = ("Content-Length", str(len(self.body)))
        for headers in ([length, length], [length, ("Transfer-Encoding", "chunked")],
                        [("Transfer-Encoding", "chunked")]):
            with self.subTest(headers=headers):
                status, body = self.post(f"{BASE}/sessions", [self.credential], framing=headers)
                self.assertEqual(400, status)
                self.assertIn(b"INVALID_REQUEST_FRAMING", body)
        self.assertEqual([], self.upstream_seen)

    def test_invalid_content_length_is_rejected_without_upstream_request(self):
        for value in ("-1", "+1", "1, 1", "not-a-number", "9999999999999999999999999"):
            with self.subTest(value=value):
                status, body = self.post(f"{BASE}/sessions", [self.credential],
                                         framing=[("Content-Length", value)])
                self.assertEqual(400, status)
                self.assertIn(b"INVALID_REQUEST_FRAMING", body)
        self.assertEqual([], self.upstream_seen)

    def test_split_ambiguous_request_closes_before_the_body_is_sent(self):
        length = ("Content-Length", str(len(self.body)))
        header = self.request_head(f"{BASE}/sessions", [self.credential], [length, length])
        with socket.create_connection(("127.0.0.1", self.gateway), timeout=5) as stream:
            stream.sendall(header)
            with http.client.HTTPResponse(stream) as response:
                response.begin()
                self.assertEqual(400, response.status)
                self.assertIn(b"INVALID_REQUEST_FRAMING", response.read())
            try:
                remaining = stream.recv(1)
            except (ConnectionResetError, ConnectionAbortedError):
                remaining = b""
            self.assertEqual(b"", remaining)
        self.assertEqual([], self.upstream_seen)

    def test_truncated_authenticated_body_is_not_forwarded(self):
        length = ("Content-Length", str(len(self.body) + 1))
        status, body = self.post(f"{BASE}/chat?sessionId=example", [self.credential],
                                 framing=[length], truncated=True)
        self.assertEqual(400, status)
        self.assertIn(b"INVALID_REQUEST_FRAMING", body)
        self.assertEqual([], self.upstream_seen)

    def test_redirect_never_sends_credentials_to_another_origin(self):
        self.status = 307
        path = f"{BASE}/sessions"
        status, body = self.post(path, [self.credential])
        self.assertEqual(502, status)
        self.assertIn(b"UPSTREAM_REDIRECT_REJECTED", body)
        self.assertEqual([(path, self.credential, self.body)], self.upstream_seen)
        self.assertEqual([], self.redirect_seen)


if __name__ == "__main__":
    unittest.main()
