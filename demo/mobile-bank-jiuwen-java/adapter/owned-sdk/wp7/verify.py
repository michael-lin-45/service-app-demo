"""Reject old or mixed bank artifacts before staging a Workflow Bank release."""
import argparse
import hashlib
from io import BytesIO
import json
from pathlib import Path
from xml.etree import ElementTree as ET
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
ADAPTER = HERE.parents[1]
BANK = {
    "bank-tools": "com/openjiuwen/example/bankintent/agent/BankTools.class",
    "business-result": "com/bankdemo/jiuwen/result/BankBusinessResultCaptureFactory.class",
    "genai-metrics": "com/bankdemo/jiuwen/result/meter/OwnedSdkNativeMeterSource.class",
}
SDK = {
    "jiuwen.core.version": ["agent-core-java"],
    "jiuwen.runtime.version": ["agent-service-" + s for s in
                                ("app", "spec", "adapters-common", "adapters-agentcore")],
    "jiuwen.agentcore-ext.version": ["agent-core-ext-intent-suite", "agent-core-ext-tool-guardrail",
                                     "agent-service-spec-ext", "agent-service-adapters-agentcore-ext"],
}


def sha(data):
    return hashlib.sha256(data).hexdigest()


# The read-only FEAT-043 harness intentionally records the request header and body.
# Keep it and its test profiles outside executable bank releases.
ACCEPTANCE_ONLY = {
    "A2aAuthObservationFilter.class", "A2aSecurityObservationConfig.class",
    "application-feat043.yml", "application-feat043-mtls.yml",
}


def reject_acceptance_files(archive):
    for name in archive.namelist():
        if name.rsplit("/", 1)[-1] in ACCEPTANCE_ONLY:
            raise ValueError(f"Acceptance-only resource in Workflow Bank: {name}")


def check(jar, sdk_receipt=None, reactor=None):
    props = ET.parse(ADAPTER / "pom.xml").find("{*}properties")
    revision = props.findtext("{*}revision")
    expected = {f"{name}-{revision}.jar": name for name in BANK}
    for key, names in SDK.items():
        version = props.findtext("{*}" + key)
        expected.update({f"{name}-{version}.jar": name for name in names})
    receipt = None
    if sdk_receipt:
        receipt = json.loads(sdk_receipt.read_text(encoding="utf8"))
        if receipt["sources"] != sha((HERE / "sources.json").read_bytes()):
            raise ValueError("SDK receipt is for a different release or source patch")
    result = {}
    with ZipFile(jar) as app:
        reject_acceptance_files(app)
        for entry in app.infolist():
            if not entry.filename.startswith("BOOT-INF/lib/"):
                continue
            name = entry.filename.removeprefix("BOOT-INF/lib/")
            if not name.endswith(".jar"):
                continue
            if not name.startswith(
                    ("agent-core-", "agent-service-", "bank-", "business-result-", "genai-metrics-")):
                with ZipFile(BytesIO(app.read(entry))) as library:
                    reject_acceptance_files(library)
                continue
            if name not in expected or name in result:
                raise ValueError(f"Unexpected or duplicate bank dependency {name}")
            artifact = expected[name]
            data = app.read(entry)
            result[name] = sha(data)
            if artifact not in BANK and receipt and result[name] != receipt["jars"].get(name):
                raise ValueError(f"Not the SDK source build: {name}")
            with ZipFile(BytesIO(data)) as nested:
                reject_acceptance_files(nested)
                if artifact in BANK and BANK[artifact] not in nested.namelist():
                    raise ValueError(f"Missing {BANK[artifact]} in {name}")
            if artifact in BANK:
                if reactor and data != (reactor / artifact / "target" / name).read_bytes():
                    raise ValueError(f"Not the reactor artifact: {name}")
    missing = expected.keys() - result.keys()
    if missing:
        raise ValueError(f"Missing dependencies: {sorted(missing)}")
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("--sdk-receipt", type=Path)
    parser.add_argument("--reactor", type=Path)
    args = parser.parse_args()
    print(json.dumps(check(args.jar, args.sdk_receipt, args.reactor), indent=2, sort_keys=True))
