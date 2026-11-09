"""Exercise the chat adapter over real loopback sockets with an SSE wire fixture."""

import contextlib
import http.client
import http.server
import io
import json
import os
from pathlib import Path
import socket
import sys
import threading
import unittest

from jiuwen_owned_client_abort import abort_owned_socket

GATEWAY_DIR = (
    Path(__file__).resolve().parents[2]
    / "demo/mobile-bank-jiuwen-java/adapter/chat-gateway"
)
sys.path.insert(0, str(GATEWAY_DIR))
from gateway import Handler


@contextlib.contextmanager
def serve(handler):
    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler) as server:
        server.daemon_threads = False
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        try:
            yield server.server_port
        finally:
            server.shutdown()
            thread.join()


def request_body():
    return json.dumps({"message": "transport fixture", "userId": "loopback"}).encode()


def read_stream(port, session):
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=8)
    try:
        connection.request(
            "POST", "/api/bank/chat?sessionId=" + session, body=request_body(),
            headers={"Content-Type": "application/json", "Accept": "text/event-stream"},
        )
        response = connection.getresponse()
        frames = [
            line.removeprefix(b"data: ")
            for line in response.read().splitlines() if line.startswith(b"data: ")
        ]
        return response.status, [json.loads(frame) for frame in frames[:-1]], frames[-1:]
    finally:
        connection.close()


@unittest.skipUnless(os.name == "nt", "D93 abortive-close fixture uses Windows Winsock")
class GatewayDisconnectTest(unittest.TestCase):
    def test_distinguishes_client_abort_from_upstream_reset(self):
        client_aborted = threading.Event()
        upstream_released = threading.Event()
        upstream_failures = []

        class Upstream(http.server.BaseHTTPRequestHandler):
            def send_chunk(self, text):
                raw = json.dumps({"type": "llm_output", "payload": {"content": text}})
                self.wfile.write(("data: " + raw + "\n\n").encode())
                self.wfile.flush()

            def do_POST(self):
                body = self.rfile.read(int(self.headers["Content-Length"]))
                session = json.loads(body)["conversation_id"]
                if session == "upstream-reset":
                    self.rfile.close()
                    abort_owned_socket(self.connection)
                    return
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()
                self.send_chunk("transport-prefix")
                if session != "client-reset":
                    return
                if not client_aborted.wait(5):
                    upstream_failures.append("client did not abort after first SSE frame")
                    return
                self.send_chunk("transport-after-reset")
                self.connection.settimeout(5)
                try:
                    if self.connection.recv(1) == b"":
                        upstream_released.set()
                except ConnectionResetError:
                    upstream_released.set()
                except TimeoutError:
                    upstream_failures.append("gateway kept the upstream socket open")

            def log_message(self, *_args):
                pass

        stderr = io.StringIO()
        with contextlib.redirect_stderr(stderr), serve(Upstream) as upstream_port:
            class Gateway(Handler):
                upstream = f"http://127.0.0.1:{upstream_port}/query"
                timeout_sec = 8

            with serve(Gateway) as gateway_port:
                with socket.create_connection(("127.0.0.1", gateway_port), timeout=5) as client:
                    body = request_body()
                    request = (
                        "POST /api/bank/chat?sessionId=client-reset HTTP/1.1\r\n"
                        f"Host: 127.0.0.1:{gateway_port}\r\n"
                        "Content-Type: application/json\r\n"
                        f"Content-Length: {len(body)}\r\n\r\n"
                    )
                    client.sendall(request.encode() + body)
                    prefix = b""
                    while b"transport-prefix" not in prefix or not prefix.endswith(b"\n\n"):
                        data = client.recv(4096)
                        self.assertTrue(data, "gateway closed before first nonterminal frame")
                        prefix += data
                    self.assertIn(b"200 OK", prefix)
                    self.assertIn(b'"type": "CHUNK"', prefix)
                    abort_owned_socket(client)
                    client_aborted.set()
                self.assertTrue(upstream_released.wait(6), upstream_failures)
                healthy = read_stream(gateway_port, "healthy")
                upstream_fault = read_stream(gateway_port, "upstream-reset")

        self.assertEqual(upstream_failures, [])
        self.assertEqual([frame["type"] for frame in healthy[1]], ["CHUNK", "COMPLETE"])
        self.assertEqual((healthy[0], healthy[2]), (200, [b"[DONE]"]))
        self.assertEqual([frame["type"] for frame in upstream_fault[1]], ["ERROR"])
        self.assertEqual(upstream_fault[1][0]["outcomeReason"], "UPSTREAM_ERROR")
        self.assertEqual((upstream_fault[0], upstream_fault[2]), (200, [b"[DONE]"]))
        log = stderr.getvalue()
        self.assertNotIn("Traceback", log, log)
        self.assertEqual(log.count("client disconnected while streaming chat"), 1, log)
        self.assertEqual(log.count("upstream failed:"), 1, log)
        print("Client RST released upstream; healthy and upstream RST controls passed.")


if __name__ == "__main__":
    unittest.main(verbosity=2)
