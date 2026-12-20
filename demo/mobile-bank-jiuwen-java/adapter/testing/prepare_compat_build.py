"""Prepare isolated original and test-corrected bank reactors without writing upstream."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess

HERE = Path(__file__).resolve().parent
BANK = HERE.parents[1]


def pinned_bytes(path, digest):
    raw = path.read_bytes()
    # The two original pins were recorded with different checkout line endings.
    for data in (raw, raw.replace(b"\r\n", b"\n"), raw.replace(b"\r\n", b"\n").replace(b"\n", b"\r\n")):
        if hashlib.sha256(data).hexdigest() == digest:
            return data
    raise ValueError(f"SHA-256 mismatch: {path.name}")


def prepare(destination):
    pin = json.loads((HERE / "test-correction.json").read_text(encoding="utf-8"))
    vendor = (BANK / "VENDOR.md").read_text(encoding="utf-8")
    if not any(line.startswith("| agent-solution |") and pin["upstreamCommit"] in line
               for line in vendor.splitlines()):
        raise ValueError("Unexpected agent-solution snapshot")
    source = BANK / "upstream"
    relative = Path(pin["relativePath"])
    reactor = Path("bank-intent-acceptance-demo")
    if not relative.is_relative_to(reactor) or ".." in relative.parts or relative.name != "FastIntentSecurityTest.java":
        raise ValueError("Unexpected test path")
    if pin["correctionFile"] != relative.name:
        raise ValueError("Unexpected correction file")
    pinned_bytes(source / relative, pin["originalSha256"])
    correction = pinned_bytes(HERE / relative.name, pin["correctionSha256"])
    repo = Path(subprocess.check_output(["git", "-C", HERE, "rev-parse", "--show-toplevel"],
                                        text=True).strip())
    target = (repo / "tmp/test" / destination).resolve()
    if not target.is_relative_to(repo / "tmp/test") or target == repo / "tmp/test":
        raise ValueError("Use a new directory beneath tmp/test")
    files = subprocess.check_output(["git", "-C", source, "ls-files", "-z", "--", reactor])
    tracked = [Path(name.decode("utf-8")) for name in files.split(b"\0") if name]
    if relative not in tracked or reactor / "pom.xml" not in tracked:
        raise ValueError("Incomplete upstream checkout")
    target.mkdir(parents=True, exist_ok=False)
    original = target / "original"
    corrected = target / "corrected"
    for path in tracked:
        (original / path).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source / path, original / path)
    pinned_bytes(original / relative, pin["originalSha256"])
    shutil.copytree(original, corrected)
    (corrected / relative).write_bytes(correction)
    print(f"Prepared {len(tracked)} tracked files in each copy under {target}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", help="new path relative to tmp/test")
    prepare(parser.parse_args().directory)
