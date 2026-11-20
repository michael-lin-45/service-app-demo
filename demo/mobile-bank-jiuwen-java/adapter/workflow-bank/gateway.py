# -*- coding: utf-8 -*-
"""Workflow 银行模式的 Python SSE 适配网关（79 原生图设计，Task 1）。

标准库实现；不做任何身份判定——mode/system/producer/指纹只由上游 Java 服务
（默认 18411）给出，网关只透传。未就绪（OWNER_NOT_REGISTERED）时上游 503，
网关原样透传拒绝，不缓存、不改写。
用法：
  python gateway.py [--port 18410] [--upstream http://127.0.0.1:18411]
端口与上游来自参数或环境变量 WORKFLOW_GATEWAY_PORT / WORKFLOW_GATEWAY_UPSTREAM；
不接受任何凭据参数（密码不进命令行）。
"""
from __future__ import annotations

import argparse
import json
import os
import math
import re
import sys
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

BASE = "/api/jiuwen/workflow-bank"
READONLY_GATEWAY_HEADER = "X-Workflow-Readonly-Gateway"


class RejectIdentityRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


_identity_opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), RejectIdentityRedirect())


class GatewayHandler(BaseHTTPRequestHandler):
    upstream = "http://127.0.0.1:18411"
    upstream_timeout = 210.0  # Java agent request budget is 180 seconds.
    protocol_version = "HTTP/1.1"
    identity_routes = False
    readonly_gateway_token = None

    def log_message(self, fmt, *args):  # 安静模式：不把请求体打进日志
        pass

    def _proxy(self, method: str, target: str, authorization=None, *, body_length=None):
        url = self.upstream + target
        length = int(self.headers.get("Content-Length") or 0) if body_length is None else body_length
        body = self.rfile.read(length) if length else None
        if body_length is not None and length and len(body) != length:
            self._reject_identity_framing()
            return
        request = urllib.request.Request(url, data=body, method=method)
        for header in ("Content-Type", "Accept"):
            if self.headers.get(header):
                request.add_header(header, self.headers[header])
        opener = urllib.request.urlopen
        if self.readonly_gateway_token is not None:
            # Never pass through a caller's copy of this header.
            request.add_header(READONLY_GATEWAY_HEADER, self.readonly_gateway_token)
            opener = _identity_opener.open
        if authorization is not None:
            request.add_header("Authorization", authorization)
            opener = _identity_opener.open
        try:
            with opener(request, timeout=self.upstream_timeout) as response:
                if response.headers.get_content_type() == "text/event-stream":
                    self._stream(response)
                else:
                    self._relay(response.status, response.headers, response.read())
        except urllib.error.HTTPError as error:
            with error:
                if (authorization is not None or self.readonly_gateway_token is not None) and 300 <= error.code < 400:
                    self._unavailable(502, "UPSTREAM_REDIRECT_REJECTED")
                else:
                    self._relay(error.code, error.headers, error.read())
        except TimeoutError:
            self._unavailable(504, "UPSTREAM_TIMEOUT")
        except urllib.error.URLError as unreachable:
            timeout = isinstance(unreachable.reason, TimeoutError)
            self._unavailable(504 if timeout else 503,
                              "UPSTREAM_TIMEOUT" if timeout else "UPSTREAM_UNREACHABLE")
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            self.close_connection = True

    def _reject_identity_framing(self):
        self.close_connection = True
        self._unavailable(400, "INVALID_REQUEST_FRAMING")

    def _unavailable(self, status, reason):
        payload = json.dumps({"ready": False, "reason": reason}).encode()
        self._relay(status, {"Content-Type": "application/json"}, payload)

    def _stream(self, response):
        self.send_response(response.status)
        self.send_header("Content-Type", response.headers.get("Content-Type"))
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        try:
            while True:
                chunk = response.read1(8192)
                if not chunk:
                    break
                self.wfile.write(chunk)
                self.wfile.flush()
        except TimeoutError:
            # Headers have already been sent: report transport failure, never a
            # fabricated business terminal or a second HTTP status line.
            self.wfile.write(b'event: error\ndata: {"reason":"UPSTREAM_TIMEOUT"}\n\n')
            self.wfile.flush()

    def _relay(self, status, headers, payload: bytes):
        self.send_response(status)
        for name in ("Content-Type",):
            if headers.get(name):
                self.send_header(name, headers[name])
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        if payload:
            self.wfile.write(payload)

    def do_GET(self):
        route = self._route_path()
        if route == "/api/bank/runtime-info":
            self._proxy("GET", self.path.replace("/api/bank/runtime-info", f"{BASE}/runtime-info", 1))
        elif route in (f"{BASE}/runtime-info", "/api/bank/accounts"): 
            self._proxy("GET", self.path)
        else:
            self.send_error(404)

    def do_POST(self):
        route = urlsplit(self.path)
        is_creation = route.path == f"{BASE}/sessions"
        if route.path != f"{BASE}/chat" and not (self.identity_routes and is_creation):
            self.send_error(404)
            return
        if not self.identity_routes and self.readonly_gateway_token is None:
            self._proxy("POST", self.path)
            return

        authorization = self.headers.get_all("Authorization", [])
        if self.identity_routes and (len(authorization) != 1 or not authorization[0].strip()):
            self._relay(401, {"Content-Type": "application/json"},
                        b'{"error":"CALLER_UNAUTHENTICATED"}')
            self.close_connection = True
            return
        if route.netloc or route.scheme or route.fragment or (is_creation and route.query):
            self._relay(400, {"Content-Type": "application/json"}, b'{"error":"INVALID_REQUEST_TARGET"}')
            self.close_connection = True
            return
        lengths = self.headers.get_all("Content-Length", [])
        length_text = lengths[0].strip(" \t") if lengths else "0"
        if (len(lengths) > 1 or self.headers.get_all("Transfer-Encoding")
                or not length_text.isascii() or not length_text.isdecimal()):
            self._reject_identity_framing()
            return
        try:
            length = int(length_text)
        except ValueError:
            self._reject_identity_framing()
            return
        if length > sys.maxsize:
            self._reject_identity_framing()
            return
        self._proxy("POST", self.path, authorization[0] if self.identity_routes else None, body_length=length)

    def _route_path(self) -> str:
        return urlsplit(self.path).path


def main() -> int:
    parser = argparse.ArgumentParser(description="Workflow bank SSE gateway")
    parser.add_argument("--port", type=int,
                        default=int(os.environ.get("WORKFLOW_GATEWAY_PORT", "18410")))
    parser.add_argument("--upstream",
                        default=os.environ.get("WORKFLOW_GATEWAY_UPSTREAM",
                                               "http://127.0.0.1:18411"))
    parser.add_argument("--upstream-timeout", type=float,
                        default=float(os.environ.get("WORKFLOW_GATEWAY_TIMEOUT", "210")))
    parser.add_argument("--identity-routes", action="store_true",
                        help="Enable authenticated session creation and chat on the fixed local workflow origin")
    parser.add_argument("--private-readonly-context", action="store_true",
                        help="Use a process-local gateway credential for the isolated read-only context")
    args = parser.parse_args()
    if args.private_readonly_context and args.identity_routes:
        parser.error("private read-only context and identity routes are separate modes")
    if args.identity_routes or args.private_readonly_context:
        origin = urlsplit(args.upstream)
        if (origin.scheme != "http" or origin.hostname != "127.0.0.1" or origin.username is not None
                or origin.password is not None or origin.path or origin.query or origin.fragment or not origin.port):
            parser.error("protected routes require an explicit http://127.0.0.1:PORT workflow origin")
    token = None
    if args.private_readonly_context:
        token = os.environ.get("WORKFLOW_BANK_READONLY_CONTEXT_GATEWAY_TOKEN", "")
        if re.fullmatch(r"[0-9a-f]{64}", token) is None:
            parser.error("private read-only context requires a gateway credential")
    if not math.isfinite(args.upstream_timeout) or args.upstream_timeout <= 0:
        parser.error("upstream timeout must be finite and positive")
    GatewayHandler.upstream = args.upstream
    GatewayHandler.upstream_timeout = args.upstream_timeout
    GatewayHandler.identity_routes = args.identity_routes
    GatewayHandler.readonly_gateway_token = token
    server = ThreadingHTTPServer(("127.0.0.1", args.port), GatewayHandler)
    # Print the actually bound port (an ephemeral port when --port 0 is requested).
    print(f"workflow gateway on 127.0.0.1:{server.server_address[1]} -> {args.upstream}", flush=True)
    server.serve_forever()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
