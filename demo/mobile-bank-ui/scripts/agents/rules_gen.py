#!/usr/bin/env python3
"""Render native rules from local sources; checks are read-only and never undo edits."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import sys
import tempfile

GENERATOR_VERSION = "2.0"
ENTRY = {"obs": "14-obs-entry.md", "bank": "10-bank-i18n.md", "ui": "11-ui-entry.md", "workspace": "12-workspace-entry.md"}
OBS_PATHS = ["docs/specs/observability/**", "docs/tests/observability/**", "demo/**", "scripts/observability/**", "observability/**"]

def digest(data):
    return hashlib.sha256(data).hexdigest()

def stable(value):
    return (json.dumps(value, ensure_ascii=False, sort_keys=True, indent=2) + "\n").encode("utf-8")

def current(path):
    return digest(path.read_bytes()) if path.is_file() else None

def safe(root, relative):
    relative = Path(relative)
    if relative.is_absolute() or ".." in relative.parts:
        raise ValueError("Invalid relative destination: " + str(relative))
    result = (root / relative).resolve()
    if not result.is_relative_to(root.resolve()):
        raise ValueError("Destination escapes target root: " + str(relative))
    return result

def frontmatter(meta):
    if not meta:
        return ""
    return "---\n" + "".join(k + ": " + json.dumps(v, ensure_ascii=False) + "\n" for k, v in meta.items()) + "---\n\n"

def render(source_root, target_root, profile, drafts=False):
    source_root, target_root = Path(source_root).resolve(), Path(target_root).resolve()
    config_bytes = (source_root / "docs/agents/rules.json").read_bytes()
    config = json.loads(config_bytes)
    if profile not in [*ENTRY, "global"]:
        raise ValueError("Unknown profile: " + profile)
    script = (source_root / "scripts/agents/rules_gen.py").read_bytes()
    names = sorted(n for n, info in config["units"].items() if info["scope"] in ["common", profile])
    if drafts:
        names = sorted(config["units"])
        actual = {p.name for p in (source_root / "docs/agents/src").glob("*.md")}
        if actual != set(names):
            raise ValueError("Source registry mismatch: " + str(actual.symmetric_difference(names)))
    sources = {n: (source_root / "docs/agents/src" / n).read_bytes() for n in names}
    source_text = {n: b.decode("utf-8").replace("\r\n", "\n").rstrip() for n, b in sources.items()}
    identity = {"generator": digest(script), "config": digest(config_bytes), "units": {n: digest(b) for n, b in sources.items()}}
    identity["references"] = {n: digest((source_root / "docs/agents/references" / n).read_bytes()) for n in ["shell-escaping.md", "context7.md"]}
    bundle = digest(stable(identity))
    outputs = {}
    target_dependencies = {}
    global_entry = "# 个人缺省与项目边界\n\n- 用户当前明确授权优先；已有批准不重复请示，规则不增加服务、数据或发布权限。\n- 有项目AGENTS.md正文时，使用其通用协作、分档入口和过渡条款，不再读取个人同题00/15/13；无项目入口且需要判断工作边界、验证范围或接续任务时，按需读docs/agents/src/00-core.md、docs/agents/src/15-common-entry.md和docs/agents/src/13-transition.md。\n- Windows按03核入口；复杂命令先按03再读docs/agents/src/05-shell-escaping.md；技术文档查docs/agents/src/04-context7.md；报告结论读docs/agents/src/02-report.md。本会话已有正文不重复读取。\n\n"
    def put(destination, units, meta=None, prefix="", global_links=False, blocks=None):
        used = units if blocks is None else [u for _, us in blocks for u in us]
        target_dependencies[destination] = list(used)
        body = "\n\n".join(source_text[u] for u in used)
        if blocks:
            body = "\n\n".join("<!-- " + marker + " -->\n" + "\n\n".join(source_text[u] for u in us) + "\n<!-- /" + marker + " -->" for marker, us in blocks)
        if global_links:
            private = ".codex" if global_links == "codex" else ".agents"
            base = (target_root / private / "rules-src").as_posix() + "/"
            body = body.replace("docs/agents/src/", base)
            body = body.replace("docs/agents/references/", (target_root / private / "reference").as_posix() + "/")
            prefix = prefix.replace("docs/agents/src/", base).replace("docs/agents/references/", (target_root / private / "reference").as_posix() + "/")
        target_identity = {"rule_version": config["rule_version"], "generator_format": GENERATOR_VERSION, "units": {u: digest(sources[u]) for u in used}, "body": digest((prefix + body).encode("utf-8")), "meta": meta or {}}
        target_sha = digest(stable(target_identity))
        head = "<!-- managed-rules: " + config["rule_version"] + "; source-sha256: " + target_sha + "; generator: " + GENERATOR_VERSION + "\nunits: " + (", ".join(used) or "(bridge; no inlined source units)") + "\nEdit source units and regenerate. A path reference is a read instruction, not an automatic include. -->\n\n"
        outputs[destination] = ((frontmatter(meta) + head + prefix + body).rstrip() + "\n").encode("utf-8")
    if profile == "global":
        blocks = [("pwsh7-coreutils-20261104", ["03-terminal.md"]), ("context7", ["04-context7.md"]), ("execution-evidence-efficiency-20261101", ["02-report.md", "09-efficiency.md"]), ("skill-routing-on-demand-20261104", ["08-skill-routing.md"])]
        put(".codex/AGENTS.md", [], global_links="codex", blocks=blocks, prefix=global_entry)
        put(".trae-cn/user_rules.md", ["03-terminal.md", "02-report.md", "08-skill-routing.md", "09-efficiency.md"], global_links=True, prefix=global_entry)
        put(".cursor/rules/dev-lifecycle.mdc", ["08-skill-routing.md"], {"description": "Common authorization and proportionate validation; legacy user directory loading must be verified", "alwaysApply": True}, global_links=True, prefix=global_entry)
        put(".cursor/rules/pwsh-coreutils.mdc", ["03-terminal.md"], {"description": "Windows PowerShell 7 and Microsoft.Coreutils", "alwaysApply": True}, global_links=True)
        put(".codebuddy/rules/core.md", ["08-skill-routing.md", "03-terminal.md"], {"alwaysApply": True}, global_links=True, prefix=global_entry)
        put(".qoder/AGENTS.md", ["08-skill-routing.md", "03-terminal.md"], global_links=True, prefix=global_entry)
        outputs[".codebuddy/CODEBUDDY.md"] = ("# 个人规则入口\n\n- 规则版本：" + config["rule_version"] + "。\n- 读取用户规则.codebuddy/rules/core.md；专项规则从当前项目AGENTS.md及本地规则目录读取。\n- 旧记忆中的无条件设计、TDD、E2E与全量顺序已被新规则取代；历史运行事实保留。\n- 本文件是人工维护的规则指针，不是自动记忆索引。\n").encode("utf-8")
        for n, b in sources.items():
            for private in [".codex", ".agents"]:
                outputs[private + "/rules-src/" + n] = b.decode("utf-8").replace("docs/agents/src/", (target_root / private / "rules-src").as_posix() + "/").replace("docs/agents/references/", (target_root / private / "reference").as_posix() + "/").encode("utf-8")
        for private in [".codex", ".agents"]:
            outputs[private + "/reference/shell-escaping.md"] = (source_root / "docs/agents/references/shell-escaping.md").read_bytes()
    else:
        entry = ENTRY[profile]
        core = ["00-core.md", "15-common-entry.md", entry, "13-transition.md"]
        put("AGENTS.md", core)
        put(".cursor/rules/core.mdc", [], {"description": "Authorization, validation triggers and project entry", "alwaysApply": True}, prefix="\n\n# 兼容入口（不重复通用正文）\n\n本项目通用规则唯一正文为仓根AGENTS.md。若该正文已经在本次上下文中，不重复读取；若尚未加载，开工前主动读取AGENTS.md。路径引用不是自动include。\n")
        put(".cursor/rules/tools.mdc", ["04-context7.md"], {"description": "Current versioned library/API documentation lookup using actually available providers", "alwaysApply": False})
        put(".cursor/rules/shell-escaping.mdc", ["05-shell-escaping.md"], {"description": "Complex shell quoting after 03 selected the runtime and profile", "alwaysApply": False})
        put(".cursor/rules/dev-lifecycle.mdc", [], {"description": "Read when selecting regression scope, planning behavior changes or reporting acceptance", "alwaysApply": False}, prefix="选择验证范围时读取docs/agents/src/01-tier.md，报告结论时读取02-report.md，执行效率与特殊语义读取09-efficiency.md。已有正文不重复读取。\n")
        put(".cursor/rules/pwsh-coreutils.mdc", [], {"description": "Windows shell: read 03, complex quoting: read 05", "alwaysApply": False}, prefix="首次新环境或环境变化读取docs/agents/src/03-terminal.md；复杂命令先核入口再读取docs/agents/src/05-shell-escaping.md。已有正文不重复读取。\n")
        put(".trae/rules/project_rules.md", [], {"description": "Common policy and project entry", "alwaysApply": True}, prefix="\n\n# 兼容入口（不重复通用正文）\n\n本项目通用规则唯一正文为仓根AGENTS.md。若该正文已经在本次上下文中，不重复读取；若尚未加载，开工前主动读取AGENTS.md。路径引用不是自动include。\n")
        put(".codebuddy/rules/core.md", [], {"alwaysApply": True}, prefix="\n\n# 兼容入口（不重复通用正文）\n\n本项目通用规则唯一正文为仓根AGENTS.md。若该正文已经在本次上下文中，不重复读取；若尚未加载，开工前主动读取AGENTS.md。路径引用不是自动include。\n")
        put(".qoder/rules/core.md", [], {"description": "Common policy and project entry", "alwaysApply": True}, prefix="\n\n# 兼容入口（不重复通用正文）\n\n本项目通用规则唯一正文为仓根AGENTS.md。若该正文已经在本次上下文中，不重复读取；若尚未加载，开工前主动读取AGENTS.md。路径引用不是自动include。\n")
        outputs[".codebuddy/CODEBUDDY.md"] = ("# 项目规则入口\n\n- 规则版本：" + config["rule_version"] + "。\n- 开工读取仓根AGENTS.md；按任务读取docs/agents/src/适用单元。\n- 本文件与.codebuddy/rules/core.md仅为兼容入口；通用正文只在AGENTS.md，已加载则不重复读取。\n- 旧记忆中的无条件设计、TDD、E2E与全量顺序已被本版本取代，历史执行事实保留。\n- 本文件是可版本化的人工指针，不是自动维护的MEMORY.md或数据库。\n").encode("utf-8")
        if profile == "obs":
            put(".cursor/rules/signoff-evidence-gates.mdc", ["07-signoff-hardstop.md"], {"description": "Runtime artifact and formal observability signoff only", "globs": ",".join(OBS_PATHS), "alwaysApply": False})
            put(".trae/rules/obs-signoff.md", ["07-signoff-hardstop.md"], {"description": "Runtime artifact and formal observability signoff only", "globs": ",".join(OBS_PATHS), "alwaysApply": False})
            put(".codebuddy/rules/project-obs.md", ["07-signoff-hardstop.md"], {"alwaysApply": False, "paths": OBS_PATHS})
            put(".qoder/rules/project-obs.md", ["07-signoff-hardstop.md"], {"description": "Runtime artifact and formal observability signoff only", "globs": ",".join(OBS_PATHS), "alwaysApply": False})
        outputs["scripts/agents/rules_gen.py"] = script
        outputs["docs/agents/rules.json"] = config_bytes
        for n, b in sources.items():
            outputs["docs/agents/src/" + n] = b
        for ref in ["shell-escaping.md", "context7.md"]:
            outputs["docs/agents/references/" + ref] = (source_root / "docs/agents/references" / ref).read_bytes()
        if drafts:
            aliases = {"AGENTS.md": "codex/AGENTS.md", ".cursor/rules/core.mdc": "cursor/.cursor/rules/core.mdc", ".cursor/rules/dev-lifecycle.mdc": "cursor/.cursor/rules/workflow.mdc", ".cursor/rules/signoff-evidence-gates.mdc": "cursor/.cursor/rules/obs-signoff.mdc", ".trae/rules/project_rules.md": "trae/project_rules.md", ".codebuddy/rules/core.md": "workbuddy/.codebuddy/rules/core.md", ".codebuddy/rules/project-obs.md": "workbuddy/.codebuddy/rules/project-obs.md", ".qoder/rules/core.md": "qoder/.qoder/rules/core.md", ".qoder/rules/project-obs.md": "qoder/.qoder/rules/project-obs.md"}
            for live, draft in aliases.items():
                outputs["docs/agents/drafts/" + draft] = outputs[live]
            put("docs/agents/drafts/cursor/user-rules.md", ["00-core.md", "15-common-entry.md", "08-skill-routing.md"], prefix="> Cursor原生User Rules界面候选；不要把本文件写入一个未证实会被读取的新用户目录。\n\n")
            global_outputs, _ = render(source_root, Path.home(), "global")
            outputs["docs/agents/drafts/codex/AGENTS.global.md"] = global_outputs[".codex/AGENTS.md"]
            outputs["docs/agents/drafts/trae/user_rules.md"] = global_outputs[".trae-cn/user_rules.md"]
            for n in ["project-memory-entry.md", "user-profile-entry.md"]:
                outputs["docs/agents/drafts/memory/" + n] = ("# " + n + "\n\n- 规则版本：" + config["rule_version"] + "。\n- 开工按仓根AGENTS.md及docs/agents/src/中的任务适用单元读取。\n- 设计、TDD、E2E、fresh、三栏仅按明确触发条件适用。\n- 历史执行结果核被测对象、输入与范围，不能据旧PASS签新版本。\n- 记忆只存稳定偏好与来源；不复制规则全文，不改自动维护索引。\n").encode("utf-8")
    for relative in outputs:
        safe(target_root, relative)
    manifest_path = ".codex/rules-manifest.json" if profile == "global" else "docs/agents/rules-manifest.json"
    manifest = {"rule_version": config["rule_version"], "profile": profile, "counts": {"records": len(outputs), "self": 1, "checked": len(outputs) + 1}, "source_sha256": bundle, "identity": identity, "target_dependencies": target_dependencies, "files": {p: digest(b) for p, b in sorted(outputs.items())}}
    outputs[manifest_path] = stable(manifest)
    return outputs, manifest_path

def apply(outputs, root, expected):
    root = Path(root).resolve()
    changed = [p for p, b in outputs.items() if current(safe(root, p)) != digest(b)]
    for p in changed:
        if p not in expected or current(safe(root, p)) != expected[p]:
            raise RuntimeError("Concurrent change or unreviewed destination: " + p)
    for p in changed:
        dest = safe(root, p)
        if current(dest) != expected[p]:
            raise RuntimeError("Concurrent change before write: " + p)
        dest.parent.mkdir(parents=True, exist_ok=True)
        fd, tmp = tempfile.mkstemp(prefix=".rules-", dir=dest.parent)
        try:
            with os.fdopen(fd, "wb") as stream:
                stream.write(outputs[p])
            os.replace(tmp, dest)
        finally:
            if os.path.exists(tmp):
                os.unlink(tmp)
    return changed

def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-root", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--root", type=Path)
    parser.add_argument("--profile", choices=[*ENTRY, "global"], required=True)
    parser.add_argument("--drafts", action="store_true")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check", action="store_true")
    mode.add_argument("--snapshot", action="store_true")
    mode.add_argument("--deploy", action="store_true")
    parser.add_argument("--expected-before", type=Path)
    args = parser.parse_args(argv)
    root = (args.root or (Path.home() if args.profile == "global" else args.source_root)).resolve()
    try:
        outputs, manifest_path = render(args.source_root, root, args.profile, args.drafts)
        if args.snapshot:
            print(json.dumps({p: current(safe(root, p)) for p in outputs}, ensure_ascii=False, indent=2))
            return 0
        if args.check:
            failures = [p for p, b in outputs.items() if current(safe(root, p)) != digest(b)]
            for p in failures:
                print("DRIFT_OR_MISSING " + p)
            print("CHECK " + ("FAIL" if failures else "PASS") + " files=" + str(len(outputs)))
            return 1 if failures else 0
        if args.expected_before:
            expected = json.loads(args.expected_before.read_text(encoding="utf-8-sig"))
        else:
            old_path = safe(root, manifest_path)
            if not old_path.is_file():
                raise RuntimeError("Initial deployment requires a reviewed --snapshot baseline via --expected-before")
            old_bytes = old_path.read_bytes()
            expected = json.loads(old_bytes)["files"]
            expected[manifest_path] = digest(old_bytes)
            for p in outputs:
                if p not in expected and current(safe(root, p)) is None:
                    expected[p] = None
        changed = apply(outputs, root, expected)
        print("DEPLOY PASS changed=" + str(len(changed)) + " files=" + str(len(outputs)))
        return 0
    except (OSError, ValueError, RuntimeError, KeyError) as error:
        print("ERROR " + str(error), file=sys.stderr)
        return 2

if __name__ == "__main__":
    sys.exit(main())
