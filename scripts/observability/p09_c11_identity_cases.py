#!/usr/bin/env python3
"""C-11 身份准入联调用例执行器（直连 workflow-bank 18411，不经 gateway）。

固定用例（顺序执行）：
  1 no-credential      无 Authorization、无 sessionId -> 401 BANK_DEMO_AUTH_REQUIRED，且不新增任何 owner key
  2 invalid-token      形状合法但不在 catalog -> 401 BANK_DEMO_AUTH_REJECTED
  3 expired-token      catalog 中已过期条目 -> 401 BANK_DEMO_AUTH_REJECTED
  4 disabled-token     catalog 中 enabled=false 条目 -> 401 BANK_DEMO_AUTH_REJECTED
  5 new-session        callerA 无 sessionId -> 新会话建立、归属落 Redis（owner + creation），SSE 完成
  6 cross-caller       callerB 使用 callerA 的 sessionId -> 403 BANK_DEMO_SESSION_FORBIDDEN，owner 原值不变
  7 unknown-session    callerA 使用不存在但形状合法的 sessionId -> 403 BANK_DEMO_SESSION_FORBIDDEN，
                       且该 sessionId 的 owner key 事后仍不存在（不按首次访问追认）
  8 balance-read       callerA 复用自己会话读余额 -> SSE COMPLETE、businessType=query_balance，
                       桩模型 toolRequests 增量中 run_balance_workflow 恰为 1

不覆盖（本轮显式 NOT_RUN）：
  - gateway.py 会话连续性：gateway 本轮只证明 Authorization 透传，不转发 sessionId
  - C-12 / Root 的 HTTP 级联调：主线只有组件与组合钩子，没有公开 HTTP 端点
  - C-13 公开提交：本轮不接

凭据纪律：tokens.json 只在本机读取，脚本与证据只输出摘要/条目数，不打印明文 token。

用法：
  python scripts/observability/p09_c11_identity_cases.py --verify-config
  python scripts/observability/p09_c11_identity_cases.py --base-url http://127.0.0.1:18411 \\
      --stub-health http://127.0.0.1:18309/health --redis-port 6385 \\
      --run-dir tmp/test/p09-c11/runs/<runId>
"""
import argparse
import hashlib
import http.client
import json
import socket
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

SYSTEM_KEY = 'mobile-bank-jiuwen-java'
ISSUER = 'bank-demo-issuer'
CHAT_PATH = '/api/jiuwen/workflow-bank/chat'
OWNER_PREFIX = 'bank:demo-session-owner:v1:'
CREATE_PREFIX = 'bank:demo-session-create:v1:'
BALANCE_TEXT = '查询余额'
TOOL = 'run_balance_workflow'


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat()


# ---------------------------------------------------------------- RESP (no deps)
class Redis:
    """最小 RESP 客户端：只覆盖 PING / GET / SCAN。值均为 JSON 文本，不含 CRLF。"""

    def __init__(self, host: str, port: int, timeout: float = 5.0):
        self.sock = socket.create_connection((host, port), timeout=timeout)
        self.rest = b''

    def _readline(self) -> bytes:
        while b'\r\n' not in self.rest:
            data = self.sock.recv(65536)
            if not data:
                raise ConnectionError('REDIS_CONNECTION_CLOSED')
            self.rest += data
        head, _, self.rest = self.rest.partition(b'\r\n')
        return head

    def _reply(self):
        line = self._readline()
        kind, body = line[:1], line[1:]
        if kind == b'+':
            return body.decode('utf-8')
        if kind == b'-':
            raise RuntimeError('REDIS_ERROR: ' + body.decode('utf-8', 'replace'))
        if kind == b':':
            return int(body)
        if kind == b'$':
            size = int(body)
            if size < 0:
                return None
            return self._readline().decode('utf-8')
        if kind == b'*':
            size = int(body)
            if size < 0:
                return None
            return [self._reply() for _ in range(size)]
        raise RuntimeError('REDIS_PROTOCOL_UNEXPECTED: ' + repr(line))

    def cmd(self, *args):
        payload = ['*%d\r\n' % len(args)]
        for arg in args:
            text = str(arg)
            payload.append('$%d\r\n%s\r\n' % (len(text.encode('utf-8')), text))
        self.sock.sendall(''.join(payload).encode('utf-8'))
        return self._reply()

    def keys(self, pattern: str):
        cursor, found = '0', []
        while True:
            reply = self.cmd('SCAN', cursor, 'MATCH', pattern, 'COUNT', 200)
            cursor, batch = reply[0], reply[1]
            found.extend(batch)
            if str(cursor) == '0':
                return found

    def owner_keys(self):
        return self.keys(OWNER_PREFIX + '*')

    def create_keys(self):
        return self.keys(CREATE_PREFIX + '*')

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


def owner_key(session_id: str) -> str:
    raw = json.dumps(['1', SYSTEM_KEY, session_id], ensure_ascii=False, separators=(',', ':'))
    return OWNER_PREFIX + hashlib.sha256(raw.encode('utf-8')).hexdigest()


# ---------------------------------------------------------------- HTTP helpers
def post_json(url: str, authorization, body: dict, timeout: float = 10.0):
    headers = {'Content-Type': 'application/json'}
    if authorization:
        headers['Authorization'] = authorization
    request = urllib.request.Request(url, data=json.dumps(body).encode('utf-8'),
                                     method='POST', headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.status, response.headers.get('Content-Type', ''), response.read().decode('utf-8', 'replace')
    except urllib.error.HTTPError as error:
        return error.code, error.headers.get('Content-Type', ''), error.read().decode('utf-8', 'replace')


def get_json(url: str, timeout: float = 5.0):
    try:
        with urllib.request.urlopen(url, timeout=timeout) as response:
            return response.status, json.loads(response.read().decode('utf-8', 'replace'))
    except urllib.error.HTTPError as error:
        return error.code, None


def post_sse(url: str, authorization, body: dict, timeout: float = 120.0):
    """返回 (status, contentType, events[])。读到 [DONE] 或超时为止；超时前的已收事件照常返回。"""
    target = urllib.parse.urlsplit(url)
    connection = http.client.HTTPConnection(target.hostname, target.port or 80, timeout=timeout)
    headers = {'Content-Type': 'application/json', 'Accept': 'text/event-stream'}
    if authorization:
        headers['Authorization'] = authorization
    try:
        connection.request('POST', target.path, body=json.dumps(body).encode('utf-8'), headers=headers)
        response = connection.getresponse()
        status = response.status
        content_type = response.getheader('Content-Type', '')
        if status != 200 or 'text/event-stream' not in content_type:
            return status, content_type, []
        events, data_lines = [], []
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            line = response.readline()
            if not line:
                break
            text = line.decode('utf-8', 'replace').rstrip('\r\n')
            if not text:
                if data_lines:
                    raw = '\n'.join(data_lines)
                    data_lines = []
                    if raw.strip() == '[DONE]':
                        break
                    try:
                        events.append(json.loads(raw))
                    except json.JSONDecodeError:
                        events.append({'type': 'UNPARSED', 'raw': raw[:200]})
                continue
            if text.startswith('data:'):
                data_lines.append(text[5:].lstrip(' '))
        return status, content_type, events
    finally:
        connection.close()


class Case:
    def __init__(self, name, status='NOT_RUN', detail=None):
        self.name, self.status, self.detail = name, status, (detail or {})

    def as_dict(self):
        return {'case': self.name, 'status': self.status, **self.detail}


def reason_of(body_text: str) -> str:
    try:
        return str(json.loads(body_text).get('reason', ''))
    except json.JSONDecodeError:
        return ''


# ---------------------------------------------------------------- config check
def verify_config(catalog_path: Path, tokens_path: Path, conf_path: Path) -> dict:
    catalog = json.loads(catalog_path.read_text(encoding='utf-8'))
    tokens = json.loads(tokens_path.read_text(encoding='utf-8'))
    problems = []
    if not isinstance(catalog, list) or len(catalog) != 4:
        problems.append('catalog entries != 4')
    for row in catalog if isinstance(catalog, list) else []:
        if not isinstance(row.get('digest'), str) or len(row['digest']) != 64:
            problems.append('digest shape: ' + str(row.get('subject')))
        for field in ('issuer', 'subject'):
            value = row.get(field)
            if not value or not isinstance(value, str):
                problems.append('%s missing: %s' % (field, row.get('digest')))
        if not row.get('credentialVersion') or row['credentialVersion'] < 1:
            problems.append('credentialVersion: ' + str(row.get('subject')))
        if row.get('notBeforeEpochMilli', -1) < 0 or row.get('expiresAtEpochMilli', 0) <= row.get('notBeforeEpochMilli', 0):
            problems.append('time window: ' + str(row.get('subject')))
    by_subject = {row['subject']: row for row in catalog if isinstance(row, dict)}
    for key in ('callerA', 'callerB', 'expired', 'disabled', 'unknown'):
        raw = tokens.get(key) or ''
        if not (43 <= len(raw) <= 128) or not all(c.isalnum() or c in '-_' for c in raw):
            problems.append('token shape: ' + key)
    for key, subject in (('callerA', 'caller-a'), ('callerB', 'caller-b'),
                         ('expired', 'caller-expired'), ('disabled', 'caller-disabled')):
        expected = hashlib.sha256((tokens.get(key) or '').encode('utf-8')).hexdigest()
        if by_subject.get(subject, {}).get('digest') != expected:
            problems.append('digest mismatch: ' + subject)
    conf = conf_path.read_text(encoding='utf-8')
    for expected in ('bind 127.0.0.1', 'port 6385', 'protected-mode yes', 'appendonly no'):
        if expected not in conf:
            problems.append('redis conf: ' + expected)
    if 'requirepass' in conf:
        problems.append('redis conf: unexpected requirepass')
    return {'status': 'PASS' if not problems else 'FAIL',
            'problems': problems,
            'entries': len(catalog) if isinstance(catalog, list) else None,
            'catalogSha256': hashlib.sha256(catalog_path.read_bytes()).hexdigest(),
            'subjects': sorted(by_subject.keys()),
            'redis': {'host': '127.0.0.1', 'port': 6385, 'database': 0, 'password': 'none'}}


# ---------------------------------------------------------------- cases
def run_cases(args, run_dir: Path) -> dict:
    tokens = json.loads(Path(args.tokens).read_text(encoding='utf-8'))
    catalog_bytes = Path(args.catalog).read_bytes()
    base = args.base_url.rstrip('/')
    chat_url = base + CHAT_PATH
    redis = Redis(args.redis_host, args.redis_port)
    results, baseline = [], None
    stub_before = None
    invocation = _run_invocation(run_dir)

    def auth(key):
        return 'Bearer ' + tokens[key]

    try:
        redis.cmd('PING')
        baseline = {'ownerKeys': len(redis.owner_keys()), 'creationKeys': len(redis.create_keys()),
                    'at': utc_now()}

        # 1 无凭据
        before_owner = set(redis.owner_keys())
        status, content_type, body = post_json(chat_url, None, {'message': BALANCE_TEXT})
        after_owner = set(redis.owner_keys())
        case = Case('no-credential')
        case.detail = {'http': status, 'reason': reason_of(body), 'contentType': content_type.split(';')[0],
                       'ownerKeysBefore': len(before_owner), 'ownerKeysAfter': len(after_owner)}
        case.status = 'PASS' if (status == 401 and case.detail['reason'] == 'BANK_DEMO_AUTH_REQUIRED'
                                 and len(after_owner - before_owner) == 0) else 'FAIL'
        results.append(case)

        # 2-4 无效 / 过期 / 禁用
        for name, key in (('invalid-token', 'unknown'), ('expired-token', 'expired'), ('disabled-token', 'disabled')):
            before = set(redis.owner_keys())
            status, content_type, body = post_json(chat_url, auth(key), {'message': BALANCE_TEXT})
            after = set(redis.owner_keys())
            case = Case(name)
            case.detail = {'http': status, 'reason': reason_of(body),
                           'ownerKeysDelta': len(after - before)}
            case.status = 'PASS' if (status == 401 and case.detail['reason'] == 'BANK_DEMO_AUTH_REJECTED'
                                     and case.detail['ownerKeysDelta'] == 0) else 'FAIL'
            results.append(case)

        # 5 callerA 新会话建立并归属
        owner_a = {}
        case = Case('new-session')
        status, content_type, events = post_sse(chat_url, auth('callerA'), {'message': BALANCE_TEXT},
                                                timeout=args.sse_timeout)
        session_ids = {e.get('session_id') for e in events if e.get('session_id')}
        complete = [e for e in events if e.get('type') == 'COMPLETE']
        sid = next(iter(session_ids), None)
        if status == 200 and sid:
            raw = redis.cmd('GET', owner_key(sid))
            owner_a = json.loads(raw) if raw else {}
        owner_ok = bool(owner_a) and owner_a.get('system') == SYSTEM_KEY and owner_a.get('issuer') == ISSUER \
            and owner_a.get('subject') == 'caller-a' and owner_a.get('session') == sid \
            and owner_a.get('version') == '1' and int(owner_a.get('createdAtEpochMilli', 0)) > 0
        case.detail = {'http': status, 'contentType': content_type.split(';')[0], 'sessionId': sid,
                       'sseEvents': len(events), 'complete': bool(complete),
                       'ownerKey': owner_key(sid) if sid else None,
                       'ownerFields': {k: owner_a.get(k) for k in ('version', 'system', 'issuer', 'subject', 'request', 'session')},
                       'creationKeysDelta': len(set(redis.create_keys())) - baseline['creationKeys'] if sid else None}
        case.status = 'PASS' if (status == 200 and sid and complete and owner_ok
                                 and case.detail['creationKeysDelta'] == 1) else 'FAIL'
        results.append(case)

        # 6 越权：callerB 使用 callerA 会话
        case = Case('cross-caller')
        if not sid:
            case.detail = {'blocked': 'new-session 未取得 sessionId'}
        else:
            raw_before = redis.cmd('GET', owner_key(sid))
            status, content_type, body = post_json(chat_url + '?sessionId=' + sid, auth('callerB'),
                                                   {'message': BALANCE_TEXT})
            raw_after = redis.cmd('GET', owner_key(sid))
            case.detail = {'http': status, 'reason': reason_of(body),
                           'ownerValueUnchanged': raw_before == raw_after}
            case.status = 'PASS' if (status == 403 and case.detail['reason'] == 'BANK_DEMO_SESSION_FORBIDDEN'
                                     and case.detail['ownerValueUnchanged']) else 'FAIL'
        results.append(case)

        # 7 未知会话：形状合法但不属于任何调用者，且事后不得被追认
        case = Case('unknown-session')
        unknown_sid = 'bank-demo-00000000-0000-4000-8000-000000000000'
        creation_before = len(redis.create_keys())
        status, content_type, body = post_json(chat_url + '?sessionId=' + unknown_sid, auth('callerA'),
                                               {'message': BALANCE_TEXT})
        adopted = redis.cmd('GET', owner_key(unknown_sid))
        case.detail = {'http': status, 'reason': reason_of(body), 'sessionId': unknown_sid,
                       'ownerKeyAfter': 'absent' if adopted is None else 'present',
                       'creationKeysDelta': len(redis.create_keys()) - creation_before}
        case.status = 'PASS' if (status == 403 and case.detail['reason'] == 'BANK_DEMO_SESSION_FORBIDDEN'
                                 and adopted is None and case.detail['creationKeysDelta'] == 0) else 'FAIL'
        results.append(case)

        # 8 正常读余额：SSE 完成 + 工具体调用恰 1 次
        case = Case('balance-read')
        tool_before = stub_tool_count(args.stub_health)
        status, content_type, events = post_sse(
            chat_url + ('?sessionId=' + sid if sid else ''), auth('callerA'), {'message': BALANCE_TEXT},
            timeout=args.sse_timeout)
        tool_after = stub_tool_count(args.stub_health)
        complete = [e for e in events if e.get('type') == 'COMPLETE']
        chunk = [e for e in events if e.get('type') == 'CHUNK']
        business = complete[0].get('businessType') if complete else None
        content = '\n'.join(str(e.get('content') or '') for e in chunk)
        tool_delta = None if (tool_before is None or tool_after is None) \
            else tool_after.get(TOOL, 0) - tool_before.get(TOOL, 0)
        case.detail = {'http': status, 'sessionId': sid, 'sseEvents': len(events),
                       'complete': bool(complete), 'businessType': business,
                       'contentMentionsBalance': '余额' in content,
                       'toolCountBefore': tool_before, 'toolCountAfter': tool_after,
                       'toolDelta': tool_delta}
        if status != 200 or not complete:
            case.status = 'FAIL'
        elif tool_delta is None:
            case.status = 'NOT_RUN'  # 桩不可达时不得用 SSE 单层证据替代工具体调用计数
            case.detail['blocked'] = 'stub-health unavailable'
        # businessType 是既有 SSE 合同值 readonly_workflows（P05 证据
        # sse-raw-balance-supported-20520.70.bin 同值），不是工具名 query_balance。
        elif business == 'readonly_workflows' and case.detail['contentMentionsBalance'] and tool_delta == 1:
            case.status = 'PASS'
        else:
            case.status = 'FAIL'
        results.append(case)
    finally:
        redis.close()

    summary = {
        'runId': run_dir.name,
        'startedAt': invocation['startedAt'],
        'finishedAt': utc_now(),
        'catalog': {'path': str(args.catalog), 'entries': len(json.loads(catalog_bytes)),
                    'sha256': hashlib.sha256(catalog_bytes).hexdigest()},
        'redis': {'host': args.redis_host, 'port': args.redis_port, 'database': 0, 'password': 'none'},
        'gateway': {'mode': 'excluded', 'authorizationPassthroughOnly': True,
                    'sessionContinuity': 'NOT_RUN'},
        'notRun': {
            'gateway-session-continuity': 'gateway.py 本轮不转发 sessionId，单独改动单独回归',
            'c12-root-http': 'C-12/Root 只有组件与组合钩子，没有 HTTP 端点',
            'c13-public-submit': '本轮不接',
        },
        'baseline': baseline,
        'cases': [c.as_dict() for c in results],
        'passed': sum(1 for c in results if c.status == 'PASS'),
        'failed': sum(1 for c in results if c.status == 'FAIL'),
        'notRunCount': sum(1 for c in results if c.status == 'NOT_RUN'),
    }
    (run_dir / 'cases.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n',
                                        encoding='utf-8')
    for case in results:
        print('[%s] %s %s' % (case.status, case.name, json.dumps(case.detail, ensure_ascii=False)))
    print(json.dumps({k: summary[k] for k in ('runId', 'passed', 'failed', 'notRunCount')},
                     ensure_ascii=False))
    return summary


def stub_tool_count(health_url):
    if not health_url:
        return None
    status, body = get_json(health_url)
    if status != 200 or not body:
        return None
    counts = body.get('toolRequests')
    return counts if isinstance(counts, dict) else None


def _run_invocation(run_dir: Path) -> dict:
    record = {'startedAt': utc_now(), 'script': 'p09_c11_identity_cases.py'}
    run_dir.mkdir(parents=True, exist_ok=True)
    (run_dir / 'invocation.json').write_text(json.dumps(record, ensure_ascii=False, indent=2) + '\n',
                                             encoding='utf-8')
    return record


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description='C-11 identity admission cases (direct 18411)')
    parser.add_argument('--verify-config', action='store_true')
    parser.add_argument('--base-url', default='http://127.0.0.1:18411')
    parser.add_argument('--stub-health', default='http://127.0.0.1:18309/health')
    parser.add_argument('--redis-host', default='127.0.0.1')
    parser.add_argument('--redis-port', type=int, default=6385)
    parser.add_argument('--catalog', default='tmp/test/p09-c11/catalog.json')
    parser.add_argument('--tokens', default='tmp/test/p09-c11/tokens.json')
    parser.add_argument('--run-dir', default='')
    parser.add_argument('--sse-timeout', type=float, default=120.0)
    args = parser.parse_args(argv)

    repo_root = Path(__file__).resolve().parents[2]
    for name in ('catalog', 'tokens'):
        path = Path(getattr(args, name))
        if not path.is_absolute():
            setattr(args, name, str(repo_root / path))

    if args.verify_config:
        conf = repo_root / 'tmp/test/p09-c11/redis-6385.conf'
        report = verify_config(Path(args.catalog), Path(args.tokens), conf)
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return 0 if report['status'] == 'PASS' else 1

    if not args.run_dir:
        print('--run-dir required when executing cases', file=sys.stderr)
        return 2
    run_dir = Path(args.run_dir)
    if not run_dir.is_absolute():
        run_dir = repo_root / run_dir
    summary = run_cases(args, run_dir)
    return 0 if summary['failed'] == 0 and summary['notRunCount'] == 0 else 1


if __name__ == '__main__':
    sys.exit(main())
