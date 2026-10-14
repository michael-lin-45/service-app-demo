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

if failures:
    for f in failures:
        print('FAIL  ' + f)
    print('合同测试失败 %d 条' % len(failures))
    sys.exit(1)
print('OK  QueryChunk → 前端事件契约成立（7 组断言，含真流式时序）')
