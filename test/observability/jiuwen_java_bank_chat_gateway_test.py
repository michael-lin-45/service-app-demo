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

import json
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
# 12b) 上游 {type:error} 终止：真实码透传 businessResultCode，outcomeReason 受控
remote_err = translate_stream([
    {'type': 'llm_reasoning', 'payload': {'content': 'x'}},
    {'type': 'error', 'error': 'Business operation failed',
     'failure': {'code': 'REMOTE_UNAVAILABLE', 'numericCode': None, 'isRetryable': False}},
])
expect(types_of(remote_err)[-1] == 'ERROR', '12b.1 上游error必须终态ERROR')
expect(not any(e['type'] == 'COMPLETE' for e in remote_err), '12b.2 error后不得补COMPLETE')
last = remote_err[-1]
expect(last.get('businessResultCode') == 'REMOTE_UNAVAILABLE', '12b.3 真实业务码必须透传')
expect(last.get('outcomeReason') == 'UPSTREAM_ERROR', '12b.4 outcomeReason必须受控枚举')
expect(last.get('terminal') is True, '12b.5 终态标记')
expect(not any(field in last for field in ('numericCode', 'isRetryable', 'failure', 'metadata')),
       '12b.6 SSE面不得泄露descriptor其余字段（真实码只走businessResultCode）')

# 12b-full) 上游携带numericCode/isRetryable：SSE面仍只透传businessResultCode，其余字段不外泄
full_desc = translate_stream([
    {'type': 'error', 'error': 'Business operation failed',
     'failure': {'code': 'BANK_MONEY_EXECUTION_UNCERTAIN', 'numericCode': 32001, 'isRetryable': True}},
])
expect(types_of(full_desc)[-1] == 'ERROR' and not any(e['type'] == 'COMPLETE' for e in full_desc),
       '12b-full.1 全字段descriptor失败必须仍单终态ERROR')
last_full = full_desc[-1]
expect(last_full.get('businessResultCode') == 'BANK_MONEY_EXECUTION_UNCERTAIN', '12b-full.2 码透传')
expect(not any(field in last_full for field in ('numericCode', 'isRetryable', 'failure')),
       '12b-full.3 numericCode/isRetryable不得上SSE面（受控面=owned-state/A2A metadata）')

# 12c) 畸形 failure/code：降级受控 UPSTREAM_ERROR，不发明码、不外泄原文
for name, raw in [
    ('failure非dict', {'type': 'error', 'failure': 'REMOTE_UNAVAILABLE'}),
    ('code非字符串', {'type': 'error', 'failure': {'code': 123}}),
    ('code含小写/特殊字符', {'type': 'error', 'failure': {'code': 'remote<unavailable>'}}),
    ('code超长', {'type': 'error', 'failure': {'code': 'A' * 65}}),
    ('error字段非字符串', {'type': 'error', 'error': 42}),
]:
    ev = translate_stream([raw])
    last = ev[-1]
    expect(types_of(ev)[-1] == 'ERROR', '12c.%s 必须终态ERROR' % name)
    expect(last.get('businessResultCode') is None, '12c.%s 畸形码不得外泄' % name)
    expect(last.get('outcomeReason') == 'UPSTREAM_ERROR', '12c.%s 受控原因码' % name)
    expect(not any(e['type'] == 'COMPLETE' for e in ev), '12c.%s 不得补COMPLETE' % name)

# 12d) 重复终态 error：第一块后 done，后续块不再产生事件
dup = translate_stream([
    {'type': 'error', 'failure': {'code': 'REMOTE_UNAVAILABLE'}},
    {'type': 'error', 'failure': {'code': 'REMOTE_TIMEOUT'}},
    {'type': 'answer', 'payload': {'output': 'x'}},
])
expect(types_of(dup).count('ERROR') == 1, '12d.1 重复终态只发一次ERROR')
expect(not any(e['type'] == 'COMPLETE' for e in dup), '12d.2 不得补COMPLETE')

# 12e) 任意 error 文案（非字符串/空）：同样受控
for raw in [{'type': 'error'}, {'type': 'error', 'error': ''}, {'type': 'error', 'failure': {}}]:
    ev = translate_stream([raw])
    expect(types_of(ev)[-1] == 'ERROR', '12e 必须终态ERROR')
    expect(ev[-1].get('businessResultCode') is None, '12e 无码不携带')
    expect(ev[-1].get('outcomeReason') == 'UPSTREAM_ERROR', '12e 受控原因')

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

# 12) 卡片直发的唯一来源是上游给的结构化结果（`tool_output.payload.content` 是 dict 字面量，
#     实测余额那轮真给：{'handledBy': 'balance-agent', 'balance': 12800.5, 'account': '当前账户',
#     'currency': 'CNY', 'status': 'COMPLETED'}）。**不许**从正文措辞里解析卡片（那是 richParse 的活，
#     复制到本层就等于把展示文案当真值）。
try:
    from gateway import cards_from_tool_output                  # noqa: E402
except Exception as exc:                                        # 缺能力时也要"断言失败"而不是整脚本炸
    expect(False, '网关缺少 cards_from_tool_output（卡片直发还没实现）：%r' % (exc,))

    def cards_from_tool_output(content):
        return []

BALANCE_TOOL_CONTENT = ("{'handledBy': 'balance-agent', 'balance': 12800.5, "
                        "'account': '当前账户', 'currency': 'CNY', 'status': 'COMPLETED'}")
acc = cards_from_tool_output(BALANCE_TOOL_CONTENT)
expect(len(acc) == 1 and acc[0]['kind'] == 'account',
       '余额工具的结构化结果必须出一张 account 卡，实得 %r' % (acc,))
expect(acc and acc[0].get('source') == 'server',
       '网关直发的卡 source 必须是 server，否则前端解析层不让位')
blob = json.dumps(acc, ensure_ascii=False)
expect('12,800.50' in blob and 'CNY' in blob,
       '卡里必须带真值（千分位与币种），实得 %s' % blob[:200])
expect(acc and acc[0].get('actions') == [{'label': '刷新余额', 'send': '查我的余额'}],
       '余额查询卡必须带一个只读动作，实得 %r' % (acc[0].get('actions') if acc else None,))
expect(cards_from_tool_output('tool error: 请确认是否向张三转账100元。') == [],
       '"tool error: …" 是护栏话术，不得据此编出卡片')
expect(cards_from_tool_output('请帮我转账') == [], '非结构化文本不得出卡')
expect(cards_from_tool_output("{'status': 'COMPLETED'}") == [],
       '没有可展示的量（余额/金额/收款人）就不得出卡 —— 空卡比没卡更误导')

# 13) 卡片挂在终结事件上，不污染逐字增量：CHUNK 只带正文，COMPLETE 才带卡
with_tool = translate_stream([
    {'type': 'llm_output', 'payload': {'content': '当前账户余额：', 'result_type': 'answer'}},
    {'type': 'tool_output', 'payload': {'content': BALANCE_TOOL_CONTENT,
                                        'tool_name': 'query_balance'}},
    {'type': 'llm_output', 'payload': {'content': '12,800.50 元（CNY）', 'result_type': 'answer'}},
    {'type': 'answer', 'payload': {'output': '当前账户余额：12,800.50 元（CNY）'}},
])
expect(all('cards' not in e for e in with_tool if e['type'] == 'CHUNK'),
       '逐字增量不得带卡（会把同一张卡重复挂上去）')
expect(with_tool[-1]['type'] == 'COMPLETE' and with_tool[-1].get('cards'),
       '有结构化结果时卡片必须挂在 COMPLETE 上，实得 %s' % types_of(with_tool))
expect(all(c['source'] == 'server' for c in (with_tool[-1].get('cards') or [])),
       '挂在 COMPLETE 上的卡同样要 source=server')
plain = translate_stream([
    {'type': 'answer', 'payload': {'output': '好的，已为您查询'}},
])
expect(all(not e.get('cards') for e in plain), '上游没给结构时不得凭空造卡')

# 14) 中断态的选项卡只认真给的 questions：实测转账那轮 `questions` 是 null ⇒ 不出卡，
#     只出 INTERRUPTED + question；换成真有候选时必须出 option 卡且候选文字来自上游
with_options = translate_stream([
    {'type': '__interaction__', 'payload': {'id': 'c1', 'value': {
        'message': '请选择一个账户：', 'toolName': 'execute_transfer',
        'context': {'_interrupt_kind': 'ask_user'},
        'questions': ['储蓄卡(尾号6157)', '信用卡(尾号6799)']}}},
])
itr_card = with_options[-1]
expect(itr_card['type'] == 'INTERRUPTED' and itr_card.get('cards'),
       '真给候选时必须随 INTERRUPTED 下发 option 卡，实得 %s' % types_of(with_options))
opts = (itr_card.get('cards') or [{}])[0].get('options') or []
expect([o['label'] for o in opts] == ['储蓄卡(尾号6157)', '信用卡(尾号6799)'],
       '卡的选项文字必须原样取自上游 questions，不得自己改写，实得 %r' % (opts,))
expect(len(opts) == 2 and [o['index'] for o in opts] == [1, 2],
       '选项序号从 1 起（前端按序号回填后端）')
expect(not (REAL_INTERACTION and translate_stream([REAL_INTERACTION])[-1].get('cards')),
       'questions 为 null 的中断轮不得造选项卡 —— 没候选就是没候选')

# 15) 入口这条路的第三种中断形状（实测 `raw-entry-clarify-1`，直连 18200 抓的原始流）：
#     顶层 `__interaction__` 但**没有 payload**，问题在顶层 `message`，靠 `state=input_required` 认，
#     候选件在 `items[]`（每项带 message/toolCallId/toolName，这里的 toolName 是 a2a_delegate，
#     不是业务意图 ⇒ 不拿来填 intent）。上一版只认带 `payload.value` 的那两种，于是入口的澄清轮
#     被判成"没结果"发 ERROR —— 把一次真的"等用户回答"渲染成失败（同样是假象，只是方向相反）。
ENTRY_INTERACTION = {
    'type': '__interaction__', 'state': 'input_required',
    'message': '请提供收款人姓名和转账金额。',
    'items': [{'message': '请提供收款人姓名和转账金额。',
               'toolCallId': 'call_c1c45b7c0afc4459b89f599e', 'toolName': 'a2a_delegate'}],
}
ent = translate_stream([
    {'type': 'llm_reasoning', 'payload': {'content': 'need ask user', 'result_type': 'answer'}},
    ENTRY_INTERACTION,
])
expect([t for t in types_of(ent) if t != 'THINK'] == ['INTERRUPTED'],
       '入口的 input_required 中断必须映射为 INTERRUPTED（不是 ERROR），实得 %s' % types_of(ent))
expect(ent and ent[-1].get('question') == '请提供收款人姓名和转账金额。',
       '问题必须取自顶层 message，实得 %r' % (ent[-1].get('question') if ent else None))
expect(ent and ent[-1].get('terminal') is True and ent[-1].get('intent') is None,
       '中断必须 terminal=true；items 里的 toolName 是 a2a_delegate（不是业务意图），不得拿来填 intent')
expect(not ent[-1].get('cards'), 'items 只有一个回问、没有真候选 ⇒ 不得出 option 卡')
expect(types_of(translate_stream([{'type': '__interaction__', 'state': 'completed',
                                   'message': '顺手一句', 'items': []}])) != ['INTERRUPTED'],
       'state 不是 input_required 的交互块不得当中断（认不出就交给收尾判 ERROR，不猜）')

# 16) 上游 FEAT-020「多候选消歧」的 dict 形态：必须出 DISAMBIGUATION + 候选卡
# 形状逐键抄自上游 `origin/common@ae30d76b4` 的
# `common/agent-core-ext-java/agent-core-ext-intent-suite/src/main/java/com/openjiuwen/agents/intent/
# deepagent/IntentConfirmationHandler.java:225-243`（`ask()`）：
#   questions = List.of(Map.of("question", 文案, "confirmationId", id,
#                              "candidates", [{intentId, description}, …]))   ← **dict 列表**
#   另加 putExtraField("confirmationId", id)；候选回填形态上游接受
#   编号 / 完整 intentId / 中文编号（同文件的选择解析与 `MultiCandidateDisambiguationAcceptanceTest`
#   MC-C2/C3/C4），无效自然语言会**重新追问**（MC-C5）⇒ 卡上的 value 必须是 intentId，不是描述文案。
# 判据出处是用例 `EVT-05`（P0）："出 DISAMBIGUATION，candidateIntents 非空且不少于 2 项，并附 option 卡"。
# 真机那一轮现在还触发不了（本快照没有 credit/debit 两枚候选叶子、自带 mock_reranker.py 也没有
# `/set_scores` 钉分，见 79 §13-P-88）⇒ 本组是**适配层合同**，不是 EVT-05 的签收。
MC_QUESTION = '请选择要办理的业务：\n1. 借记卡换卡\n2. 信用卡换卡\n请回复编号。'
MC_CANDIDATES = [{'intentId': 'a2a:debit-agent:replace_debit_card', 'description': '借记卡换卡'},
                 {'intentId': 'a2a:credit-agent:replace_credit_card', 'description': '信用卡换卡'}]
MC_CHUNK = {'type': '__interaction__',
            'payload': {'value': {
                'message': MC_QUESTION,
                'toolName': 'intent_confirmation',
                'context': {'_interrupt_kind': 'ask_user', 'confirmationId': 'cf-0001'},
                'confirmationId': 'cf-0001',
                'questions': [{'question': MC_QUESTION,
                               'confirmationId': 'cf-0001',
                               'candidates': MC_CANDIDATES}]}}}
mc = translate_stream([MC_CHUNK])
expect(types_of(mc) == ['DISAMBIGUATION'],
       '上游 FEAT-020 的 dict 形态候选必须翻成 DISAMBIGUATION，实得 %s' % types_of(mc))
expect(mc and mc[-1].get('terminal') is True, '消歧轮必须 terminal=true（等用户回答）')
expect(mc and mc[-1].get('question') == MC_QUESTION,
       '问题文案要原样取自上游 message，实得 %r' % (mc[-1].get('question') if mc else None))
cands = (mc[-1].get('candidateIntents') or []) if mc else []
expect(len(cands) >= 2, 'candidateIntents 不少于 2 项（EVT-05 判据），实得 %s' % cands)
expect(set(cands) == {c['intentId'] for c in MC_CANDIDATES},
       'candidateIntents 必须是**上游给的 intentId**（回填要用它），实得 %s' % cands)
mc_cards = (mc[-1].get('cards') or []) if mc else []
expect(len(mc_cards) == 1 and mc_cards[0].get('kind') == 'option',
       '必须附一张 option 卡，实得 %s' % mc_cards)
opts = (mc_cards[0].get('options') or []) if mc_cards else []
expect([o.get('value') for o in opts] == [c['intentId'] for c in MC_CANDIDATES],
       '卡上每一项的 value 必须是 intentId（描述文案点回去会被 MC-C5 判无效再追问），实得 %s'
       % [o.get('value') for o in opts])
expect([o.get('label') for o in opts] == [c['description'] for c in MC_CANDIDATES],
       '卡上展示的 label 用上游 description，实得 %s' % [o.get('label') for o in opts])
expect([o.get('index') for o in opts] == [1, 2],
       '序号必须与上游文案里的 1./2. 对齐（回填编号也认），实得 %s' % [o.get('index') for o in opts])
expect(all(c.get('source') == 'server' for c in mc_cards),
       '消歧卡 source 必须是 server，实得 %s' % [c.get('source') for c in mc_cards])

# 16b) 反向：candidates 只有一项 ⇒ 不是消歧，不得发 DISAMBIGUATION、不得造候选卡
one = json.loads(json.dumps(MC_CHUNK))
one['payload']['value']['questions'][0]['candidates'] = [MC_CANDIDATES[0]]
types_one = types_of(translate_stream([one]))
expect('DISAMBIGUATION' not in types_one,
       '单候选不构成消歧（上游 ask() 自己就要求 candidates 不少于 2），实得 %s' % types_one)

# 16c) 反向：candidates 空/缺 ⇒ 一律不出候选卡（不许把 message 文案里的编号列表当结构用）
for bad in ([], None):
    z = json.loads(json.dumps(MC_CHUNK))
    q0 = z['payload']['value']['questions'][0]
    if bad is None:
        q0.pop('candidates')
    else:
        q0['candidates'] = bad
    ev_bad = translate_stream([z])
    expect(all(not e.get('cards') for e in ev_bad),
           'candidates 缺失或为空时不得出卡（那是从展示文案反推结构），实得 %s'
           % [e.get('cards') for e in ev_bad if e.get('cards')])

# 16d) 兼容：字符串形态的 questions（我方既有口径）仍按老规则出卡，别被新分支抢走
mc_str = translate_stream([{'type': '__interaction__', 'payload': {'value': {
    'message': MC_QUESTION, 'toolName': 'intent_confirmation',
    'context': {'_interrupt_kind': 'ask_user'},
    'questions': ['借记卡换卡', '信用卡换卡']}}}])
expect(bool(mc_str[-1].get('cards')) and len(mc_str[-1]['cards'][0].get('options') or []) == 2,
       '字符串形态 questions 必须仍出 2 项 option 卡，实得 %s' % mc_str[-1].get('cards'))
expect(types_of(mc_str) == ['INTERRUPTED'],
       '字符串形态不是上游消歧结构，保持 INTERRUPTED 不改判，实得 %s' % types_of(mc_str))


# 17) Structured upstream result_type=error is a failure even with nonempty output or prior deltas.
for prefix in ([], [{'type': 'llm_output', 'payload': {'content': 'partial'}}]):
    typed_error = translate_stream(prefix + [
        {'type': 'answer', 'payload': {'result_type': 'error', 'output': 'private diagnostic text'}},
        {'type': 'answer', 'payload': {'result_type': 'answer', 'output': 'late duplicate'}},
    ], cards_fn=_cards)
    typed_terminals = [e for e in typed_error if e.get('terminal')]
    expect(types_of(typed_terminals) == ['ERROR'], '结构化error只能有一个ERROR终态，不得COMPLETE')
    expect(typed_terminals and typed_terminals[0].get('outcomeReason') == 'UPSTREAM_ERROR',
           '结构化error使用受控原因，不从output文案推断')
    expect(not any(e.get('cards') for e in typed_terminals), '失败终态不得携带成功业务卡')
    expect(all('private diagnostic text' not in json.dumps(e) and 'late duplicate' not in json.dumps(e)
               for e in typed_error), '不向前端泄漏上游错误正文或终结后的重复消息')
text_only_error = translate_stream([{'type': 'answer', 'payload': {
    'result_type': 'answer', 'output': 'Model stream failed after retries, no terminal result'}}])
expect(types_of(text_only_error) == ['CHUNK', 'COMPLETE'], '正常result_type不可被同样错误措辞反向改判')


# 18) 同一轮同一张卡被上游重复投递（实测：一次消息里 query_balance 被执行 48 次，
#     每次一个不同的 tool_call_id、各自一个不同的绑定）⇒ 前端只能看到 1 张卡。
#     绑定是观测凭证，不是卡片内容：它不同不代表卡不同。
def _bound_tool_output(token, content=BALANCE_TOOL_CONTENT):
    payload = {'content': content, 'tool_name': 'query_balance', 'interaction': token}
    return {'type': 'tool_output', 'payload': payload}


dupes = [_bound_tool_output('OBS_INTERACTION_BINDING_V1.bulk%d.sig%d' % (i, i)) for i in range(48)]
many = translate_stream([{'type': 'llm_output', 'payload': {'content': '当前账户余额：', 'result_type': 'answer'}}]
                        + dupes)
many_cards = (many[-1].get('cards') or []) if many else []
expect(len(many_cards) == 1,
       '同一张卡被投递 48 次只能出 1 张（否则页面并排 48 张、平台收 48 条曝光），实得 %d'
       % len(many_cards))
expect(many_cards and many_cards[0].get('interaction') == 'OBS_INTERACTION_BINDING_V1.bulk0.sig0',
       '留下的是第一张卡自己的绑定，不得改写成后续某次的 token')

two_kinds = translate_stream([
    {'type': 'llm_output', 'payload': {'content': '已办理：', 'result_type': 'answer'}},
    _bound_tool_output('OBS_INTERACTION_BINDING_V1.a.sig'),
    _bound_tool_output('OBS_INTERACTION_BINDING_V1.b.sig',
                       "{'amount': 100, 'recipient': '张三', 'currency': 'CNY', 'status': 'COMPLETED'}"),
])
two_cards = (two_kinds[-1].get('cards') or []) if two_kinds else []
expect(len(two_cards) == 2,
       '内容不同的两张卡（账户+交易结果）必须都保留，不得被去重压成一张，实得 %d' % len(two_cards))
account_card = next((card for card in two_cards if card.get('kind') == 'account'), None)
transfer_card = next((card for card in two_cards if card.get('kind') == 'spec'), None)
expect(account_card and account_card.get('actions') == [{'label': '刷新余额', 'send': '查我的余额'}],
       '同轮里的余额卡仍要有只读动作')
expect(transfer_card and 'actions' not in transfer_card,
       '交易结果卡不得塞入刷新余额，实得 %r' % (transfer_card,))

if failures:
    for f in failures:
        print('FAIL  ' + f)
    print('合同测试失败 %d 条' % len(failures))
    sys.exit(1)
print('OK  QueryChunk → 前端事件契约成立（18 组断言：结构化错误不能伪装成功、入口与叶子三种中断形状、上游 FEAT-020 消歧结构、无正文不得冒充成功、'
      '增量不翻倍、入站空正文守卫、卡片只从上游结构量出且只挂终结事件、同一张卡被重复投递只出一次、含真流式时序）')
