"""扫描器自证契约（AUTH-REG-006 / G-7）。

`secret_scan.py` 报"零命中"只有在**它确实能抓到真秘密**时才是证据。这里给每条规则一个
正向对照（合成假秘密，不是任何真实凭据），并给常见安全写法一组负向对照（掩码、占位符、
环境变量引用），防止扫描器退化成永远返回空的摆设，也防止它把仓库里的掩码约定报成泄露。
"""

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


class SecretScanContractTest(unittest.TestCase):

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


if __name__ == '__main__':
    unittest.main(verbosity=2)
