"""扫描器自证契约（AUTH-REG-006 / G-7）。

`secret_scan.py` 报"零命中"只有在**它确实能抓到真秘密**时才是证据。这里给每条规则一个
正向对照（合成假秘密，不是任何真实凭据），并给常见安全写法一组负向对照（掩码、占位符、
环境变量引用），防止扫描器退化成永远返回空的摆设，也防止它把仓库里的掩码约定报成泄露。
"""

import re
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))

import secret_scan  # noqa: E402

FAKE = Path('synthetic-only')

POSITIVE = {
    "session-cookie": b"Set-Cookie: OBSSESSION=AbCdEf1234567890abcdef; Path=/; HttpOnly",
    "xsrf-cookie": b"Cookie: XSRF-TOKEN=1a2b3c4d-5e6f-7890-abcd",
    "storage-state": b'[{"name": "OBSSESSION", "value": "abc", "domain": "x"}]',
    "password-assignment": b"login form: password=S0methingLong!  username=bob",
    "token-assignment": b'{"token": "givemefiveandahalfchars", "ok": true}',
    "authorization-header": b"Authorization: Token abcdef1234567890",
    "bearer": b"Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9",
    "basic": b"Authorization: Basic YWRtaW46c3VwZXJzZWNyZXRwYXNz",
    "private-key": b"-----BEGIN RSA PRIVATE KEY-----\nMIIEow",
    "bootstrap-env": b"OBS_INGEST_TOKEN=supersecretvalue123",
    "ipv4-private-or-cgnat": b'OPENJIUWEN_OTLP_ENDPOINT="http://10.24.31.55:4318/v1/traces"',
    "ipv4-public-literal": b'model_base_url = "http://198.18.0.55:8123/compatible-mode/v1"',
}

NEGATIVE = [
    b"password=********  # reports keep only the mask",
    b'OBS_INGEST_TOKEN="${OBS_INGEST_TOKEN}"',
    b"token=<REDACTED>",
    b"Set-Cookie: OBSSESSION=<masked>; HttpOnly",
    b"# example: password=your-password-here",
    b"OBSSESSION=x",
    b"placeholder Authorization: Bearer {{token}}",
    b'{"password": "********", "token": "<masked>"}',
    b'"ingestToken": "${OBS_INGEST_TOKEN}"',
]

# 合成地址：全部取 IANA 保留/基准测试段（198.18.0.0/15、RFC1918、RFC2544），
# 不是任何真实主机；负向组里的四段数字是本仓实测存在的版本号形态。
IP_CASES_POSITIVE = [
    ("ipv4-private-or-cgnat", b"10.24.31.55"),
    ("ipv4-private-or-cgnat", b"ssh deploy@172.20.3.4"),
    ("ipv4-private-or-cgnat", b"192.168.11.9"),
    ("ipv4-private-or-cgnat", b"cgat gateway 100.64.12.8 online"),
    ("ipv4-private-or-cgnat", b"link-local 169.254.5.6 fallback"),
    ("ipv4-public-literal", b'endpoint = "http://198.18.0.55:8123/v1"'),
    ("ipv4-public-literal", "服务器 198.18.0.99 已开放 4317".encode()),
    ("ipv4-public-literal", b"HOST=198.18.0.60"),
]

IP_CASES_NEGATIVE = [
    b"platform listens on 127.0.0.1:8099",
    b"server.address=0.0.0.0",
    b"netmask 255.255.255.255",
    b"doc range example 203.0.113.9 in README",
    b"doc range example 198.51.100.7 in README",
    b"doc range example 192.0.2.1 in README",
    b"C:\\Users\\Admi\\.m2\\repository\\spring-ai-alibaba-graph-core\\1.1.2.0\\graph-core-1.1.2.0.jar",
    b"<spring-ai-alibaba.version>1.1.2.0</spring-ai-alibaba.version>",
    b"/usr/lib/jvm/jdk-17.0.19.10-hotspot/bin/java -jar app.jar",
    b"sqlite-jdbc 3.49.1.0 released",
    b"masked 113.xxx.xxx.xxx as in the design doc",
]


class SecretScanContractTest(unittest.TestCase):

    def test_ip_ranges_are_classified_by_risk_not_by_luck(self):
        """内网/CGNAT 段无条件报；公网段要求"被当网络地址用"的证据；保留段与本机段豁免。

        为什么这么切：`79 §3.2-1` 的闸门要挡的是上游快照里的真实内网与公网出口地址。
        内网段几乎不会是别的东西（版本号不会以 10./192.168. 开头），所以可以宽；
        公网段和"四段点分"的版本号/路径段同形（实测 `1.1.2.0`、`3.49.1.0`、
        `17.0.19.10` 大量存在于 `docs/**/evidence/**` 的 classpath 与 pom 里），
        宽了就让既有零命中闸门永久变红——红等于没有闸门。
        """
        for expected_rule, payload in IP_CASES_POSITIVE:
            with self.subTest(sample=payload[:60]):
                rules = {h.rule for h in secret_scan.scan_bytes(payload, FAKE)}
                self.assertIn(expected_rule, rules,
                              f'{payload!r} 应报 {expected_rule}，实报 {rules}')
        for payload in IP_CASES_NEGATIVE:
            with self.subTest(sample=payload[:60]):
                ip_hits = [h for h in secret_scan.scan_bytes(payload, FAKE)
                           if h.rule.startswith("ipv4-")]
                self.assertEqual(ip_hits, [], f'IP 误报会淹没真命中：{payload!r}')

    def test_ip_findings_never_reproduce_the_address(self):
        """扫描报告不能变成第二个泄露面：命中标识可以，地址本体一个字节都不能出现。"""
        for _, payload in IP_CASES_POSITIVE:
            with self.subTest(sample=payload[:60]):
                hits = [h for h in secret_scan.scan_bytes(payload, FAKE)
                        if h.rule.startswith("ipv4-")]
                self.assertTrue(hits)
                for h in hits:
                    for octets in re.findall(rb"\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}", payload):
                        self.assertNotIn(octets.decode(), h.preview,
                                         f'预览漏出地址：{h.preview}')
                    self.assertIn("bytes withheld", h.preview)

    def test_every_rule_detects_its_synthetic_positive(self):
        for rule, payload in POSITIVE.items():
            with self.subTest(rule=rule):
                hits = secret_scan.scan_bytes(payload, FAKE)
                self.assertIn(rule, {h.rule for h in hits},
                              f'{rule} 规则抓不到自家对照样本，扫描器不可信')

    def test_masked_and_placeholder_forms_are_not_reported(self):
        for payload in NEGATIVE:
            with self.subTest(sample=payload[:40]):
                self.assertEqual(secret_scan.scan_bytes(payload, FAKE), [],
                                 f'误报会把真命中淹没：{payload!r}')

    def test_placeholder_never_hides_another_field_or_address(self):
        value = b"live" + b"Value789Z"
        for label in (b"example", b"placeholder", b"dummy", b"masked", b"<tag>", b"***", b"todo"):
            for sample in (label + b" password=" + value, b"token=" + value + b"  # " + label):
                hits = secret_scan.scan_bytes(sample, FAKE)
                self.assertTrue(hits, "A neighboring marker suppressed a credential")
                self.assertTrue(all(value.decode() not in h.preview for h in hits))
        for rule in ("ipv4-private-or-cgnat", "ipv4-public-literal", "private-key",
                     "session-cookie", "storage-state", "basic", "bearer"):
            with self.subTest(rule=rule):
                hits = secret_scan.scan_bytes(b"example " + POSITIVE[rule], FAKE)
                self.assertIn(rule, {h.rule for h in hits})

    def test_same_rule_after_mask_and_nonempty_defaults(self):
        field = b"password="
        value = b"live" + b"Value789Z"
        for separator in (b" ", b";", b",", b"\n"):
            hits = secret_scan.scan_bytes(field + b"********" + separator + field + value, FAKE)
            self.assertEqual([h.rule for h in hits], ["password-assignment"])
        for raw in (b"example" + value, b"$" + b"{NAME:-" + value + b"}",
                    b"$" + b"{NAME}" + value, value + b"***", b"***" + value):
            self.assertTrue(secret_scan.scan_bytes(field + raw, FAKE))
        for raw in (b"$" + b"{NAME}", b"$" + b"{NAME:}", b"<masked>", b"********"):
            self.assertFalse(secret_scan.scan_bytes(field + raw, FAKE))

    def test_masked_auth_scheme_cannot_hide_next_header(self):
        prefix = b"Authorization: Bearer " + b"{{token}}"
        self.assertFalse(secret_scan.scan_bytes(prefix, FAKE))
        quoted = b'Authorization: Bearer ' + b'$' + b'{AUTH_VALUE}' + b'\\"'
        self.assertFalse(secret_scan.scan_bytes(quoted, FAKE))
        self.assertTrue(secret_scan.scan_bytes(quoted + b' ' + POSITIVE['bearer'], FAKE))
        for sample in (prefix + b", " + POSITIVE["bearer"], POSITIVE["bearer"] + b" " + prefix):
            hits = secret_scan.scan_bytes(sample, FAKE)
            self.assertIn("authorization-header", {h.rule for h in hits})
            self.assertIn("bearer", {h.rule for h in hits})

    def test_findings_never_reproduce_the_secret(self):
        hits = [h for h in secret_scan.scan_bytes(POSITIVE["bearer"], FAKE)
                if h.rule == "bearer"]
        self.assertEqual(len(hits), 1)
        preview = hits[0].preview
        self.assertNotIn("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9", preview)
        self.assertNotIn("eyJ", preview, '掩码后仍漏出 token 片段')
        self.assertTrue(preview.startswith("Bearer"), preview)
        self.assertIn("bytes withheld", preview)

    def test_unreadable_target_is_an_error_not_a_clean_result(self):
        target = Path(__file__).parent
        with mock.patch.object(Path, 'read_bytes', side_effect=OSError('locked')):
            with self.assertRaises(RuntimeError):
                secret_scan.scan_target(target)

    def test_binary_payload_is_scanned_too(self):
        # H2 .mv.db 是二进制，秘密会以明文片段存在；按行切分不能因为非文本就跳过
        payload = b"\x00\x01OBSSESSION=AbCdEf1234567890abcdef\x00"
        self.assertTrue({h.rule for h in secret_scan.scan_bytes(payload, FAKE)}
                        >= {"session-cookie"})

    def test_exit_codes(self):
        clean = Path(__file__).with_suffix('.clean.tmp')
        clean.write_bytes(b"# benign\nOBSSESSION=<masked>\nsome_value=short\n")
        hit = Path(__file__).with_suffix('.secret.tmp')
        hit.write_bytes(POSITIVE["basic"])
        try:
            self.assertEqual(secret_scan.main(['--quiet', str(clean)]), 0, '干净文件应 0')
            self.assertEqual(secret_scan.main(['--quiet', str(hit)]), 1, '命中应 1')
            self.assertEqual(secret_scan.main(['/definitely/missing/path']), 2, '路径错应 2')
        finally:
            clean.unlink(missing_ok=True)
            hit.unlink(missing_ok=True)

    def test_waiver_ledger_suppresses_only_the_listed_rule_on_the_listed_path(self):
        """豁免台账：逐条 `路径<TAB>规则<TAB>理由`，只压登记过的那一条。

        为什么要有它：`79 §3.2-1` 判据是"退出码非 0 即阻断提交"，而上游快照里必然带
        测试常量（实测 `demo/mobile-bank-jiuwen-java/upstream` 19 处命中，全为
        `feat043-demo*` keystore 口令、`a2a-demo-token`、`request.getHeader(...)` 之类
        代码误报，0 处真凭据 0 处 IP）。既不能改 `upstream/`（§2 只读承诺 + CAR-03 逐字节
        一致），也不能把规则改窄（宁可误报不可漏报）。所以把"人工判定过的每一条"落成
        可审计的台账，而不是把闸门调松。
        """
        root = Path(tempfile.mkdtemp(prefix='secret-waive-'))
        try:
            target = root / 'app.txt'
            # 一行只喂一条规则：`OBS_...=...` 这类内容会同时命中 token-assignment 与
            # bootstrap-env，拿它当"一条豁免"的样本会把断言变成永远差一条的假失败。
            target.write_bytes(b"Set-Cookie: OBSSESSION=AbCdEf1234567890abcdef; Path=/\n"
                               b"-----BEGIN RSA PRIVATE KEY-----\nMIIEow\n")
            ledger = root / 'waivers.tsv'
            ledger.write_text("*\tsession-cookie\t上游测试 Cookie 假值\n", encoding="utf-8")
            code = secret_scan.main(['--quiet', '--waive-list', str(ledger), str(target)])
            self.assertEqual(code, 1, '只豁免一条时另一条仍须阻断')
            ledger.write_text("*\tsession-cookie\t上游测试 Cookie 假值\n"
                              "*\tprivate-key\t上游演示用假私钥头\n", encoding="utf-8")
            self.assertEqual(secret_scan.main(['--quiet', '--waive-list', str(ledger),
                                               str(target)]), 0)
        finally:
            shutil.rmtree(root, ignore_errors=True)

    def test_waiver_that_matches_nothing_breaks_the_gate(self):
        """台账不许烂成眼罩：条目对应内容一旦消失或改动，本条必须报错而不是静默生效。"""
        root = Path(tempfile.mkdtemp(prefix='secret-waive-'))
        try:
            target = root / 'clean.txt'
            target.write_bytes(b"nothing to see here\n")
            ledger = root / 'waivers.tsv'
            ledger.write_text("*\tbootstrap-env\t早就没有了\n", encoding="utf-8")
            self.assertEqual(secret_scan.main(['--quiet', '--waive-list', str(ledger),
                                               str(target)]), 1)
        finally:
            shutil.rmtree(root, ignore_errors=True)

    def test_waiver_count_mismatch_breaks_the_gate(self):
        """台账可带第四列"预期命中数"：升级快照后同一文件多出真凭据，数量一变即失败。

        没有这一列时，`某文件 password-assignment` 的豁免会连带放过该文件将来新增的
        第 N+1 条命中——整目录替换式升级（CAR-11）正好会制造这种情况。
        """
        root = Path(tempfile.mkdtemp(prefix='secret-waive-'))
        try:
            target = root / 'app.txt'
            one = b"Set-Cookie: OBSSESSION=AbCdEf1234567890abcdef; Path=/\n"
            target.write_bytes(one)
            ledger = root / 'waivers.tsv'
            ledger.write_text("*\tsession-cookie\t上游假值\t1\n", encoding="utf-8")
            self.assertEqual(secret_scan.main(['--quiet', '--waive-list', str(ledger),
                                               str(target)]), 0, '数量对上应放行')
            target.write_bytes(one + one)
            self.assertEqual(secret_scan.main(['--quiet', '--waive-list', str(ledger),
                                               str(target)]), 1, '命中数超过台账即阻断')
            ledger.write_text("*\tsession-cookie\t上游假值\tnotanumber\n", encoding="utf-8")
            self.assertEqual(secret_scan.main(['--quiet', '--waive-list', str(ledger),
                                               str(target)]), 2, '数量列不是数字即用法错误')
        finally:
            shutil.rmtree(root, ignore_errors=True)

    def test_invalid_waiver_keeps_each_finding_and_never_counts_it_as_waived(self):
        def finding(n):
            return secret_scan.Finding(Path("case.txt"), n, "case-rule", "masked", f"{n:016x}")

        a, b, c = map(finding, (1, 2, 3))
        entry = ("case.txt", a.rule, "reviewed pair", 2, secret_scan.group_fingerprint([a, b]))
        for actual in ([a], [a, b, c], [a, c]):
            with self.subTest(lines=[x.line for x in actual]):
                kept, errors, waived = secret_scan.apply_waivers(actual, [entry])
                self.assertTrue(errors)
                self.assertEqual(kept, actual)
                self.assertEqual(waived, 0)
        self.assertEqual(secret_scan.apply_waivers([b, a], [entry]), ([], [], 2))

    def test_waiver_without_reason_is_a_usage_error(self):
        root = Path(tempfile.mkdtemp(prefix='secret-waive-'))
        try:
            target = root / 'clean.txt'
            target.write_bytes(b"nothing\n")
            ledger = root / 'waivers.tsv'
            ledger.write_bytes(b"missing/path.txt\tbearer\n")
            self.assertEqual(secret_scan.main(['--quiet', '--waive-list', str(ledger),
                                               str(target)]), 2)
        finally:
            shutil.rmtree(root, ignore_errors=True)

    def test_exclude_lets_the_self_test_fixture_stay_out_of_repo_wide_scans(self):
        """自证样本必须能被排除——否则全仓扫描永远红，红也就没人看了。"""
        root = Path(tempfile.mkdtemp(prefix='secret-scan-'))
        try:
            (root / 'benign.txt').write_bytes(b"nothing to see\n")
            fixture = root / 'fixture_selftest.txt'
            fixture.write_bytes(POSITIVE["bootstrap-env"])
            self.assertEqual(secret_scan.main(['--quiet', str(root)]), 1)
            self.assertEqual(
                secret_scan.main(['--quiet', '--exclude', '*fixture_selftest.txt',
                                  str(root)]), 0)
        finally:
            shutil.rmtree(root, ignore_errors=True)


class WindowsLongPathChecks(unittest.TestCase):
    @unittest.skipUnless(sys.platform == 'win32', 'Windows long-path boundary')
    def test_long_nested_secret_is_not_silently_skipped_by_directory_scan(self):
        root = Path(tempfile.mkdtemp(prefix='secret-long-'))
        access = Path('\\\\?\\' + str(root))
        try:
            nested = access
            for index in range(5):
                nested = nested / ('nested-' + str(index) + '-' + 'z' * 48)
            nested.mkdir(parents=True)
            target = nested / 'canary.txt'
            target.write_bytes(POSITIVE['bootstrap-env'])
            self.assertGreater(len(str(target)), 260)
            findings, scanned = secret_scan.scan_target(root)
            self.assertEqual(1, scanned)
            self.assertIn('bootstrap-env', {item.rule for item in findings})
        finally:
            shutil.rmtree(access, ignore_errors=True)

    @unittest.skipUnless(sys.platform == 'win32', 'Windows long-path boundary')
    def test_explicit_long_file_and_exclusion_keep_their_original_semantics(self):
        root = Path(tempfile.mkdtemp(prefix='secret-long-'))
        access = Path('\\\\?\\' + str(root))
        try:
            nested = access
            for index in range(5):
                nested = nested / ('nested-' + str(index) + '-' + 'z' * 48)
            nested.mkdir(parents=True)
            target = nested / 'canary.txt'
            target.write_bytes(POSITIVE['bootstrap-env'])
            normal = root / target.relative_to(access)
            self.assertEqual(1, secret_scan.main(['--quiet', str(normal)]))
            self.assertEqual(0, secret_scan.main(['--quiet', '--exclude', '*canary.txt', str(root)]))
        finally:
            shutil.rmtree(access, ignore_errors=True)


if __name__ == '__main__':
    unittest.main(verbosity=2)
