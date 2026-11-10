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
        --upstream http://127.0.0.1:18200/query --port 18300 --system-key mobile-bank-jiuwen-java

前端把 `API_BASE` 指到 `http://127.0.0.1:18300/api/bank/chat` 即可，
请求体 `{message, userId, turnId?, locale?}`、`Accept: text/event-stream`（与 `api.ts` 同形）。

合同测试：`test/observability/jiuwen_java_bank_chat_gateway_test.py`。
"""

from __future__ import annotations

import argparse
import http.server
import json
import os
import re
import urllib.error
import urllib.parse
import urllib.request

DONE = 'data: [DONE]\n\n'

# 前端 outcomeReason 是受控枚举（chat.ts:26），这里只允许这几个值
REASON_UPSTREAM = 'UPSTREAM_ERROR'
REASON_NO_ANSWER = 'UNABLE_TO_ANSWER'
SAFE_ERROR_MESSAGE = '服务暂时不可用，请稍后重试。'
DEFAULT_AGENT_ID = 'intent-bank-router'      # 前端不填 agentId 时走的入口 agent（叶子名不写死）


def _canonical_locale(locale):
    if not isinstance(locale, str) or len(locale) > 64:
        return None
    match = re.fullmatch(r'(en|zh)(?:[-_][a-z0-9]{1,8})*', locale.strip(), re.IGNORECASE | re.ASCII)
    if match is None:
        return None
    return 'en-US' if match.group(1).lower() == 'en' else 'zh-CN'


def _failure_message(code=None, locale=None):
    """只翻译网关拥有的安全错误文案，保留上游业务码。"""
    if _canonical_locale(locale) == 'en-US':
        return {
            None: 'The service is temporarily unavailable. Please try again later.',
            'REMOTE_UNAVAILABLE': 'The service is temporarily unavailable. Please try again later.',
            'REMOTE_TIMEOUT': 'The service timed out. Check the result before trying again.',
            'REMOTE_RATE_LIMITED': 'The service is busy. Please try again later.',
            'REMOTE_OVERLOADED': 'The service is busy. Please try again later.',
            'REMOTE_BUSINESS_FAILURE': 'The request did not succeed. Check the details before trying again.',
        }.get(code, 'The upstream service could not complete the request.')
    if code is None:
        return SAFE_ERROR_MESSAGE
    return {
        'REMOTE_UNAVAILABLE': '当前服务暂时不可用，请稍后重试。',
        'REMOTE_TIMEOUT': '服务响应超时，请稍后重试。',
        'REMOTE_RATE_LIMITED': '当前服务繁忙，请稍后重试。',
        'REMOTE_OVERLOADED': '当前服务繁忙，请稍后重试。',
        'REMOTE_BUSINESS_FAILURE': '业务处理未成功，请核对信息后重试。',
    }.get(code, '远端业务处理未成功，请稍后重试。')


def _sse(obj):
    return 'data: ' + json.dumps(obj, ensure_ascii=False) + '\n\n'


def _money(value):
    """把上游给的数值量按千分位两位小数呈现；不是数就原样返回字符串。"""
    try:
        return '{:,.2f}'.format(float(value))
    except (TypeError, ValueError):
        return str(value)


def cards_from_tool_output(content, interaction=None, *, locale=None):
    """只从上游**结构化结果**出卡：`tool_output.payload.content` 是 dict 字面量时按量出卡。

    边界（刻意的）：不是 dict、或 dict 里没有可展示的量，就一律不出卡。
    前端 `lib/richParse.ts` 那套按措辞解析文本的逻辑不在这里复制 —— 从展示文案反推结构
    等于把文案当真值（本仓 I-4 与"禁止从展示文案反推原因"同一条红线）。

    `interaction` 是**后端签发的 opaque 绑定**，网关只搬运、不签名、不补身份：
    它由 bank 组合边界按受信 turn 签发并挂在同一个 tool_output payload 上。
    """

    parsed = _as_dict(content)
    if not parsed:
        return []
    english = _canonical_locale(locale) == 'en-US'
    if 'balance' in parsed:
        currency = str(parsed.get('currency') or '').strip()
        label = str(parsed.get('account') or ('Account' if english else '账户')).strip()
        unit = (' (%s)' if english else '（%s）') % currency if currency else ''
        return [_with_interaction({'kind': 'account', 'source': 'server', 'title': label,
                 'account': {'total': _money(parsed['balance']),
                             'totalLabel': label + unit},
                 # 查询卡的只读动作。send 复用已有余额问法，不办理、不确认、不转账。
                 'actions': [{'label': 'Refresh balance' if english else '刷新余额', 'send': '查我的余额'}]},
                interaction)]
    amount = parsed.get('amount')
    payee = parsed.get('to') or parsed.get('payee') or parsed.get('recipient')
    if amount is not None and payee:
        fields = [{'label': 'Payee' if english else '收款人', 'value': str(payee)},
                  {'label': 'Amount' if english else '金额', 'value': _money(amount)}]
        for key, zh, en in (('currency', '币种', 'Currency'), ('status', '状态', 'Transaction status'),
                            ('account', '扣款账户', 'Debit account')):
            if parsed.get(key):
                fields.append({'label': en if english else zh, 'value': str(parsed[key])})
        return [_with_interaction({'kind': 'spec', 'source': 'server',
                                   'title': 'Transaction result' if english else '交易结果',
                                   'fields': fields}, interaction)]
    return []


def _with_interaction(card, interaction):
    """把后端签发的 opaque 绑定原样挂到卡上；没有绑定就保持旧形状（向后兼容）。

    网关不生成、不校验、不改写这个 token —— 签名与身份只属于 bank 组合边界。
    """
    if not interaction:
        return card
    bound = dict(card)
    bound['interaction'] = interaction
    return bound


def _card_identity(card):
    """同一张卡的展示身份：去掉 opaque 绑定后的结构量。

    绑定是**观测侧**的凭证，不是卡片内容的一部分。两张卡只在 `interaction` 上不同，
    对用户就是同一张卡；把它算进身份，一旦上游对同一结果重复出卡（实测同一轮里
    `query_balance` 被执行 48 次），前端就会并排渲染 48 张同款卡、平台收 48 条曝光，
    漏斗转化率被系统性压低。
    """
    return {key: value for key, value in card.items() if key != 'interaction'}


def _remember_card(cards, card):
    """同一张卡只留第一张（连同它自己的绑定），后续同款丢弃。"""
    identity = _card_identity(card)
    for existing in cards:
        if _card_identity(existing) == identity:
            return
    cards.append(card)


def _as_dict(content):
    """把 dict 字面量文本解成 dict；解不出或不是 dict 一律给 None（不猜、不半解）。"""
    if isinstance(content, dict):
        return content
    if not isinstance(content, str) or 'tool error' in content.lower():
        return None
    try:
        import ast
        value = ast.literal_eval(content.strip())
    except (ValueError, SyntaxError, MemoryError, TypeError):
        return None
    return value if isinstance(value, dict) else None


def _option_card(questions):
    """真有候选才出 option 卡，文字原样取自上游 `questions`。"""
    items = [q for q in (questions or []) if isinstance(q, str) and q.strip()]
    if not items:
        return None
    return [{'kind': 'option', 'source': 'server',
             'options': [{'index': i + 1, 'label': q} for i, q in enumerate(items)]}]


def build_payload(body, sid, default_agent_id=DEFAULT_AGENT_ID):
    """把前端请求体组装成上游 `QueryRequest`；正文缺失/全空白 ⇒ **返回 None**。

    为什么要有这道守卫（实测）：`message` 缺失时上一版照样打上游，叶子回
    `Input must contain 'query'`，而这句话又作为 CHUNK 发给前端 ⇒ 界面看到"成功"，
    实际是本层把请求发坏了（违 I-4 的"失败不得伪装成成功"）。
    """
    message = (body.get('message') or '').strip()
    if not message:
        return None
    return {'agent_id': body.get('agentId') or default_agent_id,
            'conversation_id': sid,
            'messages': [{'role': 'user', 'content': message}]}


def _disambiguation(raw):
    """上游 FEAT-020「多候选消歧」的**结构**识别；不是这个形状就给 None。

    形状逐键抄自上游 `origin/common@ae30d76b4`
    `agent-core-ext-intent-suite/.../IntentConfirmationHandler.java:225-243`（`ask()`）：
    `questions = List.of(Map.of("question", 文案, "confirmationId", id,
                               "candidates", [{intentId, description}, …]))` ——
    **是 dict 列表，不是字符串列表**，另加 `putExtraField("confirmationId", id)`。
    上游 `ask()` 自己就要求候选不少于 2 条（少于 2 直接抛），所以"两条以上"是结构前提，不是我方加的门槛。

    回填值必须用 `intentId`：上游只认编号 / 完整 intentId / 中文编号（MC-C2/C3/C4），
    把 description 当回答发回去会被判"无效自然语言"再追问一次（MC-C5）——
    所以卡上 `label` 用 description（给人看）、`value` 用 intentId（点击回填）。

    刻意**不看** `_interrupt_kind`：FEAT-020 走的是 `AskUserRequest`，kind 与护栏追问同为 `ask_user`，
    按 kind 分流会把消歧误判成普通追问；这里按"有没有 candidates 结构"分流。
    """
    value = ((raw.get('payload') or {}).get('value')
             or raw.get('payload') or raw)                      # 两种嵌套都见过（见 _ask_user_interrupt）
    questions = value.get('questions')
    if not isinstance(questions, list):
        return None
    for item in questions:
        if not isinstance(item, dict):
            continue
        candidates = item.get('candidates')
        if not isinstance(candidates, list) or len(candidates) < 2:
            continue
        pairs = [(str(c.get('intentId') or '').strip(), str(c.get('description') or '').strip())
                 for c in candidates if isinstance(c, dict)]
        pairs = [p for p in pairs if p[0] and p[1]]
        if len(pairs) < 2:
            continue
        return {'question': (value.get('message') or item.get('question') or ''),
                'candidates': pairs,
                'confirmation_id': (value.get('confirmationId') or item.get('confirmationId'))}
    return None


def _disambiguation_event(hit):
    """把消歧结构翻成前端 `DISAMBIGUATION`（`chat.ts:8/19`：候选意图走 candidateIntents）。"""
    options = [{'index': i + 1, 'label': desc, 'value': intent_id}
               for i, (intent_id, desc) in enumerate(hit['candidates'])]
    ev = {'type': 'DISAMBIGUATION', 'terminal': True,
          'candidateIntents': [intent_id for intent_id, _ in hit['candidates']]}
    if hit['question']:
        ev['question'] = hit['question']
    ev['cards'] = [{'kind': 'option', 'source': 'server',
                    'title': '您指的是哪一类？', 'subtitle': '选一个继续', 'options': options}]
    if hit.get('confirmation_id'):
        ev['confirmationId'] = hit['confirmation_id']           # 原样透出，便于前端/排障对齐同一次确认
    return ev


def _ask_user_interrupt(raw):
    """从上游中断块取（问题文案, 工具名, 是否 ask_user）。

    两种形状都要认（实测 Java 高码载体用的是第二种）：
    * 旧口径：`{'type':'interrupt','payload':{'_interrupt_kind':'ask_user','message','toolName'}}`
    * 真载体：顶层 `{'type':'__interaction__','payload':{'value':{'message','toolName',
      'context':{'_interrupt_kind':'ask_user'}}}}`，同一轮里还并排一条 `controller_output`
      包同一个交互（所以只能发 1 条 INTERRUPTED）
    """
    payload = raw.get('payload') or {}
    if raw.get('type') == 'interrupt':
        if payload.get('_interrupt_kind') != 'ask_user':
            return None
        return {'question': payload.get('message') or '',
                'intent': payload.get('toolName') or None,
                'questions': payload.get('questions')}
    if raw.get('type') == '__interaction__':
        value = payload.get('value') or {}
        kind = (value.get('context') or raw.get('context') or {}).get('_interrupt_kind')
        if kind == 'ask_user':
            return {'question': value.get('message') or raw.get('message') or '',
                    'intent': value.get('toolName') or raw.get('toolName') or None,
                    'questions': value.get('questions')}
        # 入口（intent-bank-router）这条路发的是第三种形状：**没有 payload**，问题在顶层
        # `message`，靠 `state=input_required` 认，回问件在 `items[]` 里。
        # `items[].toolName` 实测是 `a2a_delegate`（委托通道名，不是业务意图）⇒ 不填 intent。
        if raw.get('state') == 'input_required' and (raw.get('message') or '').strip():
            # `items[]` 实测是同一条回问的按工具副本（不是"给用户挑的候选"）⇒ 不当候选、不出卡
            return {'question': raw['message'], 'intent': None, 'questions': None}
        return None                              # 认不出的交互种类不猜语义，交给收尾判 ERROR
    return None


def _forwarded_tool_output(raw):
    """入口（`intent-bank-router`）转发出来的**叶子** `tool_output`；不是这一形状就给 None。

    实测形状（录制夹具 `test/observability/fixtures/jiuwen-upstream-streams/
    entry-delegated-balance.jsonl`，载体 20261016-053910 那一轮）：入口把叶子每一块包成
    `{'content': <叶子的 QueryChunk>, 'metadata': {'agentEvent': {'type': 'output', ...}}}`，
    **顶层没有 `type`**；里面的 `content.type == 'tool_output'` 才是真结构量
    （`{'balance': 12800.5, 'currency': 'CNY', 'account': '当前账户', 'status': 'COMPLETED'}`）。
    顶层那条 `tool_output` 是入口自己的委托回执（`"tool error: 查我的余额"`），不是业务结果。

    刻意**只认 `tool_output`**：转发件里的 `llm_output` / `llm_reasoning` 与顶层是同句重复，
    认了就会把正文铺两遍（回放测试第 3 组钉着）。
    """
    agent_event = (raw.get('metadata') or {}).get('agentEvent') or {}
    if agent_event.get('type') != 'output':
        return None
    inner = raw.get('content')
    if not isinstance(inner, dict) or inner.get('type') != 'tool_output':
        return None
    return inner.get('payload') or {}


class _Translator:
    """逐块翻译，两份出口（纯函数 `translate_stream` / 流式 `stream_events`）共用一套规则。

    上游实测的分块语义（`tmp/test/jiuwen-bank-run/*/turn-balance.json`）：
    `llm_reasoning.payload.content` = 模型推理、`llm_output.payload.content` = 答案增量、
    `answer.payload.output` = 答案全文（有时只来这一条）、`__interaction__` = HITL 中断、
    `tool_output` / `controller_output` / `llm_usage` / `task_output` = 过程件，不给用户看
    （`tool_output` 里那句 "tool error: 请确认…" 是护栏话术，透出去就是双重误导）。
    """

    def __init__(self, cards_fn=None, locale=None):
        self.cards_fn = cards_fn
        self.locale = locale
        self.saw_delta = False                   # 走过 llm_output 增量 ⇒ answer 全文不再发
        self.saw_text = False
        self.tool_cards = []                     # 来自 tool_output 结构量的卡（只挂终结事件）
        self.done = False                        # 中断即本轮终点

    def _chunk(self, text):
        ev = {'type': 'CHUNK', 'content': text, 'terminal': False}
        if self.cards_fn is not None:
            cards = self.cards_fn(text)
            if cards:
                ev['cards'] = cards              # source 必须是 server，见合同测试第 5 组
        self.saw_text = True
        return ev

    def feed(self, raw):
        if self.done:
            return []                            # 中断之后同一轮的剩余块不再翻译（防重复 INTERRUPTED）
        payload = raw.get('payload') or {}
        kind = raw.get('type')
        if kind == 'error':
            # 上游业务失败的终止事件（`{"type":"error","failure":{"code":…}}`）：
            # UI 必须收到 ERROR 且带同一业务码，不能把兜底话术当成功补 COMPLETE（EVT-06）。
            # RV26-04：码必须是通过的类型校验的真实业务码；畸形/缺失一律降级为受控
            # UPSTREAM_ERROR 且不携带 businessResultCode，不发明码、不外泄原始文本。
            # outcomeReason 保持前端受控枚举（chat.ts），真实码只走 businessResultCode。
            self.done = True
            failure = raw.get('failure')
            failure = failure if isinstance(failure, dict) else {}
            candidate = failure.get('code')
            if not isinstance(candidate, str) or not candidate.strip():
                candidate = raw.get('error')
            code = None
            if isinstance(candidate, str):
                text = candidate.strip()
                if re.fullmatch(r'[A-Z][A-Z0-9_]{0,63}', text):
                    code = text
            return [{'type': 'ERROR',
                     'errorMessage': _failure_message(code, self.locale),
                     'businessResultCode': code,
                     'outcomeReason': REASON_UPSTREAM,
                     'outcome': 'error', 'terminal': True}]
        if kind == 'answer' and payload.get('result_type') == 'error':
            self.done = True
            return [{'type': 'ERROR', 'errorMessage': _failure_message(locale=self.locale),
                     'outcomeReason': REASON_UPSTREAM, 'outcome': 'error', 'terminal': True}]
        dis = _disambiguation(raw)
        if dis is not None:
            # 必须先于 `_ask_user_interrupt`：上游消歧也走 AskUserRequest，kind 同为 ask_user，
            # 按 kind 分流会把"两个候选"误判成"一句追问"，候选结构就丢了（EVT-05 判据要求出卡）。
            self.done = True
            return [_disambiguation_event(dis)]
        hit = _ask_user_interrupt(raw)
        if hit:
            self.done = True
            ev = {'type': 'INTERRUPTED', 'terminal': True,
                  'question': hit['question'], 'intent': hit['intent']}
            cards = _option_card(hit.get('questions'))
            if cards:
                ev['cards'] = cards              # 只在上游真给候选时出 option 卡
            return [ev]
        if kind == 'tool_output':
            # 护栏话术（"tool error: 请确认…"）不是结构量，cards_from_tool_output 会直接给 []
            for card in cards_from_tool_output(payload.get('content'), payload.get('interaction'), locale=self.locale):
                _remember_card(self.tool_cards, card)
            return []
        forwarded = _forwarded_tool_output(raw)
        if forwarded is not None:
            # 入口那条路的业务结构量只出现在转发件里（顶层那条 tool_output 是委托回执），
            # 不认它就等于"上游把卡发到了、我方丢掉"⇒ 前端只能退回 richParse 按措辞猜卡。
            for card in cards_from_tool_output(forwarded.get('content'), forwarded.get('interaction'), locale=self.locale):
                _remember_card(self.tool_cards, card)
            return []
        text = payload.get('content') if kind in ('llm_reasoning', 'llm_output') else None
        if kind == 'llm_reasoning':
            return [{'type': 'THINK', 'content': text, 'terminal': False}] if text else []
        if kind == 'llm_output':
            if not text:
                return []
            self.saw_delta = True
            return [self._chunk(text)]
        if kind == 'answer':
            out = payload.get('output')
            if not out or self.saw_delta:        # 增量已经铺过正文，再发全文会翻倍
                return []
            return [self._chunk(out)]
        return []

    def finish(self):
        if self.done:
            return []
        if self.saw_text:
            ev = {'type': 'COMPLETE', 'terminal': True, 'streamingComplete': True}
            # 卡片只挂终结事件：逐字增量每帧都带卡会让同一张卡重复出现
            if self.tool_cards:
                ev['cards'] = list(self.tool_cards)
            return [ev]
        # 整轮没拿到任何可展示正文，也没拿到中断：这是"没结果"，不是"结果为空"（I-4）。
        return [{'type': 'ERROR', 'errorMessage': _failure_message(locale=self.locale),
                 'outcomeReason': REASON_NO_ANSWER, 'outcome': 'error', 'terminal': True}]


def translate_stream(chunks, upstream_failed=False, cards_fn=None, done_marker=False, locale=None):
    """把上游 `QueryChunk` 序列翻译成前端 `BankEvent` 序列（纯函数，便于断言）。

    入参 `chunks` 是已解析的事件 dict 列表，形状抄自真载体实测样本（见 `_Translator`）。
    """
    events = []
    if upstream_failed:
        # 失败只发 ERROR：不补 COMPLETE、不把失败写成"成功但空"（I-4）
        events.append({'type': 'ERROR', 'errorMessage': _failure_message(locale=locale),
                       'outcomeReason': REASON_UPSTREAM, 'outcome': 'error',
                       'terminal': True})
        return events

    tr = _Translator(cards_fn, locale)
    for raw in chunks:
        events.extend(tr.feed(raw))
        if tr.done:
            break
    if not tr.done:
        events.extend(tr.finish())
    if done_marker:
        events.append({'raw': 'data: [DONE]'})
    return events


def stream_events(chunk_iter, emit, cards_fn=None, locale=None):
    """边消费边发出：读到一块就立刻翻成 SSE 帧回调 `emit`，**不整段缓冲**。

    上一版把上游 `resp.read()` 整段读完再翻译，前端拿不到逐字 CHUNK、长会话挂住
    （详设 79 §13-P-38 挂的账）。这里刻意做成"生成器 + 回调"，
    于是合同测试能直接断言"第 2 块产出之前第 1 块已经发出去了"。
    """
    tr = _Translator(cards_fn, locale)
    for raw in chunk_iter:
        for ev in tr.feed(raw):
            emit(_sse(ev))
        if tr.done:
            emit(DONE)
            return
    for ev in tr.finish():
        emit(_sse(ev))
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


class _DownstreamDisconnected(Exception):
    """The chat client disconnected during an SSE write."""


class _RejectCredentialRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


_credential_opener = urllib.request.build_opener(_RejectCredentialRedirect())


class Handler(http.server.BaseHTTPRequestHandler):
    upstream = 'http://127.0.0.1:18200/query'
    timeout_sec = 180
    # Display-only deployment identity. Client query/headers never choose this value.
    system_key = None
    # cards 直发走的是 `tool_cards`（`_Translator` 从上游结构量出卡、只挂终结事件），
    # 这里 `cards_fn` 保持 None 是**刻意的**：它是一条"从正文猜卡"的钩子，
    # 而本层禁止按措辞反推结构（I-4，详设 79 §13-P-47/P-87）。
    cards_fn = None

    # SSE 走 HTTP/1.0 + 不带 Content-Length：由"连接关闭"界定结束，
    # 这样每一帧 write+flush 都能立刻到达前端（1.1 的 chunked 要自己编码帧，收益不值）。
    protocol_version = 'HTTP/1.0'

    def _send(self, code, body, ctype='application/json', cache_control=None):
        raw = body.encode('utf-8')
        self.send_response(code)
        self.send_header('Content-Type', ctype)
        self.send_header('Content-Length', str(len(raw)))
        if cache_control:
            self.send_header('Cache-Control', cache_control)
        self.send_header('Access-Control-Allow-Origin', '*')
        self.end_headers()
        self.wfile.write(raw)

    def _begin_sse(self):
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream; charset=utf-8')
        self.send_header('Cache-Control', 'no-cache')
        self.send_header('Access-Control-Allow-Origin', '*')
        try:
            self.end_headers()
        except ConnectionError as exc:
            raise _DownstreamDisconnected from exc

    def _emit(self, text):
        try:
            self.wfile.write(text.encode('utf-8'))
            self.wfile.flush()
        except ConnectionError as exc:
            raise _DownstreamDisconnected from exc

    def do_OPTIONS(self):                                # 前端跨域预检
        self._send(204, '', 'text/plain')

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        if not parsed.path.endswith('/api/bank/chat'):
            self._send(404, '{"error":"not found"}')
            return
        sid = urllib.parse.parse_qs(parsed.query).get('sessionId', [''])[0]
        try:
            raw_body = json.loads(self.rfile.read(int(self.headers.get('Content-Length') or 0)).decode('utf-8'))
        except ValueError:
            raw_body = {}
        body = raw_body if isinstance(raw_body, dict) else {}
        payload = build_payload(body, sid)
        try:
            self._serve_chat(payload, sid, body.get('locale'))
        except _DownstreamDisconnected:
            self.log_message('client disconnected while streaming chat')

    def _serve_chat(self, payload, sid, locale=None):
        self._begin_sse()
        if payload is None:
            # 入站没有正文（空 message / 缺字段 / 报文不是合法 JSON）：**不打上游**，直接 ERROR。
            # 上一版照样打，叶子回 `Input must contain 'query'`，本层再把它当 CHUNK 发出去
            # ⇒ 前端看到一条"成功"的回答，实际是本层把请求发坏了（I-4）。
            self.log_message('bad request: empty message (sid=%s)', sid)
            self._emit(_sse({'type': 'ERROR', 'errorMessage': _failure_message(locale=locale),
                             'outcomeReason': REASON_NO_ANSWER, 'outcome': 'error',
                             'terminal': True}))
            self._emit(DONE)
            return
        headers = {'Content-Type': 'application/json'}
        language = _canonical_locale(locale)
        if language:
            headers['Accept-Language'] = language
        authorization = self.headers.get('Authorization')
        if authorization:
            headers['Authorization'] = authorization
        # Caller credentials are scoped to the configured upstream.
        open_upstream = _credential_opener.open if authorization else urllib.request.urlopen
        try:
            with open_upstream(
                    urllib.request.Request(
                        self.upstream, data=json.dumps(payload).encode('utf-8'), method='POST',
                        # `Accept: text/event-stream` 会让
                        # 叶子走另一条要求 `query` 字段的入口，回
                        # `IllegalArgumentException: Input must contain 'query'`。
                        headers=headers),
                    timeout=self.timeout_sec) as resp:
                stream_events(_read_sse(resp), emit=self._emit, cards_fn=self.cards_fn, locale=locale)
        except (urllib.error.URLError, OSError, TimeoutError) as exc:
            # 上游不可达/超时 ⇒ 只发 ERROR + [DONE]，绝不补 COMPLETE（I-4 缺数不伪装）。
            # 真实异常只进服务端日志，不外泄给前端。
            self.log_message('upstream failed: %r', exc)
            for ev in translate_stream([], upstream_failed=True, locale=locale):
                self._emit(_sse(ev))
            self._emit(DONE)

    def do_GET(self):
        path = urllib.parse.urlparse(self.path).path
        if path == '/api/bank/runtime-info':
            key = self.system_key
            if (not isinstance(key, str) or key.upper() == 'UNKNOWN'
                    or not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.-]{0,127}', key)):
                key = None
            self._send(200, json.dumps({'system_key': key}), cache_control='no-store')
        elif self.path.startswith('/healthz'):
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
    ap.add_argument('--system-key', default=os.environ.get('OBS_SYSTEM_KEY'),
                    help='Read-only deployment identity; must match the registered system')
    a = ap.parse_args()
    Handler.upstream, Handler.timeout_sec = a.upstream, a.timeout
    Handler.system_key = a.system_key
    http.server.ThreadingHTTPServer(('127.0.0.1', a.port), Handler).serve_forever()


if __name__ == '__main__':
    main()
