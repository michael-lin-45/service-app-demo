"""Check the registry, or run a named suite without falling back to a parent checkout."""
import argparse
import ast
import csv
from importlib.metadata import version
import json
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
HERE = ROOT / 'test/split'
PATTERN = re.compile(r'^\|\s*[*\x60]*(TOK-\w\d+|[A-Z][A-Z0-9]*(?:-[A-Z0-9]+)*-[A-Z]*\d+)[*\x60]*\s*\|')
EXPECTED = {'SPL': 36, 'TOK': 63, 'LangChain': 140, 'Dify': 132}

SPECIAL = {
    'Bank94': (94, 'CAR|SCT|EVT|PRO|FE|GRF|SEC'),
    'OJ94': (94, 'OJ'),
    'AIC': (50, 'AIC'),
    'P161': (26, 'P161'),
    'N9': (65, 'N9'),
    'P05': (24, 'P05'),
    'P06R': (53, 'P06'),
    'P06L': (10, 'P06'),
    'P09': (18, 'P09'),
    'P10': (20, 'P10'),
    'UTR': (38, 'UTR'),
    'AC': (66, 'AC'),
    'OBS-MIG': (25, 'OBS'),
    'DIAG': (9, 'DIAG'),
}
EXPECTED.update({k: v[0] for k, v in SPECIAL.items()})


def require(ok, message):
    if not ok:
        raise ValueError(message)


def file(root, path):
    p = (root / path).resolve()
    require(p.is_relative_to(root) and p.is_file(), f'missing or external file: {path}')
    return p


def registry(lane, roots, full=False, selected=None):
    entries = json.loads(file(roots[lane], f'test/split/{lane}.json').read_text(encoding='utf8'))
    require(entries, 'empty suite registry ' + lane)
    ids = {}
    for row in entries:
        for key in ('id framework goal prerequisites tests fixtures positive negative owner spec '
                    'replaces evidence maintainer command').split():
            require(row.get(key), f'missing {key}: {row.get("id")}')
        name = row['id']
        require(name.startswith(lane + '-') and name not in ids, 'wrong lane or duplicate ID: ' + name)
        ids[name] = row
        require(row['command'] == ('python scripts/split/joint.py --mall' if name in
                ('J-dify', 'J-langchain') else 'python test/split/suite.py run ' + name), 'bad command ' + name)
        if selected and name != selected:
            continue
        if full:
            for key in ('spec', 'evidence'):
                file(ROOT, row[key])
        for item in row['fixtures']:
            side, path = item.split(':', 1)
            require(lane == 'J' or side == lane, 'foreign dependency ' + item)
            file(roots[side], path)
        for path in row['tests']:
            p = file(roots[lane], path)
            tree = ast.parse(p.read_text(encoding='utf8'), filename=path)
            require(any(isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef)) and
                        n.name.startswith('test_') for n in ast.walk(tree)), 'empty test file ' + path)
    if full:
        expected = {'P': {'P-langchain', 'P-dify'}, 'A': {'A-langchain', 'A-dify'},
                    'J': {'J-langchain', 'J-dify', 'J-delivery'}}
        require(expected[lane] <= ids.keys(), 'required suite missing ' + lane)
    return ids


def java_cases(app):
    with (HERE / 'originals.tsv').open(encoding='utf8') as index:
        archived = {r['path'] for r in csv.DictReader(index, delimiter='\t')
                    if re.fullmatch('[0-9a-f]{40}', r['blob'])}
    with (HERE / 'java.tsv').open(encoding='utf8', newline='') as stream:
        rows = list(csv.DictReader(stream, delimiter='\t'))
    ids = set()
    for row in rows:
        name = row['id']
        require(name not in ids and all(row.values()), 'duplicate or incomplete Java case ' + name)
        ids.add(name)
        source = app if row['module'].startswith('demo/') else ROOT
        file(source, row['module'])
        for key in ('spec', 'evidence'):
            file(ROOT, row[key])
        if row['replaces'] != '无':
            require(row['replaces'] in archived, 'unindexed original ' + name)
        cmd = row['command']
        require(cmd.startswith('mvn.cmd ') and ' -f ' + row['module'] + ' ' in cmd and
                cmd.endswith(' test'), 'invalid Maven command ' + name)
        for path in row['entry'].split(';'):
            test = file(source, path)
            require('@Test' in test.read_text(encoding='utf8'), 'empty Java test ' + path)
            if name == 'J-spring':
                require('-Pplatform-contract' in cmd and 'platform-contract' in
                        (source / row['module']).read_text(encoding='utf8'), 'missing joint profile')
            else:
                require(test.stem in cmd, 'wrong test selector ' + name)
    require(ids == {'P-run005', 'P-spring', 'P-jiuwen', 'P-dify-java', 'P-fact', 'A-spring', 'A-jiuwen',
                    'J-spring'}, 'incomplete Java suite')
    print(len(ids), 'Java entries checked')


def cases():
    with (HERE / 'cases.tsv').open(encoding='utf8', newline='') as stream:
        rows = list(csv.DictReader(stream, delimiter='\t'))
    for row in rows:
        require(all(row.values()) and row['lane'] in ('P', 'A', 'J'), 'incomplete case ' + row.get('id', ''))
    for group, expected in EXPECTED.items():
        batch = [r for r in rows if r['group'] == group]
        require(len(batch) == expected, 'count mismatch ' + group)
        ids = {r['id'] for r in batch}
        require(len(ids) == expected, 'duplicate ID ' + group)
        paths = {r['source'] for r in batch}
        require(len(paths) == 1, 'ambiguous plan ' + group)
        lines = file(ROOT, paths.pop()).read_text(encoding='utf8').splitlines()
        actual = {}
        for line, text in enumerate(lines, 1):
            m = PATTERN.match(text)
            if m and (group != 'SPL' or m[1].startswith('TC-SPL-')):
                if group in SPECIAL and m[1].split('-')[0] not in SPECIAL[group][1].split('|'):
                    continue
                actual.setdefault(m[1], []).append(str(line))
        require(set(actual) == ids, 'unmapped IDs ' + str(set(actual) ^ ids))
        for row in batch:
            require(','.join(actual[row['id']]) == row['lines'], 'broken anchor ' + row['id'])
            file(ROOT, row['entry'])
        print(group, len(ids), 'IDs checked, acceptance NOT_RUN')
    require(len(rows) == sum(EXPECTED.values()), 'unexpected group')


class Results:
    def __init__(self):
        self.passed = 0
        self.skipped = []

    def pytest_runtest_logreport(self, report):
        if report.skipped or hasattr(report, 'wasxfail'):
            self.skipped.append(report.nodeid)
        elif report.when == 'call' and report.passed:
            self.passed += 1


def execute(name, roots):
    lane = name.split('-')[0]
    entries = registry(lane, roots, selected=name)
    require(name in entries, 'unknown suite ' + name)
    row = entries[name]
    for item in row['fixtures']:
        side, path = item.split(':', 1)
        if path.endswith('requirements.lock'):
            for line in file(roots[side], path).read_text(encoding='utf8').splitlines():
                if line and not line.startswith('#'):
                    package, pin = line.split('==')
                    require(version(package) == pin, 'wrong SDK version ' + package)
    env = {k: v for k, v in os.environ.items() if k not in (
        'OBS_METRIC_CATALOG_PATH', 'PYTEST_ADDOPTS', 'PYTEST_PLUGINS', 'SPL_PLATFORM', 'SPL_APP')}
    env['PYTEST_DISABLE_PLUGIN_AUTOLOAD'] = '1'
    if lane == 'J':
        env.update(SPL_PLATFORM=str(roots['P']), SPL_APP=str(roots['A']))
    subprocess.run([sys.executable, '-I', '-B', '-X', 'utf8', HERE / 'suite.py', '_pytest',
                    *row['tests']], cwd=roots[lane], env=env, check=True)


def run_pytest(paths):
    import pytest
    results = Results()
    require(paths, 'empty test collection')
    # AppContainer can deny access to the Windows NUL device used by fd capture.
    capture = []
    try:
        with open(os.devnull):
            pass
    except PermissionError:
        import tempfile
        log = tempfile.TemporaryDirectory()
        capture = ['-s', '--log-file', str(Path(log.name) / 'pytest.log')]
    code = pytest.main([*capture, '-q', '-p', 'no:cacheprovider', '--import-mode=importlib', *paths], plugins=[results])
    require(code == 0, f'pytest exit {code} (5 = empty collection)')
    require(results.passed > 0 and not results.skipped, f'empty or skipped: {results.skipped}')


if __name__ == '__main__':
    if sys.argv[1:2] == ['_pytest']:
        run_pytest(sys.argv[2:])
        sys.exit(0)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('check', 'run'))
    parser.add_argument('name', nargs='?')
    parser.add_argument('--app', type=Path, help='explicit application checkout for joint checks')
    args = parser.parse_args()
    if args.app:
        app = args.app.resolve(strict=True)
        require(app != ROOT and (app / 'demo').is_dir() and not (app / 'observability').exists(),
                'expected independent application source')
        roots = {'P': ROOT, 'J': ROOT, 'A': app}
    if args.action == 'check':
        if args.app:
            for lane in 'PAJ':
                print(*registry(lane, roots, full=True))
            cases()
            java_cases(app)
        else:
            lane = 'A' if (ROOT / 'demo').is_dir() else 'P'
            print(*registry(lane, {lane: ROOT}))
            if lane == 'P':
                cases()
    else:
        require(args.name and args.name not in ('J-langchain', 'J-dify'), 'select a suite, use joint.py --mall for J')
        lane = args.name.split('-')[0]
        if lane != 'J':
            require(lane in ('P', 'A'), 'unknown lane')
            forbidden = ('demo',) if lane == 'P' else ('adapters', 'observability')
            require(not any((ROOT / p).exists() for p in forbidden), 'independent task sees foreign sources')
            execute(args.name, {lane: ROOT})
        else:
            require(args.app, 'joint test requires --app')
            execute(args.name, roots)
