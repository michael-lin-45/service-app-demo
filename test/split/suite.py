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
PATTERN = re.compile(r'^\|\s*[*\x60]*(TC-SPL-\w+-\d+|TOK-\w\d+|[A-Z0-9]+-(?:D-)?\d+)[*\x60]*\s*\|')
EXPECTED = {'SPL': 36, 'TOK': 63, 'LangChain': 140, 'Dify': 132}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def file(root, path):
    p = (root / path).resolve()
    require(p.is_relative_to(root) and p.is_file(), f'missing or external file: {path}')
    return p


def registry(lane, roots, full=False):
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
    return ids


def cases():
    with (HERE / 'cases.tsv').open(encoding='utf8', newline='') as stream:
        rows = list(csv.DictReader(stream, delimiter='\t'))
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
    entries = registry(lane, roots)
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
    code = pytest.main(['-q', '-p', 'no:cacheprovider', '--import-mode=importlib', *paths], plugins=[results])
    require(code == 0, f'pytest exit {code} (5 = empty collection)')
    require(results.passed > 0 and not results.skipped, f'empty or skipped: {results.skipped}')


if __name__ == '__main__':
    if sys.argv[1:2] == ['_pytest']:
        run_pytest(sys.argv[2:])
        sys.exit(0)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('check', 'run'))
    parser.add_argument('name', nargs='?')
    args = parser.parse_args()
    if args.action == 'check':
        for lane in 'PAJ':
            print(*registry(lane, dict.fromkeys('PAJ', ROOT), full=True))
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
            execute(args.name, dict.fromkeys('PAJ', ROOT))
