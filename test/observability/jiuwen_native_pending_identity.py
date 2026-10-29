"""Observe native pre-decision capture identity; no body-count or money-permit claim.

Requires freshly compiled NativeBankPendingCaptureReadback on the supplied Java
argfile classpath. Only this invocation's exact Redis keys and Outbox sid are read.
"""
import argparse
from contextlib import closing
import datetime
import hashlib
import json
from pathlib import Path
import re
import socket
import sqlite3
import subprocess
import time
import urllib.parse
import urllib.request


def require(condition, code):
    if not condition:
        raise RuntimeError(code)


def redis(port, *parts):
    encoded = [part.encode() for part in parts]
    request = b'*' + str(len(parts)).encode() + b'\r\n'
    for part in encoded:
        request += b'$' + str(len(part)).encode() + b'\r\n' + part + b'\r\n'
    with socket.create_connection(('127.0.0.1', port), timeout=5) as connection:
        connection.sendall(request)
        with connection.makefile('rb') as stream:
            def read():
                kind = stream.read(1)
                line = stream.readline()
                require(kind and line.endswith(b'\r\n'), 'REDIS_TRUNCATED')
                line = line[:-2]
                if kind == b'$':
                    size = int(line)
                    if size == -1:
                        return None
                    require(0 <= size <= 16 * 1024 * 1024, 'REDIS_SIZE_INVALID')
                    data = stream.read(size)
                    require(len(data) == size and stream.read(2) == b'\r\n', 'REDIS_TRUNCATED')
                    return data
                raise RuntimeError('REDIS_BULK_EXPECTED')
            return read()


def run(args):
    root = args.evidence
    root.mkdir(parents=True, exist_ok=False)
    record = {'sid': args.sid, 'state': 'RUNNING', 'body_count': 'NOT_PROVEN', 'money_permit': 'OPEN'}
    sources = [Path(__file__), *Path(__file__).with_name('fixtures').glob('NativeBankPendingCaptureReadback*.java')]
    fingerprint = lambda: {str(p.resolve()): hashlib.sha256(p.read_bytes()).hexdigest() for p in sources}
    record['sources_before'] = fingerprint()

    def save():
        (root / 'summary.json').write_text(json.dumps(record, indent=2), encoding='utf-8')

    def send(message, number, terminal):
        url = args.gateway + '?' + urllib.parse.urlencode({'sessionId': args.sid})
        request = urllib.request.Request(url, data=json.dumps({'message': message, 'userId': 'anonymous'}).encode(),
                                         headers={'Content-Type': 'application/json'})
        with urllib.request.urlopen(request, timeout=120) as response:
            require(response.status == 200, 'GATEWAY_HTTP_FAILED')
            text = response.read().decode('utf-8')
        (root / ('turn' + str(number) + '.txt')).write_text(text, encoding='utf-8')
        events = [json.loads(line[5:].strip()) for line in text.splitlines()
                  if line.startswith('data:') and line[5:].strip() != '[DONE]']
        terminals = [event.get('type') for event in events if event.get('type') in ('ERROR', 'INTERRUPTED', 'COMPLETE')]
        require(terminals == [terminal], 'UNEXPECTED_TERMINAL')

    def readback(blob, sid, label):
        result = subprocess.run([str(args.java), '@' + str(args.reader_args),
                                 'NativeBankPendingCaptureReadback', sid], input=blob,
                                capture_output=True, timeout=30)
        (root / (label + '.exit.json')).write_text(json.dumps({'actual_exit_code': result.returncode}), encoding='utf-8')
        return result

    try:
        save()
        with closing(sqlite3.connect(args.outbox.as_uri() + '?mode=ro', uri=True)) as database:
            prior = database.execute('select status,event_json from session_event_outbox where session_id=? order by sequence_no',
                                     (args.sid,)).fetchall()
        if args.existing_waiting:
            require(len(prior) == 2 and all(row[0] == 'SENT' and json.loads(row[1])['status'] == 'WAITING_USER' for row in prior),
                    'EXACT_TWO_PRIOR_WAITING_REQUIRED')
            record['mode'] = 'CONTINUE_EXISTING_WAITING'
            record['prior_waiting_sha256'] = [hashlib.sha256(row[1].encode()).hexdigest() for row in prior]
        else:
            require(not prior and redis(args.redis_port, 'GET', args.sid + ':agent:transfer-agent:agent_state_blobs') is None,
                    'SID_ALREADY_USED')
            send('我想转账', 1, 'INTERRUPTED')
            send('转给赵六100元', 2, 'INTERRUPTED')
        key = args.sid + ':agent:transfer-agent:agent_state_blobs'
        require(redis(args.redis_port, 'GET', key + '_dump_type') == b'java', 'CHECKPOINT_TYPE_MISMATCH')
        blob = redis(args.redis_port, 'GET', key)
        require(blob is not None, 'CORE_PENDING_ABSENT')
        result = readback(blob, args.sid, 'before')
        require(result.returncode == 0, 'PENDING_READBACK_FAILED')
        before = json.loads(result.stdout)
        task_payload = redis(args.redis_port, 'GET', 'a2a:task:' + before['parentTaskId'])
        require(task_payload is not None, 'ORIGINAL_LEAF_TASK_ABSENT')
        task = json.loads(task_payload)['task']
        require(task['id'] == before['parentTaskId'] and task['contextId'] == args.sid
                and task['status']['state'] == 'TASK_STATE_INPUT_REQUIRED', 'ORIGINAL_LEAF_TASK_MISMATCH')
        before['core_blob_sha256'] = hashlib.sha256(blob).hexdigest()
        before.update(leaf_task_id=task['id'], leaf_context_id=task['contextId'],
                      leaf_task_state=task['status']['state'],
                      leaf_task_payload_sha256=hashlib.sha256(task_payload).hexdigest())
        before['read_at'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
        before['read_before_decision'] = True
        (root / 'before-decision.json').write_text(json.dumps(before, indent=2), encoding='utf-8')
        wrong = readback(blob, args.sid + '-wrong', 'wrong-sid')
        require(wrong.returncode != 0 and b'PENDING_IDENTITY_MISMATCH' in wrong.stderr, 'WRONG_SID_ACCEPTED')
        malformed = readback(b'\x00\x01\x02', args.sid, 'malformed')
        require(malformed.returncode != 0 and b'PENDING_STATE_UNREADABLE' in malformed.stderr, 'MALFORMED_ACCEPTED')
        record['decision_sent_at'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
        save()
        send('取消', 3, 'COMPLETE')
        deadline = time.monotonic() + 40
        while True:
            with closing(sqlite3.connect(args.outbox.as_uri() + '?mode=ro', uri=True)) as database:
                rows = database.execute('select status,event_json from session_event_outbox where session_id=? order by sequence_no',
                                        (args.sid,)).fetchall()
            if len(rows) == 3 and all(row[0] == 'SENT' for row in rows):
                break
            require(time.monotonic() <= deadline, 'THREE_SENT_REQUIRED')
            time.sleep(.2)
        events = [json.loads(row[1]) for row in rows]
        require([event['status'] for event in events] == ['WAITING_USER', 'WAITING_USER', 'COMPLETED'], 'WAITING_LOST')
        projection = events[-1]['safe_projection']
        require(projection.get('business_result_state') == 'AVAILABLE'
                and isinstance(projection.get('business_result'), dict)
                and projection['business_result'].get('scope') == 'DEMO', 'FINAL_VERIFIED_RESULT_REQUIRED')
        operations = projection['business_result']['operations']
        require(len(operations) == 1, 'FINAL_OPERATION_COUNT')
        after = operations[0]
        original = before['operations'][0]
        require((after['operation_id'], after['tool_call_id'], after['attempt']) ==
                (original['operationId'], original['toolCallId'], original['attempt']), 'OPERATION_CHANGED')
        require((after['outcome'], after['result_code'], after['code_source'], after['confirmation_decision']) ==
                ('CANCELLED', 'CANCELLED', 'CONFIRMATION_STATUS', 'CANCELLED'), 'CANCEL_SHAPE_INVALID')
        require(not after.get('receipt') and not after.get('receipt_kind'), 'CANCEL_RECEIPT_INVALID')
        record.update(state='PASS_IDENTITY_SCOPE_ONLY', operation_id=original['operationId'],
                      tool_call_id=original['toolCallId'], attempt=original['attempt'],
                      statuses=[event['status'] for event in events], delivery=['SENT'] * 3,
                      same_original_operation=True, wrong_sid_rejected=True, malformed_rejected=True,
                      trace_id=events[-1]['trace_id'])
    except Exception as error:
        record.update(state='FAIL', reason=type(error).__name__)
        raise
    finally:
        record['sources_after'] = fingerprint()
        record['sources_unchanged'] = record['sources_before'] == record['sources_after']
        if not record['sources_unchanged']:
            record.update(state='FAIL', reason='SOURCE_DRIFT')
        save()
    require(record['sources_unchanged'], 'SOURCE_DRIFT')
    print(json.dumps({key: record[key] for key in ('sid', 'state', 'operation_id', 'body_count', 'money_permit')}))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence', type=Path, required=True)
    parser.add_argument('--sid', required=True)
    parser.add_argument('--redis-port', type=int, required=True)
    parser.add_argument('--gateway', required=True)
    parser.add_argument('--outbox', type=Path, required=True)
    parser.add_argument('--java', type=Path, required=True)
    parser.add_argument('--reader-args', type=Path, required=True)
    parser.add_argument('--existing-waiting', action='store_true',
                        help='continue the same saved pending after an oracle repair; requires exactly two SENT waiting facts')
    options = parser.parse_args()
    endpoint = urllib.parse.urlsplit(options.gateway)
    require(re.fullmatch(r'[A-Za-z0-9_-]{1,80}', options.sid) is not None, 'SID_INVALID')
    require(1 <= options.redis_port <= 65535, 'REDIS_PORT_INVALID')
    require(endpoint.scheme == 'http' and endpoint.hostname == '127.0.0.1'
            and endpoint.path == '/api/bank/chat' and not endpoint.query and not endpoint.fragment
            and endpoint.username is None and endpoint.password is None, 'OWNED_GATEWAY_REQUIRED')
    options.outbox = options.outbox.resolve()
    require(options.outbox.is_file(), 'OWNED_OUTBOX_REQUIRED')
    run(options)
