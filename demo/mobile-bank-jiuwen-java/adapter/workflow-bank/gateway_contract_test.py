# -*- coding: utf-8 -*-
"""gateway.py 合同测试（Task 1 确定性腿，直接 python 运行）。

判据（WF-05）：runtime-info 逐字节透传且 system_key 徽标键原样；未就绪 503 原样
透传不改写；客户端伪造身份字段原样到达上游（由上游拒绝，网关不判身份）；
网关自身无任何身份注入。
"""
from __future__ import annotations

import json
import subprocess
import sys
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

GATEWAY = Path(__file__).with_name("gateway.py")
UPSTREAM_BODY = {
    "system_key": "mobile-bank-jiuwen-java",
    "mode": "WORKFLOW_BANK_READ_ONLY",
    "producer": "mobile-bank-jiuwen-java-workflow",
    "closure_fingerprint": "wfgw-0001",
    "ready": False,
    "ready_reason": "OWNER_NOT_REGISTERED",
}


class StubUpstream(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    seen = {}

    def log_message(self, fmt, *args):
        pass

    def _respond(self, status: int, payload: dict):
        body = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/api/jiuwen/workflow-bank/runtime-info":
            self._respond(200, UPSTREAM_BODY)
        else:
            self.send_error(404)

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        StubUpstream.seen["chat_body"] = self.rfile.read(length).decode()
        if self.path == "/api/jiuwen/workflow-bank/chat":
            self._respond(503, {"ready": False, "reason": "OWNER_NOT_REGISTERED"})
        else:
            self.send_error(404)


def main() -> int:
    failures: list[str] = []

    upstream = ThreadingHTTPServer(("127.0.0.1", 0), StubUpstream)
    upstream_port = upstream.server_address[1]
    threading.Thread(target=upstream.serve_forever, daemon=True).start()

    gateway = subprocess.Popen(
        [sys.executable, str(GATEWAY), "--port", "0",
         "--upstream", f"http://127.0.0.1:{upstream_port}"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    line = gateway.stdout.readline().strip()
    gateway_port = int(line.split("127.0.0.1:")[1].split()[0])

    try:
        info = urllib.request.urlopen(
            f"http://127.0.0.1:{gateway_port}/api/jiuwen/workflow-bank/runtime-info", timeout=10)
        body = json.loads(info.read())
        if body != UPSTREAM_BODY:
            failures.append(f"runtime-info 非逐字段透传: {body}")
        if "systemKey" in json.dumps(body):
            failures.append("徽标键必须是 system_key，不能出现别名")

        request = urllib.request.Request(
            f"http://127.0.0.1:{gateway_port}/api/jiuwen/workflow-bank/chat",
            data=json.dumps({"message": "查询余额", "mode": "DEEPAGENT", "producer": "evil"}).encode(),
            headers={"Content-Type": "application/json"}, method="POST")
        try:
            urllib.request.urlopen(request, timeout=10)
            failures.append("未就绪必须 503")
        except urllib.error.HTTPError as error:
            if error.code != 503:
                failures.append(f"期望 503 实得 {error.code}")
            refused = json.loads(error.read())
            if refused.get("reason") != "OWNER_NOT_REGISTERED":
                failures.append(f"拒绝原因被改写: {refused}")
        if '"mode": "DEEPAGENT"' not in StubUpstream.seen.get("chat_body", ""):
            failures.append("客户端伪造身份应原样到达上游（由上游裁决），网关不得吞改")

        try:
            urllib.request.urlopen(
                f"http://127.0.0.1:{gateway_port}/api/bank/chat", timeout=10)
            failures.append("网关不得暴露原 DeepAgent 入口")
        except urllib.error.HTTPError as expected:
            if expected.code != 404:
                failures.append(f"原入口应 404，实得 {expected.code}")
    finally:
        gateway.terminate()
        gateway.wait(timeout=10)
        upstream.shutdown()

    if failures:
        print("FAIL")
        for failure in failures:
            print(" -", failure)
        return 1
    print("PASS: gateway contract (passthrough/badge/503/no-identity/no-legacy-route)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
