"""可复跑的秘密扫描器（AUTH-REG-006 / G-7 的工具侧）。

为什么要有它：`AUTH-REG-006` 的判据是"无密码/token/storageState"，而此前这个结论是靠
人翻 diff 得出的——翻的人一旦漏看，报告里就会出现一个没有出处的 PASS。扫描器把判据
变成一条命令，并配 `secret_scan_contract_test.py` 自证"它能抓到真秘密"。

用法::

    python test/observability/secret_scan.py <路径> [<路径> ...]
    python test/observability/secret_scan.py --quiet <路径>   # 只输出汇总

退出码：0 = 零命中；1 = 有命中；2 = 用法/读取错误。命中只打印 **文件 + 行号 + 规则名 +
掩码预览**，绝不打印原值——扫描报告本身不能变成第二个泄露面。
"""

from __future__ import annotations

import fnmatch
import re
import sys
from dataclasses import dataclass
from pathlib import Path

# (规则名, 编译后的正则)。允许误报，不允许静默漏报：宁可人工确认，不可扫不出来。
RULES: list[tuple[str, re.Pattern[bytes]]] = [
    ("session-cookie", re.compile(rb"OBSSESSION\s*=\s*[A-Za-z0-9\-_]{8,}", re.I)),
    ("xsrf-cookie", re.compile(rb"XSRF-TOKEN\s*=\s*[A-Za-z0-9\-_]{8,}", re.I)),
    ("storage-state", re.compile(rb"\"name\"\s*:\s*\"(OBSSESSION|XSRF-TOKEN)\"", re.I)),
    # 键名与冒号之间可能有收尾引号：`"password": "…"` 是审计 details_json 的常见落点，
    # 只认 `password=` 形态会整类漏掉。宁可误报，不可静默漏报。
    ("password-assignment",
     re.compile(rb"(?:password|passwd|pwd)[\"']?\s*[=:]\s*[\"']?[^\s,\"']{4,}", re.I)),
    ("token-assignment",
     re.compile(rb"(?:token|secret|api[-_]?key|credential)[\"']?\s*[=:]\s*[\"']?[^\s,\"']{8,}", re.I)),
    ("authorization-header", re.compile(rb"authorization\s*[:=]\s*\S+", re.I)),
    ("bearer", re.compile(r"Bearer\s+[A-Za-z0-9\-._~+/]{16,}".encode())),
    ("basic", re.compile(rb"Basic\s+[A-Za-z0-9+/]{12,}={0,2}")),
    ("private-key", re.compile(rb"-----BEGIN [A-Z ]*PRIVATE KEY-----")),
    ("bootstrap-env", re.compile(rb"OBS_[A-Z_]*(?:PASSWORD|TOKEN|SECRET)[A-Z_]*\s*=\s*[^\s]{4,}")),
]

# 明确排除的形态：占位符、掩码、文档里的示例、测试里显式的假值。
BENIGN = re.compile(
    rb"(?:\*{3,}|x{6,}|REDACTED|MASKED|<[^>]{1,40}>|\$\{[^}]{1,60}\}"
    rb"|example|placeholder|your[-_]|\{\{|changeme|dummy|fake|todo)",
    re.I,
)

BINARY_SNIFF = b"\x00"


@dataclass(frozen=True)
class Finding:
    path: Path
    line: int
    rule: str
    preview: str


def mask(raw: bytes) -> str:
    """只留规则命中的**标识符前缀**与长度线索，值本体一个字节都不出现。"""
    head = re.match(rb"[^A-Za-z]*([A-Za-z][A-Za-z0-9_.\-]{0,23})", raw)
    label = (head.group(1) if head else b"match").decode("utf-8", "replace")
    return f"{label}<{max(0, len(raw) - len(label))} bytes withheld>"


def scan_bytes(data: bytes, path: Path) -> list[Finding]:
    findings: list[Finding] = []
    for index, line in enumerate(data.splitlines(), start=1):
        for rule, pattern in RULES:
            match = pattern.search(line)
            if not match:
                continue
            if BENIGN.search(line):
                continue
            findings.append(Finding(path, index, rule, mask(match.group(0))))
    return findings


def iter_files(target: Path, excludes: list[str]):
    if target.is_file():
        yield target
        return
    for path in sorted(target.rglob("*")):
        if not path.is_file():
            continue
        text = path.as_posix()
        if any(fnmatch.fnmatch(text, pattern) or f"/{pattern}" in text
               for pattern in excludes):
            continue
        yield path


def scan_target(target: Path, excludes: list[str] | None = None) -> tuple[list[Finding], int]:
    findings: list[Finding] = []
    scanned = 0
    try:
        for path in iter_files(target, excludes or []):
            data = path.read_bytes()
            scanned += 1
            findings.extend(scan_bytes(data, path))
    except OSError as exc:                          # 读不到就是没扫过，不能当零命中
        raise RuntimeError(f"无法完整读取 {target}: {exc}") from exc
    return findings, scanned


def main(argv: list[str]) -> int:
    quiet = False
    excludes: list[str] = []
    paths: list[str] = []
    cursor = 0
    while cursor < len(argv):
        arg = argv[cursor]
        if arg == "--quiet":
            quiet = True
        elif arg == "--exclude":
            cursor += 1
            if cursor >= len(argv):
                print("ERR: --exclude 需要一个参数", file=sys.stderr)
                return 2
            excludes.append(argv[cursor])
        elif arg.startswith("--"):
            print(f"ERR: 未知选项 {arg}", file=sys.stderr)
            return 2
        else:
            paths.append(arg)
        cursor += 1
    if not paths:
        print(__doc__)
        return 2
    total: list[Finding] = []
    files = 0
    for raw in paths:
        target = Path(raw)
        if not target.exists():
            print(f"ERR: 路径不存在 {target}", file=sys.stderr)
            return 2
        try:
            found, scanned = scan_target(target, excludes)
        except RuntimeError as exc:
            print(f"ERR: {exc}", file=sys.stderr)
            return 2
        files += scanned
        total.extend(found)

    if not quiet:
        for f in total:
            print(f"{f.path}:{f.line}  [{f.rule}]  {f.preview}")
    print(f"扫描 {files} 个文件，命中 {len(total)} 处"
          + ("（预览已掩码）" if total else ""))
    return 1 if total else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
