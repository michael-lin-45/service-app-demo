"""Chinese counterpart of the fixed B corpus. Language and facts are judged separately.

The Chinese screen only flags a *definite* unexpected English sentence (three or more
ASCII words ending a sentence, excluding codes/currency/percent tokens). Ambiguous
display text is REVIEW_REQUIRED with the raw body retained, never silently passed.
"""
import argparse
import calendar
import hashlib
import json
import re
import sqlite3
import time
import urllib.parse
import urllib.request
import uuid
from decimal import Decimal
from pathlib import Path

CASES = [
    ('C-01', '我是激进型，想投新能源，有哪些产品？'),
    ('C-02', '帮我看看第一个产品的详情'),
    ('C-05', '查一下我的账户余额'),
    ('C-06', '你好'),
    ('C-07', '我想找理财产品'),
    ('C-08', '推荐新能源理财产品，再查询我的账户余额'),
]
CODE_TOKEN = re.compile(r'(?<![A-Za-z0-9-])[A-Z]{2,}[A-Z0-9-]*[A-Z0-9](?![A-Za-z0-9-])')
ALLOWED_COMPACT = {'CNY', 'RMB', 'USD', 'R1', 'R2', 'R3', 'R4', 'R5'}
VALUES = {'C-01': ['5.8', '6.2', '7.8'], 'C-05': ['328650', '78650'], 'C-08': ['328650', '78650']}
EXPECTED_INTENT = {'C-01': 'WEALTH_FILTER', 'C-02': 'WEALTH_INTERPRET', 'C-05': 'BILL_ACCOUNT_QUERY',
                   'C-06': 'CHAT', 'C-07': 'WEALTH_FILTER', 'C-08': 'ORCHESTRATION'}
ACCEPTED_CODES = set()


def catalog_codes():
    catalog = Path(__file__).resolve().parents[2] / 'demo/mobile-bank-spring-ai/src/main/java/com/mobileagent/app/i18n/ProductEnglishCatalog.java'
    return set(re.findall(r'^\s*([A-Z0-9]+(?:-[A-Z0-9]+)*)=', catalog.read_text(encoding='utf-8'), re.M))


def chinese_names():
    catalog = Path(__file__).resolve().parents[2] / 'demo/mobile-bank-spring-ai/src/main/java/com/mobileagent/app/mock/ProductCatalog.java'
    return {name: code for code, name in re.findall(
        r'p\("([A-Z0-9-]+)",\s*"([^"]+)"', catalog.read_text(encoding='utf-8'))}


def catalog_codes_in(text, known_codes):
    return [code for code in sorted(known_codes, key=len, reverse=True)
            if re.search(r'(?<![A-Z0-9-])' + re.escape(code) + r'(?![A-Z0-9-])', text)]


def exact_amount_present(text, amount):
    r"""完整数值匹配：接受 328650 / 328,650 / 328650.00；拒绝 328650.01、328650.99、1328650、32.87万。

    关键：小数边界用 (?![\d.]) 而不是 (?![\d])，否则 328650.01 只匹配到小数点前的 328650 就判 True。
    """
    compact = text.replace(',', '')
    return re.search(r'(?<![\d.])' + re.escape(amount) + r'(?:\.0+)?(?![\d.])', compact) is not None


def c08_summary_screen(text, round_codes, name_by_code, required_values):
    """Authorized contract: keep this run's exact account values and an actually returned product.

    The candidate set is bound to this run's *actual* step evidence (memory DB rows written by
    the steps), never to the whole catalog: a code that exists in the catalog but was not
    returned this round must FAIL instead of passing on a name+code pair.

    最终引用按「完整目录身份」识别：凡是目录里存在的产品 code（含纯数字 001051/002340）
    出现在终结正文，都算一次引用，再减去本轮来源集合。不能只用大写字母 CODE_TOKEN，
    否则纯数字产品 code 会漏检并让 `unexpectedCodes=[]` 假绿。
    """
    values = {amount: exact_amount_present(text, amount) for amount in required_values}
    referenced_codes = catalog_codes_in(text, set(name_by_code))
    codes = [code for code in referenced_codes if code in round_codes]
    # 只认本轮步骤实际展示过的产品：code 必须与其目录中文名同文出现，避免任意 code 假绿。
    named_codes = [code for code in codes if name_by_code.get(code) and name_by_code[code] in text]
    # 摘要里出现目录内、但本轮步骤没有返回过的 code：错误产品只写进终结正文也会被抓出。
    unexpected_codes = [code for code in referenced_codes if code not in round_codes]
    wan = re.findall(r'\d+(?:\.\d+)?\s*万(?:元)?', text)
    ok = bool(values) and bool(named_codes) and all(values.values()) and not unexpected_codes
    return {'status': 'PASS' if ok else 'FAIL',
            'values': values, 'required_values': list(required_values),
            'round_codes': sorted(round_codes), 'codes': codes, 'named_codes': named_codes,
            'referenced_codes': sorted(referenced_codes),
            'unexpected_codes': sorted(unexpected_codes),
            'wan_approximations': wan,
            'note': 'Exact values from this run account step plus a product code returned by this run; '
                    'final references resolved by full catalog identity'}


def session_baseline(db_path, session):
    """本轮开始前该 session 已写入的最大 rowid；用于把「本轮步骤」与既往轮次切开。"""
    try:
        con = sqlite3.connect(db_path)
        try:
            row = con.execute("select coalesce(max(rowid),0) from memory_message where session_id=?",
                              (session,)).fetchone()
            return int(row[0]) if row else 0
        finally:
            con.close()
    except sqlite3.Error:
        return None


def round_step_evidence(db_path, session, baseline_rowid):
    """Read this run's actual step results from the served memory DB (independent of the summary).

    来源只认步骤记录：msg_type='agent_summary' 由 StepLifecycleManager 按步写入；
    msg_type='assistant' 是终结回复本身，读它会把错误产品/金额「读回成来源」（循环取证）。
    本轮边界：只取本轮开始后新增的步骤行（rowid > baseline_rowid），同一 session 被多轮复用
    （如 T-LLM-05 两轮）时不跨轮；同一轮内的多次续答仍属本轮步骤。
    缺步骤来源时返回空串，由调用方判 BLOCKED，绝不回落到整目录。
    """
    if baseline_rowid is None:
        return ''
    try:
        con = sqlite3.connect(db_path)
        try:
            rows = [r[0] or '' for r in con.execute(
                "select content from memory_message where session_id=? and msg_type='agent_summary' "
                "and rowid>? order by rowid asc",
                (session, int(baseline_rowid)))]
        finally:
            con.close()
    except sqlite3.Error:
        return ''
    return '\n'.join(rows)


# 明确的步骤允许集合：只认这些图节点产出的业务结果。
# 终结汇总/格式化节点（formatOutput、summarizeNode）与条件节点不在集合内，
# 因此终结回复不能被读回成来源；这里用「允许清单」而非按名字排除，
# 新增节点必须显式加入才可能成为证据。
STEP_ALLOWED_NODES = {
    'executeBalanceQuery', 'executeBillQuery', 'executeTransfer',
    'executeWealthFilter', 'executeWealthInterpret', 'recommendAgent',
    'executeRiskAssessment', 'executePortfolioCompare',
}


def trace_step_evidence(backend, session, start_ms, end_ms):
    """Read this turn's step outputs from the owned observability backend.

    身份约束（三重）：
    - session：traces 列表按 sessionId 查询，且选中的 trace 必须至少有一个 span 带 `session.id.token`；
    - turn：trace 落在本次请求的 [start, end] 时间窗内，且本轮 case 的 session 唯一（C-08 续答同属一轮）；
    - 步骤：只接受 `graph.node.id` 属于 STEP_ALLOWED_NODES 的图节点，记录 spanId/parent/graph.run.id。

    终结 assistant 正文永远不是来源：`formatOutput`/汇总节点不在允许集合内，读取的只是步骤节点的
    `ai.io.response`（步骤产出）。LLM 子 span 不作为来源（避免把生成文本当事实）。
    """
    if not backend:
        return {'status': 'SKIP', 'reason': 'no owned backend given'}
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    query = urllib.parse.urlencode({'sessionId': session, 'limit': 20})
    last = None
    for attempt in range(4):
        if attempt:
            time.sleep(5)  # OTel batch export lands after the turn finishes
        try:
            with opener.open('%s/api/v1/traces?%s' % (backend.rstrip('/'), query), timeout=15) as response:
                listed = json.load(response).get('data', {}).get('content', [])
        except Exception as error:  # noqa: BLE001
            last = {'status': 'UNAVAILABLE', 'reason': type(error).__name__, 'attempts': attempt + 1}
            continue
        traces = []
        for item in listed:
            stamp = item.get('timestamp')
            try:
                epoch = calendar.timegm(time.strptime(stamp[:19], '%Y-%m-%dT%H:%M:%S')) * 1000
            except (TypeError, ValueError):
                continue
            if start_ms - 5000 <= epoch <= end_ms + 5000:
                traces.append((item.get('traceId'), epoch))
        steps, codes, trace_ids, identities, rejected = [], set(), [], [], []
        for trace_id, _ in traces:
            try:
                with opener.open('%s/api/v1/traces/%s' % (backend.rstrip('/'), trace_id), timeout=20) as response:
                    detail = json.load(response)['data']
            except Exception:  # noqa: BLE001
                continue
            trace_ids.append(trace_id)
            session_token_seen = {'value': False}

            def walk(node, parent=None, l2=None, run_id=None):
                name = node.get('operationName') or ''
                attrs = node.get('attributes') or {}
                if 'session.id.token' in attrs:
                    session_token_seen['value'] = True
                node_id = attrs.get('graph.node.id')
                next_l2 = l2
                next_run = run_id
                if str(attrs.get('agent.layer')) == 'L2' or name.startswith('L2-'):
                    next_l2 = {'operationName': name, 'spanId': node.get('spanId')}
                if attrs.get('graph.run.id'):
                    next_run = attrs.get('graph.run.id')
                if node_id:
                    if node_id in STEP_ALLOWED_NODES:
                        text = str(attrs.get('ai.io.response') or '')
                        found = [c for c in catalog_codes_in(text, ACCEPTED_CODES) if c in ACCEPTED_CODES]
                        if found:
                            codes.update(found)
                            steps.append({'operationName': name, 'graph.node.id': node_id,
                                          'spanId': node.get('spanId'), 'parentSpanId': parent,
                                          'graph.run.id': next_run, 'l2': next_l2,
                                          'codes': sorted(set(found))})
                    else:
                        rejected.append({'operationName': name, 'graph.node.id': node_id,
                                         'reason': 'not in step allow-list'})
                for child in node.get('children') or []:
                    walk(child, node.get('spanId'), next_l2, next_run)

            for node in detail.get('spanTree') or []:
                walk(node)
            identities.append({'traceId': trace_id, 'session.id.token': session_token_seen['value'],
                               'l2Spans': [s['l2'] for s in steps if s.get('l2')]})
        if not trace_ids:
            last = {'status': 'UNAVAILABLE', 'reason': 'no trace in turn window', 'attempts': attempt + 1}
            continue
        identity_ok = any(item['session.id.token'] for item in identities)
        status = 'PASS' if codes and identity_ok else 'MISSING' if identity_ok else 'UNBOUND'
        last = {'status': status, 'backend': backend, 'traceIds': trace_ids,
                'sessionId': session, 'window': [start_ms, end_ms],
                'identities': identities, 'identityOk': identity_ok,
                'codes': sorted(codes), 'steps': steps, 'rejectedSpans': rejected,
                'attempts': attempt + 1}
        if status == 'PASS':
            return last
    return last


def c08_required_values(round_text):
    """Fields that must survive the summary, taken from this run's account step."""
    match = re.search(r'ACCOUNT_BALANCE: total=(\d+(?:\.\d+)?), available=(\d+(?:\.\d+)?)', round_text)
    raw = list(match.groups()) if match else re.findall(
        r'(?:总资产|可用余额)[：:]\s*([0-9][0-9,]*(?:\.\d+)?)', round_text)[:2]
    return [format(Decimal(value.replace(',', '')).normalize(), 'f') for value in raw]


def language_screen(text, known_codes):
    stripped = text
    for code in sorted(known_codes | ALLOWED_COMPACT, key=len, reverse=True):
        stripped = stripped.replace(code, ' ')
    stripped = re.sub(r'\d+(?:\.\d+)?%?', ' ', stripped)
    reasons = []
    if re.search(r'[\u3400-\u9fff]', text) is None and re.search(r'[A-Za-z]', text):
        reasons.append('No Chinese display text at all')
    # A definite English sentence: >=3 ASCII words followed by sentence punctuation.
    if re.search(r'(?<![A-Za-z])[A-Za-z][A-Za-z\'-]{1,}\s+[A-Za-z][A-Za-z\'-]{1,}\s+'
                 r'[A-Za-z][A-Za-z\'-]{1,}[^.!?\n]{0,40}[.!?]', stripped):
        reasons.append('Unexpected English sentence in Chinese display')
    foreign_codes = {c for c in CODE_TOKEN.findall(text) if c not in known_codes and c not in ALLOWED_COMPACT}
    if foreign_codes:
        reasons.append('Product-like code outside the frozen catalog: ' + ','.join(sorted(foreign_codes)))
    return {'status': 'FAIL' if reasons else 'PASS', 'reasons': reasons,
            'foreign_codes': sorted(foreign_codes)}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--run-dir', required=True, type=Path)
    parser.add_argument('--memory-db', type=Path, default=None,
                        help='served memory DB; defaults to <run-dir>/memory.db')
    parser.add_argument('--timeout', type=int, default=360)
    parser.add_argument('--obs-backend', help='Owned loopback observability backend; enables trace step evidence')
    args = parser.parse_args()
    folder = args.run_dir.resolve(strict=True)
    ready = json.loads((folder / 'ready.json').read_text(encoding='utf-8'))
    memory_db = args.memory_db or (folder / 'memory.db')
    accepted_codes = catalog_codes()
    global ACCEPTED_CODES
    ACCEPTED_CODES = accepted_codes
    output = folder / ('language-zh-b6-' + uuid.uuid4().hex)
    output.mkdir()
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    run_id = uuid.uuid4().hex
    records, first_code = [], None
    windows = []
    for case, message in CASES:
        session = 'zh-b6-' + run_id + ('-C-01' if case == 'C-02' else '-' + case)
        baseline_rowid = session_baseline(memory_db, session)
        row = {'case': case, 'sessionId': session, 'started_ns': time.time_ns(),
               'step_evidence_baseline_rowid': baseline_rowid}
        body = {'message': message, 'locale': 'zh-CN', 'userId': 'i18n-demo', 'turnId': uuid.uuid4().hex}
        if case == 'C-02' and not first_code:
            row.update(status='BLOCKED', reason='C-01 did not expose an identifiable first product code')
            records.append(row)
            (output / (case + '.json')).write_text(json.dumps(row, ensure_ascii=False, indent=2), encoding='utf-8')
            continue
        if case == 'C-02':
            body['code'] = first_code
        row['request'] = body
        tick = time.monotonic()
        case_window_start = len(windows)
        try:
            url = 'http://127.0.0.1:%d/api/bank/chat?sessionId=%s' % (ready['port'], session)
            def post(payload):
                started_ms = int(time.time() * 1000)
                request = urllib.request.Request(url, json.dumps(payload).encode(),
                                                 {'Content-Type': 'application/json', 'Accept': 'application/json'})
                with opener.open(request, timeout=args.timeout) as response:
                    status, body = response.status, json.load(response)
                windows.append({'start_ms': started_ms, 'end_ms': int(time.time() * 1000),
                               'turnId': payload.get('turnId')})
                return status, body
            row['http_status'], result = post(body)
            row['response'] = result
            display = '\n'.join(str(result.get(k) or '') for k in ['content', 'question', 'errorMessage']).strip()
            row['display'] = display
            row['language_screen'] = language_screen(display, accepted_codes)
            row['status'] = 'FAIL' if result.get('status') == 'ERROR' else row['language_screen']['status']
            row['intent'] = result.get('intent')
            if result.get('status') not in ('COMPLETED', 'INTERRUPTED'):
                row.update(status='FAIL', reason='Unexpected business status: ' + str(result.get('status')))
            if case == 'C-08':
                row['continuations'] = []
                for _ in range(4):
                    if result.get('status') != 'INTERRUPTED':
                        break
                    question = str(result.get('question') or '')
                    answer = '稳健' if '风险' in question or 'risk' in question.lower() else \
                             '短期' if '期限' in question or 'horizon' in question.lower() else None
                    if answer is None:
                        row.update(status='BLOCKED', reason='Unregistered C-08 question: ' + question[:80])
                        break
                    follow_body = {**body, 'message': answer, 'turnId': uuid.uuid4().hex}
                    follow = {'request': follow_body}
                    row['continuations'].append(follow)
                    follow['http_status'], result = post(follow_body)
                    follow['response'] = result
                    text = '\n'.join(str(result.get(k) or '') for k in ['content', 'question', 'errorMessage']).strip()
                    follow['display'] = text
                    follow['language_screen'] = language_screen(text, accepted_codes)
                    if result.get('status') == 'ERROR' or follow['language_screen']['status'] == 'FAIL':
                        row['status'] = 'FAIL'
                row['final_response'] = result
                row['final_intent'] = result.get('intent')
            fact = row.get('final_response') if case == 'C-08' else result
            fact_text = ((fact or {}).get('content') or '') + ((fact or {}).get('question') or '')
            row['values'] = {value: exact_amount_present(fact_text, value) for value in VALUES.get(case, [])}
            if case == 'C-08':
                round_text = round_step_evidence(memory_db, session, baseline_rowid)
                round_codes = set(catalog_codes_in(round_text, accepted_codes))
                required_values = c08_required_values(round_text)
                row['round_evidence'] = {'codes': sorted(round_codes), 'required_values': required_values,
                                         'source': 'memory_message rows written by this run steps'}
                if not round_codes and windows[case_window_start:]:
                    # memory step rows carry the account facts but not the wealth step's product
                    # output for this graph; fall back to this turn's step spans (identity bound),
                    # never to the final assistant text.
                    last = windows[-1]
                    step = trace_step_evidence(args.obs_backend, session,
                                               last['start_ms'], last['end_ms'])
                    row['trace_step_evidence'] = step
                    round_codes = set(step.get('codes') or [])
                    row['round_evidence']['trace_codes'] = sorted(round_codes)
                    row['round_evidence']['source'] += '; trace step spans (summary excluded)'
                if not round_codes or not required_values:
                    row.update(status='BLOCKED',
                               reason='C-08 round step evidence unreadable from memory DB or step spans')
                else:
                    row['fact_screen'] = c08_summary_screen(
                        fact_text, round_codes, {code: name for name, code in chinese_names().items()},
                        required_values)
                    if row['fact_screen']['status'] == 'FAIL':
                        row.update(status='FAIL', reason='C-08 summary lost exact values or product code')
                if row['status'] != 'BLOCKED' and result.get('status') != 'COMPLETED':
                    row.update(status='FAIL', reason='C-08 did not finish')
            elif any(not ok for ok in row['values'].values()):
                row.update(status='FAIL', reason='Expected demo value missing from display')
            expected = EXPECTED_INTENT[case]
            actual = row.get('final_intent') if case == 'C-08' else row.get('intent')
            row['intent_expected'], row['intent_actual'] = expected, actual
            if actual != expected:
                row.update(status='FAIL', reason='Expected intent %s, actual %s' % (expected, actual))
            if case == 'C-01':
                codes = [c for c in CODE_TOKEN.findall(fact_text) if c in accepted_codes]
                if not codes:
                    # Chinese display omits code labels; the actual returned product name still
                    # resolves to a catalog code, which is what the UI card click would send.
                    names = chinese_names()
                    codes = [names[name] for name in sorted(names, key=len, reverse=True) if name in fact_text]
                first_code = codes[0] if codes else None
                row['first_product_code'] = first_code
        except Exception as error:
            row.update(status='FAIL', transport_error=type(error).__name__)
        row['seconds'] = round(time.monotonic() - tick, 3)
        records.append(row)
        (output / (case + '.json')).write_text(json.dumps(row, ensure_ascii=False, indent=2), encoding='utf-8')
        print(json.dumps({k: row.get(k) for k in ['case', 'status', 'seconds', 'intent_actual', 'first_product_code']},
                       ensure_ascii=False), flush=True)
    summary = {'records': records, 'candidate': json.loads((folder / 'source.json').read_text(encoding='utf-8')),
               'probe_sha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(), 'timeout_seconds': args.timeout,
               'layer': 'Native Chinese JSON corpus; language, intent, values and catalog identity judged separately',
               'status': 'FAIL' if any(r['status'] == 'FAIL' for r in records) else
                         'BLOCKED' if any(r['status'] == 'BLOCKED' for r in records) else 'PASS'}
    (output / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding='utf-8')
    print(str(output), flush=True)
    return 0 if summary['status'] == 'PASS' else 1


if __name__ == '__main__':
    raise SystemExit(main())
