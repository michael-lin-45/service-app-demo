# -*- coding: utf-8 -*-
"""参考实现：Dify 网关埋点（通道 D）。

职责（74 §A5，四条规范）：
  1. 调 Dify API 前生成/携带业务 ``session_id``；并在 HTTP header 注入 W3C ``traceparent``。
  2. 首答响应取回 ``conversation_id``，持久化 ``biz_session_id -> conversation_id`` 映射。
  3. 每轮结束把「映射 + 会话事实」上报给中台 session sink（不新造 15 字段之外的字段）。
  4. ``user`` 字段 = 业务用户 ID，**禁止**塞会话键。

设计要点：Dify 的 ``conversation_id`` 是服务端 uuid4，**不是**业务会话；它只作为
中转键。导出器（``adapters/dify-db-exporter``）用它反查业务会话，查不到就拒发。

本文件是**纯标准库**参考实现，可离线自测：
    python demo/credit-mall-dify/gateway_stub.py --selftest
接真实 Dify：
    python demo/credit-mall-dify/gateway_stub.py --serve --port 18090 \
        --dify-url http://127.0.0.1/v1/chat-messages --dify-key app-xxx
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import threading
import uuid
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, HTTPServer

DEFAULT_DIFY_URL = "http://127.0.0.1/v1/chat-messages"
DEFAULT_DIFY_KEY = "app-local-dev-key"
TRACEPARENT_VERSION = "00"


def new_session_id() -> str:
    return "sess-" + uuid.uuid4().hex


def new_traceparent() -> str:
    return "-".join(
        (
            TRACEPARENT_VERSION,
            uuid.uuid4().hex,
            uuid.uuid4().hex[:16],
            "01",
        )
    )


class SessionMap:
    """Persist ``biz_session_id -> conversation_id`` (channel D).

    A JSON file keeps the stub dependency-free; production swaps this for the real
    mapping store. The map is what the DB exporter reads to resolve a business
    session; without it the exporter refuses to emit (never guesses).
    """

    def __init__(self, path: str | None = None) -> None:
        self._path = path
        self._by_session: dict[str, str] = {}
        self._lock = threading.Lock()
        if path and os.path.exists(path):
            with open(path, encoding="utf-8") as handle:
                self._by_session = json.load(handle)

    def bind(self, biz_session_id: str, conversation_id: str) -> None:
        if not biz_session_id or not conversation_id:
            return
        with self._lock:
            self._by_session[biz_session_id] = conversation_id
            self._flush()

    def conversation_of(self, biz_session_id: str) -> str | None:
        return self._by_session.get(biz_session_id)

    def session_of(self, conversation_id: str) -> str | None:
        for session_id, conv in self._by_session.items():
            if conv == conversation_id:
                return session_id
        return None

    def as_dict(self) -> dict:
        return dict(self._by_session)

    def _flush(self) -> None:
        if not self._path:
            return
        with open(self._path, "w", encoding="utf-8") as handle:
            json.dump(self._by_session, handle, ensure_ascii=False, indent=2)


class Gateway:
    """Turn a user request into a Dify call plus a channel-D mapping report."""

    def __init__(self, transport, session_map: SessionMap, *, sink=None) -> None:
        self._transport = transport
        self._sessions = session_map
        self._sink = sink

    def handle(
        self,
        message: str,
        *,
        user_id: str,
        biz_session_id: str | None = None,
        conversation_id: str | None = None,
    ) -> dict:
        session_id = biz_session_id or new_session_id()
        traceparent = new_traceparent()
        response = self._transport.chat(
            message=message,
            user_id=user_id,
            conversation_id=conversation_id,
            traceparent=traceparent,
        )
        conv = response.get("conversation_id")
        if conv:
            # Rule 2 + 3: persist and report the mapping (never into ``user``).
            self._sessions.bind(session_id, conv)
        if self._sink is not None and conv:
            self._sink.emit(
                "TURN_COMPLETED",
                conversation_id=conv,
                message_id=response.get("message_id") or response.get("id"),
                trace_id=response.get("trace_id") or self._trace_id(traceparent),
                user_id=user_id,
                safe_projection={
                    "duration_ms": response.get("elapsed_ms"),
                    "tokens": response.get("usage") or {},
                    "channel": "gateway_stub",
                },
            )
        return {
            "biz_session_id": session_id,
            "conversation_id": conv,
            "answer": response.get("answer"),
            "traceparent": traceparent,
        }

    @staticmethod
    def _trace_id(traceparent: str) -> str | None:
        parts = traceparent.split("-")
        return parts[1] if len(parts) >= 2 else None


class UrllibTransport:
    """Real transport against a Dify instance (stdlib only)."""

    def __init__(self, url: str, api_key: str, *, user_field: str = "user") -> None:
        self._url = url
        self._api_key = api_key
        self._user_field = user_field

    def chat(self, *, message, user_id, conversation_id, traceparent) -> dict:
        import urllib.request

        payload = {
            "inputs": {},
            "query": message,
            "response_mode": "blocking",
            self._user_field: user_id,
        }
        if conversation_id:
            payload["conversation_id"] = conversation_id
        request = urllib.request.Request(
            self._url,
            data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            headers={
                "Content-Type": "application/json",
                "Authorization": f"Bearer {self._api_key}",
                # Rule 1: propagate the W3C trace context into Dify.
                "traceparent": traceparent,
            },
            method="POST",
        )
        with urllib.request.urlopen(request, timeout=60) as resp:  # noqa: S310
            body = json.loads(resp.read().decode("utf-8"))
        return {
            "conversation_id": body.get("conversation_id"),
            "message_id": body.get("message_id"),
            "answer": body.get("answer"),
            "usage": (body.get("metadata") or {}).get("usage"),
            "elapsed_ms": (body.get("metadata") or {}).get("elapsed_time"),
            "trace_id": body.get("trace_id"),
        }


class FakeTransport:
    """Deterministic offline transport for the self-test."""

    def __init__(self) -> None:
        self.calls: list[dict] = []

    def chat(self, *, message, user_id, conversation_id, traceparent) -> dict:
        self.calls.append(
            {
                "message": message,
                "user_id": user_id,
                "conversation_id": conversation_id,
                "traceparent": traceparent,
            }
        )
        return {
            "conversation_id": conversation_id or "conv-" + uuid.uuid4().hex[:12],
            "message_id": "msg-" + uuid.uuid4().hex[:12],
            "answer": "[stub] 已收到：" + message,
            "usage": {"prompt_tokens": 12, "completion_tokens": 18},
            "elapsed_ms": 1500,
            "trace_id": traceparent.split("-")[1],
        }


class _Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    gateway: Gateway | None = None

    def _json(self, code: int, obj: dict) -> None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):  # noqa: N802
        if self.path.startswith("/health"):
            self._json(200, {"status": "UP", "service": "credit-mall-dify-gateway-stub"})
            return
        self._json(404, {"error": "NOT_FOUND", "path": self.path})

    def do_POST(self):  # noqa: N802
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b"{}"
        try:
            payload = json.loads(raw.decode("utf-8") or "{}")
        except ValueError:
            self._json(400, {"error": "BAD_JSON"})
            return
        result = self.gateway.handle(
            str(payload.get("query") or payload.get("message") or ""),
            user_id=str(payload.get("user_id") or "anonymous"),
            conversation_id=payload.get("conversation_id"),
        )
        self._json(200, result)

    def log_message(self, fmt, *args):  # noqa: A003
        sys.stderr.write("[gateway-stub] %s %s\n" % (self.command, self.path))


def selftest() -> int:
    ok = True
    sessions = SessionMap()
    transport = FakeTransport()
    gateway = Gateway(transport, sessions)

    first = gateway.handle("分期怎么算", user_id="U-1001")
    ok &= first["conversation_id"] is not None
    ok &= sessions.conversation_of(first["biz_session_id"]) == first["conversation_id"]
    print("  %s 首轮生成 sessionId 并持久化 conversation_id 映射" % ("PASS" if ok else "FAIL"))

    # Rule 4: user 字段必须是业务用户 ID，且绝不能是会话键。
    call = transport.calls[0]
    user_ok = call["user_id"] == "U-1001" and "sess-" not in call["user_id"]
    ok &= user_ok
    print("  %s user 字段为业务用户 ID，未塞会话键" % ("PASS" if user_ok else "FAIL"))

    # Rule 1: traceparent 必须是 W3C 形态且随请求下发。
    parts = call["traceparent"].split("-")
    tp_ok = len(parts) == 4 and len(parts[1]) == 32 and len(parts[2]) == 16
    ok &= tp_ok
    print("  %s 注入 W3C traceparent(%s)" % ("PASS" if tp_ok else "FAIL", call["traceparent"][:20] + "..."))

    # Continuous turn: same conversation reuses the mapping.
    second = gateway.handle(
        "那积分呢",
        user_id="U-1001",
        biz_session_id=first["biz_session_id"],
        conversation_id=first["conversation_id"],
    )
    cont_ok = second["biz_session_id"] == first["biz_session_id"]
    ok &= cont_ok
    print("  %s 多轮复用同一业务会话（conversation_id 续传）" % ("PASS" if cont_ok else "FAIL"))

    print("\n自测结果: %s" % ("ALL PASS" if ok else "HAS FAILURE"))
    return 0 if ok else 1


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=18090)
    parser.add_argument("--selftest", action="store_true")
    parser.add_argument("--dify-url", default=os.environ.get("DIFY_API_URL", DEFAULT_DIFY_URL))
    parser.add_argument("--dify-key", default=os.environ.get("DIFY_API_KEY", DEFAULT_DIFY_KEY))
    parser.add_argument("--map-path", default=os.environ.get("BANK_DFY_MAP_PATH", ""))
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    sessions = SessionMap(args.map_path or None)
    transport = FakeTransport() if args.dify_url == "fake" else UrllibTransport(args.dify_url, args.dify_key)
    _Handler.gateway = Gateway(transport, sessions)
    print("[gateway-stub] listening on 127.0.0.1:%d -> %s" % (args.port, args.dify_url))
    HTTPServer(("127.0.0.1", args.port), _Handler).serve_forever()
    return 0


if __name__ == "__main__":
    sys.exit(main())
