"""Supplement C-07 with its required personalized-recommendation branch, no hidden state injection."""
import argparse
import hashlib
import json
import re
import time
import urllib.request
import uuid
from pathlib import Path


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--run-dir', type=Path, required=True)
    args = parser.parse_args()
    folder = args.run_dir.resolve(strict=True)
    ready = json.loads((folder / 'ready.json').read_text())
    output = folder / ('clarification-' + uuid.uuid4().hex + '.json')
    session = 'c07-required-' + uuid.uuid4().hex
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    records = []
    status, failure = 'FAIL', None
    try:
        for message, expected in [
            ("Please give me a personalized wealth recommendation.",
             'What is your risk preference? (Aggressive/Balanced/Conservative)'),
            ('Balanced', 'What is your investment horizon? (Short-term/Medium-term/Long-term)'),
        ]:
            body = {'message': message, 'locale': 'en-US', 'userId': 'i18n-demo', 'turnId': uuid.uuid4().hex}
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
                    row['events'].append(json.loads(data))
            row['seconds'] = round(time.monotonic()-tick, 3)
            assert row.get('done'), 'Missing actual SSE DONE'
            assert not any(e.get('type') == 'ERROR' for e in row['events']), 'Actual server ERROR before required-question route'
            questions = [e for e in row['events'] if e.get('type') == 'INTERRUPTED'
                         and e.get('intent') == 'WEALTH_RECOMMEND']
            assert questions and questions[-1].get('question') == expected, 'Wrong actual child missing-parameter question'
            visible = ''.join(e.get('content') or e.get('question') or e.get('errorMessage') or ''
                              for e in row['events'] if e.get('type') in
                              ['CHUNK', 'COMPLETE', 'INTERRUPTED', 'DISAMBIGUATION', 'ERROR'])
            assert not re.search(r'[\u3400-\u9fff]', visible), 'Chinese in actual customer-visible SSE text'
        status = 'PASS'
    except Exception as error:
        failure = type(error).__name__ + ': ' + str(error)
    result = {'status': status, 'failure': failure, 'records': records,
              'probe_sha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
              'layer': 'Actual two-turn SSE child required-question branch; top-level orchestration is allowed; not a replacement for the fixed six inputs'}
    output.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps({'status': status, 'failure': failure, 'output': str(output)}))
    return 0 if status == 'PASS' else 1


if __name__ == '__main__':
    raise SystemExit(main())
