"""148 original SDK terminal durable, then original client response lost. No Task writes."""
import argparse
import datetime
import hashlib
import http.client
import json
import os
import sys
import time
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path

import jiuwen_candidate_build as build
from jiuwen_bank_sdk_durable_push import Relay, require_archive_ready, verify_dependency_source_lock
from jiuwen_confirmation_joint_recovery import free_port, request, task_state
from jiuwen_money_http import OwnedRedis, await_events, await_pending, redis, send, task_updates
from jiuwen_restricted_recovery import body_observation, frozen_event_payloads, require
from jiuwen_sdk_terminal_store_http import FaultNode, current_journal, loaded
from jiuwen_shadow_first_create import argfile, dependency_snapshot, normalize_classpath, strict_json
from jiuwen_terminal_response_fault import (
    ResponseRelay, require_qualified_inputs, terminal_frame, validate_client, validate_durable,
)


CASES = ('drop-query', 'drop-stream', 'forward-query', 'forward-stream')


def save(path, value):
    build.write(path, value)


def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def prepare(args):
    parent = args.repository.parent
    receipt = strict_json((parent/'evidence/final-app-fresh-v3/result.json').read_bytes())
    require(receipt['actual']['actual_exit'] == 0 and receipt['sourceStable']
            and receipt['privateCacheStable'] and receipt['parentCacheStable'], 'RESPONSE_APP_QUALIFICATION')
    bank = args.module.parent
    require(strict_json((bank/'result.json').read_bytes())['complete'], 'RESPONSE_BANK_QUALIFICATION')
    lock = verify_dependency_source_lock(args)
    for name, entry in lock['sources'].items():
        source = getattr(args, name)
        require(build.git(source, 'rev-parse', 'HEAD') == entry['head']
                and not build.git(source, 'status', '--porcelain'), 'RESPONSE_SOURCE_HEAD_OR_DIRTY')
    before = strict_json((bank/'source-before.json').read_bytes())
    current = Path(__file__).resolve().parents[2]/'demo/mobile-bank-jiuwen-java/adapter/business-result'
    require(build.source_manifest(current) == build.source_manifest(args.module) == before,
            'RESPONSE_A1_SOURCE_DRIFT')
    qualification = Path(__file__).resolve().parents[2]/'docs/tests/observability/evidence/jiuwen-p03-body-144-1105/source-class-closure.json'
    args.qualification = strict_json(qualification.read_bytes())
    require(all(build.sha(args.module/'target/classes'/name) == digest
                for name, digest in args.qualification['mainClassSha256'].items()), 'RESPONSE_A1_CLASS_DRIFT')
    xml = args.module/'target/surefire-reports/TEST-com.bankdemo.jiuwen.result.BankSdkConfirmationDeliveryTest.xml'
    suite = ET.parse(xml).getroot()
    properties = {p.get('name'): p.get('value') for p in suite.find('properties')}
    cp = normalize_classpath(properties.get('surefire.test.class.path') or properties['java.class.path'], args.module)
    prior = parent/'fault-five'
    old = strict_json((prior/'summary.json').read_bytes())
    require(old['complete'] and old['sourceStable'], 'RESPONSE_PRIOR_FIXTURE_QUALIFICATION')
    old_classes = prior/'fixture-classes'
    qualified_roots = [*cp, old_classes, args.fixture_source, qualification, xml]
    qualified_inputs = dependency_snapshot(qualified_roots)
    require_qualified_inputs(qualified_inputs, old['inputSha256'], qualified_roots)
    copied = args.evidence/'fixture-classes'
    copied.mkdir()
    for path in old_classes.rglob('*'):
        if not path.is_file():
            continue
        target = copied/path.relative_to(old_classes)
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open('xb') as output:
            output.write(path.read_bytes())
        require(build.sha(target) == build.sha(path) and not os.path.samefile(target, path),
                'RESPONSE_FIXTURE_COPY')
    temp = args.evidence/'temp'
    temp.mkdir()
    java_args = args.evidence/'java.args'
    argfile(java_args, ['-Downed.callback-loopback=true', '-Dfile.encoding=UTF-8',
                       '-Djava.io.tmpdir='+str(temp), '-cp', os.pathsep.join(map(str, [copied, *cp]))])
    inputs = [*cp, copied, java_args, xml, args.fixture_source, qualification, args.java, args.redis,
              parent/'bank-dependency-source-lock.json']
    inputs += [Path(m.__file__).resolve() for name, m in sys.modules.copy().items()
               if name.startswith('jiuwen_') and getattr(m, '__file__', None)]
    inputs.append(Path(__file__).resolve())
    save(args.evidence/'qualified-reuse.json', dict(
        appFull=dict(path=str(parent/'evidence/final-app-fresh-v3/result.json'),
                     sha256=build.sha(parent/'evidence/final-app-fresh-v3/result.json')),
        priorFixture=dict(path=str(prior/'summary.json'), sha256=build.sha(prior/'summary.json')),
        classpathXml=dict(path=str(xml), sha256=build.sha(xml)),
        originalQualifiedInputs=qualified_inputs, actualClasspath=list(map(str, [copied, *cp])),
        sourceHeads={k: e['head'] for k, e in lock['sources'].items()},
        fixtureReuse='Real independent copy; exact existing qualified class bytes; no new compilation'))
    return java_args, inputs


def run_case(args, name, java_args):
    drop, leg = name.split('-')
    dropped, stream = drop == 'drop', leg == 'stream'
    folder = args.evidence/name
    folder.mkdir()
    d = dict(case=name, status='RUNNING', complete=False, cleanupErrors=[], startedAtUtc=now())
    nodes = []
    server = push = response = None
    primary = None
    started = time.monotonic()
    try:
        server = OwnedRedis(folder, args.redis)
        root_port, leaf_port = free_port(), free_port()
        push = Relay(root_port, folder, server.port)
        sid = 'response-148-'+uuid.uuid4().hex[:12]
        d['sid'] = sid

        def node(role, port):
            result = FaultNode(folder, role, port, leaf_port, root_port, push.port, server.port,
                               java_args, args.module, args.java, 'healthy', sid)
            nodes.append(result)
            ready = result.await_ready()
            require_archive_ready('BUSINESS_ARTIFACTS_V2', ready)
            d[role+'Ready'] = ready
            d[role+'Loaded'] = loaded(args, ready)
            return result

        leaf = node('leaf', leaf_port)
        node('root', root_port)
        raw, frames = send(root_port, sid, '向张三转账100元', False)
        (folder/'initial-wire.txt').write_text(raw, encoding='utf-8')
        initial = task_updates(frames)[-1]
        require(task_state(initial) == 'input-required', 'RESPONSE_INITIAL_WAIT_REQUIRED')
        task = initial['id']
        d['rootTask'] = task
        state = request(f'http://127.0.0.1:{root_port}/owned/state?task={task}')
        leaf_task = state['shadow']['metadata']['_remote_batch']['members'][0]['remoteTaskId']
        d['leafTask'] = leaf_task
        d['leafBefore'] = await_pending(leaf_port, leaf_task)
        save(folder/'identities.json', dict(rootTask=task, leafTask=leaf_task))
        keys = redis(server.port, 'KEYS', 'bank:money-execution:v1:*')
        require(len(keys) == 1, 'RESPONSE_PERMIT_COUNT')
        key = keys[0].decode()
        permit = redis(server.port, 'GET', key)
        require(strict_json(permit)['state'] == 'PREPARED', 'RESPONSE_PREPARED_REQUIRED')
        d.update(moneyKey=key, permitBefore=permit.decode())
        await_events(folder/'root/outbox.db', sid, 1)
        d['waitingBytes'] = frozen_event_payloads(folder/'root/outbox.db', sid)
        require(request(f'http://127.0.0.1:{root_port}/owned/sdk-write-fault/arm',
                        dict(sid=sid, task=task)) == {'armed': True}, 'RESPONSE_COUNTER_NOT_ARMED')
        leaf.stop()
        nodes.remove(leaf)
        payload = dict(jsonrpc='2.0', id=uuid.uuid4().hex,
                       method='SendStreamingMessage' if stream else 'SendMessage',
                       params=dict(message=dict(role='ROLE_USER', contextId=sid, taskId=task,
                                                messageId=uuid.uuid4().hex,
                                                parts=[dict(kind='text', text='确认')]),
                                   configuration=dict(returnImmediately=False)))
        save(folder/'request.json', payload)
        raw_task_at_delivery = []

        def observe():
            stored = redis(server.port, 'GET', 'a2a:task:'+task)
            writes = [strict_json(x) for x in (folder/'root/sdk-write-fault.jsonl').read_bytes().splitlines()]
            snapshot = dict(journal=current_journal(server.port, task), task=strict_json(stored)['task'], writes=writes)
            validate_durable(snapshot, sid, task, d['rootReady']['pid'])
            snapshot['observedAtUtc'] = now()
            snapshot['taskBytesSha256'] = hashlib.sha256(stored).hexdigest()
            save(folder/'at-delivery.json', snapshot)
            d['atDelivery'] = snapshot
            raw_task_at_delivery.append(stored)
            return dict(snapshotPath=str(folder/'at-delivery.json'),
                        snapshotSha256=build.sha(folder/'at-delivery.json'),
                        state='ACKNOWLEDGED', taskBytesSha256=snapshot['taskBytesSha256'])

        response = ResponseRelay(root_port, payload, stream, dropped, observe)
        client = http.client.HTTPConnection('127.0.0.1', response.port, timeout=45)
        try:
            client.request('POST', '/a2a/', json.dumps(payload, ensure_ascii=False).encode(),
                           {'Content-Type': 'application/json'})
            reply = client.getresponse()
            client_raw = reply.read()
            d['client'] = dict(status=reply.status, eof=True, bytes=len(client_raw),
                               sha256=hashlib.sha256(client_raw).hexdigest())
        finally:
            client.close()
        (folder/'client-wire.txt').write_bytes(client_raw)
        response.close()
        d['responseRelay'] = response.snapshot()
        save(folder/'response-relay.json', d['responseRelay'])
        require(not response.errors and len(response.rows) == 1
                and response.rows[0]['terminalObserved'] and response.rows[0]['dropped'] == dropped,
                'RESPONSE_CUT_NOT_OBSERVED')
        require(client_raw == response.forwarded and bool(response.withheld) == dropped,
                'RESPONSE_ACTUAL_CLIENT_BYTES')
        client_frames = ([strict_json(line[5:].strip()) for line in client_raw.splitlines()
                          if line.startswith(b'data:') and line[5:].strip() != b'[DONE]'] if stream
                         else [strict_json(client_raw)] if client_raw else [])
        validate_client(client_frames, dropped, payload['id'], task, sid)
        read_id = uuid.uuid4().hex
        readback = request(f'http://127.0.0.1:{root_port}/a2a/',
                           dict(jsonrpc='2.0', id=read_id, method='GetTask', params=dict(id=task)))
        require(terminal_frame(readback, read_id, task, sid), 'RESPONSE_GET_TASK_NOT_ORIGINAL_FAILED')
        save(folder/'get-task.json', readback)
        final_raw = redis(server.port, 'GET', 'a2a:task:'+task)
        require(raw_task_at_delivery == [final_raw], 'RESPONSE_GET_TASK_CHANGED_SDK_BYTES')
        final = current_journal(server.port, task)
        original = d['atDelivery']['journal']
        require(final['head'] == original['head'] and final['entry']['state'] == 'ACKNOWLEDGED'
                and all(final['entry'][k] == original['entry'][k]
                        for k in ['source', 'generation', 'event', 'fingerprint', 'binding', 'checksum']),
                'RESPONSE_READBACK_CHANGED_ORIGINAL_EVENT')
        require(redis(server.port, 'GET', key) == permit and redis(server.port, 'TTL', key) == -1
                and redis(server.port, 'KEYS', 'bank:money-execution:v1:*') == keys,
                'RESPONSE_PERMISSION_CHANGED')
        await_events(folder/'root/outbox.db', sid, 2)
        events = frozen_event_payloads(folder/'root/outbox.db', sid)
        require(len(events) == 2 and all(events.get(k) == v for k, v in d['waitingBytes'].items()),
                'RESPONSE_ORIGINAL_WAITING_FACT_CHANGED')
        rows = [strict_json(x) for x in (folder/'body.jsonl').read_bytes().splitlines()]
        d['counts'] = body_observation(rows, [d['leafReady']['pid']], 0)
        d.update(finalTask=strict_json(final_raw)['task'], finalJournal=final, getTask=readback,
                 permitAfter=redis(server.port, 'GET', key).decode(), finalEventBytes=events,
                 clientReceivedTerminal=not dropped, complete=True)
    except BaseException as error:
        primary = error
        d.update(failureType=type(error).__name__, failureCode=str(error))
    finally:
        if response is not None:
            try:
                response.close()
            except BaseException as error:
                d['cleanupErrors'].append(type(error).__name__)
        for item in reversed(nodes):
            try: item.stop()
            except BaseException as error: d['cleanupErrors'].append(type(error).__name__)
        if push is not None:
            try: push.close()
            except BaseException as error: d['cleanupErrors'].append(type(error).__name__)
        if server is not None:
            try: server.close(folder)
            except BaseException as error: d['cleanupErrors'].append(type(error).__name__)
        if d['cleanupErrors']: d['complete'] = False
        d['status'] = 'PASS' if d['complete'] else 'FAIL'
        d.update(seconds=round(time.monotonic()-started, 3), endedAtUtc=now())
        save(folder/'summary.json', d)
    if primary is not None:
        raise primary
    require(d['complete'], 'RESPONSE_CLEANUP')
    return d


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('runtime', 'solution', 'core', 'module', 'repository', 'fixture-source', 'evidence', 'java', 'redis'):
        parser.add_argument('--'+name, type=Path, required=True)
    parser.add_argument('--case', choices=('all', *CASES), default='all')
    args = parser.parse_args()
    args.evidence.mkdir(parents=True)
    selected = CASES if args.case == 'all' else (args.case,)
    report = dict(complete=False, startedAtUtc=now(), selectedCases=selected,
                  cases={name:dict(status='NOT_RUN') for name in CASES})
    started = time.monotonic()
    save(args.evidence/'command.json', dict(argv=[sys.executable, *sys.argv], cwd=str(Path.cwd())))
    before = inputs = None
    try:
        java_args, inputs = prepare(args)
        before = dependency_snapshot(inputs)
        save(args.evidence/'input-before.json', before)
        for name in selected:
            report['cases'][name] = run_case(args, name, java_args)
        report['complete'] = True
    except BaseException as error:
        report.update(failureType=type(error).__name__, failureCode=str(error))
        for case in CASES:
            path = args.evidence/case/'summary.json'
            if path.exists(): report['cases'][case] = strict_json(path.read_bytes())
    finally:
        if before is not None:
            try:
                after = dependency_snapshot(inputs)
                save(args.evidence/'input-after.json', after)
                report['sourceStable'] = before == after
                lock = strict_json((args.evidence/'dependency-source-lock.json').read_bytes())
                source_after = {k:dict(head=build.git(getattr(args, k), 'rev-parse', 'HEAD'),
                                      dirty=build.git(getattr(args, k), 'status', '--porcelain'))
                                for k in lock['sources']}
                save(args.evidence/'source-roots-after.json', source_after)
                report['sourceRootsStable'] = all(v['head'] == lock['sources'][k]['head']
                                                 and not v['dirty'] for k, v in source_after.items())
                current = Path(__file__).resolve().parents[2]/'demo/mobile-bank-jiuwen-java/adapter/business-result'
                report['a1SourceStable'] = (build.source_manifest(current)
                    == strict_json((args.module.parent/'source-before.json').read_bytes()))
                report['complete'] = (report['complete'] and report['sourceStable']
                                      and report['sourceRootsStable'] and report['a1SourceStable'])
            except BaseException as error:
                report.update(complete=False, inputCheckError=type(error).__name__+':'+str(error))
        report.update(seconds=round(time.monotonic()-started, 3), endedAtUtc=now())
        save(args.evidence/'summary.json', report)
    return 0 if report['complete'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
