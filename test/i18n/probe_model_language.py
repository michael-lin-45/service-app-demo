"""Fixed B-language corpus against an owned isolated bank. Does not mutate hidden state.

Automatic checks are conservative: a clean language screen is not functional acceptance.
Raw display text is retained for a human to judge sentence/quotation boundaries.
"""
import argparse
import hashlib
import json
import re
import time
import urllib.request
import uuid
from pathlib import Path

CASES = [
    ('C-01', "I'm an aggressive investor. Any new-energy products?"),
    ('C-02', 'Tell me more about the first one'),
    ('C-05', "What's my balance?"),
    ('C-06', 'Hello'),
    ('C-07', "I'd like to explore wealth products."),
    ('C-08', 'Recommend new-energy wealth products and show my account balance.'),
]


def language_screen(text):
    visible = re.sub(r'\s', '', text)
    chinese = len(re.findall(r'[\u3400-\u9fff]', text))
    ratio = chinese / max(1, len(visible))
    reasons = []
    # This fixed English corpus contains no quoted Chinese input or legitimate Chinese product labels.
    if chinese:
        reasons.append('Chinese text in fixed English display corpus')
    if not visible:
        reasons.append('empty display output')
    if ratio > .05:
        reasons.append('Chinese characters exceed 5 percent')
    if re.search(r'[\u3400-\u9fff][^\n.!?。！？]*[。！？]', text):
        reasons.append('Chinese sentence candidate: review raw display')
    if re.search(r'请问|请选择|请提供|请确认|您希望|您的风险', text):
        reasons.append('Chinese follow-up template')
    return {'status': 'FAIL' if reasons else 'PASS', 'chinese_characters': chinese,
            'non_whitespace_characters': len(visible), 'chinese_ratio': ratio, 'reasons': reasons}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--run-dir', required=True, type=Path)
    parser.add_argument('--timeout', type=int, default=360)
    args = parser.parse_args()
    folder = args.run_dir.resolve(strict=True)
    ready = json.loads((folder / 'ready.json').read_text(encoding='utf-8'))
    output = folder / ('language-b6-' + uuid.uuid4().hex)
    output.mkdir()
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    def model_metrics():
        snapshot = {}
        for metric in ['llm.call.started', 'llm.call.failed']:
            try:
                with opener.open('http://127.0.0.1:%d/actuator/metrics/%s' % (ready['port'], metric), timeout=3) as response:
                    snapshot[metric] = json.load(response)
            except Exception as error:
                snapshot[metric] = {'unavailable': type(error).__name__}
        return snapshot
    run_id = uuid.uuid4().hex
    records = []
    first_code = None
    for case, message in CASES:
        session = 'b6-' + run_id + ('-C-01' if case == 'C-02' else '-' + case)
        row = {'case': case, 'sessionId': session, 'started_ns': time.time_ns()}
        if case == 'C-02' and not first_code:
            row.update(status='BLOCKED', reason='C-01 did not expose an identifiable first product code')
        else:
            body = {'message': message, 'locale': 'en-US', 'userId': 'i18n-demo', 'turnId': uuid.uuid4().hex}
            if case == 'C-02':
                body['code'] = first_code
            row['request'] = body
            row['metrics_before'] = model_metrics()
            tick = time.monotonic()
            try:
                request = urllib.request.Request(
                    'http://127.0.0.1:%d/api/bank/chat?sessionId=%s' % (ready['port'], session),
                    json.dumps(body).encode(), {'Content-Type': 'application/json', 'Accept': 'application/json'})
                with opener.open(request, timeout=args.timeout) as response:
                    row.update(http_status=response.status, response=json.load(response))
                result = row['response']
                display = '\n'.join(str(result.get(key) or '') for key in ['content', 'question', 'errorMessage']).strip()
                row.update(display=display, language_screen=language_screen(display))
                row['status'] = 'FAIL' if result.get('status') == 'ERROR' else row['language_screen']['status']
                if case == 'C-08':
                    row['continuations'] = []
                    answers = {
                        'What is your risk preference? (Aggressive/Balanced/Conservative)': 'Balanced',
                        'What is your investment horizon? (Short-term/Medium-term/Long-term)': 'Short-term',
                    }
                    for _ in range(3):
                        if result.get('status') != 'INTERRUPTED':
                            break
                        answer = answers.get(result.get('question'))
                        if answer is None:
                            row.update(status='BLOCKED', reason='Unregistered C-08 question requires explicit input')
                            break
                        follow_body = {**body, 'message': answer, 'turnId': uuid.uuid4().hex}
                        follow = {'request': follow_body}
                        row['continuations'].append(follow)
                        follow_request = urllib.request.Request(request.full_url, json.dumps(follow_body).encode(),
                                {'Content-Type': 'application/json', 'Accept': 'application/json'})
                        with opener.open(follow_request, timeout=args.timeout) as response:
                            result = json.load(response)
                            follow.update(http_status=response.status, response=result)
                        follow_text = '\n'.join(str(result.get(key) or '') for key in ['content', 'question', 'errorMessage']).strip()
                        follow['language_screen'] = language_screen(follow_text)
                        if result.get('status') == 'ERROR' or follow['language_screen']['status'] == 'FAIL':
                            row['status'] = 'FAIL'
                    row['final_response'] = result
                    if row['status'] != 'BLOCKED' and result.get('status') != 'COMPLETED':
                        row['status'] = 'FAIL'
                if case == 'C-01':
                    if not re.search(r'\baggressive\b', display, re.I) or not re.search(r'new[- ]energy', display, re.I):
                        row.update(status='FAIL', reason='Explicit aggressive/new-energy constraints were not preserved in the actual display result')
                    match = re.search(r'\bCode\s*[:：]?\s*([A-Za-z0-9-]+)', display, flags=re.I)
                    first_code = match.group(1) if match else None
                    row['first_product_code'] = first_code
            except Exception as error:
                row.update(status='FAIL', transport_error=type(error).__name__)
            row['seconds'] = round(time.monotonic() - tick, 3)
            row['metrics_after'] = model_metrics()
        records.append(row)
        (output / (case + '.json')).write_text(json.dumps(row, ensure_ascii=False, indent=2), encoding='utf-8')
        print(json.dumps({key: row.get(key) for key in ['case', 'status', 'seconds', 'first_product_code']}, ensure_ascii=False), flush=True)
    summary = {'records': records, 'candidate': json.loads((folder / 'source.json').read_text(encoding='utf-8')),
               'probe_sha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
               'timeout_seconds': args.timeout, 'layer': 'Native JSON API language screen; functional/manual review required',
               'status': 'FAIL' if any(r['status'] == 'FAIL' for r in records) else
                         'BLOCKED' if any(r['status'] == 'BLOCKED' for r in records) else 'PASS',
               'scheme_review_required': sum(r['status'] == 'FAIL' for r in records) >= 3}
    (output / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding='utf-8')
    print(str(output), flush=True)
    return 0 if summary['status'] == 'PASS' else 1


if __name__ == '__main__':
    raise SystemExit(main())
