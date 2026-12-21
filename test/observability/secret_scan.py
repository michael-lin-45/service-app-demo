"""可复跑的秘密扫描器（AUTH-REG-006 / G-7 的工具侧）。

为什么要有它：`AUTH-REG-006` 的判据是"无密码/token/storageState"，而此前这个结论是靠
人翻 diff 得出的——翻的人一旦漏看，报告里就会出现一个没有出处的 PASS。扫描器把判据
变成一条命令，并配 `secret_scan_contract_test.py` 自证"它能抓到真秘密"。

用法::

    python test/observability/secret_scan.py <路径> [<路径> ...]
    python test/observability/secret_scan.py --quiet <路径>        # 只输出汇总
    python test/observability/secret_scan.py --waive-list <tsv> <路径>   # 逐条豁免已人工判定的命中

退出码：0 = 零命中；1 = 有命中（或台账里有本次一处都没命中的失效条目）；2 = 用法/读取错误。
命中只打印 **文件 + 行号 + 规则名 + 掩码预览**，绝不打印原值——扫描报告本身不能变成第二个泄露面。

规则面：凭据类 10 条（Cookie、密码/令牌赋值、Authorization、Bearer、Basic、私钥、环境变量），
IPv4 形态 2 条（`ipv4-private-or-cgnat` 内网/CGNAT/链路本地无条件报；`ipv4-public-literal` 要求
"被当网络地址用"的证据，避免把四段版本号与路径段一并误判——实测本仓该形态绝大多数并非
网络形态（样例与次数见详设 79 §3.2-1；这类样例别与"地址、端口"写进同一行，见 §13-P-17），
通扫会让既有零命中卫生门永久变红）。

`--waive-list` 的语义是"这一条我看过，判定它不是秘密"，不是"这一类我不看"：
每行 `路径glob<TAB>规则<TAB>理由`，缺理由即退出码 2；台账里任何一条在本次扫描中一处都没命中，
即视为失效并返回 1，防止台账随时间烂成眼罩。
"""

from __future__ import annotations

import fnmatch
import hashlib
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

# 只认可值本身完整的占位写法。不能因同行有注释、HTML 标签或另一个掩码就跳过整行。
# 带非空默认值的变量仍须复核。同一规则每行保留首个未掩码命中，沿用台账计数口径。
_VALUE_START = re.compile(rb"""[=:]\s*["']?""")
_PLACEHOLDER = re.compile(
    rb"""(?:\*{3,}|x{6,}|REDACTED|MASKED|<(?:REDACTED|MASKED|TOKEN|PASSWORD|SECRET|API[_-]?KEY)>"""
    rb"""|\$\{[A-Za-z_][A-Za-z0-9_.-]*:?\}|\{\{[A-Za-z_][A-Za-z0-9_.-]*\}\}"""
    rb"""|your[-_](?:password(?:-here)?|api[-_]key|chat-api-key|reranker-key|token|secret))"""
    rb"""(?=$|\\["']|[\s,;'"`])""", re.I,
)
_SCHEME = re.compile(rb"(?:Bearer|Basic)[ \t]+", re.I)


def _first_unmasked(line: bytes, rule: str, pattern: re.Pattern[bytes]) -> re.Match[bytes] | None:
    if rule not in ("password-assignment", "token-assignment", "bootstrap-env",
                    "session-cookie", "xsrf-cookie", "authorization-header"):
        return pattern.search(line)
    pos = 0
    while match := pattern.search(line, pos):
        separator = _VALUE_START.search(line, match.start(), match.end())
        if not separator:
            return match
        start = separator.end()
        if rule == "authorization-header":
            scheme = _SCHEME.match(line, start)
            if scheme:
                start = scheme.end()
        placeholder = _PLACEHOLDER.match(line, start)
        if not placeholder:
            return match
        # 正则有时会连同分号后的赋值一起消费；从占位结束位置继续。
        pos = placeholder.end()
    return None


# --- IPv4 形态规则（P-09 / BL-2：`79 §3.2-1` 要求快照同时扫明文凭据与内网/公网 IP）-----
#
# 为什么不能一条"点分四段"通扫：本仓实测四段数字里绝大多数是**版本号/路径段**，不是地址
# （`docs/**/evidence/**` 的 classpath、pom、进程快照里 `1.1.2.0` 66 次、`3.49.1.0` 56 次、
# `17.0.19.10` 16 次）。通扫会让既有零命中卫生门永久变红，而"永久红"等于没有闸门。
# 所以按风险不对称处理：
#   内网/CGNAT/链路本地段 —— 版本号不会长成这样，**无条件报**；
#   公网段 —— 必须有"被当网络地址用"的证据（URL 权威段、host:port、赋值、@、或同行网络
#   关键词）才报；
#   回环 / 0.0.0.0 / 受限广播 / RFC5737 文档段 —— 豁免，否则本仓 732 次 `127.0.0.1` 全是噪音。
# 已知漏报面（如实记录，不假装没有）：正文里裸写、无关键词、无端口无协议前缀的公网形态，
# 例如紧跟句点的一串四段数字（句末写法）会被版本号判定吃掉 ⇒ 快照入库仍以人工过目为辅。
_OCTET = rb"(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)"
IPV4_RE = re.compile(
    rb"(?<![\w.])(" + _OCTET + rb"(?:\." + _OCTET + rb"){3})(?![\w])(?!\.\d)"
)

# 版本号/路径段的结构性特征（只对公网段生效；内网段不走这里，避免漏报）。
_IP_VERSION_ADJACENT = (b"\\", b"/", b">", b"<", b"-")
# "被当网络地址用"的同行证据。
_IP_NETWORK_HINT = re.compile(
    (r"(?://|[?&](?:host|addr|ip|url|uri|endpoint|server)="
     r"|\b(?:host|hostname|addr|address|ip|ipv4|endpoint|server"
     r"|origin|proxy|upstream|gateway|bind|listen|listener|peer|ssh|curl|wget|node|port"
     r"|url|uri|otlp|collector|ingest)\b"
     r"|服务器|内网|公网|地址|端口|出口|直连|机房)").encode("utf-8"),
    re.I,
)

# 豁免段：本机/保留/文档用地址，不可能是真实主机。
_IP_BENIGN_DOC_PREFIXES = ("192.0.2.", "198.51.100.", "203.0.113.")
_IP_BENIGN_EXACT = {"0.0.0.0", "255.255.255.255"}


def _ipv4_class(ip: str) -> str:
    """`private` / `public` / `benign`——按段判风险，不按运气。"""
    a, b = (int(p) for p in ip.split(".")[:2])
    if ip in _IP_BENIGN_EXACT or a == 0 or a == 127:
        return "benign"
    if any(ip.startswith(p) for p in _IP_BENIGN_DOC_PREFIXES):
        return "benign"
    if a == 10 or a == 172 and 16 <= b <= 31 or a == 192 and b == 168:
        return "private"
    if a == 100 and 64 <= b <= 127:          # CGNAT，云内网常用
        return "private"
    if a == 169 and b == 254:                # 链路本地
        return "private"
    return "public"

def _ipv4_hits(line: bytes) -> list[tuple[str, bytes]]:
    """一行里所有需要上报的 IPv4 形态，返回 (规则名, 命中字节)。"""
    hits: list[tuple[str, bytes]] = []
    hint = _IP_NETWORK_HINT.search(line)
    for match in IPV4_RE.finditer(line):
        raw = match.group(1)
        start, end = match.span(1)
        klass = _ipv4_class(raw.decode())
        if klass == "benign":
            continue
        if klass == "private":                      # 内网段无条件报，不给版本号留余地
            hits.append(("ipv4-private-or-cgnat", raw))
            continue
        before = line[:start]
        # 三种"被当网络地址用"的形态直接定性，不看关键词
        as_address = (before.endswith(b"//")                      # URL 权威段
                      or line[end:end + 1] == b":" and line[end + 1:end + 2].isdigit()
                      or before.endswith((b"=", b"@")))
        # 结构性版本号特征：classpath 路径段 / <version> 标签 / jdk-x.y.z.w
        version_like = (before.endswith(_IP_VERSION_ADJACENT)
                        or line[end:end + 1] in (b"-", b"<"))
        if as_address or (hint and not version_like):
            hits.append(("ipv4-public-literal", raw))
    return hits


BINARY_SNIFF = b"\x00"


@dataclass(frozen=True)
class Finding:
    path: Path
    line: int
    rule: str
    preview: str
    # 该行去除首尾空白后的 sha256 前 16 位：用于把豁免绑定到「具体代码片段」，
    # 而不是只绑定「这个文件这条规则命中了几次」。
    code_sha: str = ''


def mask(raw: bytes, label: str | None = None) -> str:
    """只留规则命中的**标识符前缀**与长度线索，值本体一个字节都不出现。"""
    if label:
        return f"{label}<{len(raw)} bytes withheld>"
    head = re.match(rb"[^A-Za-z]*([A-Za-z][A-Za-z0-9_.\-]{0,23})", raw)
    label = (head.group(1) if head else b"match").decode("utf-8", "replace")
    return f"{label}<{max(0, len(raw) - len(label))} bytes withheld>"


def scan_bytes(data: bytes, path: Path) -> list[Finding]:
    findings: list[Finding] = []
    for index, line in enumerate(data.splitlines(), start=1):
        code_sha = hashlib.sha256(line.strip()).hexdigest()[:16]
        for rule, pattern in RULES:
            match = _first_unmasked(line, rule, pattern)
            if match:
                findings.append(Finding(path, index, rule, mask(match.group(0)), code_sha))
        for rule, raw in _ipv4_hits(line):
            findings.append(Finding(path, index, rule, mask(raw, label="ipv4"), code_sha))
    return findings


def load_waivers(path: Path) -> list[tuple[str, str, str, int | None, str]]:
    """读豁免台账：每行 `路径glob<TAB>规则<TAB>理由[<TAB>预期命中数]`，`#` 起头为注释。

    缺理由即用法错误（退出码 2）——台账的价值全在"每一条都有人写过为什么"，
    允许空理由就等于把闸门改成可无限扩张的眼罩。
    第四列可选：写上预期命中数后，本次实际豁免数与之不等即阻断（升级快照时同一文件
    多出一条真凭据，就是靠这一列把"静默放过"变成"必须重新判定"）。
    """
    rows: list[tuple[str, str, str, int | None, str]] = []
    for lineno, raw in enumerate(path.read_text(encoding='utf-8').splitlines(), start=1):
        line = raw.strip()
        if not line or line.startswith('#'):
            continue
        parts = line.split('\t')
        if len(parts) < 3 or not parts[2].strip():
            raise ValueError(f'豁免台账第 {lineno} 行必须是 路径<TAB>规则<TAB>理由[<TAB>预期命中数]：{line!r}')
        expected: int | None = None
        if len(parts) >= 4:
            if not parts[3].strip().isdigit():
                raise ValueError(f'豁免台账第 {lineno} 行的预期命中数不是非负整数：{parts[3]!r}')
            expected = int(parts[3].strip())
        # 第五列（可选）是行片段指纹：填了就必须与实到命中的 code_sha 一致，
        # 从而把「同命中数被替换成字面量」变成可检出的失败。
        sha = parts[4].strip().lower() if len(parts) >= 5 else ''
        if sha and not re.fullmatch(r'[0-9a-f]{16}', sha):
            raise ValueError(f'豁免台账第 {lineno} 行的片段指纹必须是 16 位十六进制：{parts[4]!r}')
        rows.append((parts[0].strip(), parts[1].strip(), parts[2].strip(), expected, sha))
    return rows


def group_fingerprint(items: list[Finding]) -> str:
    """一条豁免对应多行命中时的组指纹：行指纹排序拼接后再取 sha256 前 16 位。

    这样「命中数不变、内容被替换」会改变组指纹，而「同一组内容重排」不会误报。
    """
    shas = sorted(f.code_sha for f in items if f.code_sha)
    if not shas:
        return ''
    return hashlib.sha256('|'.join(shas).encode('ascii')).hexdigest()[:16]


def apply_waivers(findings: list[Finding],
                  waivers: list[tuple[str, str, str, int | None, str]]
                  ) -> tuple[list[Finding], list[str], int]:
    """只压"登记过的那一条"；失效项（一处没命中）与数量不符项反过来阻断闸门。"""
    # 先按豁免分组：一条豁免可能覆盖同文件同规则的多行命中，
    # 因此指纹用「组指纹」——该组所有命中行 code_sha 排序拼接后再取 sha256 前 16 位。
    groups: dict[int, list[Finding]] = {i: [] for i in range(len(waivers))}
    kept: list[Finding] = []
    for f in findings:
        text = f.path.as_posix()
        matched = None
        for i, (glob, rule, _reason, _expected, _sha) in enumerate(waivers):
            if rule not in ('*', f.rule):
                continue
            if fnmatch.fnmatch(text, glob) or fnmatch.fnmatch(text, f'*{glob}'):
                matched = i
                break
        if matched is None:
            kept.append(f)
        else:
            groups[matched].append(f)

    failures: list[str] = []
    used_total = 0
    for i, items in groups.items():
        glob, rule, _reason, expected, registered = waivers[i]
        n = len(items)
        if n == 0:
            failures.append(f'{glob}|{rule}  本次扫描一处都没命中，台账已失效')
            continue
        if expected is not None and n != expected:
            kept.extend(items)
            failures.append(f'{glob}|{rule}  预期豁免 {expected} 处，实到 {n} 处，须重新逐条判定')
            continue
        if registered:
            actual = group_fingerprint(items)
            if actual != registered:
                # 命中数没变但内容被换掉：典型是「把表达式换成字面量假令牌」
                failures.append(f'{glob}|{rule}  组指纹不符（登记 {registered}，实到 {actual}），内容已被替换')
                kept.extend(items)
                continue
        used_total += n
    return kept, failures, used_total


def _access_path(path: Path) -> Path:
    """Windows I/O uses extended paths; reports and waiver matching keep original paths."""
    if sys.platform != "win32":
        return path
    absolute = str(path.absolute())
    if absolute.startswith("\\\\?\\"):
        return Path(absolute)
    if absolute.startswith("\\\\"):
        return Path("\\\\?\\UNC\\" + absolute[2:])
    return Path("\\\\?\\" + absolute)


def iter_files(target: Path, excludes: list[str]):
    access_root = _access_path(target)
    if access_root.is_file():
        yield target
        return
    for access_file in sorted(access_root.rglob("*")):
        if not access_file.is_file():
            continue
        path = target / access_file.relative_to(access_root)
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
            data = _access_path(path).read_bytes()
            scanned += 1
            findings.extend(scan_bytes(data, path))
    except OSError as exc:                          # 读不到就是没扫过，不能当零命中
        raise RuntimeError(f"无法完整读取 {target}: {exc}") from exc
    return findings, scanned


def main(argv: list[str]) -> int:
    quiet = False
    excludes: list[str] = []
    paths: list[str] = []
    waive_arg = ""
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
        elif arg == "--waive-list":
            cursor += 1
            if cursor >= len(argv):
                print("ERR: --waive-list 需要一个台账文件参数", file=sys.stderr)
                return 2
            waive_arg = argv[cursor]
        elif arg.startswith("--"):
            print(f"ERR: 未知选项 {arg}", file=sys.stderr)
            return 2
        else:
            paths.append(arg)
        cursor += 1
    if not paths:
        print(__doc__)
        return 2
    waivers: list[tuple[str, str, str, int | None]] = []
    if waive_arg:
        waiver_path = Path(waive_arg)
        if not waiver_path.is_file():
            print(f"ERR: 豁免台账不存在 {waiver_path}", file=sys.stderr)
            return 2
        try:
            waivers = load_waivers(waiver_path)
        except (OSError, ValueError) as exc:
            print(f"ERR: 豁免台账不可用：{exc}", file=sys.stderr)
            return 2
    total: list[Finding] = []
    files = 0
    for raw in paths:
        target = Path(raw)
        if not _access_path(target).exists():
            print(f"ERR: 路径不存在 {target}", file=sys.stderr)
            return 2
        try:
            found, scanned = scan_target(target, excludes)
        except RuntimeError as exc:
            print(f"ERR: {exc}", file=sys.stderr)
            return 2
        files += scanned
        total.extend(found)

    kept, failures, waived = apply_waivers(total, waivers)
    if not quiet:
        for f in kept:
            print(f"{f.path}:{f.line}  [{f.rule}]  {f.preview}")
        for s in failures:
            print(f"[waiver-invalid]  {s}")
    tail = ""
    if waivers:
        tail = f"；台账 {len(waivers)} 条，已豁免 {waived} 处，异常 {len(failures)} 条"
    print(f"扫描 {files} 个文件，命中 {len(kept)} 处{tail}"
          + ("（预览已掩码）" if kept else ""))
    return 1 if (kept or failures) else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
