"""Observe original subprocess stdout without replacing tool output or business state."""
import atexit
import hashlib
import json
import os
from pathlib import Path
import sys
import time

_original = sys.stdout
_capture = bytearray()
_started = time.time_ns()

class _Bytes:
    def write(self, value):
        _capture.extend(value)
        return _original.buffer.write(value)
    def __getattr__(self, name): return getattr(_original.buffer, name)

class _Text:
    buffer = _Bytes()
    def write(self, value):
        _capture.extend(value.encode(_original.encoding or 'utf-8', errors='replace'))
        return _original.write(value)
    def __getattr__(self, name): return getattr(_original, name)

sys.stdout = _Text()

@atexit.register
def save():
    folder = os.environ.get('I18N_PYTHON_PROBE_DIR')
    if not folder: return
    target = Path(folder); target.mkdir(parents=True, exist_ok=True)
    script = Path(sys.argv[0]).resolve()
    record = {'argv': sys.argv, 'cwd': os.getcwd(), 'script_sha256': hashlib.sha256(script.read_bytes()).hexdigest() if script.is_file() else None,
              'started_ns': _started, 'ended_ns': time.time_ns(), 'stdout': _capture.decode('utf-8', errors='replace'),
              'layer': 'Observed original stdout; no business decisions supplied by fixture'}
    (target / (str(_started) + '-' + str(os.getpid()) + '.json')).write_text(json.dumps(record, ensure_ascii=False, indent=2), encoding='utf-8')
