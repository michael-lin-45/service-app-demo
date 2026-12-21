"""Materialize the bank SDK from pinned release trees, without using a private branch or JAR."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

HERE = Path(__file__).resolve().parent
MODULES = {
    "core": ("core/pom.xml", []),
    "runtime": ("pom.xml", ["-pl", ":agent-service-app,:agent-service-adapters-agentcore", "-am"]),
    "solution": ("pom.xml", ["-pl", ":agent-service-adapters-agentcore-ext", "-am"]),
}


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def materialize(name, pin, repos, dest):
    patch = HERE / (name + ".patch")
    if digest(patch) != pin["patch_sha256"]:
        raise ValueError(f"{name} patch checksum mismatch")
    origin = repos / pin["project"]
    objects = subprocess.check_output(
        ["git", "-C", origin, "rev-parse", "--path-format=absolute", "--git-path", "objects"],
        text=True).strip()
    dest.mkdir(parents=True, exist_ok=False)
    env = dict(os.environ, GIT_ALTERNATE_OBJECT_DIRECTORIES=objects)

    def git(*args):
        return subprocess.check_output(
            ["git", "-c", "core.autocrlf=false", "-c", "core.longpaths=true", *args],
            cwd=dest, env=env, text=True).strip()

    git("init", "-q")
    git("read-tree", pin["commit"])
    git("apply", "--cached", "--whitespace=nowarn", str(patch))
    if git("write-tree") != pin["tree"]:
        raise ValueError(f"{name} source tree mismatch")
    git("checkout-index", "--all")


def prepare_windows_core_tests(dest):
    """Keep the Windows stdio probe and launch on the same real Python interpreter."""
    test = dest / "core/src/test/java/com/openjiuwen/core/foundation/tool/mcp/client/McpDiscoveryTimeoutTest.java"
    if digest(test) != "c2f0762be81921d57ac1b987bb902214c64ff1fb65e8ce845456d7d4dcff7923":
        raise ValueError("Recheck the Windows MCP test adapter for this Core revision")
    python = Path(sys.executable)
    if python.name not in ("python.exe", "python3.exe") or not python.is_file():
        raise ValueError("Run --test-sdk with python.exe or python3.exe")
    command = json.dumps(python.as_posix(), ensure_ascii=True).encode("ascii")
    original = test.read_bytes()
    if original.count(b'"python3"') != 2:
        raise ValueError("Expected exactly two MCP interpreter references")
    test.write_bytes(original.replace(b'"python3"', command))
    print("WP-7 Windows test adapter: MCP version probe and stdio fixture use the build interpreter", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repos", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--m2", type=Path, required=True)
    parser.add_argument("--settings", type=Path)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--test-sdk", action="store_true",
                        help="Run default tests of selected bank SDK modules and their reactor prerequisites")
    args = parser.parse_args()
    repo = args.m2.resolve()
    out = args.output.resolve()
    if any((repo / p).exists() for p in ("com/openjiuwen", "com/bankdemo", "wp7-sdk.json")):
        parser.error("use a clean SDK repository")
    if os.environ.get("MAVEN_ARGS") or "maven.repo.local.tail" in os.environ.get("MAVEN_OPTS", ""):
        parser.error("unset inherited Maven arguments and repository tails")
    out.mkdir(parents=True, exist_ok=False)
    pins = json.loads((HERE / "sources.json").read_text(encoding="utf8"))
    cmd = [shutil.which("mvn.cmd" if os.name == "nt" else "mvn") or "mvn",
           "-B", "-ntp", f"-Dmaven.repo.local={repo}"]
    if args.settings:
        cmd += ["-s", str(args.settings.resolve())]
    if args.offline:
        cmd += ["-o"]
    if not args.test_sdk:
        cmd += ["-Dmaven.test.skip=true"]
    for name, (pom, modules) in MODULES.items():
        dest = out / name
        materialize(name, pins[name], args.repos.resolve(), dest)
        if args.test_sdk and os.name == "nt" and name == "core":
            prepare_windows_core_tests(dest)
        subprocess.run([*cmd, "-f", str(dest / pom), *modules, "clean", "install"], check=True)
    write_receipt(repo, out)


def write_receipt(repo, out):
    jars = {p.name: digest(p) for p in sorted((repo / "com/openjiuwen").rglob("*.jar"))}
    receipt = json.dumps({"sources": digest(HERE / "sources.json"), "jars": jars}, indent=2)
    (out / "built.json").write_text(receipt, encoding="utf8")
    (repo / "wp7-sdk.json").write_text(receipt, encoding="utf8")


if __name__ == "__main__":
    main()
