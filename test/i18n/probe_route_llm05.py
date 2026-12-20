"""T-LLM-05 中英等义两轮三列对照（真实隔离栈，不改业务语种）。

每对样本：中文与英文等义输入；每轮独立 session，避免历史污染。
三列严格分层（全部来自本轮实际输出，原始 L1 判定不得写进 resolved 列）：
- 模型判定 model：`[SubGraphRouter] Result: intent=…, rewritten=…`（raw L1 输出）
- 应用解析 resolved：`[SubGraphResolver] Phase2: …` 的解析/补偿结果 + `Routing resolution: status/intent/outOfDomain`
- 实际执行 execution：L0/多意图/确定性路由、REROUTE 记录、最终响应 status/intent/businessType

用法：
  python test/i18n/probe_route_llm05.py --run-dir tmp/test/iso-20261105b/bank-c \
      --out tmp/test/iso-20261105b/evidence-C/c08 [--rounds 2] [--timeout 300]
"""
import argparse
import hashlib
import json
import re
import time
import urllib.request
import uuid
from datetime import datetime
from pathlib import Path

PAIRS = [
    ('account', '查一下我的账户余额', "What's my account balance?", 'BILL_ACCOUNT_QUERY'),
    ('chat', '你好', 'Hello', 'CHAT'),
    ('transfer', '我要转账', 'I want to transfer money', 'TRANSFER'),
    ('filter', '我是激进型，想投新能源，有哪些产品？', "I'm an aggressive investor. Any new-energy products?",
     'WEALTH_FILTER'),
    ('purchase', '帮我买 1000 元 003171', 'Buy fund 003171 for CNY 1000', 'WEALTH_PURCHASE'),
    ('bill', '查一下我的账单', 'Show me my bills', 'BILL_QUERY'),
    ('risk', '帮我做风险测评', 'Help me with a risk assessment', 'WEALTH_RISK_ASSESSMENT'),
    ('compare', '对比一下两款理财产品', 'Compare two wealth products', 'WEALTH_PORTFOLIO_COMPARE'),
]

RE_L0 = re.compile(r'\[BankController\] L0 domain: ([A-Z_]+)')
RE_MULTI = re.compile(r'multi-intent route selected: domains=\[([^\]]*)\]')
RE_DET = re.compile(r'\[DomainRouter\] Deterministic route: domain=([A-Z_]+)')
RE_SG = re.compile(r'\[SubGraphRouter\] Result: intent=([A-Z_]+), rewritten=(.*)$')
RE_PH2 = re.compile(r'\[SubGraphResolver\] Phase2: intent=([A-Z_]+), ambiguous=(\w+), candidates=\[([^\]]*)\]')
RE_PH1 = re.compile(r'\[(?:WealthService|BillService|TransferService)\] Phase1: routeType=(\w+)')
RE_RESOLUTION = re.compile(r'\[(?:WealthService|BillService|TransferService)\] Routing resolution: '
                           r'status=(\w+), intent=([A-Z_]+), outOfDomain=(\w+)')
RE_CROSS_DOMAIN = re.compile(r'Cross-domain intent detected: intent=([A-Z_]+) not in handledIntents')
RE_OUT_OF_DOMAIN = re.compile(r'Out-of-domain intent detected: intent=([A-Z_]+)')
RE_REROUTE = re.compile(r'\[BankController\] REROUTE #(\d+): domain=([A-Z_]+) excluded, '
                        r'rerouteIntent=([^,]+)')
RE_L0_FAIL = re.compile(r'\[BankController\] REROUTE_EXHAUSTED|fallback')


def sha256_file(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def read_window(path, offset):
    with open(path, 'rb') as handle:
        handle.seek(offset)
        return handle.read().decode('utf-8', 'replace')


def parse_markers(window):
    lines = window.splitlines()
    markers = {'l0_domains': [], 'multi_domains': [], 'deterministic': [], 'llm_intent': None,
               'rewritten': None, 'ambiguous': None, 'candidates': [], 'route_types': [],
               'resolutions': [], 'cross_domain': [], 'out_of_domain': [], 'reroutes': [],
               'phase2_intent': None}
    for line in lines:
        if m := RE_L0.search(line):
            markers['l0_domains'].append(m.group(1))
        if m := RE_MULTI.search(line):
            markers['multi_domains'].append([d.strip() for d in m.group(1).split(',') if d.strip()])
        if m := RE_DET.search(line):
            markers['deterministic'].append(m.group(1))
        if m := RE_SG.search(line):
            # raw L1 判定：同一轮最多一条有效；取最后一条本窗口记录
            markers['llm_intent'] = m.group(1)
            markers['rewritten'] = m.group(2).strip()
        if m := RE_PH2.search(line):
            markers['ambiguous'] = m.group(2)
            markers['candidates'] = [c.strip() for c in m.group(3).split(',') if c.strip()]
            markers['phase2_intent'] = m.group(1)
        if m := RE_PH1.search(line):
            markers['route_types'].append(m.group(1))
        if m := RE_RESOLUTION.search(line):
            markers['resolutions'].append({'status': m.group(1), 'intent': m.group(2),
                                           'outOfDomain': m.group(3) == 'true'})
        if m := RE_CROSS_DOMAIN.search(line):
            markers['cross_domain'].append(m.group(1))
        if m := RE_OUT_OF_DOMAIN.search(line):
            markers['out_of_domain'].append(m.group(1))
        if m := RE_REROUTE.search(line):
            markers['reroutes'].append({'count': int(m.group(1)), 'excluded_domain': m.group(2),
                                        'reroute_intent': m.group(3).strip()})
    return markers


def post(port, message, locale, timeout):
    session = 'llm05-%s' % uuid.uuid4().hex[:10]
    body = {'message': message, 'locale': locale, 'userId': 'i18n-demo', 'turnId': uuid.uuid4().hex}
    url = 'http://127.0.0.1:%d/api/bank/chat?sessionId=%s' % (port, session)
    request = urllib.request.Request(url, json.dumps(body).encode(),
                                     {'Content-Type': 'application/json', 'Accept': 'application/json'})
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    started = time.monotonic()
    with opener.open(request, timeout=timeout) as response:
        payload = json.load(response)
    return {'http': response.status, 'seconds': round(time.monotonic() - started, 3),
            'sessionId': session, 'response': payload}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--run-dir', required=True, type=Path)
    parser.add_argument('--out', required=True, type=Path)
    parser.add_argument('--rounds', type=int, default=2)
    parser.add_argument('--timeout', type=int, default=300)
    parser.add_argument('--recompare', action='store_true',
                        help='只重算 compare.json（读取 out 目录已有 llm05-round*.json），不重跑模型')
    args = parser.parse_args()
    folder = args.run_dir.resolve(strict=True)
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    ready = json.loads((folder / 'ready.json').read_text(encoding='utf-8'))
    bank_source = json.loads((folder / 'source.json').read_text(encoding='utf-8'))
    log_path = folder / 'bank-redacted.log'
    repo = Path(__file__).resolve().parents[2]
    config_hashes = {name: sha256_file(repo / name) for name in [
        'demo/mobile-bank-spring-ai/src/main/java/com/mobileagent/app/config/ModelConfig.java',
        'demo/mobile-bank-spring-ai/src/main/java/com/mobileagent/app/config/ModelThinkingProperties.java',
        'demo/mobile-bank-spring-ai/src/main/resources/application.yml']}

    batch = {'batch_id': uuid.uuid4().hex, 'started_at': datetime.now().astimezone().isoformat(),
             'port': ready['port'], 'bank_jar': bank_source['jar'],
             'bank_jar_sha256': bank_source['jar_sha256'], 'config_sha256': config_hashes,
             'probe_sha256': sha256_file(Path(__file__))}
    round_rows = {n: [] for n in range(1, args.rounds + 1)}
    if args.recompare:
        for round_no in range(1, args.rounds + 1):
            existing = out / ('llm05-round%d.json' % round_no)
            round_rows[round_no] = json.loads(existing.read_text(encoding='utf-8'))['rows']
        batch = json.loads((out / 'llm05-round1.json').read_text(encoding='utf-8'))['batch']
        batch['recompared_at'] = datetime.now().astimezone().isoformat()
        batch['recompare_probe_sha256'] = sha256_file(Path(__file__))
    else:
        for round_no in range(1, args.rounds + 1):
            for key, zh, en, expected in PAIRS:
                for locale, message in (('zh-CN', zh), ('en-US', en)):
                    offset = log_path.stat().st_size
                    row = {'pair': key, 'round': round_no, 'locale': locale, 'message': message,
                           'expected': expected, 'log_offset': offset}
                    try:
                        result = post(ready['port'], message, locale, args.timeout)
                        row.update(result)
                        time.sleep(0.6)  # let logback flush before reading the window
                        markers = parse_markers(read_window(log_path, offset))
                        payload = result['response']
                        resolutions = markers['resolutions']
                        # 三列严格分层：raw L1 判定不得写入 resolved。
                        row['columns'] = {
                            'model': {
                                'intent': markers['llm_intent'],
                                'rewritten': markers['rewritten'],
                            },
                            'resolved': {
                                'phase2_intent': markers['phase2_intent'],
                                'ambiguous': markers['ambiguous'],
                                'candidates': markers['candidates'],
                            },
                            'execution': {
                                'routing_resolution': resolutions,
                                'l0_domains': markers['l0_domains'],
                                'multi_domains': markers['multi_domains'],
                                'deterministic': markers['deterministic'],
                                'route_types': markers['route_types'],
                                'cross_domain': markers['cross_domain'],
                                'out_of_domain': markers['out_of_domain'],
                                'reroutes': markers['reroutes'],
                                'response_status': payload.get('status'),
                                'response_intent': payload.get('intent'),
                                'business_type': payload.get('businessType'),
                            },
                        }
                        row['match_expected'] = payload.get('intent') == expected
                        row['resolved_matches_expected'] = (
                            resolutions[-1]['intent'] == expected if resolutions
                            else markers['phase2_intent'] == expected)
                        row['status'] = 'PASS' if row['match_expected'] else 'FAIL'
                    except Exception as error:  # noqa: BLE001
                        row.update(status='FAIL', error=type(error).__name__)
                    round_rows[round_no].append(row)
                    print(json.dumps({'round': round_no, 'pair': key, 'locale': locale,
                                      'status': row['status'],
                                      'model': row.get('columns', {}).get('model', {}).get('intent'),
                                      'resolved': row.get('columns', {}).get('resolved', {}).get('phase2_intent'),
                                      'execution': row.get('columns', {}).get('execution', {}).get('response_intent')},
                                     ensure_ascii=False), flush=True)
            (out / ('llm05-round%d.json' % round_no)).write_text(
                json.dumps({'batch': batch, 'round': round_no, 'rows': round_rows[round_no]},
                           ensure_ascii=False, indent=2), encoding='utf-8')

    def sig(value):
        return json.dumps(value, sort_keys=True, ensure_ascii=False)

    # 比较视图：raw 模型只比 intent（rewritten 是各语种原文，天然不同，不能当偏差）；
    # 解析列比 phase2 结果；执行列比路由记录与最终响应。
    # execution 的 deterministic 只记录“本轮由关键词还是模型决定 L0”，中文关键词表命中、
    # 英文走模型属既有语种差异，不改变最终域/意图；保留在原件中，但不计入执行列一致性，
    # 单独记为 deterministic_keyword_locale_asymmetry。
    EXECUTION_COMPARE_KEYS = (
        'routing_resolution', 'l0_domains', 'multi_domains', 'route_types',
        'cross_domain', 'out_of_domain', 'reroutes', 'response_status', 'response_intent',
        'business_type')

    def column_view(column, cell):
        if cell is None:
            return None
        if column == 'model':
            return {'intent': cell.get('intent')}
        if column == 'resolved':
            return {k: cell.get(k) for k in ('phase2_intent', 'ambiguous', 'candidates')}
        return {k: cell.get(k) for k in EXECUTION_COMPARE_KEYS}

    compare_rows = []
    for key, zh, en, expected in PAIRS:
        per = {r: {loc: next(row for row in round_rows[r] if row['pair'] == key and row['locale'] == loc)
                   for loc in ('zh-CN', 'en-US')} for r in round_rows}
        columns = ('model', 'resolved', 'execution')
        row = {'pair': key, 'expected': expected, 'columns': {}, 'deviations': [], 'notes': []}
        for column in columns:
            values = {r: {loc: column_view(column, per[r][loc].get('columns', {}).get(column))
                          for loc in ('zh-CN', 'en-US')} for r in per}
            stable = {loc: sig(values[1][loc]) == sig(values[2][loc]) if 2 in values else False
                      for loc in ('zh-CN', 'en-US')}
            cross = {str(r): sig(values[r]['zh-CN']) == sig(values[r]['en-US']) for r in values}
            row['columns'][column] = {'values': values, 'round_stable': stable, 'cross_lang_equal': cross}
            for r, equal in cross.items():
                if not equal:
                    # 偏差归因：raw 模型不一致 → 采样摆动；解析不一致 → 候选集/解析问题
                    kind = {'model': 'sampling_model_output',
                            'resolved': 'candidate_set_or_resolution',
                            'execution': 'execution_route'}[column]
                    row['deviations'].append({
                        'round': int(r), 'column': column, 'kind': kind,
                        'zh-CN': values[int(r)]['zh-CN'], 'en-US': values[int(r)]['en-US'],
                    })
        for r in per:
            zhs = per[r]['zh-CN'].get('columns', {}).get('execution', {}) or {}
            ens = per[r]['en-US'].get('columns', {}).get('execution', {}) or {}
            if zhs.get('deterministic') != ens.get('deterministic'):
                row['deviations'].append({
                    'round': r, 'column': 'execution',
                    'kind': 'deterministic_keyword_locale_asymmetry',
                    'affects_final_route': False,
                    'zh-CN': zhs.get('deterministic'), 'en-US': ens.get('deterministic'),
                    'explanation': '中文命中 matchDomainKeywords 关键词表直接定域，英文走模型定域；最终域/意图相同，属既有语种路径差异，不是候选集或采样偏差。',
                })
        if all((per[r][loc].get('columns', {}).get('resolved') or {}).get('phase2_intent') is None
               for r in per for loc in per[r]):
            row['notes'].append('该域未经过 L1 Phase2 解析（L0 直达该域图），resolved 列为空属预期，不是缺证。')
        statuses = [row['status'] for r in round_rows for row in round_rows[r] if row['pair'] == key]
        row['statuses'] = statuses
        # PASS 取决于解析列与执行列中英一致且全部命中期望；模型列偏差单列记录，不掩盖也不强行算绿。
        row['pass'] = (all(all(c['round_stable'].values()) and all(c['cross_lang_equal'].values())
                           for name, c in row['columns'].items() if name in ('resolved', 'execution'))
                       and statuses and all(s == 'PASS' for s in statuses))
        compare_rows.append(row)
    if not args.recompare:
        batch['finished_at'] = datetime.now().astimezone().isoformat()
    status = 'PASS' if all(r['pass'] for r in compare_rows) else 'FAIL'
    summary = {'batch': batch, 'status': status, 'pairs': compare_rows,
               'failed_pairs': [r['pair'] for r in compare_rows if not r['pass']]}
    (out / 'compare.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps({'status': status, 'failed_pairs': summary['failed_pairs']}, ensure_ascii=False))
    return 0 if status == 'PASS' else 1


if __name__ == '__main__':
    raise SystemExit(main())
