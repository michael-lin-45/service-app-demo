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
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BASE = "/api/jiuwen/workflow-bank"


class GatewayHandler(BaseHTTPRequestHandler):
    upstream = "http://127.0.0.1:18411"
    upstream_timeout = 210.0  # Java agent request budget is 180 seconds.
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # 安静模式：不把请求体打进日志
        pass

    def _proxy(self, method: str):
        url = self.upstream + self.path
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else None
        request = urllib.request.Request(url, data=body, method=method)
        for header in ("Content-Type", "Accept"):
            if self.headers.get(header):
                request.add_header(header, self.headers[header])
        try:
            with urllib.request.urlopen(request, timeout=self.upstream_timeout) as response:
                if response.headers.get_content_type() == "text/event-stream":
                    self._stream(response)
                else:
                    self._relay(response.status, response.headers, response.read())
        except urllib.error.HTTPError as error:
            self._relay(error.code, error.headers, error.read())
        except TimeoutError:
            self._unavailable(504, "UPSTREAM_TIMEOUT")
        except urllib.error.URLError as unreachable:
            timeout = isinstance(unreachable.reason, TimeoutError)
            self._unavailable(504 if timeout else 503,
                              "UPSTREAM_TIMEOUT" if timeout else "UPSTREAM_UNREACHABLE")
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            self.close_connection = True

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
        if self._route_path() == f"{BASE}/runtime-info":
            self._proxy("GET")
        else:
            self.send_error(404)

    def do_POST(self):
        if self._route_path() == f"{BASE}/chat":
            self._proxy("POST")
        else:
            self.send_error(404)

    def _route_path(self) -> str:
        return urllib.parse.urlsplit(self.path).path


def main() -> int:
    parser = argparse.ArgumentParser(description="Workflow bank SSE gateway")
    parser.add_argument("--port", type=int,
                        default=int(os.environ.get("WORKFLOW_GATEWAY_PORT", "18410")))
    parser.add_argument("--upstream",
                        default=os.environ.get("WORKFLOW_GATEWAY_UPSTREAM",
                                               "http://127.0.0.1:18411"))
    parser.add_argument("--upstream-timeout", type=float,
                        default=float(os.environ.get("WORKFLOW_GATEWAY_TIMEOUT", "210")))
    args = parser.parse_args()
    if not math.isfinite(args.upstream_timeout) or args.upstream_timeout <= 0:
        parser.error("upstream timeout must be finite and positive")
    GatewayHandler.upstream = args.upstream
    GatewayHandler.upstream_timeout = args.upstream_timeout
    server = ThreadingHTTPServer(("127.0.0.1", args.port), GatewayHandler)
    # Print the actually bound port (an ephemeral port when --port 0 is requested).
    print(f"workflow gateway on 127.0.0.1:{server.server_address[1]} -> {args.upstream}", flush=True)
    server.serve_forever()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
