#!/usr/bin/env python3
"""Mock OpenAI-compatible /rerank endpoint for bank-intent-acceptance-demo verification.

Listens on 127.0.0.1:18099 and answers POST /rerank with keyword-driven relevance
scores, so the IntentBankRouter can run end-to-end without a real reranker model.

Scoring model (mock data): for each intent description we keep one UNIQUE token
(the description is the only document containing it). A trigger word found in the
reranker query marks that token "hit"; every document containing a hit token gets
0.9, everything else 0.01 (below the 0.45 match threshold -> fallback).

Implemented on top of the stdlib WSGI server (wsgiref) rather than http.server's
do_GET/do_POST dispatch, so routing uses string constants instead of
reflection-driven method names.
"""
import json
import logging
import sys
from socketserver import ThreadingMixIn
from wsgiref.simple_server import WSGIRequestHandler, WSGIServer, make_server

logging.basicConfig(level=logging.INFO, format="%(message)s", stream=sys.stdout)  # NOSONAR(S4792)

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 18099

# Standalone handoff requests use the ordinary fallback; they carry no transfer intent.
HANDOFF_REQUESTS = {"转人工", "转人工客服", "转客服"}


# (trigger words in the query, unique token inside the intent description)
RULES = [
    (("余额", "账户余额", "查余额", "账户"), "余额"),
    (("转账", "汇款", "转给", "转到", "转钱", "转"), "转账"),
    (("购买", "认购", "申购", "买入", "买"), "购买"),
    (("推荐", "稳健", "投资", "理财"), "推荐"),
    (("计算", "算术", "等于", "多少", "加", "减", "乘", "除"), "计算"),
    (("日期", "星期", "今天", "几号", "周几"), "日期"),
    (("天气", "气温", "下雨", "下雪", "晴"), "天气"),
]


# 精确分数映射：{意图描述子串: 分数}。通过 POST /set_scores 动态设置，用于钉死多候选场景的
# 近分/远分/同分/阈值边界分数（如 {"借记卡": 0.90, "信用卡": 0.88}），替代关键词模式的粗粒度 0.9/0.01。
SCORE_MAP = {}


def score_documents(query, documents):
    if SCORE_MAP:
        # 精确分数模式：对每个 doc 按命中的第一个子串返回预设分数，未命中默认 0.01（低于阈值→fallback）。
        results = []
        for i, doc in enumerate(documents):
            score = 0.01
            for key, value in SCORE_MAP.items():
                if key and key in doc:
                    score = value
                    break
            results.append({"index": i, "relevance_score": score})
        return results
    # 默认关键词模式：命中 token 的 doc 得 0.9，其余 0.01。
    handoff_query = query.strip()
    instruction, _, payload = handoff_query.partition("\n")
    if instruction.startswith("<Instruct>: ") and payload.startswith("<Query>: "):
        handoff_query = payload.removeprefix("<Query>: ")
    handoff_text = "".join(handoff_query.removeprefix("用户请求：").split()).strip("。！？!?").removeprefix("请")
    hits = set()
    # 购买动作词独占：一旦出现"购买/认购/申购/买入/买"即为购买意图，
    # 避免"购买刚才推荐的第一个产品"这类指代句同时命中"购买"和"推荐"两个意图。
    purchase_triggers = ("购买", "认购", "申购", "买入", "买")
    if any(t in query for t in purchase_triggers):
        hits.add("购买")
    elif handoff_text not in HANDOFF_REQUESTS:
        for triggers, token in RULES:
            if any(t in query for t in triggers):
                hits.add(token)
    results = []
    for i, doc in enumerate(documents):
        score = 0.9 if any(t in doc for t in hits) else 0.01
        results.append({"index": i, "relevance_score": score})
    return results


def _json(body, start_response, code="200 OK"):
    payload = json.dumps(body, ensure_ascii=False).encode("utf-8")
    start_response(code, [("Content-Type", "application/json"),
                          ("Content-Length", str(len(payload)))])
    return [payload]


def application(environ, start_response):
    global SCORE_MAP
    path = environ.get("PATH_INFO", "").rstrip("/")
    method = environ.get("REQUEST_METHOD", "")

    if method == "GET" and path in ("", "/health"):
        return _json({"status": "healthy"}, start_response)

    if method == "POST" and path == "/set_scores":
        try:
            length = int(environ.get("CONTENT_LENGTH", 0) or 0)
            req = json.loads(environ["wsgi.input"].read(length).decode("utf-8"))
            SCORE_MAP = dict(req.get("scores", {}))
            logging.info("[mock-rerank] set_scores -> %s", SCORE_MAP)
            return _json({"status": "ok", "scores": SCORE_MAP}, start_response)
        except Exception as exc:
            logging.error("[mock-rerank] set_scores error: %r", exc)
            return _json({"error": str(exc)}, start_response, "500 Internal Server Error")

    if method == "POST" and path == "/clear_scores":
        SCORE_MAP = {}
        logging.info("[mock-rerank] clear_scores")
        return _json({"status": "ok"}, start_response)

    if method == "POST" and path == "/rerank":
        try:
            length = int(environ.get("CONTENT_LENGTH", 0) or 0)
            req = json.loads(environ["wsgi.input"].read(length).decode("utf-8"))
            query = req.get("query", "")
            documents = req.get("documents", [])
            results = score_documents(query, documents)
            logging.info("[mock-rerank] query=%r docs=%d -> %s", query, len(documents),
                         [(r["index"], r["relevance_score"]) for r in results])
            return _json({"results": results}, start_response)
        except Exception as exc:
            logging.error("[mock-rerank] error: %r", exc)
            return _json({"error": str(exc)}, start_response, "500 Internal Server Error")

    return _json({"error": "not found"}, start_response, "404 Not Found")


class _ThreadingServer(ThreadingMixIn, WSGIServer):
    daemon_threads = True


class _QuietHandler(WSGIRequestHandler):
    def log_message(self, fmt, *args):
        pass


if __name__ == "__main__":
    logging.info("mock reranker listening on http://127.0.0.1:%d/rerank", PORT)
    make_server("127.0.0.1", PORT, application,
                server_class=_ThreadingServer,
                handler_class=_QuietHandler).serve_forever()