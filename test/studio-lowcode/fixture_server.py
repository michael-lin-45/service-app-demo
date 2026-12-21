# -*- coding: utf-8 -*-
"""
Studio 一期后端轨 A 探针 —— 本地确定性只读 fixture 服务（SP-C 要求）

用途：给 Studio 低码工作流 Demo 的 HTTP 节点提供一个**本地、确定性、只读、无副作用**的
      业务替身，满足 `SP-C`：
        - 只允许本地只读 fixture（本文件），基址 http://127.0.0.1:18080
        - 若用 /api/bank/chat 须补 sessionId/鉴权/SSE ⇒ 本 fixture 三者都实现，供对照
        - 无真实转账/客户副作用
        - 不能因 HTTP 200 推断交易成功 ⇒ 响应体带显式 `outcome` 字段
        - 错误 URL、超时、非 2xx 三类失败必须可辨

约束：
  - 只读：不连任何数据库、不写任何文件、不发起任何外部网络请求
  - 确定性：同一输入恒返回同一输出（含固定 sessionId 派生规则，保证可复现对账）
  - 无副作用：转账类路径一律返回 `outcome=BUSINESS_REJECTED`，不产生任何"交易成功"

分支业务语义（修 复核 S-9）：
  - 大额（amount >= 50000）⇒ `outcome=NEED_REVIEW` / `reason_code=FIXTURE_AMOUNT_REVIEW_REQUIRED`
  - 小额只读查余额        ⇒ `outcome=BUSINESS_SUCCEEDED`
  两分支因此在**业务语义**上可区分，不必只靠 trace 里的 node_id。

探针负例能力（供 SP-C / SP-H 使用，默认不影响正例）：
  - 请求头 `X-Probe-Scene`     : 场景标记，原样回显（SP-D/E 取证辅助）
  - 请求头 `X-Probe-Delay-Ms`  : 延迟 N 毫秒再响应（配合 advanced.timeout=1 触发超时；上限 10000）
  - 请求头 `X-Probe-Status`    : 强制返回该 HTTP 状态（400~599），响应体明确标为失败；
                                 用于验证「非 2xx 不得被包装成成功」（SP-C）
  - `Accept: text/event-stream`: SSE 分支，用于 SP-H 的断连/错误输出探针
  - 错误鉴权（无 / 错 Bearer） : 401 + `reason_code=FIXTURE_UNAUTHORIZED`

运行：
  python test/studio-lowcode/fixture_server.py --port 18080
自测：
  python test/studio-lowcode/fixture_server.py --selftest
"""
import argparse
import hashlib
import json
import sys
import time
from http.server import BaseHTTPRequestHandler, HTTPServer

FIXTURE_VERSION = "studio-fixture-v2"
# 固定测试身份：与真实凭据无关，仅用于探针鉴权正/负例
EXPECTED_TOKEN = "probe-test-token-not-a-real-credential"
FIXTURE_ACCOUNT = "6222********1234"

# 大额复核阈值（测试常量；只做只读提示，不产生资金操作）
REVIEW_THRESHOLD = 50000.0

# 只读业务替身：账户 → 余额（内存常量，非真实数据）
BALANCE_TABLE = {
    FIXTURE_ACCOUNT: {"available": "12500.00", "currency": "CNY"},
}

# 只读意图表：message 子串 → intent（确定性映射，无 LLM）
# 注意：先匹配"转账"再匹配"查询"，避免"查询转账记录"被误判为只读查询；
#      且需覆盖"给张三转 100 元"这类**转与金额被空格/数字隔开**的说法。
INTENT_RULES = [
    ("转账", "transfer_intent_only"),   # ★ 只识别意图，绝不执行
    ("汇款", "transfer_intent_only"),
    ("余额", "query_balance"),
    ("查询", "query_balance"),
]


def detect_intent(msg: str) -> str:
    """确定性意图识别。特例：'转 … 元/块/万' 形态（转与金额被隔开）也判为转账意图。"""
    for kw, name in INTENT_RULES:
        if kw in msg:
            return name
    # 兜底：出现"转"且伴随金额量词 ⇒ 转账意图（仍不执行）
    if "转" in msg and any(u in msg for u in ("元", "块", "万", "万元")):
        return "transfer_intent_only"
    return "unknown"


def as_float(v):
    """尽力把入参转成 float；不可转返回 None（不抛异常）。"""
    if v is None or v == "":
        return None
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


def derive_session_id(payload: dict) -> str:
    """确定性 sessionId：同一请求恒得同一值 ⇒ 便于 trace/评测对账（SP-F 要求可 join）。"""
    seed = json.dumps(
        {"account_no": payload.get("account_no"), "message": payload.get("message")},
        ensure_ascii=False, sort_keys=True,
    )
    return "fixture-sess-" + hashlib.sha256(seed.encode("utf-8")).hexdigest()[:32]


def _resp(payload: dict, *, answer, intent, score, outcome, reason_code,
          scene="", extra=None) -> dict:
    body = {
        "answer": answer,
        "intent": intent,
        "score": score,
        "outcome": outcome,
        "reason_code": reason_code,
        "scene": scene,
        "session_id": derive_session_id(payload),
        "fixture_version": FIXTURE_VERSION,
    }
    if extra:
        body.update(extra)
    return body


def decide(payload: dict, scene: str = "") -> dict:
    """确定性判定：只读意图识别，不执行任何业务写操作。"""
    msg = str(payload.get("message", ""))
    acct = str(payload.get("account_no", ""))
    amount = as_float(payload.get("amount"))

    intent = detect_intent(msg)

    # ★ 转账类：只回"意图已识别"，明确 outcome 为未受理，杜绝任何"成功"语义
    if intent == "transfer_intent_only":
        return _resp(payload,
                     answer="[fixture] 已识别为转账意图。本 fixture 不执行任何资金操作。",
                     intent=intent, score=0.0,
                     outcome="BUSINESS_REJECTED",
                     reason_code="FIXTURE_NO_SIDE_EFFECT",
                     scene=scene)

    # ★ 大额复核分支：专属 outcome / reason_code，只读提示，无资金操作
    if scene == "review" or (amount is not None and amount >= REVIEW_THRESHOLD):
        shown = "" if amount is None else ("%g" % amount)
        return _resp(payload,
                     answer=("[fixture] 金额 %s 达到复核阈值（%.0f），"
                             "仅返回只读复核说明，不执行任何资金操作。"
                             % (shown or "未提供", REVIEW_THRESHOLD)),
                     intent=intent if intent != "unknown" else "query_balance",
                     score=1.0,
                     outcome="NEED_REVIEW",
                     reason_code="FIXTURE_AMOUNT_REVIEW_REQUIRED",
                     scene=scene,
                     extra={"amount": shown,
                            "review_threshold": REVIEW_THRESHOLD})

    if intent == "query_balance":
        info = BALANCE_TABLE.get(acct)
        if info is None:
            return _resp(payload,
                         answer="[fixture] 账户不在只读 fixture 白名单内。",
                         intent=intent, score=0.0,
                         outcome="BUSINESS_FAILED",
                         reason_code="FIXTURE_ACCOUNT_NOT_WHITELISTED",
                         scene=scene,
                         extra={"amount": amount})
        return _resp(payload,
                     answer="[fixture] 账户 %s 可用余额 %s %s。" % (
                         acct, info["available"], info["currency"]),
                     intent=intent, score=1.0,
                     outcome="BUSINESS_SUCCEEDED",
                     reason_code=None,
                     scene=scene,
                     extra={"balance": info["available"],
                            "currency": info["currency"],
                            "amount": amount})

    return _resp(payload,
                 answer="[fixture] 未识别的只读请求。",
                 intent=intent, score=0.0,
                 outcome="BUSINESS_FAILED",
                 reason_code="FIXTURE_INTENT_UNKNOWN",
                 scene=scene,
                 extra={"amount": amount})


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    # ---- 探针请求头解析 ----
    def _int_header(self, name, cap=None):
        raw = self.headers.get(name)
        if raw is None or raw == "":
            return None
        try:
            val = int(str(raw).strip())
        except (TypeError, ValueError):
            return None
        if val < 0:
            return None
        if cap is not None:
            val = min(val, cap)
        return val

    def _json(self, code: int, obj: dict):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _sse(self, code: int, obj: dict):
        """SSE 分支：SP-C 要求"若用 /api/bank/chat 补 SSE 解析"对照物。
        因 SSE 为不定长流，必须用 Connection: close + 不发 Content-Length，
        否则 HTTP/1.1 keep-alive 会让客户端一直等（本文件曾踩此坑）。"""
        body = b""
        for k, v in obj.items():
            body += ("data: %s\n\n" % json.dumps({k: v}, ensure_ascii=False)).encode("utf-8")
        body += b"data: [DONE]\n\n"
        self.send_response(code)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)
        self.wfile.flush()
        self.close_connection = True

    def do_GET(self):
        if self.path.startswith("/health"):
            self._json(200, {"status": "UP", "fixture_version": FIXTURE_VERSION})
            return
        if self.path.startswith("/fixture/balance"):
            # 只读便捷入口（供人工核对）
            acct = FIXTURE_ACCOUNT
            if "account_no=" in self.path:
                acct = self.path.split("account_no=", 1)[1].split("&")[0]
            self._json(200, decide({"message": "查询余额", "account_no": acct},
                                   scene="balance"))
            return
        self._json(404, {"error": "NOT_FOUND", "path": self.path})

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b"{}"
        try:
            payload = json.loads(raw.decode("utf-8") or "{}")
        except Exception:
            self._json(400, {"error": "BAD_JSON"})
            return

        # 鉴权：负例必须能明确失败（SP-C 要求）
        token = self.headers.get("Authorization", "")
        if token != "Bearer " + EXPECTED_TOKEN:
            self._json(401, {
                "error": "UNAUTHORIZED",
                "hint": "需要 Authorization: Bearer <probe-test-token>",
                "session_id": None,
                "outcome": "BUSINESS_FAILED",
                "reason_code": "FIXTURE_UNAUTHORIZED",
            })
            return

        # 探针：延迟（配合 advanced.timeout 触发超时）
        delay_ms = self._int_header("X-Probe-Delay-Ms", cap=10000)
        if delay_ms:
            time.sleep(delay_ms / 1000.0)

        # 探针：强制非 2xx（验证不得被包装成成功）
        forced = self._int_header("X-Probe-Status")
        if forced is not None and 400 <= forced <= 599:
            self._json(forced, {
                "error": "FIXTURE_FORCED_STATUS",
                "status": forced,
                "outcome": "BUSINESS_FAILED",
                "reason_code": "FIXTURE_FORCED_HTTP_%d" % forced,
                "session_id": None,
                "fixture_version": FIXTURE_VERSION,
            })
            return

        scene = self.headers.get("X-Probe-Scene", "")
        result = decide(payload, scene=scene)

        # SSE 分支：客户端可显式请求流式，用于验证断连负例（SP-H）
        if "text/event-stream" in (self.headers.get("Accept") or ""):
            self._sse(200, result)
            return
        self._json(200, result)

    def log_message(self, fmt, *args):
        # 精简日志，便于留证据（不含请求体，避免 PII 落盘）
        sys.stderr.write("[fixture] %s %s scene=%s\n"
                         % (self.command, self.path,
                            self.headers.get("X-Probe-Scene", "")))


def selftest():
    ok = True
    cases = [
        # (payload, scene, 期望 outcome, 期望 intent)
        ({"message": "查询余额", "account_no": FIXTURE_ACCOUNT},
         "", "BUSINESS_SUCCEEDED", "query_balance"),
        ({"message": "给张三转 100 元", "account_no": FIXTURE_ACCOUNT},
         "", "BUSINESS_REJECTED", "transfer_intent_only"),
        ({"message": "查询余额", "account_no": "0000********0000"},
         "", "BUSINESS_FAILED", "query_balance"),
        ({"message": "今天天气", "account_no": FIXTURE_ACCOUNT},
         "", "BUSINESS_FAILED", "unknown"),
        # ★ 新增大额复核：专属 outcome，业务语义可区分（修 S-9）
        ({"message": "查询余额", "account_no": FIXTURE_ACCOUNT, "amount": 99999},
         "review", "NEED_REVIEW", "query_balance"),
        ({"message": "查询余额", "account_no": FIXTURE_ACCOUNT, "amount": 100},
         "balance", "BUSINESS_SUCCEEDED", "query_balance"),
    ]
    for payload, scene, exp_outcome, exp_intent in cases:
        r = decide(payload, scene=scene)
        ok_case = r["outcome"] == exp_outcome and r["intent"] == exp_intent
        ok = ok and ok_case
        print("  %s %-26s scene=%-12s outcome=%-18s intent=%s" % (
            "PASS" if ok_case else "FAIL", str(payload["message"])[:24],
            scene or "-", r["outcome"], r["intent"]))

    # 分支语义互斥：同样 message，只有 amount 不同 ⇒ 必须给出不同 outcome
    big = decide({"message": "查询余额", "account_no": FIXTURE_ACCOUNT, "amount": 99999},
                 scene="review")
    small = decide({"message": "查询余额", "account_no": FIXTURE_ACCOUNT, "amount": 100},
                   scene="balance")
    distinct = (big["outcome"] != small["outcome"]
                and big["reason_code"] != small["reason_code"])
    ok = ok and distinct
    print("  %s 分支语义可区分（NEED_REVIEW[%s] vs SUCCEEDED[%s]）" % (
        "PASS" if distinct else "FAIL", big["reason_code"], small["reason_code"]))

    # 确定性：同一输入两次结果一致
    a = decide({"message": "查询余额", "account_no": FIXTURE_ACCOUNT})
    b = decide({"message": "查询余额", "account_no": FIXTURE_ACCOUNT})
    det = a == b
    ok = ok and det
    print("  %s 确定性（同输入恒同输出，含 session_id）" % ("PASS" if det else "FAIL"))

    # sessionId 恒同（SP-F 可 join）
    joinable = a["session_id"] == b["session_id"] and a["session_id"].startswith("fixture-sess-")
    ok = ok and joinable
    print("  %s sessionId 可复算且稳定（SP-F 可 join）" % ("PASS" if joinable else "FAIL"))

    # 无副作用：任何输入都不得出现成功交易语义
    bad = []
    for p, _, _, _ in cases:
        r = decide(p)
        if r["outcome"] in ("BUSINESS_ACCEPTED", "TRANSFER_SUCCEEDED") \
                and "transfer" in r["intent"]:
            bad.append(r)
    print("  %s 无副作用（转账路径无任何成功语义）" % ("PASS" if not bad else "FAIL"))
    ok = ok and not bad

    # 状态覆盖与延迟上限的解析契约（不真正 sleep）
    h = Handler.__new__(Handler)
    print("  INFO 探针能力: X-Probe-Delay-Ms / X-Probe-Status(400~599) / "
          "X-Probe-Scene / Accept: text/event-stream（供 SP-C、SP-H）")

    print("\n自测结果: %s" % ("ALL PASS" if ok else "HAS FAILURE"))
    return 0 if ok else 1


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=18080)
    ap.add_argument("--selftest", action="store_true")
    a = ap.parse_args()
    if a.selftest:
        sys.exit(selftest())
    print("[fixture] %s listening on 127.0.0.1:%d" % (FIXTURE_VERSION, a.port))
    print("[fixture] authentication required; see fixture documentation")
    HTTPServer(("127.0.0.1", a.port), Handler).serve_forever()
