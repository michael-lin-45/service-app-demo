"""A02-W1: requeue one frozen entry in a new verified copy; never dispatch a worker.

The Java child's successful exit is only one prerequisite. A separate post seal,
full database comparison and durable create-only receipt are required for success.
After child invocation, incomplete audit is UNCERTAIN and must not be retried.
"""
import argparse
from contextlib import closing
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import sqlite3
import stat
import subprocess
import sys
import zipfile

_BACKUP_SPEC = importlib.util.spec_from_file_location(
    "strict_copy_owned_backup", Path(__file__).with_name("backup-jiuwen-outbox.py"))
_BACKUP = importlib.util.module_from_spec(_BACKUP_SPEC)
_BACKUP_SPEC.loader.exec_module(_BACKUP)
seal = _BACKUP.seal  # Fixed repository implementation, never supplied by an argument/environment.

TABLES = ("session_event_outbox", "session_event_sequence")
ENTRY_KEYS = {"producer", "sessionId", "turnId", "sequence", "eventId", "payloadSha256", "expectedStatus",
              "expectedReason", "oldAttempt", "oldCreatedAt", "oldNextAttemptAt", "oldLeaseUntil", "nowMs"}
PLAN_KEYS = {"version", "entry", "sourceDatabase", "sourceTablesSha256"}
CLASSPATH_KEYS = {"version", "classpath", "commandClassSha256", "maintenanceClassSha256"}
INTENT_KEYS = {"version", "entry", "sourceDatabase", "beforeManifestSha256", "workManifestSha256",
               "workDatabaseSha256", "commandClassSha256", "maintenanceClassSha256"}
RECEIPT_KEYS = {"entry", "oldAttempt", "oldError", "oldCreatedAt", "oldNextAttemptAt", "oldLeaseUntil",
                "newStatus", "newNextAttemptAt", "newLeaseUntil"}
CLASS_ROOT = "com/openjiuwen/service/adapters/agentcore/ext/middleware/otel/session/"
COMMAND_CLASS = CLASS_ROOT.replace("/", ".") + "SessionOutboxRequeueCommand"
CLASS_FILES = {"commandClassSha256": CLASS_ROOT + "SessionOutboxRequeueCommand.class",
               "maintenanceClassSha256": CLASS_ROOT + "SessionOutboxMaintenance.class"}


class WrapperFailure(RuntimeError):
    """Only stable codes cross the operational boundary; no SQL/payload exception chain."""


def _require(condition):
    if not condition:
        raise ValueError("STRICT_COPY_PRECONDITION_FAILED")


def _sha(data):
    return hashlib.sha256(data).hexdigest()


def _json_default(value):
    if isinstance(value, bytes):
        return {"blob_hex": value.hex()}
    raise ValueError("UNSUPPORTED_DATABASE_VALUE")


def _encoded(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"),
                      allow_nan=False, default=_json_default).encode("utf-8")


def _pairs(pairs):
    result = {}
    for key, value in pairs:
        _require(key not in result)
        result[key] = value
    return result


def _invalid_constant(value):
    raise ValueError("NON_JSON_NUMBER")


def _json(data):
    return json.loads(data.decode("utf-8"), object_pairs_hook=_pairs, parse_constant=_invalid_constant)


def _keys(value, expected):
    _require(type(value) is dict and set(value) == expected)


def _hash_value(value):
    _require(type(value) is str and re.fullmatch("[0-9a-f]{64}", value) is not None)
    return value


def _safe_path(value, *, kind=None, must_exist=True):
    raw = os.fspath(value)
    _require(type(raw) is str and raw and not any(p in (".", "..") for p in raw.replace("\\", "/").split("/")))
    # Offline local files only. UNC/device forms can alias paths or initiate network probes.
    _require(not raw.startswith(("\\\\", "//")))
    path = Path(raw).absolute()
    if os.name == "nt":
        reserved = {"CON", "PRN", "AUX", "NUL"} | {prefix+str(number) for prefix in ("COM", "LPT") for number in range(1,10)}
        for component in path.parts[1:]:
            _require(":" not in component and component.rstrip(" .") == component
                     and component.split(".",1)[0].upper() not in reserved)
    parts = list(reversed(path.parents)) + [path]
    for index, part in enumerate(parts):
        if not os.path.lexists(part):
            _require(not must_exist and index == len(parts)-1)
            continue
        info = part.lstat()
        _require(not stat.S_ISLNK(info.st_mode) and not (getattr(info, "st_file_attributes", 0) & 0x400))
        if stat.S_ISREG(info.st_mode):
            _require(info.st_nlink == 1)
        else:
            _require(stat.S_ISDIR(info.st_mode))
    _require(path == path.resolve(strict=must_exist))
    if must_exist:
        if kind == "file": _require(path.is_file())
        if kind == "directory": _require(path.is_dir())
    return path


def _read_bound_file(path, expected):
    path = _safe_path(path, kind="file")
    data = path.read_bytes()
    _require(_sha(data) == _hash_value(expected))
    return path, data


def _create_file(path, data):
    path = _safe_path(path, must_exist=False)
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_BINARY", 0)
    with os.fdopen(os.open(path, flags, 0o600), "wb") as output:
        output.write(data)
        output.flush()
        os.fsync(output.fileno())
    _require(_safe_path(path, kind="file").read_bytes() == data)
    return _sha(data)


def _entry(value):
    _keys(value, ENTRY_KEYS)
    for name in ("producer", "sessionId", "turnId", "eventId"):
        _require(type(value[name]) is str and value[name].strip() and len(value[name]) <= 1024)
    for name in ("sequence", "oldAttempt", "oldCreatedAt", "oldNextAttemptAt", "oldLeaseUntil", "nowMs"):
        _require(type(value[name]) is int and 0 <= value[name] <= 2**63-1)
    _require(value["sequence"] > 0)
    _hash_value(value["payloadSha256"])
    _require(value["expectedStatus"] == "DEAD" and type(value["expectedStatus"]) is str)
    _require(type(value["expectedReason"]) is str and
             re.fullmatch("[A-Z0-9_.:-]{1,96}", value["expectedReason"]) is not None)


def _tree_files(directory):
    files = {}
    def visit(parent):
        with os.scandir(parent) as entries:
            children = sorted(entries, key=lambda item: item.name)
        for item in children:
            path = _safe_path(item.path)
            if path.is_dir():
                visit(path)
            else:
                _require(path.is_file())
                files[path.relative_to(directory).as_posix()] = _sha(path.read_bytes())
    visit(directory)
    return files


def _jar_policy(archive, names):
    # JDK JAR indexes can discover additional JARs even without manifest Class-Path.
    _require(not any(name.casefold() == "meta-inf/index.list" for name in names))
    # The JVM can follow a manifest Class-Path beyond the explicitly sealed list.
    # Unfold bytes before interpreting headers: a continuation can split a value.
    manifests = [name for name in names if name.casefold() == "meta-inf/manifest.mf"]
    _require(len(manifests) <= 1)
    for name in manifests:
        physical = archive.read(name).replace(b"\r\n", b"\n").replace(b"\r", b"\n").split(b"\n")
        logical = []
        for line in physical:
            if line.startswith(b" "):
                _require(logical and logical[-1])
                logical[-1] += line[1:]
            else:
                logical.append(line)
        for line in logical:
            if not line:
                continue
            key, colon, value = line.partition(b":")
            _require(colon and re.fullmatch(rb"[A-Za-z0-9_-]+", key) and value.startswith(b" "))
            if key.lower() == b"class-path":
                _require(not value.strip())
    # The approved SHA names the base class bytes, never a runtime-selected override.
    # Ordinary multi-release third-party classes remain supported.
    targets = set(CLASS_FILES.values())
    for name in names:
        if name.startswith("META-INF/versions/"):
            version, separator, relative = name[len("META-INF/versions/"):].partition("/")
            _require(not (separator and re.fullmatch("[0-9]+", version) and relative in targets))


def _classpath(value):
    _keys(value, CLASSPATH_KEYS)
    _require(value["version"] == "outbox-requeue-classpath/v1")
    for name in CLASS_FILES: _hash_value(value[name])
    _require(type(value["classpath"]) is list and len(value["classpath"]) > 0)
    paths, found = [], {name: [] for name in CLASS_FILES}
    for item in value["classpath"]:
        _keys(item, {"path", "sha256"})
        _require(type(item["path"]) is str and Path(item["path"]).is_absolute())
        _require(os.pathsep not in item["path"] and "*" not in item["path"])
        path = _safe_path(item["path"])
        _require(not any(path.samefile(old) for old in paths))
        paths.append(path)
        if path.is_dir():
            files = _tree_files(path)
            actual = _sha(_encoded(files))
            for key, relative in CLASS_FILES.items():
                if relative in files: found[key].append(files[relative])
        else:
            _require(path.suffix.lower() == ".jar")
            actual = _sha(path.read_bytes())
            with zipfile.ZipFile(path) as archive:
                names = archive.namelist()
                _jar_policy(archive, names)
                for key, relative in CLASS_FILES.items():
                    _require(names.count(relative) <= 1)
                    if relative in names: found[key].append(_sha(archive.read(relative)))
        _require(actual == _hash_value(item["sha256"]))
    for key in CLASS_FILES:
        _require(found[key] == [value[key]])
    return os.pathsep.join(str(path) for path in paths)


def _snapshot(database):
    database = _safe_path(database, kind="file")
    with closing(sqlite3.connect(database.as_uri()+"?mode=ro", uri=True, timeout=0)) as db:
        db.execute("BEGIN")
        _require(db.execute("PRAGMA quick_check").fetchall() == [("ok",)])
        _require(tuple(row[0] for row in db.execute("SELECT name FROM sqlite_master WHERE type='table' ORDER BY name")) == TABLES)
        result = {"schema": db.execute("SELECT type,name,tbl_name,rootpage,sql FROM sqlite_master ORDER BY type,name").fetchall()}
        for table in TABLES:
            cursor = db.execute('SELECT * FROM "'+table+'"')
            names = [item[0] for item in cursor.description]
            _require(len(set(names)) == len(names))
            result[table] = sorted([dict(zip(names, row)) for row in cursor.fetchall()], key=_encoded)
        db.rollback()
    return result


def _database_image(database):
    image = {}
    for suffix in ("", "-wal", "-journal", "-shm"):
        path = Path(str(database)+suffix)
        if os.path.lexists(path):
            path = _safe_path(path, kind="file")
            # SQLite read marks in shared memory are not committed database data.
            if suffix != "-shm": image[suffix] = _sha(path.read_bytes())
    return image


def _sealed(directory):
    directory = _safe_path(directory, kind="directory")
    database = _safe_path(directory/"root-outbox.db", kind="file")
    raw = _safe_path(directory/"backup-manifest.json", kind="file").read_bytes()
    manifest = _json(raw)
    _keys(manifest, {"version", "tables", "database_sha256"})
    _require(type(manifest["version"]) is int and manifest["version"] == 2)
    _keys(manifest["tables"], set(TABLES))
    _require(_hash_value(manifest["database_sha256"]) == _sha(database.read_bytes()))
    return database, manifest, _sha(raw)


def _target(before, entry):
    rows = [row for row in before["session_event_outbox"] if row.get("event_id") == entry["eventId"]]
    _require(len(rows) == 1)
    row = rows[0]
    for column, key in {"session_id":"sessionId", "sequence_no":"sequence", "status":"expectedStatus",
                        "last_error":"expectedReason", "attempt":"oldAttempt", "created_at":"oldCreatedAt",
                        "next_attempt_at":"oldNextAttemptAt", "lease_until":"oldLeaseUntil"}.items():
        _require(column in row and type(row[column]) is type(entry[key]) and row[column] == entry[key])
    _require(type(row.get("event_json")) is str and _sha(row["event_json"].encode("utf-8")) == entry["payloadSha256"])
    payload = _json(row["event_json"].encode("utf-8"))
    _require(type(payload) is dict)
    for key, expected in {"producer":entry["producer"], "session_id":entry["sessionId"], "turn_id":entry["turnId"],
                          "sequence":entry["sequence"], "event_id":entry["eventId"]}.items():
        _require(type(payload.get(key)) is type(expected) and payload[key] == expected)


def _child_receipt(path, entry, intent_sha, classpath):
    raw = _safe_path(path, kind="file").read_bytes()
    child = _json(raw)
    _keys(child, {"version", "intentSha256", "receipt", "commandClassSha256", "maintenanceClassSha256"})
    _require(child["version"] == "outbox-copy-requeue-child/v1" and child["intentSha256"] == intent_sha)
    for key in CLASS_FILES: _require(child[key] == classpath[key])
    receipt = child["receipt"]
    _keys(receipt, RECEIPT_KEYS)
    _entry(receipt["entry"])
    _require(receipt["entry"] == entry)
    for key in ("oldAttempt", "oldCreatedAt", "oldNextAttemptAt", "oldLeaseUntil"):
        _require(type(receipt[key]) is int and receipt[key] == entry[key])
    _require(receipt["oldError"] == entry["expectedReason"] and type(receipt["oldError"]) is str)
    _require(receipt["newStatus"] == "PENDING" and type(receipt["newStatus"]) is str)
    _require(type(receipt["newNextAttemptAt"]) is int and receipt["newNextAttemptAt"] == entry["nowMs"])
    _require(type(receipt["newLeaseUntil"]) is int and receipt["newLeaseUntil"] == 0)
    return _sha(raw)


def _expected_after(before, entry):
    expected = {"schema": before["schema"], "session_event_sequence": before["session_event_sequence"],
                "session_event_outbox": [dict(row) for row in before["session_event_outbox"]]}
    for row in expected["session_event_outbox"]:
        if row["event_id"] == entry["eventId"]:
            row.update(status="PENDING", next_attempt_at=entry["nowMs"], lease_until=0, last_error=None)
    expected["session_event_outbox"].sort(key=_encoded)
    return expected


def _perform(plan_file, plan_sha256, classpath_manifest, classpath_manifest_sha256, run_directory, java, state):
    plan_file, plan_raw = _read_bound_file(plan_file, plan_sha256)
    cp_file, cp_raw = _read_bound_file(classpath_manifest, classpath_manifest_sha256)
    plan, classpath = _json(plan_raw), _json(cp_raw)
    _keys(plan, PLAN_KEYS)
    _require(plan["version"] == "outbox-copy-requeue-plan/v1")
    _entry(plan["entry"])
    _hash_value(plan["sourceTablesSha256"])
    _require(type(plan["sourceDatabase"]) is str and Path(plan["sourceDatabase"]).is_absolute())
    source = _safe_path(plan["sourceDatabase"], kind="file")
    classpath_text = _classpath(classpath)
    run = _safe_path(run_directory, must_exist=False)
    _require(not os.path.lexists(run))
    source_image, source_before = _database_image(source), _snapshot(source)
    run.mkdir(parents=False, exist_ok=False)
    _create_file(run/"plan.json", plan_raw)
    _create_file(run/"classpath-manifest.json", cp_raw)
    seal(source, run/"before")
    before_db, before_manifest, before_sha = _sealed(run/"before")
    _require(_sha(_encoded(before_manifest["tables"])) == plan["sourceTablesSha256"])
    seal(before_db, run/"work")
    work_db, work_manifest, work_sha = _sealed(run/"work")
    _require(before_manifest["tables"] == work_manifest["tables"])
    _require(not source.samefile(before_db) and not source.samefile(work_db) and not before_db.samefile(work_db))
    before = _snapshot(before_db)
    _require(before == source_before and _snapshot(work_db) == before)
    _target(before, plan["entry"])
    before_image = _database_image(before_db)
    intent = dict(version="outbox-copy-requeue-intent/v1", entry=plan["entry"], sourceDatabase=str(source),
                  beforeManifestSha256=before_sha, workManifestSha256=work_sha,
                  workDatabaseSha256=work_manifest["database_sha256"], commandClassSha256=classpath["commandClassSha256"],
                  maintenanceClassSha256=classpath["maintenanceClassSha256"])
    _keys(intent, INTENT_KEYS)
    intent_sha = _create_file(run/"intent.json", _encoded(intent))
    for name in ("child-receipt.json", "post", "receipt.json"):
        _require(not os.path.lexists(run/name))
    # All artifacts (not just the two classes) and both frozen external files are rechecked.
    _read_bound_file(plan_file, plan_sha256); _read_bound_file(cp_file, classpath_manifest_sha256)
    _require(_classpath(classpath) == classpath_text)
    _require(_database_image(source) == source_image and _snapshot(source) == source_before)
    _require(_database_image(before_db) == before_image)
    state["child_invoked"] = True
    child_environment = {key: value for key, value in os.environ.items()
                         if key.upper() not in {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH"}}
    result = subprocess.run([os.fspath(java), "-cp", classpath_text, COMMAND_CLASS, str(run), intent_sha],
                            capture_output=True, check=False, timeout=60, env=child_environment)
    _require(type(result.returncode) is int and result.returncode == 0)
    _read_bound_file(run/"intent.json", intent_sha)
    _read_bound_file(run/"plan.json", plan_sha256)
    _read_bound_file(run/"classpath-manifest.json", classpath_manifest_sha256)
    _read_bound_file(plan_file, plan_sha256); _read_bound_file(cp_file, classpath_manifest_sha256)
    _require(_classpath(classpath) == classpath_text)
    _require(_sha(_safe_path(run/"before/backup-manifest.json",kind="file").read_bytes()) == before_sha)
    _require(_sha(_safe_path(run/"work/backup-manifest.json",kind="file").read_bytes()) == work_sha)
    _require(_database_image(source) == source_image and _snapshot(source) == source_before)
    _require(_database_image(before_db) == before_image and _snapshot(before_db) == before)
    child_sha = _child_receipt(run/"child-receipt.json", plan["entry"], intent_sha, classpath)
    work_after = _snapshot(work_db)
    _require(work_after == _expected_after(before, plan["entry"]))
    seal(work_db, run/"post")
    post_db, post_manifest, post_sha = _sealed(run/"post")
    _require(_snapshot(post_db) == work_after)
    _require(_database_image(source) == source_image and _snapshot(source) == source_before)
    _require(_database_image(before_db) == before_image and _snapshot(before_db) == before)
    _require(_sha(_safe_path(run/"before/backup-manifest.json",kind="file").read_bytes()) == before_sha)
    _require(_sha(_safe_path(run/"work/backup-manifest.json",kind="file").read_bytes()) == work_sha)
    _require(_snapshot(work_db) == work_after)
    _read_bound_file(run/"intent.json", intent_sha)
    _read_bound_file(run/"plan.json", plan_sha256)
    _read_bound_file(run/"classpath-manifest.json", classpath_manifest_sha256)
    _read_bound_file(plan_file, plan_sha256); _read_bound_file(cp_file, classpath_manifest_sha256)
    _require(_classpath(classpath) == classpath_text)
    _require(_child_receipt(run/"child-receipt.json", plan["entry"], intent_sha, classpath) == child_sha)
    receipt = dict(version="outbox-copy-requeue-receipt/v1", status="COPY_REQUEUED", workerAck="NOT_RUN",
                   planSha256=plan_sha256, intentSha256=intent_sha, beforeManifestSha256=before_sha,
                   workManifestSha256=work_sha, postManifestSha256=post_sha, childReceiptSha256=child_sha,
                   commandClassSha256=classpath["commandClassSha256"], maintenanceClassSha256=classpath["maintenanceClassSha256"],
                   classpathManifestSha256=classpath_manifest_sha256, childExit=result.returncode)
    _create_file(run/"receipt.json", _encoded(receipt))
    return receipt


def requeue_copy(*, plan_file, plan_sha256, classpath_manifest, classpath_manifest_sha256, run_directory, java="java"):
    state = {"child_invoked": False}
    try:
        return _perform(plan_file, plan_sha256, classpath_manifest, classpath_manifest_sha256, run_directory, java, state)
    except BaseException:
        code = "OUTBOX_COPY_REQUEUE_UNCERTAIN" if state["child_invoked"] else "OUTBOX_COPY_REQUEUE_REJECTED"
    # Raising outside the except block also drops the raw exception __context__.
    raise WrapperFailure(code) from None


class _Parser(argparse.ArgumentParser):
    def error(self, message):
        raise ValueError("STRICT_COPY_ARGUMENTS_REQUIRED")


def main(argv=None):
    try:
        parser = _Parser(description=__doc__, add_help=False)
        parser.add_argument("--plan", required=True, dest="plan_file")
        parser.add_argument("--plan-sha256", required=True)
        parser.add_argument("--classpath-manifest", required=True)
        parser.add_argument("--classpath-manifest-sha256", required=True)
        parser.add_argument("--run-directory", required=True)
        parser.add_argument("--java", default="java")
        requeue_copy(**vars(parser.parse_args(argv)))
    except WrapperFailure as failure:
        print(str(failure), file=sys.stderr)
        return 2 if str(failure) == "OUTBOX_COPY_REQUEUE_UNCERTAIN" else 1
    except Exception:
        print("OUTBOX_COPY_REQUEUE_REJECTED", file=sys.stderr)
        return 1
    print("OUTBOX_COPY_REQUEUED")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
