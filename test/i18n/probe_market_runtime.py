"""Observe actual market-script execution and its English SSE presentation, without replacing output."""
import argparse
import ast
import hashlib
import json
from pathlib import Path
import re
import time
import urllib.request
import uuid


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--run-dir', type=Path, required=True)
    parser.add_argument('--message', default='Show me a market overview and my account balance.')
    args = parser.parse_args()
    folder = args.run_dir.resolve(strict=True)
    ready = json.loads((folder / 'ready.json').read_text(encoding='utf-8'))
    session = 'market-runtime-' + uuid.uuid4().hex
    record = {'sessionId': session, 'events': []}
    started_ns, tick = time.time_ns(), time.monotonic()
    status, failure = 'FAIL', None
    scripts = []
    try:
        body = {'message': args.message, 'locale': 'en-US',
                'userId': 'i18n-demo', 'turnId': uuid.uuid4().hex}
        record['request'] = body
        req = urllib.request.Request('http://127.0.0.1:%d/api/bank/chat?sessionId=%s' % (ready['port'], session),
                json.dumps(body).encode(), {'Content-Type': 'application/json', 'Accept': 'text/event-stream'})
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        with opener.open(req, timeout=360) as response:
            record['http_status'] = response.status
            for line in response:
                if not line.startswith(b'data:'):
                    continue
                data = line[5:].strip()
                if data == b'[DONE]':
                    record['done'] = True
                    break
                record['events'].append(json.loads(data))
        assert record.get('done'), 'Missing actual SSE DONE'
        assert not any(e.get('type') == 'ERROR' for e in record['events']), 'Actual market ERROR'
        terminal = [e for e in record['events'] if e.get('terminal')]
        assert terminal and terminal[-1].get('type') == 'COMPLETE', 'Market did not complete'
        visible = ''.join(e.get('content') or e.get('question') or e.get('errorMessage') or ''
                          for e in record['events'] if e.get('type') in
                          ['CHUNK', 'COMPLETE', 'INTERRUPTED', 'DISAMBIGUATION', 'ERROR'])
        assert len(visible.strip()) > 60 and not re.search(r'[\u3400-\u9fff]', visible), 'Missing English market presentation'
        root = folder / 'sandbox'
        canonical = root / 'scripts/seed/market_insight.py'
        templates = next(ast.literal_eval(n.value) for n in ast.parse(canonical.read_text(encoding='utf-8')).body
                         if isinstance(n, ast.Assign) and any(isinstance(t, ast.Name) and t.id == 'TEMPLATES' for t in n.targets))
        templates_en = next((ast.literal_eval(n.value) for n in ast.parse(canonical.read_text(encoding='utf-8')).body
                             if isinstance(n, ast.Assign) and any(isinstance(t, ast.Name) and t.id == 'TEMPLATES_EN' for t in n.targets)), [])
        for p in (folder / 'native-script-stdout').glob('*.json'):
            row = json.loads(p.read_text(encoding='utf-8'))
            if row['started_ns'] >= started_ns and Path(row['argv'][0]).name == 'market_insight.py':
                actual = Path(row['cwd']) / row['argv'][0]
                assert row['script_sha256'] == hashlib.sha256(actual.resolve(strict=True).read_bytes()).hexdigest(), 'Executed script hash mismatch'
                assert row['stdout'].strip() in templates or row['stdout'].strip() in templates_en, 'Original script stdout differs from canonical template set'
                scripts.append(row)
        assert scripts, 'No actual market script observed'
        status = 'PASS'
    except Exception as error:
        failure = type(error).__name__ + ': ' + str(error)
    result = {'status': status, 'failure': failure, 'seconds': round(time.monotonic()-tick, 3),
              'record': record, 'scripts': scripts,
              'probe_sha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
              'layer': 'Original synthetic demo market script and English presentation, not real-time market accuracy'}
    output = folder / ('market-runtime-' + uuid.uuid4().hex + '.json')
    output.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps({'status': status, 'failure': failure, 'seconds': result['seconds'], 'output': str(output)}))
    return 0 if status == 'PASS' else 1


if __name__ == '__main__':
    raise SystemExit(main())
