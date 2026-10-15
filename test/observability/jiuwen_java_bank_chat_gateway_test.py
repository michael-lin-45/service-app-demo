#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""阶段② 第一刀的合同测试：上游 `QueryChunk` → 前端 7 类终结态与 cards 直发。

为什么先有它（`AGENTS.md §1` 的"先测试后实现"）：这一层的价值全在**不伪装**上 ——
上游只给 `QueryChunk(conversation_id, message, stream)`，承载不了前端的
`INTERRUPTED / DISAMBIGUATION / THINK / ERROR` 语义；一旦没有测试钉住，
实现最容易滑成"没信号也补一个 THINK""下游失败也回 COMPLETE 空正文"，
那正是本仓反复禁止的两件事（I-4 缺数不伪装、禁止从展示文案反推原因）。

契约来源（实测抄录，不凭记忆）：
* 前端 `mobile-ai-bank-ui/src/types/chat.ts:4-45`：`StreamType` 六枚
  （CHUNK / COMPLETE / INTERRUPTED / DISAMBIGUATION / ERROR / THINK）、
  `BankEvent{type,intent,content,question,candidateIntents,errorMessage,outcome,
  outcomeReason,businessType,businessResultCode,terminal,streamingComplete,cards}`、
  `DONE_MARKER='[DONE]'`；
* `RichCard.source` 只能是 `'parsed' | 'server'` ⇒ 网关直发的结构必须是 `'server'`，
  否则前端解析层（`lib/richParse.ts`）不会让位；
* 上游 `/query` 的事件体（实测样本见载体运行目录 `tmp/test/jiuwen-bank-run/*/turn-balance.json`）：
  `type=interrupt` 的块里带 `_interrupt_kind=ask_user`、`toolName`、`message`；
  终块 `type=answer` 带 `payload.result_type`。

跑法：`python test/observability/jiuwen_java_bank_chat_gateway_test.py`
退出码 0 = 全部成立。只用标准库，不联网、不起真载体（翻译层是纯函数）。
"""

from __future__ import annotations

import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[2]
                       / 'demo' / 'mobile-bank-jiuwen-java' / 'adapter' / 'chat-gateway'))

try:
    from gateway import translate_stream                      # noqa: E402
except Exception as exc:                                       # 先红的正确形态：能力还不存在
    print('FAIL  无法导入 gateway.translate_stream: %r' % (exc,))
    sys.exit(1)


def types_of(events):
    return [e['type'] for e in events]


failures = []


def expect(cond, msg):
    if not cond:
        failures.append(msg)


# 1) 正常回答：逐块 CHUNK，末尾 COMPLETE 且 terminal + streamingComplete
ans = translate_stream([
    {'type': 'answer', 'payload': {'output': '尾号', 'result_type': 'answer', 'stream': True}},
    {'type': 'answer', 'payload': {'output': '5678 余额 200 元', 'result_type': 'answer', 'stream': True}},
])
expect(types_of(ans)[:1] == ['CHUNK'], '正常回答首块应发 CHUNK，实得 %s' % types_of(ans))
expect(ans[-1]['type'] == 'COMPLETE' and ans[-1].get('terminal') is True
       and ans[-1].get('streamingComplete') is True,
       '末块必须是 COMPLETE + terminal + streamingComplete，实得 %s' % ans[-1])
expect(''.join(e.get('content') or '' for e in ans if e['type'] == 'CHUNK')
       == '尾号5678 余额 200 元', 'CHUNK 正文必须原样拼接，不得吞字或改写')

# 2) INTERRUPTED：上游 ask_user 中断必须映射为 INTERRUPTED，且不得同时冒 COMPLETE
itr = translate_stream([
    {'type': 'interrupt', 'payload': {'_interrupt_kind': 'ask_user',
                                      'toolName': 'execute_transfer',
                                      'message': '请确认是否向张三转账100元。'}},
])
expect(types_of(itr) == ['INTERRUPTED'],
       'ask_user 必须且只能映射为 INTERRUPTED，实得 %s' % types_of(itr))
expect(itr and itr[0].get('terminal') is True, 'INTERRUPTED 必须 terminal=true（等用户回答）')
expect(itr and itr[0].get('question') == '请确认是否向张三转账100元。',
       '中断问题必须放进 question，不得塞进 content 让前端去猜')

# 3) 下游失败：必须 ERROR + 受控原因，**禁止**转成"成功但空"（I-4）
err = translate_stream([], upstream_failed=True)
expect(types_of(err) == ['ERROR'], '上游失败必须发 ERROR，实得 %s' % types_of(err))
expect(err and err[0].get('outcomeReason') == 'UPSTREAM_ERROR',
       'ERROR 必须带受控 outcomeReason=UPSTREAM_ERROR，不得从文案反推')
expect(err and err[0].get('errorMessage'), 'ERROR 必须带安全文案 errorMessage（前端只认这个字段）')
expect(err and not any(e['type'] == 'COMPLETE' for e in err),
       '下游失败不得回 COMPLETE —— 那会把失败伪装成"成功但空"')

# 4) 无信号不得伪造 THINK / DISAMBIGUATION
expect(all(t != 'THINK' for t in types_of(ans)), '没有推理钩子时不得发 THINK')
expect(all(t != 'DISAMBIGUATION' for t in types_of(ans)), '没有多候选信号时不得发 DISAMBIGUATION')

# 5) cards 直发：source 必须是 server，且不再依赖正文解析
def _cards(text):
    return [{'kind': 'account', 'source': 'server',
             'account': {'label': '储蓄卡', 'balance': '200.00'}}]


with_cards = [e for e in translate_stream([
    {'type': 'answer', 'payload': {'output': '余额 200 元', 'result_type': 'answer', 'stream': True}},
], cards_fn=_cards) if e.get('cards')]
expect(with_cards, '有结构化结果时必须直发 cards')
expect(all(c['source'] == 'server' for e in with_cards for c in e['cards']),
       '网关直发的卡片 source 必须是 server，否则前端解析层不让位')

# 6) 流结束标记：与上游同款 [DONE]，前端靠它收敛 onDone
expect(translate_stream([], done_marker=True)[-1].get('raw') == 'data: [DONE]',
       '必须以 data: [DONE] 收尾')

# 7) 真流式：必须在"读到下一块之前"就把上一块发出去，而不是整段读完再翻
#    （上一版用 resp.read() 整段缓冲，前端拿不到逐字 CHUNK —— 详设 79 §13-P-38 挂的账）
from gateway import stream_events                          # noqa: E402

seen_writes = []
EMITTED = []


def spy_chunks():
    """生成器自带探针：每吐一块之前，先看此刻已经发了几个事件。"""
    seen_writes.append(len(EMITTED))
    yield {'type': 'answer', 'payload': {'output': 'A', 'result_type': 'answer', 'stream': True}}
    seen_writes.append(len(EMITTED))
    yield {'type': 'answer', 'payload': {'output': 'B', 'result_type': 'answer', 'stream': True}}
    seen_writes.append(len(EMITTED))


stream_events(spy_chunks(), emit=lambda text: EMITTED.append(text))
expect(len(EMITTED) >= 3, '流式收尾至少要有 CHUNK+CHUNK+COMPLETE，实得 %d 件' % len(EMITTED))
expect(seen_writes[0] == 0 and seen_writes[1] >= 1,
       '缓冲式实现（整段读完再发）：第 2 块产出前已发事件数=%d，应 ≥1'
       % (seen_writes[1] if len(seen_writes) > 1 else -1))
expect(all(t.startswith('data: ') and t.endswith('\n\n') for t in EMITTED),
       '每个事件都得是独立 SSE 帧，不能拼成一整块')

# 8) 真载体 HITL 形状（实测抄录）：中断块是顶层 `__interaction__`，
#    `_interrupt_kind` 藏在 `payload.value.context`（也镜像在顶层），
#    **整轮没有 answer 块**。上一版只认 `type=interrupt`，于是浏览器里看到的是
#    "COMPLETE 但一个正文都没有" —— 把中断伪装成成功空回答（违 I-4）。
REAL_INTERACTION = {
    'type': '__interaction__', 'index': 0,
    'payload': {'id': 'call_5f192eac68a94b78b96e359a',
                'value': {'interruptId': None,
                          'message': '请确认是否向张三转账100元。',
                          'context': {'_interrupt_kind': 'ask_user'},
                          'payloadSchema': {}, 'autoConfirmKey': None,
                          'toolCallId': 'call_5f192eac68a94b78b96e359a',
                          'toolName': 'execute_transfer', 'questions': None}},
    'message': '请确认是否向张三转账100元。',
    'context': {'_interrupt_kind': 'ask_user'},
    'toolCallId': 'call_5f192eac68a94b78b96e359a',
    'toolName': 'execute_transfer',
}
# `controller_output(type=task_interaction)` 与顶层 `__interaction__` 在同一轮里**都出现**
# （实测同一条流各 1 块），只允许发一条 INTERRUPTED。
REAL_CONTROLLER_WRAPPER = {
    'type': 'controller_output', 'index': 51,
    'payload': {'type': 'task_interaction',
                'data': [{'data': {'payload': REAL_INTERACTION['payload'],
                                   'type': '__interaction__'}, 'type': 'json'}],
                'metadata': {'task_id': 'deep_agent_task_x_1',
                             'stream_kind': 'inner_agent'}},
}
real_itr = translate_stream([
    {'type': 'task_output', 'payload': {'task_id': 't1', 'description': '给张三转100元'}},
    {'type': 'llm_reasoning', 'payload': {'content': 'Need to call execute_transfer.',
                                          'result_type': 'answer', 'task_id': 't1'}},
    {'type': 'tool_output', 'payload': {'content': 'tool error: 请确认是否向张三转账100元。',
                                        'tool_name': 'execute_transfer', 'task_id': 't1'}},
    REAL_CONTROLLER_WRAPPER,
    REAL_INTERACTION,
])
expect([t for t in types_of(real_itr) if t != 'THINK'] == ['INTERRUPTED'],
       '真载体中断流必须且只能出 1 条 INTERRUPTED（THINK 除外），实得 %s' % types_of(real_itr))
expect(real_itr and real_itr[-1].get('question') == '请确认是否向张三转账100元。',
       'INTERRUPTED 的 question 必须取自 payload.value.message，实得 %r'
       % (real_itr[-1].get('question') if real_itr else None))
expect(real_itr and real_itr[-1].get('intent') == 'execute_transfer',
       'INTERRUPTED 的 intent 必须取自 payload.value.toolName')
expect(not any(e['type'] == 'COMPLETE' for e in real_itr),
       '中断轮不得补 COMPLETE')
expect(not any('tool error' in (e.get('content') or '') for e in real_itr),
       'tool_output 的 "tool error: …" 不得当正文透给前端')

# 9) 上游整轮既没正文也没中断 ⇒ ERROR（受控原因），不得 COMPLETE（I-4 缺数不伪装）
silent = translate_stream([
    {'type': 'task_output', 'payload': {'task_id': 't1'}},
    {'type': 'llm_usage', 'payload': {'result_type': 'answer',
                                      'usage_metadata': {'code': 0}, 'task_id': 't1'}},
])
expect(types_of(silent) == ['ERROR'],
       '整轮无正文无中断必须发 ERROR，不得用 COMPLETE 冒充成功，实得 %s' % types_of(silent))
expect(silent and silent[0].get('outcomeReason') == 'UNABLE_TO_ANSWER',
       '传输没失败、只是没拿到可回答内容 ⇒ outcomeReason 必须是 UNABLE_TO_ANSWER（受控枚举），实得 %r'
       % (silent[0].get('outcomeReason') if silent else None))
expect(silent and silent[0].get('outcome') == 'error' and silent[0].get('terminal') is True,
       'ERROR 必须 outcome=error + terminal=true')

# 10) 逐字流式：`llm_output.payload.content` 是答案增量（实测有），终块 `answer` 是整段全文。
#     增量已经发过就不能再发全文，否则前端正文翻倍；只有增量缺失时才用 answer 兜底。
delta = [
    {'type': 'llm_output', 'payload': {'content': '当前账户', 'result_type': 'answer'}},
    {'type': 'llm_output', 'payload': {'content': '余额 12,800.50 元', 'result_type': 'answer'}},
    {'type': 'answer', 'payload': {'output': '当前账户余额 12,800.50 元', 'result_type': 'answer'}},
]
delta_events = translate_stream(delta)
expect(types_of(delta_events)[:2] == ['CHUNK', 'CHUNK'],
       'llm_content 增量必须逐块成 CHUNK，实得 %s' % types_of(delta_events))
expect(''.join(e.get('content') or '' for e in delta_events if e['type'] == 'CHUNK')
       == '当前账户余额 12,800.50 元',
       '有增量时不得再补发 answer 全文（会把正文翻倍），实得拼接 %r'
       % ''.join(e.get('content') or '' for e in delta_events if e['type'] == 'CHUNK'))
expect(delta_events[-1]['type'] == 'COMPLETE', '增量流末尾仍要 COMPLETE')
no_delta = translate_stream([
    {'type': 'llm_output', 'payload': {'tool_calls': [{'name': 'query_balance'}]}},
    {'type': 'answer', 'payload': {'output': '余额 200 元', 'result_type': 'answer'}},
])
expect([e.get('content') for e in no_delta if e['type'] == 'CHUNK'] == ['余额 200 元'],
       '没有增量时必须用 answer 全文兜底成一条 CHUNK，实得 %s' % types_of(no_delta))

# 11) 入站报文守卫：前端没给 message（或只有空白）时**不许**带着空正文去打上游。
#     实测：空 content 会让叶子回一句 `Input must contain 'query'`，
#     而网关把它当 CHUNK 发出去 ⇒ 前端看到"成功"，其实是本层把请求发坏了。
try:
    from gateway import build_payload                     # noqa: E402
except Exception as exc:                                  # 缺能力时也要"断言失败"而不是整脚本炸
    expect(False, '网关缺少 build_payload（入站守卫还没实现）：%r' % (exc,))

    def build_payload(body, sid, agent_id=None):
        return {'agent_id': agent_id, 'conversation_id': sid,
                'messages': [{'role': 'user', 'content': body.get('message') or ''}]}


expect(build_payload({'message': '  '}, 'sid-1') is None,
       'message 为空/全空白时不得构造上游请求（应直接 ERROR），实得 %r'
       % (build_payload({'message': '  '}, 'sid-1'),))
expect(build_payload({}, 'sid-1') is None, '缺 message 字段同样不得构造上游请求')
bp = build_payload({'message': '查我的余额', 'agentId': 'balance-agent'}, 'sid-2')
expect(bp and bp['agent_id'] == 'balance-agent' and bp['conversation_id'] == 'sid-2'
       and bp['messages'][0]['content'] == '查我的余额',
       '上游请求体必须按 QueryRequest{agent_id,conversation_id,messages[]} 组装，实得 %r' % (bp,))
expect(build_payload({'message': '查我的余额'}, 'sid-3')['agent_id'] == 'intent-bank-router',
       '前端没给 agentId 时默认走入口 agent，不得把默认写死成叶子名')

if failures:
    for f in failures:
        print('FAIL  ' + f)
    print('合同测试失败 %d 条' % len(failures))
    sys.exit(1)
print('OK  QueryChunk → 前端事件契约成立（11 组断言：真载体 HITL 形状、无正文不得冒充成功、'
      '增量不翻倍、入站空正文守卫、含真流式时序）')
