"""WP-7 regression gates. Run after a clean adapter reactor package."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
from xml.etree import ElementTree as ET
from zipfile import ZipFile
from io import BytesIO

ROOT = Path(__file__).resolve().parents[2]
ADAPTER = ROOT / "demo/mobile-bank-jiuwen-java/adapter"
SDK = ADAPTER / "owned-sdk/wp7"
spec = importlib.util.spec_from_file_location("wp7_verify", SDK / "verify.py")
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def rejected(jar, receipt, reason):
    try:
        release.check(jar, receipt, ADAPTER)
    except ValueError as exc:
        if reason in str(exc):
            return
        raise
    raise AssertionError(f"accepted {reason}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("repository", type=Path)
    args = parser.parse_args()
    repo = args.repository
    receipt = repo / "wp7-sdk.json"
    for name, pin in json.loads((SDK / "sources.json").read_text()).items():
        require(hashlib.sha256((SDK / (name + ".patch")).read_bytes()).hexdigest()
                == pin["patch_sha256"], name)
    for group in ("com/bankdemo", "com/openjiuwen/example"):
        require(not list((repo / group).rglob("*.jar")), f"preinstalled dependency in {group}")
    pom = ET.parse(ADAPTER / "pom.xml")
    revision = pom.findtext("{*}properties/{*}revision")
    modules = {m.text for m in pom.findall("{*}modules/{*}module")}
    require(modules == {*release.BANK, "workflow-bank"}, "unexpected reactor")
    for module in modules:
        child = ET.parse(ADAPTER / module / "pom.xml")
        for dep in child.findall("{*}dependencies/{*}dependency"):
            if dep.findtext("{*}groupId") in ("com.bankdemo.jiuwen", "com.openjiuwen"):
                require(dep.find("{*}version") is None, f"private version in {module}")
    bank = ADAPTER / "workflow-bank/target" / f"workflow-bank-{revision}.jar"
    actual = release.check(bank, receipt, ADAPTER)
    with tempfile.TemporaryDirectory() as tmp:
        bad = Path(tmp) / "bank.jar"
        with ZipFile(bad, "w") as out:
            out.writestr("BOOT-INF/lib/business-result-legacy.jar", b"unexpected")
        rejected(bad, receipt, "Unexpected")
        with ZipFile(bad, "w") as out:
            out.writestr("BOOT-INF/classes/empty", b"")
        rejected(bad, receipt, "Missing dependencies")
        core = next(name for name in actual if name.startswith("agent-core-java-"))
        with ZipFile(bad, "w") as out:
            out.writestr("BOOT-INF/lib/" + core, b"not the source build")
        rejected(bad, receipt, "Not the SDK source build")
        with ZipFile(bank) as app, ZipFile(bad, "w") as out:
            key = "BOOT-INF/lib/business-result-" + revision + ".jar"
            out.writestr(key, app.read(key) + b"drift")
        rejected(bad, receipt, "Not the reactor artifact")
        # An unrelated dependency name must not bypass the acceptance-only class guard.
        trace_filter = "com/openjiuwen/example/bankintent/runtime/A2aAuthObservationFilter.class"
        with ZipFile(bad, "w") as out:
            out.writestr("BOOT-INF/classes/" + trace_filter, b"forbidden")
        rejected(bad, receipt, "Acceptance-only")
        payload = BytesIO()
        with ZipFile(payload, "w") as dep:
            dep.writestr(trace_filter, b"forbidden")
        with ZipFile(bad, "w") as out:
            out.writestr("BOOT-INF/lib/unrelated.jar", payload.getvalue())
        rejected(bad, receipt, "Acceptance-only")
        with ZipFile(bad, "w") as out:
            out.writestr("BOOT-INF/classes/application-feat043-mtls.yml", b"fixture")
        rejected(bad, receipt, "Acceptance-only")
    print(f"PASS {len(actual)} embedded artifacts, seven rejection cases, no preinstalled bank JARs")


if __name__ == "__main__":
    main()
