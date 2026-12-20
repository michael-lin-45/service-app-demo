"""Read actual C-08 SSE outputs, including step text hidden by the final JSON summary."""
import argparse
import hashlib
import json
import re
import time
import urllib.request
import uuid
from pathlib import Path


def check_summary(wealth, summary, known_codes):
    def codes_in(text):
        return {code for code in known_codes if re.search(
            r'(?<![A-Z0-9-])' + re.escape(code) + r'(?![A-Z0-9-])', text)}
    actual, reported = codes_in(wealth), codes_in(summary)
    assert actual & reported, 'Summary lost this actual recommendation identity'
    assert reported <= actual, 'Summary introduced a catalog code absent from the actual recommendation'
    # No substring/negation heuristic can prove semantic consistency. Preserve the exact
    # input for a separate recorded review, including seemingly positive outputs.
    return {'status': 'REVIEW_REQUIRED', 'actual_codes': sorted(actual),
            'summary_codes': sorted(reported), 'wealth_body': wealth, 'summary_body': summary}


def check_account_currency(summary, english=True):
    compact = summary.replace(',', '')
    account_amount = r'(?:328650(?:\.0+)?|78650(?:\.0+)?)(?![\d])'
    other_currency = r'(?:USD|EUR|GBP|JPY|HKD)'
    if english:
        assert 'CNY' in summary, 'Account summary lost the recorded CNY currency'
    assert re.search(r'328650(?:\.0+)?(?![\d])', compact), 'Account summary lost exact total assets'
    assert re.search(r'78650(?:\.0+)?(?![\d])', compact), 'Account summary lost exact available balance'
    assert not re.search(r'(?:' + other_currency + r'\s*|[$€£]\s*)' + account_amount, compact, re.I), 'Account amount relabelled with another currency'
    assert not re.search(account_amount + r'\s*' + other_currency, compact, re.I), 'Account amount relabelled with another currency'


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--run-dir', type=Path, required=True)
    parser.add_argument('--locale', choices=['en-US', 'zh-CN'], default='en-US')
    args = parser.parse_args()
    folder = args.run_dir.resolve(strict=True)
    ready = json.loads((folder / 'ready.json').read_text())
    catalog_path = Path(__file__).resolve().parents[2] / 'demo/mobile-bank-spring-ai/src/main/java/com/mobileagent/app/i18n/ProductEnglishCatalog.java'
    catalog_source = catalog_path.read_text(encoding='utf-8')
    known_codes = re.findall(r'^\s*([A-Z0-9]+(?:-[A-Z0-9]+)*)=', catalog_source, re.M)
    assert len(known_codes) == 49, 'Frozen product catalog precondition changed'
    session = 'c08-sse-' + uuid.uuid4().hex
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    records, visible = [], {}
    status, failure = 'FAIL', None
    summary_review = None
    english = args.locale == 'en-US'
    message = 'Recommend new-energy wealth products and show my account balance.' if english else '推荐新能源理财产品，再查询我的账户余额'

    def answer_for(question):
        if english:
            return {'What is your risk preference? (Aggressive/Balanced/Conservative)': 'Balanced',
                    'What is your investment horizon? (Short-term/Medium-term/Long-term)': 'Short-term'}.get(question)
        if '风险' in question:
            return '稳健'
        if '期限' in question:
            return '短期'
        return None
    try:
        for _ in range(4):
            body = {'message': message, 'locale': args.locale, 'userId': 'i18n-demo', 'turnId': uuid.uuid4().hex}
            row = {'sessionId': session, 'request': body, 'events': []}
            records.append(row)
            request = urllib.request.Request('http://127.0.0.1:%d/api/bank/chat?sessionId=%s' % (ready['port'], session),
                    json.dumps(body).encode(), {'Content-Type': 'application/json', 'Accept': 'text/event-stream'})
            tick = time.monotonic()
            with opener.open(request, timeout=360) as response:
                row['http_status'] = response.status
                for line in response:
                    if not line.startswith(b'data:'):
                        continue
                    data = line[5:].strip()
                    if data == b'[DONE]':
                        row['done'] = True
                        break
                    event = json.loads(data)
                    row['events'].append(event)
                    if event.get('type') in ['CHUNK', 'COMPLETE', 'INTERRUPTED', 'DISAMBIGUATION', 'ERROR']:
                        text = event.get('content') or event.get('question') or event.get('errorMessage') or ''
                        if text:
                            visible.setdefault(event.get('intent') or 'unknown', []).append(text)
            row['seconds'] = round(time.monotonic()-tick, 3)
            terminal = [e for e in row['events'] if e.get('terminal')]
            assert row.get('done') and terminal, 'Missing actual DONE or terminal SSE event'
            last = terminal[-1]
            assert not any(e.get('type') == 'ERROR' for e in row['events']), 'Actual server ERROR in SSE frames'
            if last.get('type') == 'COMPLETE':
                break
            assert last.get('type') == 'INTERRUPTED', 'Unregistered follow-up'
            reply = answer_for(last.get('question') or '')
            assert reply is not None, 'Unregistered follow-up: ' + str(last.get('question'))
            message = reply
        assert last.get('type') == 'COMPLETE', 'C-08 did not finish'
        # THINK/REROUTE are retained as machine records, not counted as customer prose.
        display = {key: ''.join(parts) for key, parts in visible.items()}
        if english:
            assert all(not re.search(r'[\u3400-\u9fff]', text) for text in display.values()), 'Chinese in actual customer-visible SSE text'
        else:
            summary_only = display.get('ORCHESTRATION', '')
            assert re.search(r'[\u3400-\u9fff]', summary_only), 'Chinese summary has no Chinese display text'
            assert not re.search(r'(?<![A-Za-z])[A-Za-z][A-Za-z\'-]{1,}\s+[A-Za-z][A-Za-z\'-]{1,}\s+'
                                r'[A-Za-z][A-Za-z\'-]{1,}[^.!?\n]{0,40}[.!?]', summary_only), 'Unexpected English sentence in Chinese summary'
        wealth = display.get('WEALTH_RECOMMEND', '')
        assert any(re.search(r'(?<![A-Z0-9-])' + re.escape(code) + r'(?![A-Z0-9-])', wealth) for code in known_codes), 'Missing actual product recommendation/catalog code'
        if not english:
            # Chinese step prose may name products instead of printing codes; map names back to the
            # frozen catalog so the summary can be bound to this run's actual recommendation.
            from probe_model_language_zh import chinese_names
            mapped = [code for name, code in chinese_names().items() if name in wealth]
            if mapped:
                wealth = wealth + ' ' + ' '.join(mapped)
        assert 'Recommendation generation completed' not in wealth, 'Completion placeholder is not a recommendation'
        account = display.get('BILL_ACCOUNT_QUERY', '').replace(',', '')
        assert '328650' in account and '78650' in account, 'Missing fixed demo account values'
        if english:
            assert 'CNY' in account, 'Missing demo account currency'
        summary = display.get('ORCHESTRATION', '')
        check_account_currency(summary, english)
        summary_review = check_summary(wealth, summary, known_codes)
        status = 'REVIEW_REQUIRED'
    except Exception as error:
        failure = type(error).__name__ + ': ' + str(error)
    result = {'catalog_source_sha256': hashlib.sha256(catalog_path.read_bytes()).hexdigest(), 'status': status, 'failure': failure, 'records': records, 'visible_by_intent': visible,
              'automatic_status': 'PASS' if status == 'REVIEW_REQUIRED' else 'FAIL', 'summary_review': summary_review,
              'probe_sha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
              'layer': 'Actual SSE step prose and fixed demo query values, not financial recommendation quality'}
    output = folder / ('c08-sse-' + uuid.uuid4().hex + '.json')
    output.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps({'status': status, 'failure': failure, 'output': str(output)}))
    return 0 if status == 'REVIEW_REQUIRED' else 1


if __name__ == '__main__':
    raise SystemExit(main())
