#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""adapter/chat-gateway —— 阶段② 第一刀：上游 `QueryChunk` → 前端 `BankEvent` 事件契约。

定性（`AGENTS.md §2.1`）：这是**我方适配层**，`upstream/` 一个字节不改；
上游换成别的版本时，整目录替换 `upstream/` 后本层照常工作。

为什么必须有这一层：上游 `agent-runtime-java` 的 `/query` 只给
`QueryChunk(conversation_id, message, stream)`，承载不了前端
`mobile-ai-bank-ui/src/types/chat.ts` 声明的 6 类终结态
（CHUNK / COMPLETE / INTERRUPTED / DISAMBIGUATION / ERROR / THINK）与结构化 cards。
不补这层，前端只能靠 `lib/richParse.ts` 从纯文本里**猜**卡片与中断，
消歧、人工确认、思考流、失败态在 Java 后端上全都对不上。

两条硬规矩（本仓不变式）：
* **I-4 缺数不伪装** —— 没有真实信号就**不发**该类事件：
  没有推理钩子不发 THINK，没有多候选不发 DISAMBIGUATION，
  下游失败只发 ERROR（绝不发"COMPLETE + 空正文"），也不得拿展示文案反推 `outcomeReason`；
* **一个边界一个 owner** —— 本层只负责**事件形状**，不再产一份 span；
  LLM/工具的 span 归 tracerotel，会话事实归会话事件腿（见详设 79 §4 的 owner 规则）。

跑法（本地验收用，纯标准库）::

    python demo/mobile-bank-jiuwen-java/adapter/chat-gateway/gateway.py \\
        --upstream http://127.0.0.1:18200/query --port 18300

前端把 `API_BASE` 指到 `http://127.0.0.1:18300/api/bank/chat` 即可，
请求体 `{message, userId, turnId?}`、`Accept: text/event-stream`（与 `api.ts:33-66` 同形）。

合同测试：`test/observability/jiuwen_java_bank_chat_gateway_test.py`。
"""

from __future__ import annotations

import argparse
import http.server
import json
import urllib.error
import urllib.parse
import urllib.request

DONE = 'data: [DONE]\n\n'

# 前端 outcomeReason 是受控枚举（chat.ts:26），这里只允许这几个值
REASON_UPSTREAM = 'UPSTREAM_ERROR'
SAFE_ERROR_MESSAGE = '服务暂时不可用，请稍后重试。'


def _sse(obj):
    return 'data: ' + json.dumps(obj, ensure_ascii=False) + '\n\n'


def translate_stream(chunks, upstream_failed=False, cards_fn=None, done_marker=False):
    """把上游 `QueryChunk` 序列翻译成前端 `BankEvent` 序列（纯函数，便于断言）。

    入参 `chunks` 是已解析的事件 dict 列表，形状与上游实测一致：
    `{'type': 'answer'|'interrupt', 'payload': {...}}`。
    """
    events = []
    if upstream_failed:
        # 失败只发 ERROR：不补 COMPLETE、不把失败写成"成功但空"（I-4）
        events.append({'type': 'ERROR', 'errorMessage': SAFE_ERROR_MESSAGE,
                       'outcomeReason': REASON_UPSTREAM, 'outcome': 'error',
                       'terminal': True})
        return events

    saw_interrupt = False
    for raw in chunks:
        payload = raw.get('payload') or {}
        kind = raw.get('type')
        if kind == 'interrupt' and payload.get('_interrupt_kind') == 'ask_user':
            saw_interrupt = True
            # 问题放 question（前端 INTERRUPTED 专属字段），不塞 content 让它去猜
            events.append({'type': 'INTERRUPTED', 'terminal': True,
                           'question': payload.get('message') or '',
                           'intent': payload.get('toolName') or None})
            continue
        text = payload.get('output')
        if text is None:
            text = payload.get('message') or ''
        if text:
            ev = {'type': 'CHUNK', 'content': text, 'terminal': False}
            if cards_fn is not None:
                cards = cards_fn(text)
                if cards:
                    ev['cards'] = cards                     # source 必须是 server，见合同测试第 5 组
            events.append(ev)

    if saw_interrupt:
        return events                                        # 中断即本轮终点，不再补 COMPLETE

    events.append({'type': 'COMPLETE', 'terminal': True, 'streamingComplete': True})
    if done_marker:
        events.append({'raw': 'data: [DONE]'})
    return events


def stream_events(chunk_iter, emit):
    """边消费边发出：读到一块就立刻翻成 SSE 帧回调 `emit`，**不整段缓冲**。

    上一版把上游 `resp.read()` 整段读完再翻译，前端拿不到逐字 CHUNK、长会话挂住
    （详设 79 §13-P-38 挂的账）。这里刻意做成"生成器 + 回调"，
    于是合同测试能直接断言"第 2 块产出之前第 1 块已经发出去了"。
    """
    saw_interrupt = False
    for raw in chunk_iter:
        payload = raw.get('payload') or {}
        if raw.get('type') == 'interrupt' and payload.get('_interrupt_kind') == 'ask_user':
            saw_interrupt = True
            emit(_sse({'type': 'INTERRUPTED', 'terminal': True,
                      'question': payload.get('message') or '',
                      'intent': payload.get('toolName') or None}))
            emit(DONE)
            return
        text = payload.get('output')
        if text is None:
            text = payload.get('message') or ''
        if text:
            emit(_sse({'type': 'CHUNK', 'content': text, 'terminal': False}))
    emit(_sse({'type': 'COMPLETE', 'terminal': True, 'streamingComplete': True}))
    emit(DONE)


def _post_upstream(url, body, timeout):
    req = urllib.request.Request(url, data=json.dumps(body).encode('utf-8'), method='POST',
                                 headers={'Content-Type': 'application/json',
                                          'Accept': 'text/event-stream'})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return _read_sse(resp)


def _read_sse(resp):
    """逐行产出上游 SSE 块（生成器）：配合 stream_events 才是真流式。"""
    for raw in resp:
        line = raw.decode('utf-8', 'replace').strip()
        if not line.startswith('data:'):
            continue
        data = line[5:].strip()
        if not data or data == '[DONE]':
            continue
        try:
            yield json.loads(data)
        except ValueError:
            yield {'type': 'answer', 'payload': {'output': data}}


class Handler(http.server.BaseHTTPRequestHandler):
    upstream = 'http://127.0.0.1:18200/query'
    timeout_sec = 180

    # SSE 走 HTTP/1.0 + 不带 Content-Length：由"连接关闭"界定结束，
    # 这样每一帧 write+flush 都能立刻到达前端（1.1 的 chunked 要自己编码帧，收益不值）。
    protocol_version = 'HTTP/1.0'

    def _send(self, code, body, ctype='application/json'):
        raw = body.encode('utf-8')
        self.send_response(code)
        self.send_header('Content-Type', ctype)
        self.send_header('Content-Length', str(len(raw)))
        self.send_header('Access-Control-Allow-Origin', '*')
        self.end_headers()
        self.wfile.write(raw)

    def _begin_sse(self):
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream')
        self.send_header('Cache-Control', 'no-cache')
        self.send_header('Access-Control-Allow-Origin', '*')
        self.end_headers()

    def _emit(self, text):
        self.wfile.write(text.encode('utf-8'))
        self.wfile.flush()                        # 不 flush 就等于缓冲，等于没流式

    def do_OPTIONS(self):                                # 前端跨域预检
        self._send(204, '', 'text/plain')

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        if not parsed.path.endswith('/api/bank/chat'):
            self._send(404, '{"error":"not found"}')
            return
        sid = urllib.parse.parse_qs(parsed.query).get('sessionId', [''])[0]
        try:
            body = json.loads(self.rfile.read(int(self.headers.get('Content-Length') or 0)).decode('utf-8'))
        except ValueError:
            body = {}
        message = body.get('message') or ''
        payload = {'agent_id': body.get('agentId') or 'intent-bank-router',
                   'conversation_id': sid,
                   'messages': [{'role': 'user', 'content': message}]}
        self._begin_sse()
        try:
            with urllib.request.urlopen(
                    urllib.request.Request(
                        self.upstream, data=json.dumps(payload).encode('utf-8'), method='POST',
                        # 对上游**只带 Content-Type**。实测：多带 `Accept: text/event-stream` 会让
                        # 叶子走另一条要求 `query` 字段的入口，回
                        # `IllegalArgumentException: Input must contain 'query'`（本轮 E2E 抓到）；
                        # 载体 runner 那套"只带 Content-Type"的传法能拿到 SSE 正文，本层与它对齐。
                        headers={'Content-Type': 'application/json'}),
                    timeout=self.timeout_sec) as resp:
                stream_events(_read_sse(resp), emit=self._emit)
        except (urllib.error.URLError, OSError, TimeoutError) as exc:
            # 上游不可达/超时 ⇒ 只发 ERROR + [DONE]，绝不补 COMPLETE（I-4 缺数不伪装）。
            # 真实异常只进服务端日志，不外泄给前端。
            self.log_message('upstream failed: %r', exc)
            for ev in translate_stream([], upstream_failed=True):
                self._emit(_sse(ev))
            self._emit(DONE)

    def do_GET(self):
        if self.path.startswith('/healthz'):
            self._send(200, '{"status":"OK"}')
        else:
            self._send(404, '{"error":"not found"}')

    def log_message(self, fmt, *args):                   # 不打印业务正文
        super().log_message(fmt, *args)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--upstream', default=Handler.upstream)
    ap.add_argument('--port', type=int, default=18300)
    ap.add_argument('--timeout', type=int, default=180)
    a = ap.parse_args()
    Handler.upstream, Handler.timeout_sec = a.upstream, a.timeout
    http.server.ThreadingHTTPServer(('127.0.0.1', a.port), Handler).serve_forever()


if __name__ == '__main__':
    main()
