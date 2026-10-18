"""One manifest and one HTTP driver for both bank implementations.

This captures native business protocol evidence. Platform and browser case gates remain separate.
"""
import argparse
import hashlib
import json
import pathlib
import re
import urllib.parse
import urllib.request
import uuid

TERMINALS = {'COMPLETE', 'ERROR', 'INTERRUPTED', 'DISAMBIGUATION', 'CANCELLED'}


def load_manifest(path):
    manifest = json.loads(pathlib.Path(path).read_text(encoding='utf-8'))
    if manifest.get('schemaVersion') != 1 or not manifest.get('scenarios'):
        raise ValueError('Unsupported or empty scenario manifest')
    seen = set()
    for scenario in manifest['scenarios']:
        identity = scenario.get('id', '')
        if not re.fullmatch('[a-z][a-z0-9-]{0,63}', identity) or identity in seen:
            raise ValueError('Invalid or duplicate scenario identity')
        seen.add(identity)
        if not all(scenario.get(key) for key in ('caseIds', 'systemKeys', 'mode', 'preconditions', 'steps',
                                                 'expectedTrace', 'requiredPlatformEvidence', 'negativeAssertions')):
            raise ValueError('Incomplete scenario evidence contract')
        for step in scenario['steps']:
            if not step.get('message') or step.get('expected', {}).get('terminal') not in TERMINALS:
                raise ValueError('Incomplete input or terminal expectation')
    return manifest


def parse_sse(text):
    events = []
    for block in re.split(r'\r?\n\r?\n', text):
        data = '\n'.join(line[5:].strip() for line in block.splitlines() if line.startswith('data:'))
        if data and data != '[DONE]':
            events.append(json.loads(data))
    return events


def assert_step(events, expected):
    terminal = [event for event in events if event.get('type') in TERMINALS]
    assert len(terminal) == 1, 'exactly one terminal required'
    assert terminal[0]['type'] == expected['terminal'], 'unexpected terminal outcome'
    chunks = [event for event in events if event.get('type') == 'CHUNK' and event.get('content')]
    assert len(chunks) >= expected.get('minContentChunks', 0), 'missing visible reply content'
    if 'minCandidates' in expected:
        candidates = terminal[0].get('candidateIntents', [])
        assert isinstance(candidates, list) and len(candidates) >= expected['minCandidates'], 'missing real candidates'


def run(manifest_path, scenario_id, base_url, system_key, output_dir, timeout=180):
    path = pathlib.Path(manifest_path)
    manifest = load_manifest(path)
    scenarios = [row for row in manifest['scenarios'] if row['id'] == scenario_id]
    if len(scenarios) != 1 or system_key not in scenarios[0]['systemKeys']:
        raise ValueError('Scenario is absent or not applicable to this system')
    scenario = scenarios[0]
    directory = pathlib.Path(output_dir)
    directory.mkdir(parents=True, exist_ok=True)
    sid = 'bank-' + scenario_id + '-' + uuid.uuid4().hex[:12]
    proof = {'scenarioId': scenario_id, 'systemKey': system_key, 'sessionId': sid,
             'manifestSha256': hashlib.sha256(path.read_bytes()).hexdigest(), 'mode': scenario['mode'],
             'evidenceLayer': 'business-http', 'platformReconciled': False,
             'fullBankAcceptanceClaimed': False, 'pass': False, 'steps': []}
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        for index, step in enumerate(scenario['steps'], 1):
            payload = {'message': step['message'], 'userId': 'jiuwen-e2e', 'turnId': sid + '-t' + str(index)}
            url = base_url.rstrip('/') + '/api/bank/chat?' + urllib.parse.urlencode({'sessionId': sid})
            request = urllib.request.Request(url, data=json.dumps(payload, ensure_ascii=False).encode('utf-8'),
                                             headers={'Content-Type': 'application/json', 'Accept': 'text/event-stream'}, method='POST')
            with opener.open(request, timeout=timeout) as response:
                raw = response.read(8 * 1024 * 1024 + 1)
                (directory / ('turn-' + str(index) + '.response')).write_bytes(raw)
                assert response.status == 200, 'business request did not succeed'
                assert 'text/event-stream' in response.headers.get('Content-Type', ''), 'business response is not SSE'
                assert len(raw) <= 8 * 1024 * 1024, 'business response exceeds capture budget'
            (directory / ('turn-' + str(index) + '.sse')).write_bytes(raw)
            events = parse_sse(raw.decode('utf-8'))
            proof['steps'].append({'index': index, 'message': step['message'], 'eventCount': len(events),
                                   'terminalTypes': [event['type'] for event in events if event.get('type') in TERMINALS]})
            assert_step(events, step['expected'])
        proof['pass'] = True
    except Exception as error:
        proof['failureClass'] = type(error).__name__
        if isinstance(error, AssertionError):
            proof['failureReason'] = str(error)
    finally:
        (directory / 'result.json').write_text(json.dumps(proof, ensure_ascii=False, indent=2), encoding='utf-8')
    return proof


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--manifest', default=str(pathlib.Path(__file__).parents[2] / 'demo/mobile-bank-jiuwen-java/scenarios/bank-e2e.json'))
    parser.add_argument('--scenario', required=True)
    parser.add_argument('--base-url', required=True)
    parser.add_argument('--system-key', required=True)
    parser.add_argument('--output', required=True)
    args = parser.parse_args()
    result = run(args.manifest, args.scenario, args.base_url, args.system_key, args.output)
    print(json.dumps(result, ensure_ascii=False))
    raise SystemExit(0 if result['pass'] else 1)
