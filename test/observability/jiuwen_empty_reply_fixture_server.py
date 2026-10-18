"""Owned HTTP fixture for EVT-02, NOT an upstream application or LLM run.

Starts the real gateway against an explicit zero-chunk upstream and a body control.
Only loopback ephemeral listeners; killing this helper cannot affect shared services.
"""
import http.server
import json
import pathlib
import sys
import threading

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'demo/mobile-bank-jiuwen-java/adapter/chat-gateway'))
from gateway import Handler  # noqa: E402


class Upstream(http.server.BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.0'

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        message = body['messages'][0]['content']
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream')
        self.end_headers()
        if message == 'EVT02_BODY_CONTROL':
            event = {'type': 'answer', 'payload': {'output': 'EVT02-BODY-CONTROL', 'result_type': 'answer'}}
            self.wfile.write(('data: ' + json.dumps(event) + '\n\n').encode())
        elif message != 'EVT02_EMPTY':
            raise ValueError('Only explicit fixture scenarios are allowed.')
        self.wfile.write(b'data: [DONE]\n\n')
        self.wfile.flush()

    def log_message(self, *_):
        pass


upstream = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Upstream)
threading.Thread(target=upstream.serve_forever, daemon=True).start()
Handler.upstream = f'http://127.0.0.1:{upstream.server_port}/query'
Handler.system_key = 'mobile-bank-jiuwen-java'
gateway = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
print(json.dumps({'gatewayPort': gateway.server_port, 'fixtureOnly': True}), flush=True)
try:
    gateway.serve_forever()
finally:
    gateway.server_close()
    upstream.shutdown()
    upstream.server_close()
