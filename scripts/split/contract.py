"""Validate a published contract or an offline bank pin. No network or parent checkout."""
import argparse
import hashlib
import json
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[2]
RES = 'src/main/resources/observability'
CAT = 'metric-catalog-v1.yaml'
PIN = 'contract-v1.lock.json'
DOCS = 'observability/docs/contracts'
VERSIONS = {'format': 1, 'schema': '2.0', 'catalog': '2026-12-12.1', 'events': '1.0.0',
            'openapi': '1.0.0', 'otlp': 'v1', 'compatible': 'exact'}
EVIDENCE = 'tools/observability/metric-implementation-evidence.tsv'
FILES = ['openapi-v1.yaml', 'events-schema-v1.json', 'otlp-resource-conventions.md',
         'compatibility-matrix.md']


def require(ok, description):
    if not ok:
        raise ValueError(description)


def sha(path):
    # Text pins survive Git checkout on both Windows and Linux.
    return hashlib.sha256(path.read_bytes().replace(b'\r\n', b'\n')).hexdigest()


def read_catalog(path):
    text = path.read_text(encoding='utf8')
    for key, value in [('schema_version', VERSIONS['schema']), ('catalog_version', VERSIONS['catalog'])]:
        require(re.findall('^' + key + r': "([^"]+)"$', text, re.M) == [value], key)
    require('generation_status: "READY"' in text and 'fail_if_loaded: false' in text, 'catalog unavailable')
    return text


def release(root):
    docs = root / DOCS
    catalog = root / 'observability/backend' / RES / CAT
    text = read_catalog(catalog)
    workbook = re.search(r'^source_workbook: "([^"]+)"$', text, re.M)[1]
    require(Path(workbook).name == workbook, 'workbook name')
    data = (root / 'tools/observability' / workbook).read_bytes()
    require(f'source_sha256: "{hashlib.sha256(data).hexdigest()}"' in text, 'workbook differs')
    require(f"  version: {VERSIONS['openapi']}" in (docs / FILES[0]).read_text(encoding='utf8'), 'OpenAPI version')
    require('oneOf' in json.loads((docs / FILES[1]).read_text(encoding='utf8')), 'event schema')
    matrix = (docs / FILES[3]).read_text(encoding='utf8')
    for component, key in [('metric-catalog','catalog'), ('events-schema','events')]:
        require(f'| {component} | {VERSIONS[key]} |' in matrix, component)
    return dict(**VERSIONS, sha256={CAT: sha(catalog), **{p: sha(docs / p) for p in FILES}})


def validate(root, side):
    require(side in ('platform', 'bank'), 'unknown contract side')
    base = root / DOCS if side == 'platform' else root / 'demo/mobile-bank-spring-ai' / RES
    pin = json.loads((base / PIN).read_text(encoding='utf8'))
    require(set(pin) == set(VERSIONS) | {'sha256'} and all(pin[k] == v for k, v in VERSIONS.items()),
            'unsupported contract version')
    require(set(pin['sha256']) == {*FILES, CAT} and
            all(re.fullmatch('[a-f0-9]{64}', v) for v in pin['sha256'].values()), 'contract hashes')
    if side == 'platform':
        require(pin == release(root), 'platform files differ from pinned contract')
    else:
        read_catalog(base / CAT)
        require(pin['sha256'][CAT] == sha(base / CAT), 'bank catalog drift')
    return pin


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('side', choices=('platform', 'bank', 'print-release'))
    args = parser.parse_args()
    data = release(ROOT) if args.side == 'print-release' else validate(ROOT, args.side)
    print(json.dumps(data, indent=2))
