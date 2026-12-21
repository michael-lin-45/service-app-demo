"""Validate the three bank releases, including rendered single-stack routing."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import tarfile
import tempfile
import zipfile


def check(stage, mode):
    manifest = json.loads((stage / 'stage-manifest.json').read_text(encoding='utf-8-sig'))
    assert (stage / 'bank-mode').read_text(encoding='utf8').strip() == mode == manifest['mode']
    for name, meta in manifest['artifacts'].items():
        with (stage / name).open('rb') as src:
            assert hashlib.file_digest(src, 'sha256').hexdigest() == meta['sha256'], name
    assert not list(stage.rglob('application-local.yml'))
    expected = {name: meta['sha256'] for name, meta in manifest['artifacts'].items()}
    checks = (stage / 'SHA256SUMS').read_text(encoding='utf8').splitlines()
    assert {name: digest for digest, name in (line.split('  ', 1) for line in checks)} == expected
    archive = stage.parent / 'mobile-bank-demo.tar.gz'
    if archive.exists():
        for name in ('SHA256SUMS', 'stage-manifest.json'):
            expected[name] = hashlib.sha256((stage / name).read_bytes()).hexdigest()
        with tarfile.open(archive, 'r|gz') as bundle:
            for entry in bundle:
                if entry.isdir():
                    continue
                name = entry.name.removeprefix('./')
                assert entry.isfile() and name in expected, name
                with bundle.extractfile(entry) as stream:
                    digest = hashlib.sha256()
                    for chunk in iter(lambda: stream.read(1024 * 1024), b''):
                        digest.update(chunk)
                    assert digest.hexdigest() == expected.pop(name), name
        assert not expected, list(expected)
    # This suite exercises the builder's default, newly seeded demonstration accounts.
    with sqlite3.connect((stage / 'demo-customer.sqlite').resolve().as_uri() + '?mode=ro', uri=True) as db:
        assert db.execute("SELECT assessment_status,risk_level FROM customer_risk_assessment WHERE customer_id='沈砚'").fetchone() == ('missing', None)
        assert db.execute("SELECT count(*) FROM customer_risk_assessment WHERE assessment_status='missing'").fetchone()[0] == 5
    assert (stage / 'opentelemetry-javaagent.jar').exists() == (mode != 'jiuwen')
    with tempfile.TemporaryDirectory() as temp:
        target = Path(temp)
        assert 'data-obs-portal href="/obs/"' in (stage / 'portal/index.html').read_text(encoding='utf8')
        for folder in ['portal', 'nginx']:
            shutil.copytree(stage / folder, target / folder)
        shutil.copyfile(stage / 'bank-mode', target / 'bank-mode')
        subprocess.run([sys.executable, '-B', str(stage / 'render-bank.py'), temp], check=True,
                       env={**os.environ, 'OBS_BACKEND_URL': 'http://localhost:9090', 'OBS_PORTAL_URL': ''})
        site = (target / 'bank-demo-site.rendered.conf').read_text(encoding='utf8')
        page = (target / 'portal/index.html').read_text(encoding='utf8')
        assert '@OBS_' not in site and '@BANK_' not in site and '@OBS_' not in page
        assert 'href="http://localhost:9090/"' in page
        assert site.count('proxy_pass $bank_platform_origin/') == 4
        for side, jar, port in [('spring', 'spring-bank.jar', 18085), ('jiuwen', 'workflow-bank.jar', 18090)]:
            enabled = mode in ('dual', side)
            for path in (jar, f'ui-{side}/index.html', f'systemd/{side}-bank.service', f'bin/run-{side}-bank.sh'):
                assert (stage / path).exists() == enabled, (mode, path)
            assert (f'href="/{side}/"' in page) == enabled
            assert (f'location ^~ /{side}/' in site) == enabled
            assert (f'127.0.0.1:{port}' in site) == enabled
            if enabled:
                launch = (stage / f'bin/run-{side}-bank.sh').read_text(encoding='utf8')
                assert 'SHARED_RAG' not in launch
                assert 'WORKFLOW_BANK_PRODUCT_CATALOG_DB=/opt/mobile-bank-demo/current/demo-customer.sqlite' in launch
                assert 'workflow.bank.product-catalog.db=$WORKFLOW_BANK_PRODUCT_CATALOG_DB' in launch
                assert 'workflow.bank.account.db=$ACCOUNT_DB' in launch
                if side == 'jiuwen':
                    assert 'mktemp -d /opt/mobile-bank-demo/data/jiuwen-bank/trace-sender.XXXXXXXX' in launch
                    assert 'WORKFLOW_BANK_TRACE_SENDER_JOURNAL="$trace_sender_dir/trace-sender.jsonl"' in launch
                    assert 'WORKFLOW_BANK_TRACE_SENDER_RUN="${trace_sender_dir##*/}"' in launch
                if side == 'jiuwen':
                    assert '18085' not in launch and '--workflow.bank.products.local=true' in launch
                with zipfile.ZipFile(stage / jar) as z:
                    assert any(n.endswith('/ProductSelection.class') for n in z.namelist())
                    assert any(n.endswith('/XfyunReRanker.class') for n in z.namelist())
                    assert not any(n.endswith('application-local.yml') for n in z.namelist())
        if mode != 'dual':
            assert '$bank_demo_accounts' not in site and 'location = /api/bank/accounts' in site
        subprocess.run([sys.executable, '-B', str(stage / 'render-bank.py'), temp], check=True,
                       env={**os.environ, 'OBS_BACKEND_URL': '', 'OBS_PORTAL_URL': ''})
        offline = (target / 'bank-demo-site.rendered.conf').read_text(encoding='utf8')
        assert 'proxy_pass $bank_platform_origin' not in offline and offline.count('return 503;') == 4
        assert 'location = /api/bank/accounts' in offline
        assert 'data-obs-portal href="/obs/"' in (target / 'portal/index.html').read_text(encoding='utf8')
        print('PASS', mode, len(manifest['artifacts']))


if __name__ == '__main__':
    for name in ('spring', 'jiuwen', 'dual'):
        check(Path(sys.argv[1]) / name / 'stage', name)
