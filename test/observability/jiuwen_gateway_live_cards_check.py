#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""真载体在线那层的可复跑判据：读网关的 SSE 出口，断言"卡片到了前端"而不是"翻译对了"。

为什么要有它（`AGENTS.md §1` + 主人的"E2E 标准"）：离线三层（合成 dict 合同 15 组、
真录制回放 6 组、HTTP 腿 5 组）证的都是网关自己，**证不了在线那一轮**。本件把在线那一轮的
判据固化成一条命令，两种模式：

* `--gateway-url`：真打网关（要载体与网关在跑；`gateway_url` 指向哪条路径由你决定）；
* `--from-file`：读**已落盘的原始 SSE**（当次产物 `tmp/test/jiuwen-bank-run/live-gateway-sse.txt`），
  用来在载体停掉之后复核"当时到底发到了什么"。两种模式跑的是同一套断言，不另写一套。

八条断言（与《阶段② 实跑记录-1016》§4.1 同一条口径）：
⓪ 每一帧都是合法 JSON（入口转发件是嵌套 JSON，最容易在这里断帧）；
① 只有一个终结态且是 `COMPLETE`（不得同时出 `INTERRUPTED`）；② 正文里的余额是真取的；
③ 正文不重复（默认按"余额"只出现一次算，可用 `--keyword` 换）；
④ 终结态带 `kind=account` 且 `source=server` 的卡；⑤ 卡上的量等于上游结构量的千分位形态；
⑥ 逐字增量帧不得带卡（同一张卡重复出现会让前端渲染两遍）；⑦ 以 `[DONE]` 收尾。

跑法：

    python -X utf8 test/observability/jiuwen_gateway_live_cards_check.py `
        --gateway-url http://127.0.0.1:18310/api/bank/chat --session live-cards-1016
    python -X utf8 test/observability/jiuwen_gateway_live_cards_check.py `
        --from-file tmp/test/jiuwen-bank-run/live-gateway-sse.txt

退出码 0 = 七条全过；1 = 有不过（打印每条实测值，不打整段正文）。
"""

from __future__ import annotations

import argparse
import contextlib
import io
import json
import re
import sys
import time
import urllib.request

SAFE_DOC_MAX = 220


def _as_float(token):
    """把 `12,800.50` / `12800.5` 这类呈现都折成同一个数值；不是数就给 None。

    为什么必须按**数值**比：上游话术实测是 `12800.5`（一位小数），而卡上的量按千分位两位小数
    写成 `12,800.50`。第一版我拿字符串去等，直接把一条真过的轮子判成红 —— 比的是写法不是量。
    """
    try:
        return float(str(token).replace(',', '').strip())
    except ValueError:
        return None


def read_sse(lines_iter):
    """把 SSE 行流拆成 `(事件列表, 最后是否 [DONE], 首帧相对秒, 墙钟秒)`。"""
    events, last_marker, first_off, start = [], None, None, time.monotonic()
    for line in lines_iter:
        line = line.rstrip('\r\n')
        if not line.startswith('data:'):
            continue
        data = line[5:].strip()
        if not data:
            continue
        if data == '[DONE]':
            last_marker = '[DONE]'
            continue
        try:
            events.append(json.loads(data))
        except ValueError:
            events.append({'_unparsed': data[:120]})
        if first_off is None:
            first_off = time.monotonic() - start
    return events, last_marker, first_off, time.monotonic() - start


@contextlib.contextmanager
def open_live(url, session, message, user, timeout):
    """打开网关出口的 SSE 响应；**必须在 with 块里读完**。

    这里踩过一次自己的坑（10-16 15:39 实跑暴露）：上一版把响应交给一个生成器就 return，
    `with` 块一结束响应已关闭，调用方拿到的是**空流**（0 条事件）——
    而 curl 同一条 URL 明明拿到 2 帧 ⇒ 判据把"我的读法坏了"写成"网关没发东西"。
    读侧必须在连接还开着的时候做完。
    """
    full = '%s?sessionId=%s' % (url, session)
    body = json.dumps({'message': message, 'userId': user}).encode('utf-8')
    req = urllib.request.Request(full, data=body, method='POST',
                                 headers={'Content-Type': 'application/json',
                                          'Accept': 'text/event-stream'})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        yield resp


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument('--gateway-url', default='',
                    help='网关出口，形如 http://127.0.0.1:18310/api/bank/chat')
    ap.add_argument('--from-file', default='',
                    help='已落盘的原始 SSE（载体停掉后复核用），与 --gateway-url 二选一')
    ap.add_argument('--session', default='live-cards-check')
    ap.add_argument('--message', default='查我的余额')
    ap.add_argument('--user', default='e2e-live')
    ap.add_argument('--timeout', type=int, default=300)
    ap.add_argument('--expect-total', default='12,800.50',
                    help='卡上应出现的余额呈现（取自上游结构量的千分位形态）')
    ap.add_argument('--keyword', default='余额', help='正文去重用的关键词')
    a = ap.parse_args()

    if bool(a.gateway_url) == bool(a.from_file):
        print('用法：--gateway-url 与 --from-file 必须且只能给一个', file=sys.stderr)
        return 2

    if a.from_file:
        lines = io.open(a.from_file, encoding='utf-8').read().split('\n')
        ctype, (events, last, first_at, wall) = 'text/event-stream（离线复核）', read_sse(lines)
    else:
        with open_live(a.gateway_url, a.session, a.message, a.user, a.timeout) as resp:
            ctype = resp.headers.get('Content-Type', '')
            # 必须在 with 块内读完：响应一出块就关闭，之后迭代得到的是空流
            events, last, first_at, wall = read_sse(
                raw.decode('utf-8', 'replace') for raw in resp)

    kinds = [e.get('type') for e in events]
    chunk_text = ''.join(e.get('content') or '' for e in events if e.get('type') == 'CHUNK')
    cards = [c for e in events for c in (e.get('cards') or [])]
    account = next((c for c in cards if c.get('kind') == 'account'), None)
    hits = re.findall(re.escape(a.keyword), chunk_text)
    unparsed = [e for e in events if '_unparsed' in e]

    print('来源        : %s' % (a.from_file or (a.gateway_url + '?sessionId=' + a.session)))
    print('出口类型    : %s' % ctype)
    print('事件序列    : %s（共 %d 条%s）'
          % (''.join((k[0] if k else '?') for k in kinds), len(events),
             '，时序不适用：离线复核是一次读完' if a.from_file
             else '，墙钟 %.1fs、首帧 %.2fs' % (wall, first_at if first_at is not None else -1)))
    print('终结态      : %s / [DONE]=%s / 不可解析帧 %d 条'
          % (kinds[-1] if kinds else None, last, len(unparsed)))
    print('正文        : %s（%d 字符，%r 出现 %d 次）'
          % (chunk_text.replace('\n', ' ')[:SAFE_DOC_MAX], len(chunk_text), a.keyword, len(hits)))
    print('cards       : %s' % json.dumps(cards, ensure_ascii=False)[:SAFE_DOC_MAX])

    failed = []

    def check(name, cond, detail):
        print('%s  %s ｜ %s' % ('PASS' if cond else 'FAIL', name, detail))
        if not cond:
            failed.append(name)

    check('帧帧可解析', not unparsed, '不可解析 %d 条' % len(unparsed))
    check('只有一个终结态且是 COMPLETE',
          kinds.count('COMPLETE') == 1 and kinds[-1] == 'COMPLETE' and kinds.count('INTERRUPTED') == 0,
          'COMPLETE %d / INTERRUPTED %d / 末位 %s'
          % (kinds.count('COMPLETE'), kinds.count('INTERRUPTED'), kinds[-1] if kinds else None))
    check('正文里余额是真取的',
          any(_as_float(m) == _as_float(a.expect_total)
              for m in re.findall(r'[\d,]+\.?\d*', chunk_text)),
          '期望正文出现数值 %r（上游话术是 %r 这种位数写法，所以按**数值**比，不按字符串比）'
          % (a.expect_total, '12800.5'))
    check('正文不重复（关键词只出现一次）', len(hits) == 1, '出现 %d 次' % len(hits))
    check('终结态带 server 的 account 卡',
          bool(account) and account.get('source') == 'server',
          'cards %d 张，source=%r' % (len(cards), (account or {}).get('source')))
    check('卡上的量取自结构量',
          bool(account) and (account.get('account') or {}).get('total') == a.expect_total,
          'total=%r 期望 %r' % ((account or {}).get('account', {}).get('total'), a.expect_total))
    check('逐字增量帧不带卡',
          all('cards' not in e for e in events if e.get('type') == 'CHUNK'), '')
    check('以 [DONE] 收尾', last == '[DONE]', 'last=%r' % last)

    print('总判定      : %s' % ('在线判据全过' if not failed else '未过：%s' % '、'.join(failed)))
    return 0 if not failed else 1


if __name__ == '__main__':
    sys.exit(main())
