#!/usr/bin/env python3
"""Replay r2 closeout checks; write actual command exits to the closure audit."""
import datetime
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
AUDIT = ROOT / "docs/agents/audit/20261105-r2"
OUT = AUDIT / "closure"
ENV = dict(os.environ, GIT_OPTIONAL_LOCKS="0")

def digest(data):
    return hashlib.sha256(data).hexdigest()

def run(command, cwd=ROOT):
    started = datetime.datetime.now(datetime.timezone.utc).isoformat()
    result = subprocess.run(command, cwd=cwd, capture_output=True, text=True, encoding="utf-8", env=ENV)
    record = {"command": command, "cwd": str(cwd), "started_at_utc": started, "exit": result.returncode, "stdout": result.stdout, "stderr": result.stderr}
    records.append(record)
    if result.returncode:
        raise RuntimeError("Command failed: " + " ".join(command) + "\n" + result.stdout + result.stderr)
    return result

records = []
report = {"evidence_class": "IMPLEMENTER_SELF_TEST", "commands": records, "source_policy_changed": False}
try:
    OUT.mkdir(parents=True, exist_ok=True)
    tests = run([sys.executable, "-X", "utf8", "-m", "unittest", "discover", "-s", "scripts/agents", "-p", "test_*.py", "-v"])
    match = re.search(r"Ran (\d+) tests", tests.stdout + tests.stderr)
    if not match or int(match.group(1)) != 19:
        raise RuntimeError("Unexpected r2 test count")
    print("TESTS PASS count=19 exit=0", flush=True)
    targets = json.loads((AUDIT / "R2-TARGETS.json").read_text(encoding="utf-8"))
    counts = []
    for target in targets:
        root = Path(target["root"])
        script = ROOT / "scripts/agents/rules_gen.py" if target["profile"] == "global" else root / "scripts/agents/rules_gen.py"
        cmd = [sys.executable, "-X", "utf8", str(script), "--root", str(root), "--profile", target["profile"], "--check"]
        if target.get("drafts"):
            cmd.append("--drafts")
        result = run(cmd, ROOT if target["profile"] == "global" else root)
        count = int(re.search(r"CHECK PASS files=(\d+)", result.stdout).group(1))
        counts.append({"root": str(root), "profile": target["profile"], "files": count, "exit": result.returncode})
        print(result.stdout.strip(), flush=True)
    if sum(t["files"] for t in counts) != 215:
        raise RuntimeError("Unexpected managed-file total")
    report["managed_targets"] = counts
    report["managed_file_denominator"] = "sum of each target's manifest records plus that manifest itself"
    run([sys.executable, "-X", "utf8", "scripts/agents/restore_rules.py", "--receipt", "docs/agents/audit/20261105-r2/DEPLOYMENT.json", "--check"])
    ledger = json.loads((ROOT / "docs/agents/MIGRATION.json").read_text(encoding="utf-8"))
    dispositions = {}
    for item in ledger["project"]:
        value = item["v4_disposition"]
        dispositions[value] = dispositions.get(value, 0) + 1
    if dispositions != {"保留": 29, "迁移": 8, "取代": 3, "部分迁移": 2}:
        raise RuntimeError("Disposition accounting mismatch")
    if len(ledger["global44"]) != 44:
        raise RuntimeError("Global accounting mismatch")
    for item in ledger["global44"]:
        if item.get("status") != "SOURCE_LOCATED" or item.get("behavior_status") != "NOT_RUN":
            raise RuntimeError("Unscoped or empty status: " + item["id"])
        ev = item["evidence"]
        source = (ROOT / ev["source"]).read_bytes()
        if digest(source) != ev["source_sha256"] or source.decode("utf-8").splitlines()[ev["line"] - 1] != ev["anchor"]:
            raise RuntimeError("Clause anchor drift: " + item["id"])
    report["ledger"] = {"project_dispositions": dispositions, "project_total": 42, "global_total": 44, "global_status": "SOURCE_LOCATED", "behavior": "NOT_RUN"}
    pairs = [(ROOT / "docs/agents/drafts/codex/AGENTS.global.md", Path.home() / ".codex/AGENTS.md"), (ROOT / "docs/agents/drafts/trae/user_rules.md", Path.home() / ".trae-cn/user_rules.md"), (ROOT / "docs/agents/references/shell-escaping.md", Path.home() / ".codex/reference/shell-escaping.md")]
    report["outside_repo_comparisons"] = []
    for expected, live in pairs:
        left, right = expected.read_bytes(), live.read_bytes()
        same = left == right
        report["outside_repo_comparisons"].append({"source": str(expected), "deployed": str(live), "source_sha256": digest(left), "deployed_sha256": digest(right), "source_lines": len(left.decode("utf-8").splitlines()), "deployed_lines": len(right.decode("utf-8").splitlines()), "source_bytes": len(left), "deployed_bytes": len(right), "conclusion": "一致" if same else "已漂移"})
        if not same:
            raise RuntimeError("Deployed file drift")
    report["outside_repo_conclusion"] = "一致"
    for patterns in [[], ["docs/agents/**/*.md"], ["docs/agents/**/*.mdc"]]:
        run([sys.executable, "-X", "utf8", "scripts/observability/table_pipe_audit.py", *patterns])
    report["status"] = "PASS"
    print("CLOSEOUT PASS managed=215 global44=SOURCE_LOCATED outside=一致", flush=True)
except (OSError, RuntimeError, ValueError, KeyError, AttributeError) as error:
    report["status"] = "FAIL"
    report["error"] = str(error)
    print(str(error), file=sys.stderr)
finally:
    report["recorded_at_utc"] = datetime.datetime.now(datetime.timezone.utc).isoformat()
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "VALIDATION.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
sys.exit(0 if report.get("status") == "PASS" else 1)
