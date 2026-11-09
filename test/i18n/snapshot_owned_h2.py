"""Copy an explicitly stopped owned H2 database, then read it without SQL writes."""
import argparse
import csv
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import time
import zipfile

ROOT = Path(__file__).resolve().parents[2]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--obs-run', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--security-probe', type=Path, required=True)
    args = parser.parse_args()
    folder = args.out.resolve()
    owned = args.obs_run.resolve(strict=True)
    if not folder.is_relative_to((ROOT / 'tmp/test').resolve()) or not owned.is_relative_to((ROOT / 'tmp/test').resolve()):
        parser.error('Only this checkout test directories are allowed')
    stopped = json.loads((owned / 'exit.json').read_text(encoding='utf-8'))
    assert all(p['stopped'] for p in stopped['processes']), 'Owned backend must stop before copying the database'
    folder.mkdir(parents=True, exist_ok=False)
    original = owned / 'observability.mv.db'
    copied = folder / 'storage.mv.db'
    shutil.copy2(original, copied)
    source = json.loads((owned / 'source.json').read_text(encoding='utf-8'))
    with zipfile.ZipFile(source['jar']) as archive:
        entry, = [name for name in archive.namelist() if name.startswith('BOOT-INF/lib/h2-') and name.endswith('.jar')]
        driver = folder / Path(entry).name
        driver.write_bytes(archive.read(entry))
    csv_path = folder / 'spans.csv'
    sql = "CALL CSVWRITE('%s', 'SELECT trace_id,span_id,parent_span_id,operation_name,attributes FROM spans', 'charset=UTF-8');" % csv_path.as_posix().replace("'", "''")
    argv = [shutil.which('java'), '-Xmx256m', '-cp', str(driver), 'org.h2.tools.Shell',
            '-url', 'jdbc:h2:file:' + (folder / 'storage').as_posix() + ';MODE=MySQL;DATABASE_TO_LOWER=TRUE;IFEXISTS=TRUE;ACCESS_MODE_DATA=r',
            '-user', 'sa', '-password', '', '-sql', sql]
    tick = time.monotonic()
    run = subprocess.run(argv, capture_output=True, encoding='utf-8', errors='replace', timeout=60,
                         creationflags=subprocess.CREATE_NO_WINDOW)
    (folder / 'native.log').write_text(run.stdout + '\n' + run.stderr, encoding='utf-8')
    result = {'native_exit': run.returncode, 'seconds': time.monotonic() - tick, 'status': 'FAIL',
              'original_sha256': hashlib.sha256(original.read_bytes()).hexdigest(),
              'copy_sha256': hashlib.sha256(copied.read_bytes()).hexdigest(), 'argv': argv}
    try:
        assert run.returncode == 0 and csv_path.exists(), 'Read-only raw database export failed'
        with csv_path.open(encoding='utf-8', newline='') as stream:
            rows = list(csv.DictReader(stream))
        probe = json.loads(args.security_probe.read_text(encoding='utf-8'))
        trace = probe['traces']['governed']
        row = next(row for row in rows if row['trace_id'] == trace and row['operation_name'] == 'L0-DomainRouter')
        attributes = json.loads(row['attributes'])
        assert attributes['display.name'] == probe['attributes']['display.name']
        assert attributes['display.locale'] == 'en-US'
        assert not any(key in attributes for key in ['unknown.fixture', 'password', 'ai.io.prompt'])
        counts = {}
        for row in rows:
            locale = json.loads(row['attributes'] or '{}').get('display.locale', 'absent')
            counts[locale] = counts.get(locale, 0) + 1
        assert counts.get('en-US', 0) and counts.get('zh-CN', 0), 'Real two-language records missing from raw H2'
        result.update(status='PASS', rows=len(rows), display_locale_counts=counts, probe_trace=trace,
                      layer='raw persisted H2 from actual stopped backend, copied then queried read-only')
    except Exception as failure:
        result['failure'] = str(failure)
    (folder / 'result.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
    print(json.dumps({k: result.get(k) for k in ['status', 'native_exit', 'rows', 'display_locale_counts', 'failure']}))
    return 0 if result['status'] == 'PASS' else 1


if __name__ == '__main__':
    raise SystemExit(main())
