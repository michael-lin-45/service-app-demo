"""Create a new six-role release and launcher-compatible manifest; never replace an old release."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import stat
import subprocess
import zipfile

ROLES = ("intent", "balance", "transfer", "wealth-advisor", "wealth-purchase", "general-assistant")
A1_ROLES = frozenset(("intent", "balance", "transfer", "wealth-purchase"))
LIBRARIES = {"core": ("agent-core-java", "0.1.17-obs-bank-consumer-1"),
             "spec": ("agent-service-spec", "0.1.3"),
             "common": ("agent-service-adapters-common", "0.1.3"),
             "app": ("agent-service-app", "0.1.3"),
             "ext": ("agent-service-adapters-agentcore-ext", "0.1.2"),
             "agentcore": ("agent-service-adapters-agentcore", "0.1.3"),
             "business_result": ("business-result", "0.1.2")}


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def business_result_roles(baseline):
    legacy = [role for role in ROLES if role in A1_ROLES]
    current = [role for role in ROLES if role != 'general-assistant']
    if 'businessResultRoles' not in baseline:
        return frozenset(legacy)
    declared = baseline['businessResultRoles']
    if type(declared) is not list or (declared != legacy and declared != current):
        raise ValueError('BUSINESS_RESULT_ROLE_PROFILE_INVALID')
    return frozenset(declared)


def freeze(demo, destination, libraries, baseline):
    a1_roles = business_result_roles(baseline)
    # Validate every input before reserving the create-only output directory.
    artifacts = {}
    for role in ROLES:
        module = "bank-" + role + "-agent-runtime"
        jar = demo / (role + "-agent-runtime") / "target" / (module + "-0.1.2.jar")
        embedded = {}
        with zipfile.ZipFile(jar) as archive:
            for kind, (artifact, version) in LIBRARIES.items():
                # The ext artifact shares the agentcore prefix: assign the longest known owner.
                names = [n for n in archive.namelist()
                         if n.startswith("BOOT-INF/lib/" + artifact + "-") and n.endswith(".jar")
                         and not any(len(other)>len(artifact) and n.startswith("BOOT-INF/lib/"+other+"-")
                                      for other in [*(name for name,_ in LIBRARIES.values()), 'agent-service-spec-ext'])]
                if kind=="business_result" and role not in a1_roles:
                    if names:
                        raise ValueError("UNEXPECTED_BUSINESS_RESULT_ROLE_"+role)
                    embedded[kind]=None
                    continue
                if len(names) != 1:
                    raise ValueError("EMBEDDED_LIBRARY_CARDINALITY_" + kind)
                if names[0] != "BOOT-INF/lib/"+artifact+"-"+version+".jar":
                    raise ValueError("EMBEDDED_LIBRARY_COORDINATE_" + kind)
                embedded[kind] = hashlib.sha256(archive.read(names[0])).hexdigest()
                if embedded[kind] != digest(libraries[kind]):
                    raise ValueError("STALE_EMBEDDED_LIBRARY_" + kind)
        artifacts[module] = (jar, digest(jar), embedded)
    destination.mkdir(parents=False, exist_ok=False)
    sut = destination / "sut-artifacts"
    sut.mkdir()
    modules = {}
    for module, (source, expected, embedded) in artifacts.items():
        copied = sut / source.name
        shutil.copy2(source, copied)
        if digest(copied) != expected:
            raise ValueError("RELEASE_COPY_MISMATCH")
        copied.chmod(stat.S_IREAD)
        modules[module] = {"path": str(copied.resolve()), "sha256": expected, "embedded": embedded}
    manifest = {"role": "experiment", "baseline": baseline, "modules": modules}
    with (destination / "sut-manifest-experiment.json").open("x", encoding="utf-8") as stream:
        json.dump(manifest, stream, ensure_ascii=False, indent=2)
    (destination / "sut-manifest-experiment.json").chmod(stat.S_IREAD)
    return manifest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--closure-root", required=True, type=Path)
    parser.add_argument("--destination", required=True, type=Path)
    args = parser.parse_args()
    closure = args.closure_root.resolve()
    baseline = {"sourceVersion": "0.1.16"}
    for tree in ("core", "runtime", "solution"):
        root = closure / tree
        dirty = subprocess.check_output(["git", "-C", str(root), "status", "--porcelain"])
        if dirty.strip():
            raise ValueError("SOURCE_TREE_DIRTY_" + tree)
        baseline[tree + "Commit"] = subprocess.check_output(
            ["git", "-C", str(root), "rev-parse", "HEAD"], text=True).strip()
    worktree = Path(__file__).resolve().parents[2]
    if subprocess.check_output(["git", "-C", str(worktree), "status", "--porcelain"]).strip():
        raise ValueError("SOURCE_TREE_DIRTY_worktree")
    baseline["worktreeCommit"] = subprocess.check_output(
        ["git", "-C", str(worktree), "rev-parse", "HEAD"], text=True).strip()
    libraries = {kind: closure / ("repository/com/bankdemo/jiuwen" if kind=="business_result" else "repository/com/openjiuwen")
                 / artifact / version / (artifact + "-" + version + ".jar")
                 for kind, (artifact, version) in LIBRARIES.items()}
    baseline["coreSha256"] = digest(libraries["core"])
    manifest = freeze(closure / "solution/common/example/bank-intent-acceptance-demo",
                      args.destination.resolve(), libraries, baseline)
    print(json.dumps({"release": "CREATED", "modules": len(manifest["modules"]),
                      "baseline": baseline}, ensure_ascii=False))


if __name__ == "__main__":
    main()
