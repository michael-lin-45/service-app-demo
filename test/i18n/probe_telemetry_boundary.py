"""Real production safe writer -> Java exporter -> real Collector -> H2/API.

Only synthetic faults are injected. Never fabricates banking steps or inserts SQL.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import time
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[2]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--jar', type=Path, required=True)
    parser.add_argument('--obs-run', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    jar = args.jar.resolve(strict=True)
    folder = args.out.resolve()
    if not folder.is_relative_to((ROOT / 'tmp/test').resolve()):
        parser.error('Output must be inside checkout tmp/test')
    folder.mkdir(parents=True, exist_ok=False)
    ready = json.loads((args.obs_run / 'ready.json').read_text(encoding='utf-8'))
    classes, libraries = folder / 'classes', folder / 'lib'
    classes.mkdir()
    libraries.mkdir()
    with zipfile.ZipFile(jar) as archive:
        for entry in archive.infolist():
            if entry.is_dir():
                continue
            if entry.filename.startswith('BOOT-INF/classes/'):
                target = (classes / entry.filename[len('BOOT-INF/classes/'):]).resolve()
                if not target.is_relative_to(classes):
                    raise ValueError('Unsafe archive path')
            elif entry.filename.startswith('BOOT-INF/lib/') and entry.filename.endswith('.jar'):
                target = libraries / Path(entry.filename).name
            else:
                continue
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(archive.read(entry))
    fixture = ROOT / 'test/i18n/TelemetryBoundaryProbe.java'
    agent = ROOT / 'observability/opentelemetry-javaagent.jar'
    argv = [shutil.which('java'), '-Xmx256m', '-Dfile.encoding=UTF-8', '-javaagent:' + str(agent),
            '-Dotel.exporter.otlp.endpoint=' + ready['otlp_url'], '-Dotel.exporter.otlp.protocol=http/protobuf',
            '-Dotel.metrics.exporter=none', '-Dotel.logs.exporter=none', '-Dotel.bsp.schedule.delay=1000',
            '-Dotel.service.name=i18n-security-fixture', '-cp', str(classes) + ';' + str(libraries / '*'), str(fixture)]
    source = {'jar_sha256': hashlib.sha256(jar.read_bytes()).hexdigest(), 'argv': argv,
              'probe_sha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
              'fixture_sha256': hashlib.sha256(fixture.read_bytes()).hexdigest(),
              'obs_source': json.loads((args.obs_run / 'source.json').read_text(encoding='utf-8'))}
    (folder / 'source.json').write_text(json.dumps(source, indent=2), encoding='utf-8')
    started = time.monotonic()
    run = subprocess.run(argv, capture_output=True, encoding='utf-8', errors='replace', timeout=90,
                         creationflags=subprocess.CREATE_NO_WINDOW)
    (folder / 'native.log').write_text(run.stdout + '\n' + run.stderr, encoding='utf-8')
    evidence = {'native_exit': run.returncode, 'status': 'FAIL'}
    try:
        assert run.returncode == 0, 'Native exporter fixture failed'
        traces = {key.lower(): trace for key, trace in re.findall(r'PROBE_(GOVERNED|EXTERNAL)_TRACE=([a-f0-9]{32})', run.stdout)}
        assert len(traces) == 2 and all(set(trace) != {'0'} for trace in traces.values()), 'Real trace identities required'
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        actual = {}
        for kind, trace in traces.items():
            for _ in range(30):
                try:
                    with opener.open(ready['backend_url'] + '/api/v1/traces/' + trace, timeout=5) as response:
                        data = json.load(response)
                    if data.get('code') == 0 and data.get('data', {}).get('spanTree'):
                        actual[kind] = data['data']
                        break
                except Exception:
                    pass
                time.sleep(.5)
            assert kind in actual, 'Actual receiver persistence missing: ' + kind
        def flatten(nodes):
            for node in nodes:
                yield node
                yield from flatten(node.get('children') or [])
        controlled = next(n for n in flatten(actual['governed']['spanTree']) if n.get('operationName') == 'L0-DomainRouter')
        attributes = controlled['attributes']
        assert attributes['display.locale'] == 'en-US'
        title = attributes['display.name']
        assert len(title) == 512, 'Production truncation limit not preserved'
        assert '13800138000' not in title and 'NON_SECRET_SENTINEL' not in title and '[REDACTED]' in title
        for denied in ['unknown.fixture', 'password', 'ai.io.prompt']:
            assert denied not in attributes, 'Production safe writer accepted denied attribute: ' + denied
        external = next(n for n in flatten(actual['external']['spanTree']) if n.get('operationName') == 'Legacy external fixture')
        assert 'display.name' not in external['attributes'] and 'display.locale' not in external['attributes']
        (folder / 'api-originals.json').write_text(json.dumps(actual, ensure_ascii=False, indent=2), encoding='utf-8')
        evidence.update(status='PASS', traces=traces, attributes=attributes,
                        layer='actual safe writer/exporter/Collector/receiver API; H2 raw-file and UI checks separate')
    except Exception as error:
        evidence['failure'] = str(error)
    evidence['seconds'] = time.monotonic() - started
    (folder / 'result.json').write_text(json.dumps(evidence, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps({k: evidence.get(k) for k in ['status', 'native_exit', 'failure', 'seconds']}))
    return 0 if evidence['status'] == 'PASS' else 1


if __name__ == '__main__':
    raise SystemExit(main())
