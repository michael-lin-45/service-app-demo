"""Real cross-language continuation on an owned isolated bank.

Turn 1: English recommendation (en-US). Turn 2: same session, Chinese follow-up
(zh-CN) carrying the actual returned product code. Asserts the language really
switches, the same product identity survives, and at least one numeric fact
(amount / rate) carries across languages. Raw responses are retained.
"""
import argparse
import hashlib
import json
import re
import time
import urllib.request
import uuid
from pathlib import Path

NUMERIC = re.compile(r'\d{1,3}(?:,\d{3})+(?:\.\d+)?%?|\d+(?:\.\d+)?%|\d{4,}(?:\.\d+)?')
EN_SENTENCE = re.compile(
    r'(?<![A-Za-z])[A-Za-z][A-Za-z\'-]{1,}\s+[A-Za-z][A-Za-z\'-]{1,}\s+'
    r'[A-Za-z][A-Za-z\'-]{1,}[^.!?\n]{0,40}[.!?]')


def numeric_facts(text):
    return {token.replace(',', '').rstrip('%') + ('%' if token.endswith('%') else '')
            for token in NUMERIC.findall(text)}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--run-dir', required=True, type=Path)
    parser.add_argument('--timeout', type=int, default=300)
    parser.add_argument('--out', required=True, type=Path)
    args = parser.parse_args()
    folder = args.run_dir.resolve(strict=True)
    ready = json.loads((folder / 'ready.json').read_text(encoding='utf-8'))
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    session = 'xl-i18n05-' + uuid.uuid4().hex
    result = {'case': 'T-I18N-05', 'sessionId': session, 'status': 'FAIL', 'steps': []}

    def post(message, locale, code, timeout):
        body = {'message': message, 'locale': locale, 'userId': 'i18n-demo', 'turnId': uuid.uuid4().hex}
        if code:
            body['code'] = code
        url = 'http://127.0.0.1:%d/api/bank/chat?sessionId=%s' % (ready['port'], session)
        step = {'request': body, 'url': url}
        tick = time.monotonic()
        try:
            request = urllib.request.Request(url, json.dumps(body).encode(),
                                             {'Content-Type': 'application/json', 'Accept': 'application/json'})
            with opener.open(request, timeout=timeout) as response:
                step['http_status'] = response.status
                step['response'] = json.load(response)
        except Exception as error:  # noqa: BLE001
            step['transport_error'] = type(error).__name__
        step['seconds'] = round(time.monotonic() - tick, 3)
        raw = step.get('response') or {}
        step['display'] = '\n'.join(str(raw.get(key) or '') for key in ('content', 'question', 'errorMessage')).strip()
        step['han'] = len(re.findall(r'[\u3400-\u9fff]', step['display']))
        step['numeric_facts'] = sorted(numeric_facts(step['display']))
        result['steps'].append(step)
        return step

    def fail(reason):
        result['reason'] = reason
        return 1

    try:
        first = post("I'm an aggressive investor. Any new-energy products?", 'en-US', None, args.timeout)
        raw = first.get('response') or {}
        code = None
        if first.get('http_status') == 200 and raw.get('status') == 'COMPLETED':
            match = re.search(r'\bCode\s*[:：]?\s*([A-Za-z0-9-]+)', first['display'], re.I)
            code = match.group(1) if match else None
        result['first_product_code'] = code
        if not code:
            return fail('English turn did not expose an identifiable product code')
        if first['han']:
            return fail('Chinese leaked into the English turn')
        if raw.get('intent') != 'WEALTH_FILTER':
            result['first_intent'] = raw.get('intent')

        second = post('请用中文说明这个产品代码', 'zh-CN', code, args.timeout)
        raw = second.get('response') or {}
        result['second_intent'] = raw.get('intent')
        if second.get('http_status') != 200 or raw.get('status') != 'COMPLETED':
            return fail('Chinese continuation did not complete: %s' % raw.get('status'))
        if raw.get('intent') != 'WEALTH_INTERPRET':
            return fail('Continuation intent was %s, not WEALTH_INTERPRET' % raw.get('intent'))
        if second['han'] < 20:
            return fail('Continuation answer did not switch to substantive Chinese (han=%d)' % second['han'])
        result['english_sentence_candidate'] = EN_SENTENCE.search(second['display']) is not None
        if not re.search(r'(?<![A-Za-z0-9-])' + re.escape(code) + r'(?![A-Za-z0-9-])', second['display']):
            return fail('Continuation lost the product code carried from the English turn')
        shared = sorted(set(first['numeric_facts']) & set(second['numeric_facts']))
        result['shared_numeric_facts'] = shared
        if not shared:
            return fail('No numeric fact (amount/rate) carried across languages')
        result['code_retained'] = True
        result['status'] = 'PASS'
        return 0
    finally:
        result['probe_sha256'] = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
        result['layer'] = 'Real isolated Graph/model JSON API; language and product identity judged separately'
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
        print(json.dumps({key: result.get(key) for key in
                          ('status', 'reason', 'first_product_code', 'first_intent', 'second_intent',
                           'shared_numeric_facts')}, ensure_ascii=False))


if __name__ == '__main__':
    raise SystemExit(main())
