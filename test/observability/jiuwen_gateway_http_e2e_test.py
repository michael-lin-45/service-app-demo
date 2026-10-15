#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""HTTP 腿的真流式验证：把录制回放搬到**真 socket** 上，证 `cards` 能穿过序列化到达前端。

为什么回放测试还不够（`AGENTS.md §1`、主人反复强调"组件级绿灯不算 E2E"）：
`jiuwen_gateway_upstream_replay_test.py` 调的是纯函数 `translate_stream`，它证的是
"翻译规则对真上游结构正确"；而前端拿到的是网关 HTTP 出口的一帧帧 SSE ——
中间还隔着 `_read_sse` 逐行解析、`stream_events` 边读边发、`wfile.write + flush` 三段。
入口转发件那种**嵌套 JSON**（`content` 里再套一整块 QueryChunk）最容易在这三段里出事：
一行里带换行就断帧，flush 没进去就变成"最后一次性给"。这一件把同一份夹具经真 HTTP 走一遍。

形状对齐（实测抄录，不凭记忆）：
* 前端请求：`POST /api/bank/chat?sessionId=…`，体 `{message,userId,turnId?}`，
  `Accept: text/event-stream`（`mobile-ai-bank-ui/src/api.ts:33-66`）；
* 上游请求：网关只带 `Content-Type`，**不带** `Accept: text/event-stream`
  （多带会让叶子走另一条要求 `query` 字段的入口，详设 79 §13-P-38 里同批记的那条坑）；
* 出口：HTTP/1.0 + 无 Content-Length，逐帧 `write+flush`，以 `[DONE]` 收尾（P-38）。

跑法：`python test/observability/jiuwen_gateway_http_e2e_test.py`（退出码 0=成立）。
只用标准库；两个 http.server 都绑 127.0.0.1 随机端口，不联网、不起真载体。
"""

from __future__ import annotations

import http.server
import json
import pathlib
import socket
import sys
import threading
import time
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[2]
GATEWAY_DIR = ROOT / 'demo' / 'mobile-bank-jiuwen-java' / 'adapter' / 'chat-gateway'
sys.path.insert(0, str(GATEWAY_DIR))

import gateway                                               # noqa: E402
from gateway import Handler, translate_stream                 # noqa: E402

FIXTURES = ROOT / 'test' / 'observability' / 'fixtures' / 'jiuwen-upstream-streams'
failures = []


def expect(cond, msg):
    if not cond:
        failures.append(msg)


def load(name):
    path = FIXTURES / (name + '.jsonl')
    if not path.exists():
        expect(False, '夹具缺失：%s' % path)
        return []
    return [json.loads(line) for line in
            path.read_text(encoding='utf-8').splitlines()
            if line.strip() and not line.startswith('#')]


def free_port():
    with socket.socket() as s:
        s.bind(('127.0.0.1', 0))
        return s.getsockname()[1]


def make_upstream(chunks, delay_after_frames=0, delay_sec=0.0, marks=None):
    """假上游：按真 `/query` 的写法逐帧吐 SSE，每帧 flush。

    `delay_after_frames + delay_sec` 是给第 5 组"真流式"判据用的：上游发够 N 帧后睡一段，
    睡的前后时刻写进 `marks`。客户端首帧若**远早于上游恢复**（不晚于窗口起点 + 1/3 时长），
    才证明网关是边读边发、没有整段缓冲（P-38 当年挂的就是这一条）。
    ★ 睡眠必须插在"第一帧真能发出东西"之后：判据要用 `_Translator.feed()` 算这一帧，
      不能用 `translate_stream(chunks[:i])` 非空 —— 后者含 `finish()` 兜底，只喂一帧
      `task_output` 也会因"整轮没正文"得到一条 ERROR，于是睡眠落在没有可发内容的位置，
      客户端首帧稳定等于睡眠结束，**判据绿而什么都没测**（10-16 实测，79 §13-P-88 附带记录）。
    """
    state = {'served': 0}

    class Up(http.server.BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.0'

        def do_POST(self):
            self.send_response(200)
            self.send_header('Content-Type', 'text/event-stream')
            self.end_headers()
            for i, c in enumerate(chunks, 1):
                frame = 'data: ' + json.dumps(c, ensure_ascii=False) + '\n\n'
                self.wfile.write(frame.encode('utf-8'))
                self.wfile.flush()
                state['served'] += 1
                if marks is not None and i == delay_after_frames:
                    marks['sleep_started_at'] = time.monotonic()
                    time.sleep(delay_sec)
                    marks['sleep_ended_at'] = time.monotonic()
            self.wfile.write(b'data: [DONE]\n\n')
            self.wfile.flush()

        def log_message(self, fmt, *args):
            pass

    srv = http.server.ThreadingHTTPServer(('127.0.0.1', free_port()), Up)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv, state


def start_gateway(upstream_url):
    Handler.upstream = upstream_url
    Handler.timeout_sec = 60
    port = free_port()
    srv = http.server.ThreadingHTTPServer(('127.0.0.1', port), Handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv, port


def call_gateway(port, session_id, message='查我的余额'):
    """返回 `(Content-Type, 事件列表, 最后一帧标记, 首帧到达时刻, 末帧到达时刻)`。"""
    body = json.dumps({'message': message, 'userId': 'e2e-user'}).encode('utf-8')
    req = urllib.request.Request(
        'http://127.0.0.1:%d/api/bank/chat?sessionId=%s' % (port, session_id),
        data=body, method='POST',
        headers={'Content-Type': 'application/json', 'Accept': 'text/event-stream'})
    events, last_marker, first_at, last_at = [], None, None, None
    with urllib.request.urlopen(req, timeout=60) as resp:
        ctype = resp.headers.get('Content-Type', '')
        for raw in resp:
            line = raw.decode('utf-8', 'replace').strip()
            if not line.startswith('data:'):
                continue
            data = line[5:].strip()
            if not data:
                continue
            stamp = time.monotonic()
            if data == '[DONE]':
                last_marker = '[DONE]'
                last_at = stamp
                continue
            if first_at is None:
                first_at = stamp
            try:
                events.append(json.loads(data))
            except ValueError:
                events.append({'_unparsed': data})
            last_at = stamp
    return ctype, events, last_marker, first_at, last_at


def answer_of(chunks):
    for c in chunks:
        if c.get('type') == 'answer':
            return ((c.get('payload') or {}).get('output') or '')
    return ''


def strip_forwarded_tool_output(chunks):
    out = []
    for c in chunks:
        ae = ((c.get('metadata') or {}).get('agentEvent') or {})
        body = c.get('content')
        if ae.get('type') == 'output' and isinstance(body, dict) and body.get('type') == 'tool_output':
            continue
        out.append(c)
    return out


def first_visible_frame_index(chunks):
    """上游发到第几帧，翻译层才**第一次真正发出东西** —— 用 `_Translator.feed` 自己算。

    为什么不能用 `translate_stream(chunks[:i])` 判"非空"（这是我第一版的错）：
    `translate_stream` 在流结束时还会跑 `finish()`，只喂一帧 `task_output` 也会因为
    "整轮没正文"得到一条 **ERROR** ⇒ 非空 ⇒ 函数返回 1 ⇒ 睡眠插在"根本还没有可发内容"的那帧后面，
    客户端首帧必然等于睡眠结束，判据测的是个假象（实测：n=1 时首帧稳定 t=3.00s）。
    `feed()` 才是"这一帧本身能不能发出东西"的正确口径。
    """
    tr = gateway._Translator(None)
    for i, raw in enumerate(chunks, 1):
        if tr.feed(raw):
            return i
    return 0


def buffering_stream_events(chunk_iter, emit, cards_fn=None):
    """变异检查用的"整段缓冲版"：把所有块读完再一次性发 —— 就是 P-38 那个旧缺陷的形状。"""
    events = translate_stream(list(chunk_iter), cards_fn=cards_fn)
    for ev in events:
        emit(gateway._sse(ev))
    emit(gateway.DONE)


entry = load('entry-delegated-balance')
if not entry:
    print('FAIL  入口委托夹具为空，HTTP 腿没法验')
    sys.exit(1)

# ── 1) 真 socket 走一遍：帧序、正文不重复、终结态带卡、[DONE] 收尾 ──────────────
up, _ = make_upstream(entry)
gw, gw_port = start_gateway('http://127.0.0.1:%d/query' % up.server_address[1])
chunk_text = ''
try:
    ctype, events, last, _, _ = call_gateway(gw_port, 'http-e2e-1')
    expect(ctype.startswith('text/event-stream'), '出口 Content-Type 必须是 SSE，实得 %r' % ctype)
    expect(last == '[DONE]', '出口必须以 [DONE] 收尾，实得 %r' % last)
    expect(all('_unparsed' not in e for e in events),
           '每一帧都必须是合法 JSON（嵌套转发件最容易在这里断帧）：%s'
           % [e for e in events if '_unparsed' in e][:2])
    kinds = [e.get('type') for e in events]
    expect(kinds[-1] == 'COMPLETE', '终结态必须是 COMPLETE，实得 %s' % kinds[-3:])
    expect(kinds.count('COMPLETE') == 1 and kinds.count('INTERRUPTED') == 0,
           '一轮只能有一个终结态：COMPLETE %d 次 / INTERRUPTED %d 次'
           % (kinds.count('COMPLETE'), kinds.count('INTERRUPTED')))
    chunk_text = ''.join(e.get('content') or '' for e in events if e.get('type') == 'CHUNK')
    expect(chunk_text == answer_of(entry),
           '经 HTTP 之后正文仍必须与上游全文一字不差（不重复、不丢帧）：%r / %r'
           % (chunk_text, answer_of(entry)))
    cards = [c for e in events for c in (e.get('cards') or [])]
    expect(any(c.get('kind') == 'account' for c in cards),
           '★ 卡片必须穿过序列化到达前端：入口委托轮经真 socket 仍应拿到 account 卡，实得 %s' % cards)
    expect(all(c.get('source') == 'server' for c in cards),
           '到达前端的卡 source 必须仍是 server：%s' % [c.get('source') for c in cards])
    total = next(((c.get('account') or {}).get('total')
                  for c in cards if c.get('kind') == 'account'), None)
    expect(total == '12,800.50', '卡上的量必须还是结构量 12800.5 的千分位形态，实得 %r' % total)
    expect(all('cards' not in e for e in events if e.get('type') == 'CHUNK'),
           '卡只挂终结事件：逐字增量帧不得带卡')
finally:
    gw.shutdown()
    up.shutdown()

# ── 2) 差分：把转发件里的结构源拿掉，经 HTTP 也必须不出卡 ─────────────────────
up2, _ = make_upstream(strip_forwarded_tool_output(entry))
gw2, gw2_port = start_gateway('http://127.0.0.1:%d/query' % up2.server_address[1])
try:
    _, events2, _, _, _ = call_gateway(gw2_port, 'http-e2e-2')
    expect(all(not e.get('cards') for e in events2),
           '结构源被删后仍出卡 ⇒ 卡是从正文猜出来的（违 I-4）：%s'
           % [e.get('cards') for e in events2 if e.get('cards')])
    expect(''.join(e.get('content') or '' for e in events2 if e.get('type') == 'CHUNK') == chunk_text,
           '只删结构源不得改变经 HTTP 的正文')
finally:
    gw2.shutdown()
    up2.shutdown()

# ── 3) 真流式：上游在"网关已经能发第一帧"之后睡 3s，客户端首帧必须早早落在窗口里 ──
# 为什么留 1/3 余量而不是"落在窗口内就行"：10-16 第一次跑这条时窗口取 1.2s，
# 实测首帧落在 `sleep_ended` 之后 15ms —— 边界判定会被 loopback 调度噪声翻红（同一份件重跑就绿）。
# 判据要的是"首帧远早于上游恢复"，所以断言 `首帧 ≤ 窗口起点 + 1/3 时长`，
# 而缓冲版（3′ 组）必然把首帧推到窗口末端之后，两者差距是**秒级**，不会被噪声抹平。
DELAY_SEC = 3.0
MARGIN_FRAC = 1.0 / 3.0
n = first_visible_frame_index(entry)
expect(n > 1, '夹具第 1 帧就"可发"是假象（只喂一帧会得到收尾 ERROR），n 必须落在真增量上；实得 n=%d' % n)
expect(n > 0, '夹具里算不出"第几帧才有可发事件"，真流式判据没法做')
if n:
    marks = {}
    up3, _ = make_upstream(entry, delay_after_frames=n, delay_sec=DELAY_SEC, marks=marks)
    gw3, gw3_port = start_gateway('http://127.0.0.1:%d/query' % up3.server_address[1])
    try:
        _, _, _, first_at, _ = call_gateway(gw3_port, 'http-e2e-3')
        expect(bool(marks.get('sleep_started_at')), '上游没走到睡眠点，判据空转')
        deadline = marks.get('sleep_started_at', 0) + DELAY_SEC * MARGIN_FRAC
        expect(first_at is not None and first_at <= deadline,
               '★ 首帧必须远早于上游恢复（边读边发）。实测：上游 sleep_started %.3f、'
               '客户端首帧 %.3f、判定线 %.3f（= 窗口起点 + %.0f%% 时长）、sleep_ended %.3f '
               '⇒ 首帧晚于窗口末端的就是整段缓冲'
               % (marks.get('sleep_started_at', 0), first_at or 0, deadline,
                  MARGIN_FRAC * 100, marks.get('sleep_ended_at', 0)))
    finally:
        gw3.shutdown()
        up3.shutdown()

    # 变异检查：换成"整段缓冲版"，上面那条必须**破**（否则第 3 组是空转断言）
    orig_stream_events = gateway.stream_events
    gateway.stream_events = buffering_stream_events
    marks_b = {}
    up4, _ = make_upstream(entry, delay_after_frames=n, delay_sec=DELAY_SEC, marks=marks_b)
    gw4, gw4_port = start_gateway('http://127.0.0.1:%d/query' % up4.server_address[1])
    try:
        _, _, _, first_b, _ = call_gateway(gw4_port, 'http-e2e-4')
        expect(first_b is not None and first_b > marks_b.get('sleep_ended_at', 0),
               '缓冲版没能把首帧推到睡眠之后 ⇒ 第 3 组断言其实咬不住（假绿）。'
               '实测 sleep_ended %.3f、缓冲版首帧 %.3f'
               % (marks_b.get('sleep_ended_at', 0), first_b or 0))
    finally:
        gateway.stream_events = orig_stream_events
        gw4.shutdown()
        up4.shutdown()

# ── 4) 上游不可达：只发 ERROR + [DONE]，不得补 COMPLETE ────────────────────────
dead_port = free_port()
gw5, gw5_port = start_gateway('http://127.0.0.1:%d/query' % dead_port)
try:
    _, events5, last5, _, _ = call_gateway(gw5_port, 'http-e2e-5')
    expect([e.get('type') for e in events5] == ['ERROR'],
           '上游不可达只能发一条 ERROR，实得 %s' % [e.get('type') for e in events5])
    expect(last5 == '[DONE]', '失败路径也要以 [DONE] 收尾')
    expect(events5[0].get('outcomeReason') == 'UPSTREAM_ERROR',
           '失败原因必须是 UPSTREAM_ERROR（不得洗成"成功但空"），实得 %r'
           % events5[0].get('outcomeReason'))
finally:
    gw5.shutdown()

# ── 5) 入站空正文守卫：不打上游，直接 ERROR ───────────────────────────────────
up6, state6 = make_upstream(entry)
gw6, gw6_port = start_gateway('http://127.0.0.1:%d/query' % up6.server_address[1])
try:
    _, events6, _, _, _ = call_gateway(gw6_port, 'http-e2e-6', message='   ')
    expect([e.get('type') for e in events6] == ['ERROR'],
           '空白 message 必须就地 ERROR，实得 %s' % [e.get('type') for e in events6])
    expect(state6['served'] == 0, '空白 message 不得打上游（上游收到 %d 帧）' % state6['served'])
finally:
    gw6.shutdown()
    up6.shutdown()

if failures:
    for f in failures:
        print('FAIL  ' + f)
    print('HTTP 腿验证失败 %d 条' % len(failures))
    sys.exit(1)

print('OK  HTTP 腿成立（5 组 %d 帧夹具：真 socket 逐帧到达且带 server 卡、删结构源不出卡、'
      '首帧远早于上游恢复（窗口起点 + 1/3 时长）且整段缓冲版必破该断言、上游不可达只发 ERROR、入站空正文不打上游）'
      % len(entry))
