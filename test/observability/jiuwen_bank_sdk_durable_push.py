"""119 T6 owned bank network driver. Real SDK/S/Core/money; no candidate/native claim."""
import argparse, copy, datetime, hashlib, http.client, json, os, shutil, socket, subprocess, sys
import threading, time, uuid, xml.etree.ElementTree as ET
from urllib.parse import urlparse, unquote
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from jiuwen_bank_sdk_inactive_callback import idle, root_confirm, body_once, body_records
from jiuwen_bank_sdk_callback_cancel import journal, raw_task, wait, save
from jiuwen_confirmation_joint_recovery import Node, free_port, task_state, request
from jiuwen_money_http import redis, send, task_updates, await_events
from jiuwen_restricted_recovery import require, frozen_event_payloads, retained_event_payloads
from jiuwen_shadow_first_create import argfile, run_process, strict_json

CASES = ('503', 'leaf-cold', 'root-cold', 'lost-receipt', 'dual-owner', 'aof-cold')
MODULE = Path('demo/mobile-bank-jiuwen-java/adapter/business-result')
SELECTORS = ('BankSdkConfirmationDeliveryTest', 'BankConfirmationShadowRestartTest',
             'BankCaptureContinuationOrderingTest', 'BankBusinessResultHttpVerticalTest',
             'BankRootStreamClosureProcessTest', 'BankConfirmationContractTest')
ARCHIVE_V1 = 'ALL_ARTIFACTS_V1'
ARCHIVE_V2 = 'BUSINESS_ARTIFACTS_V2'
PROGRESS_KEY = 'openjiuwen.stream.progress.v1'


def require_archive_ready(expected, ready):
    require(ready.get('streamArchiveVersion') == expected, 'BANK_ARCHIVE_PROFILE_NOT_LOADED')


def require_archive_terminal(version, task):
    if version == ARCHIVE_V2:
        require((task.get('metadata') or {}).get(PROGRESS_KEY) ==
                dict(version='business-artifacts-v2', state='CLOSED'), 'BANK_ARCHIVE_TERMINAL_NOT_CLOSED')
    return dict(taskId=task.get('id'), version=version, progress=(task.get('metadata') or {}).get(PROGRESS_KEY))


def sha(raw): return hashlib.sha256(raw).hexdigest()


def access(path):
    p = Path(path).absolute()
    return p if os.name != 'nt' or str(p).startswith('\\\\?\\') else Path('\\\\?\\' + str(p))


def hashes(root):
    r = access(root)
    return {p.relative_to(r).as_posix(): sha(p.read_bytes()) for p in sorted(r.rglob('*')) if p.is_file()}


def verify_dependency_source_lock(args):
    """The owned dependency build supplies its source/class proof, never infer provenance from version."""
    lock_path = getattr(args, 'dependency_lock', None) or args.repository.parent/'bank-dependency-source-lock.json'
    lock = strict_json(lock_path.read_bytes())
    for name in ('runtime', 'solution', 'core'):
        entry = lock['sources'][name]
        require(Path(entry['path']).resolve() == getattr(args, name).resolve(), 'BANK_SOURCE_ROOT_MISMATCH')
        actual = {p:sha(access(getattr(args,name)/p).read_bytes()) for p in entry['files']}
        require(actual == entry['files'], 'BANK_SOURCE_LOCK_DRIFT_'+name)
    for name, digest in lock['jars'].items():
        require(sha(access(args.repository/name).read_bytes()) == digest, 'BANK_DEPENDENCY_SOURCE_LOCK_DRIFT')
    save(args.evidence/'dependency-source-lock.json', lock)
    return lock


def assert_loaded(args, ready):
    observed = []
    for cls, item in ready['loadedClasses'].items():
        origin = unquote(urlparse(item['source']).path)
        if os.name == 'nt' and origin.startswith('/') and origin[2:3] == ':': origin = origin[1:]
        path = Path(origin)
        resource = cls.replace('.', '/')+'.class'
        if path.suffix == '.jar':
            import zipfile
            artifact=getattr(args,'artifact',None)
            require(path.is_relative_to(args.repository) or (artifact is not None and path.resolve()==artifact.resolve()
                    and sha(access(path).read_bytes())==args.artifact_sha), 'BANK_LOADED_FOREIGN_JAR')
            with zipfile.ZipFile(access(path)) as z: digest = sha(z.read(resource))
        else:
            require(path.is_relative_to(args.evidence), 'BANK_LOADED_FOREIGN_CLASSES')
            digest = sha(access(path/resource).read_bytes())
        require(digest == item['sha256'], 'BANK_ACTUAL_LOADED_CLASS_MISMATCH')
        observed.append(dict(className=cls, origin=str(path), classSha256=digest))
    return observed


class DurableNode(Node):
    """Only process deployment; inherited stop owns exactly this Popen."""
    def __init__(self, folder, role, stage, port, leaf_port, root_port, relay_port, redis_port, java_args, module, java,
                 stream_archive_version=ARCHIVE_V1, pending_projection=False, decisions=False, source_decisions=False, dispatches=False, dispatch_crash=None, money_crash=None, dispatch_timeout_millis=120000, dual_dispatch_workers=False, ready_seconds=75):
        self.root, self.role, self.stage, self.port = folder, role, stage, port
        require(30 <= ready_seconds <= 150, 'BANK_READY_BUDGET')
        self.ready_seconds = ready_seconds
        self.ready = folder / f'{role}-{stage}-ready.json'
        workspace = folder / role
        workspace.mkdir(exist_ok=True)
        config = folder / f'{role}-{stage}-config.json'
        save(config, dict(durablePush=True, strictDelivery=True, streamArchiveVersion=stream_archive_version, role=role, port=port,
             leafPort=leaf_port, rootPort=root_port, relayPort=relay_port, redisPort=redis_port,
             enableEpoch='owned-bank-133', restored=stage >= 2, moneyEnabled=role == 'leaf', pendingProjection=pending_projection, decisions=decisions,
             sourceDecisionProbe=source_decisions and role=='root', dispatches=dispatches and role=='root', leafCheckpoint=str(folder/'leaf/core.db'),
             dispatchCrash=dispatch_crash if role=='root' else None, moneyCrash=money_crash if role=='leaf' else None, dispatchTimeoutMillis=dispatch_timeout_millis, dualDispatchWorkers=dual_dispatch_workers,
             redisReadTimeoutMillis=8000 if dispatches else None,
             workspace=str(workspace), checkpoint=str(workspace/'core.db'),
             outbox=str(workspace/'outbox.db'), ready=str(self.ready),
             identities=str(folder/'identities.json'), counter=str(folder/'body.jsonl')))
        self.log = (folder/f'{role}-{stage}.log').open('xb')
        self.started = time.monotonic()
        try:
            self.process = subprocess.Popen([str(java), '@'+str(java_args),
                'bankjoint.testsupport.BankJointRecoveryProcess', str(config)],
                cwd=module, stdout=self.log, stderr=subprocess.STDOUT)
        except BaseException:
            self.log.close()
            raise

    def await_ready(self):
        def ready():
            require(self.process.poll() is None, f'{self.role}_EXITED_BEFORE_READY')
            if not self.ready.exists(): return None
            try: r = strict_json(self.ready.read_bytes())
            except PermissionError: return None  # Windows atomic rename handle, bounded by ready timeout.
            require(r['pid'] == self.process.pid and 'PersistenceCheckpointer' in r['checkpoint'], 'BANK_PID_CHECKPOINT')
            require(r.get('durablePush', {}).get('ready') is True, 'BANK_DURABLE_BUNDLE_NOT_READY')
            # 129/79: the authenticated new route is independent of the legacy HTTP-sender gate.
            require(r['deliveryProfile'] == 'ROOT' and r['durableCallbackBound'], 'BANK_PUSH_PROFILE')
            return r
        return wait(ready, 'BANK_READY_TIMEOUT', self.ready_seconds)


class Relay:
    """Owned fixed receiver: inject transport faults, forward original bytes/headers."""
    def __init__(self, port, folder, redis_port):
        self.folder, self.mode = folder, '503'
        self.lock = threading.Lock()
        self.events, self.errors = [], []
        owner = self
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args): pass
            def do_POST(self):
                connection = None
                try:
                    require(self.path == '/a2a/push-notifications/callback', 'RELAY_FIXED_ROUTE')
                    size = int(self.headers['Content-Length'])
                    require(0 < size <= 1048576, 'RELAY_SIZE')
                    raw = self.rfile.read(size)
                    require(len(raw) == size, 'RELAY_TRUNCATED')
                    headers = {k: self.headers[k] for k in ['Content-Type', 'X-Jiuwen-Push-Proof',
                               'X-Jiuwen-Push-Mac', 'X-A2A-Notification-Id']}
                    require(all(headers.values()), 'RELAY_PROOF_HEADERS_MISSING')
                    with owner.lock:
                        mode = owner.mode
                        if mode == 'lost': owner.mode = 'forward'
                        event = dict(index=len(owner.events), payloadSha256=sha(raw), mode=mode,
                                     deliveryId=headers['X-A2A-Notification-Id'], forwarded=False,
                                     proofSha256=sha(headers['X-Jiuwen-Push-Proof'].encode()),
                                     macSha256=sha(headers['X-Jiuwen-Push-Mac'].encode()))
                        owner.events.append(event)
                    event['claimWitness'] = push_rows(redis_port)
                    if mode == '503': status, response = 503, b'{"error":"owned unavailable"}'
                    else:
                        connection = http.client.HTTPConnection('127.0.0.1', port, timeout=20)
                        connection.request('POST', self.path, raw, headers)
                        reply = connection.getresponse()
                        status, response = reply.status, reply.read()
                        event['forwarded'] = True
                    event.update(status=status, responseSha256=sha(response))
                    with (folder/'relay-events.jsonl').open('a', encoding='utf-8') as observed:
                        observed.write(json.dumps(event)+'\n')
                    if mode == 'lost':
                        event['responseDropped'] = True
                        self.close_connection = True
                        self.connection.shutdown(socket.SHUT_RDWR)
                        return
                    self.send_response(status)
                    self.send_header('Content-Type', 'application/json')
                    self.send_header('Content-Length', str(len(response)))
                    self.end_headers()
                    self.wfile.write(response)
                except BaseException as error:
                    with owner.lock: owner.errors.append(type(error).__name__+':'+str(error))
                finally:
                    if connection: connection.close()
        self.server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        self.server.daemon_threads = False
        self.port = self.server.server_port
        self.thread = threading.Thread(target=self.server.serve_forever, name='owned-durable-relay')
        self.thread.start()

    def set_mode(self, mode):
        require(mode in ('503', 'lost', 'forward'), 'RELAY_MODE')
        with self.lock: self.mode = mode

    def snapshot(self):
        with self.lock: return copy.deepcopy(dict(events=self.events, errors=self.errors))

    def close(self):
        self.server.shutdown(); self.server.server_close(); self.thread.join(5)
        save(self.folder/'relay.json', self.snapshot())
        require(not self.thread.is_alive() and not self.errors, 'RELAY_CLEANUP')


class AofRedis:
    """Owns PID/port/AOF directory; cold restart never deletes persistence."""
    def __init__(self, folder, exe):
        self.folder, self.exe, self.port, self.stage = folder, exe, free_port(), 0
        self.directory = folder/'redis'; self.directory.mkdir()
        self.process = None
        try: self.start()
        except BaseException:
            if self.process is not None:
                if self.process.poll() is None: self.process.terminate()
                self.process.wait(timeout=15)
            self.log.close()
            raise

    def start(self):
        self.stage += 1
        self.log = (self.folder/f'redis-{self.stage}.log').open('xb')
        self.process = subprocess.Popen([str(self.exe), '--bind', '127.0.0.1', '--port', str(self.port),
            '--dir', str(self.directory), '--save', '', '--appendonly', 'yes', '--appendfsync', 'always'],
            stdout=self.log, stderr=subprocess.STDOUT)
        def ready():
            require(self.process.poll() is None, 'OWNED_REDIS_EXITED')
            try:
                # AOF startup may answer LOADING before INFO is available; do not swallow other Redis errors.
                with socket.create_connection(('127.0.0.1', self.port), timeout=2) as connection:
                    connection.sendall(b'*1\r\n$4\r\nPING\r\n')
                    with connection.makefile('rb') as response: reply = response.readline(2048)
                if reply.startswith(b'-LOADING '): return False
                require(reply == b'+PONG\r\n', 'REDIS_UNEXPECTED_READY_REPLY')
                require(b'process_id:'+str(self.process.pid).encode() in redis(self.port, 'INFO', 'server').splitlines(), 'REDIS_PID')
                require(redis(self.port, 'CONFIG', 'GET', 'appendonly') == [b'appendonly', b'yes'], 'REDIS_AOF')
                require(redis(self.port, 'CONFIG', 'GET', 'appendfsync') == [b'appendfsync', b'always'], 'REDIS_FSYNC')
                return True
            except OSError: return False
        wait(ready, 'REDIS_READY', 15)

    def stop(self):
        if self.process.poll() is None:
            require(b'process_id:'+str(self.process.pid).encode() in redis(self.port, 'INFO', 'server').splitlines(), 'REDIS_STOP_OWNER')
            self.process.terminate(); self.process.wait(timeout=15)
        self.log.close()
        save(self.folder/f'redis-{self.stage}-exit.json', dict(pid=self.process.pid, actualExit=self.process.returncode))


def push_rows(port):
    """Independent raw persistence observation; no proof/MAC bytes in diagnostics."""
    result = []
    for raw in redis(port, 'KEYS', 'a2a:push-work:v1:*'):
        key = raw.decode(); record = redis(port, 'HGET', key, 'record')
        value = strict_json(record)
        # Receipt/MAC and frozen payload remain in the owned Redis original; persist only safe fields.
        safe = {k: value[k] for k in ('state', 'attempts', 'fence', 'version', 'reason', 'binding', 'eventFingerprint', 'leaseOwner', 'leaseUntilMillis',
                'payloadSha256', 'deliveryId', 'createdAtMillis', 'deadlineMillis') if k in value}
        safe['receiptSha256'] = sha(value.get('receipt', '').encode())
        result.append(dict(key=key, ttl=redis(port, 'TTL', key), record=safe))
    return result


def shadow(port, task):
    return request(f'http://127.0.0.1:{port}/owned/state?task={task}')['shadow']


def assert_sdk_origin(batch, acknowledged):
    system, agent, task, context, conversation, turn, producer = strict_json(acknowledged['entry']['binding'])
    expected = dict(schema='1', system=system, agent=agent, task=task, context=context,
                    conversation=conversation, input=turn, producer=producer)
    require(batch['sdkInput'] == expected, 'BANK_ORIGINAL_SDK_INPUT_NOT_PRESERVED')
    return expected


def receipts(port):
    rows = []
    for key in redis(port, 'KEYS', 'a2a:push-receipt:v1:*'):
        raw = redis(port, 'GET', key.decode()); value = strict_json(raw)
        rows.append(dict(key=key.decode(), sha256=sha(raw), receipt={k:v for k,v in value.items() if k != 'mac'}))
    return rows


def submit_owned_decision(port, view, choice, request_id, dispatches=False):
    """Test fixture calls production Java admission. This is not a C11 public credential test."""
    connection = http.client.HTTPConnection('127.0.0.1', port, timeout=20)
    try:
        body = json.dumps(dict(projection=view, choice=choice)).encode()
        connection.request('POST', '/owned/dispatch-decisions' if dispatches else '/owned/decisions', body, {'Content-Type': 'application/json', 'X-Owned-Probe-Id': request_id})
        reply = connection.getresponse()
        return dict(status=reply.status, payload=strict_json(reply.read()))
    finally:
        connection.close()


def case(args, name, java_args, module):
    folder = args.evidence/name; folder.mkdir()
    nodes = []; relay = server = None
    started = time.monotonic()
    report = dict(case=name, status='NOT_RUN', cleanupErrors=[], startedAtUtc=datetime.datetime.now(datetime.timezone.utc).isoformat())
    failure = None
    try:
        server = AofRedis(folder, args.redis)
        rp, lp = free_port(), free_port()
        relay = Relay(rp, folder, server.port)
        sid = 'durable-bank-'+uuid.uuid4().hex[:12]; report['sid'] = sid
        stages = {}
        dispatch_started = False
        def node(role, stage, port):
            stage = max(stage, stages.get(role, 0)+1); stages[role] = stage
            n = DurableNode(folder, role, stage, port, lp, rp, relay.port, server.port,
                            java_args, module, args.java, args.stream_archive_version, getattr(args, 'pending_projection', False), getattr(args, 'decisions', False), getattr(args,'source_decisions',False),getattr(args,'dispatches',False),
                            ready_seconds=getattr(args, 'node_ready_seconds', 75))
            nodes.append(n); report[f'{role}{stage}Ready'] = n.await_ready()
            report[f'{role}{stage}StartupSeconds'] = time.monotonic()-n.started
            require_archive_ready(args.stream_archive_version, report[f'{role}{stage}Ready'])
            require(report[f'{role}{stage}Ready'].get('pendingProjectionEnabled') ==
                    (role == 'leaf' and getattr(args, 'pending_projection', False)), 'BANK_PENDING_PROFILE_NOT_LOADED')
            require(report[f'{role}{stage}Ready'].get('decisionsEnabled') ==
                    (role == 'leaf' and getattr(args, 'decisions', False)), 'BANK_DECISION_PROFILE_NOT_LOADED')
            if hasattr(args, 'repository'):
                report[f'{role}{stage}LoadedBindings'] = assert_loaded(args, report[f'{role}{stage}Ready'])
            # A pre-decision cold restart still waits for the first explicit start below.
            if role=='root' and dispatch_started:
                report[f'root{stage}DispatchRecoveryStarted']=request(f'http://127.0.0.1:{port}/owned/start-dispatch',{})
            return n
        leaf = node('leaf', 1, lp)
        if name == 'dual-owner': node('leaf', 2, free_port())
        root = node('root', 1, rp)
        raw, frames = send(rp, sid, '向张三转账100元', False)
        (folder/'initial-wire.txt').write_text(raw, encoding='utf-8')
        first = task_updates(frames)[-1]
        require(task_state(first) == 'input-required', 'BANK_INITIAL_WAIT')
        rt = first['id']; report['rootTask'] = rt
        report['initialJournal'] = journal(server.port, 'intent-bank-router', rt, 1)
        initial_batch = shadow(rp, rt)['metadata']['_remote_batch']
        report['initialSdkOrigin'] = assert_sdk_origin(initial_batch, report['initialJournal'])
        member = initial_batch['members'][0]
        lt = member['remoteTaskId']; report['leafTask'] = lt
        save(folder/'identities.json', dict(rootTask=rt, leafTask=lt))
        await_events(folder/'root/outbox.db', sid, 1)
        original = frozen_event_payloads(folder/'root/outbox.db', sid)
        money_keys = redis(server.port, 'KEYS', 'bank:money-execution:v1:*')
        require(len(money_keys) == 1, 'BANK_MONEY_COUNT')
        mk = money_keys[0].decode(); prepared = strict_json(redis(server.port, 'GET', mk))
        require(prepared['state'] == 'PREPARED', 'BANK_NOT_PREPARED')
        if getattr(args, 'pending_projection', False):
            def pending_view():
                state = request(f'http://127.0.0.1:{lp}/owned/state?task={lt}')
                observation = state.get('pendingProjectionObservation') or {}
                view = observation.get('view')
                require(observation.get('issueCode') is None and view is not None, 'BANK_PENDING_VIEW_MISSING')
                binding = strict_json(prepared['binding'].encode())
                require(len(binding) == 8 and binding[2] == sid and binding[3] == lt, 'BANK_PENDING_MONEY_BINDING')
                require(view == dict(sessionId=sid, leafTaskId=lt, operationId=binding[5],
                        attempt=binding[6], projectionVersion=1, state='PENDING'), 'BANK_PENDING_ORIGINAL_IDENTITY')
                return dict(view=view, stamp=state['pendingProjectionStamp'], carrier=state['pendingCapture'])
            initial_projection = pending_view(); report['pendingProjectionBefore'] = initial_projection
            if name in ('leaf-cold', 'aof-cold'):
                if name == 'aof-cold':
                    for n in reversed(nodes): n.stop()
                    nodes.clear(); server.stop(); server.start()
                    leaf = node('leaf', 2, lp); root = node('root', 2, rp)
                else:
                    leaf.stop(); nodes.remove(leaf); leaf = node('leaf', 2, lp)
                report['pendingProjectionCold'] = pending_view()
                require(report['pendingProjectionCold'] == initial_projection, 'BANK_PENDING_COLD_IDENTITY_CHANGED')
        require(not any(r['event'] in ('BODY_ENTER', 'BODY_RETURN') for r in body_records(folder)), 'BANK_PREMATURE_BODY')
        dispatches=getattr(args,'dispatches',False);decision_port=rp if dispatches else lp
        if getattr(args, 'decisions', False):
            view = initial_projection['view']
            report['decisionAdmission'] = submit_owned_decision(decision_port, view, 'CONFIRM', uuid.uuid4().hex, dispatches)
            admission = report['decisionAdmission']
            require(admission['status'] == 200 and admission['payload']['replayed'] is False and
                    admission['payload']['receipt']['state'] == 'ACCEPTED', 'BANK_DECISION_NOT_PERSISTED')
            changed_view = dict(view, projectionVersion=2)
            report['decisionVersionReplay'] = submit_owned_decision(decision_port, changed_view, 'CONFIRM', uuid.uuid4().hex, dispatches)
            replay = report['decisionVersionReplay']
            require(replay['status'] == 200 and replay['payload']['replayed'] is True and
                    replay['payload']['receipt'] == admission['payload']['receipt'], 'BANK_DECISION_REPLAY_REFRESHED')
            report['decisionConflict'] = submit_owned_decision(decision_port, view, 'CANCEL', uuid.uuid4().hex, dispatches)
            require(report['decisionConflict']['status'] == 409, 'BANK_DECISION_CONFLICT_ALLOWED')
            require(strict_json(redis(server.port, 'GET', mk)) == prepared, 'BANK_ADMISSION_CONSUMED_MONEY')
            report['decisionExecutingPid'] = leaf.process.pid
        confirmation = dict(jsonrpc='2.0', id=uuid.uuid4().hex, method='SendMessage', params=dict(
            message=dict(role='ROLE_USER', taskId=rt, contextId=sid, messageId=uuid.uuid4().hex,
                         parts=[dict(kind='text', text='确认')]), configuration=dict(returnImmediately=False)))
        if dispatches:
            report['dispatchStarted']=request(f'http://127.0.0.1:{rp}/owned/start-dispatch',{})
            dispatch_started = True
            # Admission can be durable while the public task still shows the preceding input.
            report['waitingJournal'] = journal(server.port, 'intent-bank-router', rt, 2)
            confirmed=request(f'http://127.0.0.1:{rp}/owned/state?task={rt}')['task']
            report['dispatchWaiting']=request(f'http://127.0.0.1:{rp}/owned/dispatch-decision?sid={sid}&operation={view["operationId"]}&attempt={view["attempt"]}')
        else:
            confirmed = root_confirm(rp, confirmation, folder, False)
        require(task_state(confirmed) == 'input-required' and confirmed['id'] == rt, 'BANK_CONFIRM_WAIT')
        if not dispatches:
            report['waitingJournal'] = journal(server.port, 'intent-bank-router', rt, 2)
        waiting_batch = shadow(rp, rt)['metadata']['_remote_batch']
        report['waitingSdkOrigin'] = assert_sdk_origin(waiting_batch, report['waitingJournal'])
        if dispatches:
            origin = report['waitingSdkOrigin']
            require(report['dispatchWaiting']['rootInput'] == dict(producer=origin['producer'],
                    conversationId=origin['conversation'], inputId=origin['input']), 'BANK_DISPATCH_WRONG_ADMITTED_INPUT')
        idle(rp, rt)
        wait(lambda: any(e.get('status') == 503 for e in relay.snapshot()['events']), 'BANK_NO_503', 25)
        wait(lambda: task_state(raw_task(server.port, lt)) == 'completed', 'BANK_LEAF_NOT_COMPLETED', 20)
        report['body'] = body_once(folder)
        consumed = strict_json(redis(server.port, 'GET', mk))
        require(consumed['state'] == 'CONSUMED' and consumed['binding'] == prepared['binding'], 'BANK_MONEY_IDENTITY')
        if getattr(args, 'pending_projection', False):
            state = request(f'http://127.0.0.1:{lp}/owned/state?task={lt}')
            require(state['pendingProjectionStamp']['state'] == 'RESOLVED' and
                    state['pendingProjectionStamp']['revision'] == 1 and
                    state['pendingProjectionObservation']['view'] is None, 'BANK_PENDING_NOT_RESOLVED')
            keys = redis(server.port, 'KEYS', 'bank:pending-transfer-projection:v1:*')
            require(len(keys) == 1, 'BANK_PENDING_AUTHORITY_COUNT')
            report['pendingProjectionResolved'] = dict(core=state['pendingProjectionStamp'],
                    authority=strict_json(redis(server.port, 'GET', keys[0].decode())), ttl=redis(server.port, 'TTL', keys[0].decode()))
            require(report['pendingProjectionResolved']['authority'] == state['pendingProjectionStamp'] and
                    report['pendingProjectionResolved']['ttl'] == -1, 'BANK_PENDING_AUTHORITY_RESOLUTION')
        core = request(f'http://127.0.0.1:{rp}/owned/session?sid={sid}')
        report['coreBefore'] = core
        require(core['corePending'] and core['corePendingData']['interruptedTools'][0]['toolCall']['id'] == member['toolCallId'], 'BANK_CORE_ORIGINAL_WAIT')
        report['workBefore'] = push_rows(server.port)
        require(len(report['workBefore']) == 1, 'BANK_DURABLE_WORK_COUNT')
        signed_input = folder/'verification-input.json'
        save(signed_input, dict(binding=waiting_batch['members'][0]['businessResultBinding'], task=raw_task(server.port, lt)))
        verification = run_process([str(args.java), '@'+str(java_args), 'bankjoint.testsupport.BankCallbackVerificationProcess', str(signed_input)], folder/'verification.log')
        report['businessSignatureVerification'] = verification
        require(verification['actual_exit'] == 0, 'BANK_ORIGINAL_BUSINESS_SIGNATURE')
        if name == 'leaf-cold': leaf.stop(); nodes.remove(leaf); leaf = node('leaf', 2, lp)
        elif name == 'root-cold': root.stop(); nodes.remove(root); root = node('root', 2, rp)
        elif name == 'aof-cold':
            for n in reversed(nodes): n.stop()
            nodes.clear()
            frozen_work = push_rows(server.port); report['aofWorkBefore'] = frozen_work
            before = hashes(server.directory); require(bool(before), 'BANK_NO_AOF_FILES')
            report['aofBefore'] = before; old_pid = server.process.pid
            server.stop(); server.start()
            require(server.process.pid != old_pid, 'BANK_REDIS_NOT_NEW_PID')
            require(push_rows(server.port) == frozen_work, 'BANK_AOF_WORK_CHANGED')
            leaf = node('leaf', 2, lp); root = node('root', 2, rp)
        relay.set_mode('lost' if name == 'lost-receipt' else 'forward')
        wait(lambda: task_state(raw_task(server.port, rt)) == 'completed', 'BANK_AUTO_ROOT_NOT_COMPLETED', 50)
        report['finalJournal'] = journal(server.port, 'intent-bank-router', rt, 3)
        report['leafJournal'] = journal(server.port, 'transfer-agent', lt, 2)
        idle(rp, rt)
        report['coreAfter'] = request(f'http://127.0.0.1:{rp}/owned/session?sid={sid}')
        require(report['coreAfter']['corePending'] is False, 'BANK_CORE_NOT_RESUMED')
        def delivered():
            rows = push_rows(server.port)
            return rows if rows and all(x['record'].get('state') == 'DELIVERED' for x in rows) else None
        report['workAfter'] = wait(delivered, 'BANK_WORK_NOT_DELIVERED', 50)
        require(all(r['ttl'] == -1 for r in report['workAfter']), 'BANK_WORK_TTL')
        before_work, after_work = report['workBefore'][0]['record'], report['workAfter'][0]['record']
        for field in ('binding', 'eventFingerprint', 'payloadSha256', 'deliveryId', 'createdAtMillis', 'deadlineMillis'):
            require(before_work[field] == after_work[field], 'BANK_FROZEN_WORK_IDENTITY_CHANGED')
        report['receiptsAfter'] = receipts(server.port)
        require(len(report['receiptsAfter']) == 1 and report['receiptsAfter'][0]['sha256'] == after_work['receiptSha256'], 'BANK_RECEIPT_NOT_ORIGINAL')
        receipt = report['receiptsAfter'][0]['receipt']
        require(receipt['deliveryId'] == after_work['deliveryId'] and receipt['payloadSha256'] == after_work['payloadSha256'], 'BANK_RECEIPT_COORDINATES')
        events = relay.snapshot()['events']; successful = [e for e in events if e.get('status') == 200]
        require(successful and len({e['deliveryId'] for e in events}) == 1 and len({e['payloadSha256'] for e in events}) == 1, 'BANK_FROZEN_RETRY_CHANGED')
        require(all(len(e['claimWitness']) == 1 for e in events), 'BANK_HTTP_CLAIM_WITNESS')
        claims = [e['claimWitness'][0]['record'] for e in events]
        require(all(c['state'] == 'IN_FLIGHT' and c['leaseOwner'] for c in claims) and
                len({(c['leaseOwner'],c['fence']) for c in claims}) == len(events), 'BANK_UNIQUE_HTTP_CLAIM')
        # A claim may stop at a later gate or fail before reaching this receiver. It is not a wire count.
        require(after_work['attempts'] >= len(events) and
                all(c['fence'] <= after_work['fence'] for c in claims) and
                [c['fence'] for c in claims] == sorted(c['fence'] for c in claims), 'BANK_HTTP_CLAIM_ORDER')
        report['deliveryCounts'] = dict(persistedClaims=after_work['attempts'], observedHttpRequests=len(events),
            claimsWithoutObservedHttp=after_work['attempts']-len(events),
            attribution='Extra claims are not attributed to a specific pre-send or network cause without an original witness.')
        if name == 'dual-owner':
            report['ownerSnapshots'] = [request(f'http://127.0.0.1:{n.port}/owned/push?task={lt}') for n in nodes if n.role == 'leaf']
            require(len(report['ownerSnapshots']) == 2 and len({x['pid'] for x in report['ownerSnapshots']}) == 2 and
                    all(x['runtime']['ready'] and x['runtime']['cycles'] > 0 for x in report['ownerSnapshots']), 'BANK_TWO_OWNERS_NOT_ACTIVE')
        if name == 'lost-receipt':
            require(len(successful) >= 2 and successful[0].get('responseDropped') and
                    successful[0]['responseSha256'] == successful[1]['responseSha256'], 'BANK_ORIGINAL_RECEIPT_NOT_REUSED')
        body_once(folder)
        require(strict_json(redis(server.port, 'GET', mk)) == consumed and
                redis(server.port, 'KEYS', 'bank:money-execution:v1:*') == money_keys and redis(server.port, 'TTL', mk) == -1, 'BANK_MONEY_CHANGED')
        retained_event_payloads(original, frozen_event_payloads(folder/'root/outbox.db', sid), 1)
        if getattr(args,'source_decisions',False):
            facts=await_events(folder/'root/outbox.db',sid,2);before_queries=frozen_event_payloads(folder/'root/outbox.db',sid);observations=[]
            for fact in facts:
                observed=request(f'http://127.0.0.1:{rp}/owned/source-decision?sid={sid}&turn={fact["turn_id"]}')
                expected={'COMPLETED':'COMPLETED','FAILED':'FAILED','WAITING_USER':'WAITING_INPUT','CANCELLED':'CANCELLED'}[fact['status']]
                require(observed['status']=='PERSISTED' and observed['state']==expected
                        and observed['input']==dict(producer=fact['producer'],conversationId=sid,inputId=fact['turn_id'])
                        and observed['receipt']==dict(eventId=fact['event_id'],sequence=fact['sequence'])
                        and observed['schemaVersion']==fact['schema_version'] and observed['occurredAt']==fact['occurred_at'],
                        'BANK_ORIGINAL_SOURCE_QUERY_MISMATCH')
                observations.append(dict(originalFact=fact,observed=observed))
            require(before_queries==frozen_event_payloads(folder/'root/outbox.db',sid),'BANK_SOURCE_QUERY_MUTATED_FACTS')
            report['sourceDecisions']=observations
        root_after, leaf_after = raw_task(server.port, rt), raw_task(server.port, lt)
        report['archiveTerminals'] = dict(root=require_archive_terminal(args.stream_archive_version, root_after),
                leaf=require_archive_terminal(args.stream_archive_version, leaf_after))
        if dispatches:
            def observed_dispatch_source():
                value=request(f'http://127.0.0.1:{rp}/owned/dispatch-decision?sid={sid}&operation={view["operationId"]}&attempt={view["attempt"]}')
                return value if value['dispatchPhase']=='SOURCE_OBSERVED' and value['source']['status']=='PERSISTED' else None
            wait(observed_dispatch_source,'BANK_DISPATCH_SOURCE_NOT_OBSERVED',15)
            report['dispatchSource']=observed_dispatch_source()
            require(report['dispatchSource']['rootInput']==report['dispatchWaiting']['rootInput'],'BANK_DISPATCH_SOURCE_IDENTITY_CHANGED')
            require(report['dispatchSource']['source']['reference']['input']==report['dispatchWaiting']['rootInput'],'BANK_DISPATCH_FOREIGN_SOURCE')
        if getattr(args, 'decisions', False):
            rows = redis(server.port, 'KEYS', 'bank:transfer-decision:v1:*')
            executions = redis(server.port, 'KEYS', 'bank:transfer-decision-execution:v1:*')
            require(len(rows) == len(executions) == 1, 'BANK_DECISION_IDENTITY_COUNT')
            decision_raw = redis(server.port, 'GET', rows[0].decode())
            execution = strict_json(redis(server.port, 'GET', executions[0].decode()))
            report['persistedDecision'] = strict_json(decision_raw)
            report['persistedDecisionExecution'] = execution
            require(execution['pid'] == report['decisionExecutingPid'] and execution['fence'] == 1 and
                    execution['state'] == 'CONSUMED_UNRESOLVED' and execution['choice'] == 'CONFIRM' and
                    execution['claimId'] == consumed['owner'], 'BANK_ORIGINAL_MONEY_CLAIM_NOT_BOUND')
            report['decisionResolvedReplay'] = submit_owned_decision(decision_port, view, 'CONFIRM', uuid.uuid4().hex, dispatches)
            replay = report['decisionResolvedReplay']
            require(replay['status'] == 200 and replay['payload']['replayed'] is True and
                    replay['payload']['receipt'] == admission['payload']['receipt'] and
                    redis(server.port, 'GET', rows[0].decode()) == decision_raw, 'BANK_RESOLVED_REPLAY_CHANGED')
            require(redis(server.port, 'TTL', rows[0].decode()) == redis(server.port, 'TTL', executions[0].decode()) == -1,
                    'BANK_DECISION_TTL')
            body_once(folder)
        report.update(status='PASS', money=consumed, finalRootTask=root_after, finalLeafTask=leaf_after)
    except BaseException as error:
        failure = error; report.update(status='FAIL', error=str(error), errorType=type(error).__name__)
        # Observe originals before stopping this case's own processes; never dispatch a callback here.
        if server and (folder/'identities.json').exists():
            try:
                ids = strict_json((folder/'identities.json').read_bytes())
                save(folder/'failure-originals.json', dict(rootTask=raw_task(server.port, ids['rootTask']),
                     leafTask=raw_task(server.port, ids['leafTask']), rootShadow=shadow(rp, ids['rootTask']),
                     rootCore=request(f'http://127.0.0.1:{rp}/owned/session?sid={sid}'), work=push_rows(server.port)))
            except BaseException as observation: report['failureObservationError'] = str(observation)
    finally:
        if relay:
            try: relay.close(); report['relay'] = relay.snapshot()
            except BaseException as error: report['cleanupErrors'].append(str(error))
        for n in reversed(nodes):
            try: n.stop()
            except BaseException as error: report['cleanupErrors'].append(str(error))
        if server:
            try: server.stop()
            except BaseException as error: report['cleanupErrors'].append(str(error))
        report['elapsedSeconds'] = time.monotonic()-started
        report['endedAtUtc'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
        save(folder/'case.json', report)
    if failure: raise failure
    require(not report['cleanupErrors'], 'BANK_CLEANUP')
    return report


def build(args):
    """Default actual-POM output under create-only source copy; never shared M2."""
    source_root = args.evidence/'source'
    module = source_root/MODULE
    module.mkdir(parents=True)
    before = {p.relative_to(args.module).as_posix(): sha(p.read_bytes())
              for p in [args.module/'pom.xml', *sorted((args.module/'src').rglob('*'))] if p.is_file()}
    save(args.evidence/'source-before.json', before)
    for name, digest in before.items():
        dest = module/name; dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(args.module/name, dest)
        require(sha(dest.read_bytes()) == digest, 'BANK_COPY_SHA')
    fixture = Path(__file__).parent/'fixtures/BankRootStreamClosureCarrier.java'
    copied = source_root/'test/observability/fixtures'/fixture.name
    copied.parent.mkdir(parents=True); shutil.copyfile(fixture, copied)
    auxiliary = {str(fixture):sha(fixture.read_bytes()), str(copied):sha(copied.read_bytes())}
    # The actual A1 POM imports this one canonical source relative to the repository root.
    # Keep that layout inside our snapshot instead of resolving outside the owned evidence.
    handoff = Path(__file__).resolve().parents[2]/'demo/mobile-bank-spring-ai/src/main/java/com/mobileagent/app/observability/HandoffKeyword.java'
    handoff_copy = source_root/'src/main/java/com/mobileagent/app/observability/HandoffKeyword.java'
    handoff_copy.parent.mkdir(parents=True); shutil.copyfile(handoff, handoff_copy)
    auxiliary.update({str(handoff):sha(handoff.read_bytes()), str(handoff_copy):sha(handoff_copy.read_bytes())})
    save(args.evidence/'auxiliary-source-before.json', auxiliary)
    temp = args.evidence/'temp'; temp.mkdir()
    env = os.environ.copy()
    for k in ('JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'MAVEN_OPTS', 'CLASSPATH'): env.pop(k, None)
    env.update(JAVA_HOME=str(args.java.parent.parent), TEMP=str(temp), TMP=str(temp), MAVEN_OPTS='-Dfile.encoding=UTF-8 -Djava.io.tmpdir='+temp.as_posix())
    cmd = [str(args.maven), '-o', '-B', '-ntp', '-Dmaven.repo.local='+args.repository.as_posix(),
           '-Djava.io.tmpdir='+temp.as_posix(), '-Dfeat037.redis.executable='+str(args.redis),
           '-Dbank.business-result.vertical.enabled=true',
           '-Dr37.root.closure.evidence='+(args.evidence/'root-stream-evidence').as_posix(),
           '-Dtest='+','.join(SELECTORS), 'clean', 'test']
    save(args.evidence/'build-command.json', dict(cwd=str(module), argv=cmd,
         startedAtUtc=datetime.datetime.now(datetime.timezone.utc).isoformat(),
         environmentReferences=['JAVA_HOME', 'TEMP', 'TMP', 'MAVEN_OPTS']))
    started = time.monotonic()
    with (args.evidence/'maven.log').open('xb') as log:
        result = subprocess.run(cmd, cwd=module, env=env, shell=os.name == 'nt', stdout=log, stderr=subprocess.STDOUT)
    rows = []
    for xml in sorted((module/'target/surefire-reports').glob('TEST-*.xml')):
        root = ET.parse(xml).getroot()
        rows.append(dict(path=str(xml), **{k: root.attrib[k] for k in ['name', 'tests', 'failures', 'errors', 'skipped']}))
    save(args.evidence/'build-result.json', dict(actualExit=result.returncode, elapsedSeconds=time.monotonic()-started,
         endedAtUtc=datetime.datetime.now(datetime.timezone.utc).isoformat(), tests=rows))
    require(result.returncode == 0 and rows and all(int(r['failures'])+int(r['errors'])+int(r['skipped']) == 0 for r in rows), 'BANK_FRESH_BUILD')
    xml = ET.parse(rows[0]['path']).getroot()
    cp = next(p.attrib['value'] for p in xml.find('properties') if p.attrib['name'] == 'java.class.path').split(os.pathsep)
    require(all(Path(p).exists() for p in cp), 'BANK_CLASSPATH')
    for p in cp:
        if p.endswith('.jar'): require(Path(p).is_relative_to(args.repository), 'BANK_FOREIGN_DEPENDENCY')
    save(args.evidence/'classpath.json', dict(classpath=cp, jars={p: sha(access(p).read_bytes()) for p in cp if p.endswith('.jar')}))
    # Read-only verifier is a separate source input; it never supplies a callback or a business decision.
    verifier = Path(__file__).parent/'fixtures/BankCallbackVerificationProcess.java'
    probe_classes = args.evidence/'probe-classes'; probe_classes.mkdir()
    probe_args = args.evidence/'probe-javac.args'
    argfile(probe_args, ['-encoding', 'UTF-8', '-cp', os.pathsep.join(cp), '-d', str(probe_classes), str(verifier)])
    probe_result = run_process([str(args.java.with_name('javac.exe')), '@'+str(probe_args)], args.evidence/'probe-compile.log')
    save(args.evidence/'probe-compile.json', dict(**probe_result, source=str(verifier), sourceSha256=sha(verifier.read_bytes())))
    require(probe_result['actual_exit'] == 0, 'BANK_PROBE_COMPILE')
    java_args = args.evidence/'java.args'
    argfile(java_args, ['-Downed.callback-loopback=true', '-Dfile.encoding=UTF-8', '-Djava.io.tmpdir='+str(temp), '-cp', os.pathsep.join([str(probe_classes),*cp])])
    return module, java_args, before


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for k in ('runtime', 'solution', 'core', 'repository', 'java', 'maven', 'redis', 'evidence'):
        p.add_argument('--'+k, type=Path, required=True)
    p.add_argument('--cases', choices=['all'], default='all')
    p.add_argument('--stream-archive-version', choices=[ARCHIVE_V1, ARCHIVE_V2], default=ARCHIVE_V1)
    p.add_argument('--pending-projection', action='store_true', help='Explicit new bank pending projection capability; owned fixture only.')
    p.add_argument('--decisions', action='store_true', help='Explicit C13 Java admission and original claim; C11 owned fixture only.')
    p.add_argument('--source-decisions', action='store_true', help='Read actual R/S Source port against immutable original facts; no fixture settlement.')
    p.add_argument('--dependency-lock', type=Path)
    p.add_argument('--node-ready-seconds', type=int, default=75)
    p.add_argument('--first-case', choices=CASES)
    p.add_argument('--dispatches', action='store_true', help='Production v2 intent, owned worker and actual SDK handoff; no direct confirmation sender.')
    args = p.parse_args()
    require(not args.dispatches or (args.decisions and args.source_decisions), 'BANK_DISPATCH_REQUIRES_SOURCE_AND_DECISIONS')
    require(not args.decisions or args.pending_projection, 'BANK_DECISIONS_REQUIRE_PROJECTION')
    for k in ('runtime', 'solution', 'core', 'repository', 'java', 'maven', 'redis'):
        require(getattr(args, k).exists(), 'BANK_INPUT_'+k)
    args.module = Path(__file__).resolve().parents[2]/MODULE
    args.evidence = args.evidence.absolute(); args.evidence.mkdir(parents=True, exist_ok=False)
    started = time.monotonic()
    report = dict(complete=False, startedAtUtc=datetime.datetime.now(datetime.timezone.utc).isoformat(), cases={n:dict(status='NOT_RUN') for n in CASES})
    python_inputs = {str(Path(m.__file__).resolve()):sha(Path(m.__file__).read_bytes()) for name,m in sys.modules.copy().items()
                     if name.startswith('jiuwen_') and getattr(m,'__file__',None)}
    python_inputs[str(Path(__file__).resolve())] = sha(Path(__file__).read_bytes())
    save(args.evidence/'driver-source-before.json', python_inputs)
    save(args.evidence/'command.json', dict(argv=[sys.executable,*sys.argv], cwd=str(Path.cwd()), python=sys.version))
    before = None
    lock = None
    try:
        save(args.evidence/'source-roots.json', {k:dict(path=str(getattr(args,k)), head=subprocess.check_output(['git','-C',str(getattr(args,k)),'rev-parse','HEAD'],text=True).strip()) for k in ('runtime','solution','core')})
        lock = verify_dependency_source_lock(args)
        deps = hashes(args.repository); save(args.evidence/'dependency-before.json', deps)
        module, java_args, before = build(args)
        order = CASES if args.first_case is None else (args.first_case, *(name for name in CASES if name != args.first_case))
        for name in order:
            try: report['cases'][name] = case(args, name, java_args, module)
            except BaseException:
                report['cases'][name] = strict_json((args.evidence/name/'case.json').read_bytes()); break
        report['complete'] = all(r['status'] == 'PASS' and not r.get('cleanupErrors') for r in report['cases'].values())
    except BaseException as error: report.update(error=str(error), errorType=type(error).__name__)
    finally:
        if before is None and (args.evidence/'source-before.json').exists():
            before = strict_json((args.evidence/'source-before.json').read_bytes())
        if before is not None:
            after = {name: sha((args.module/name).read_bytes()) for name in before}
            save(args.evidence/'source-after.json', after)
            report['sourceStable'] = after == before
            dep_after = hashes(args.repository); save(args.evidence/'dependency-after.json', dep_after)
            report['dependenciesStable'] = deps == dep_after
            report['complete'] = report['complete'] and report['sourceStable'] and report['dependenciesStable']
        if lock is not None:
            source_after = {k:{n:sha(access(getattr(args,k)/n).read_bytes()) for n in entry['files']}
                            for k,entry in lock['sources'].items()}
            save(args.evidence/'dependency-source-after.json', source_after)
            report['dependencySourcesStable'] = all(source_after[k] == v['files'] for k,v in lock['sources'].items())
            report['complete'] = report['complete'] and report['dependencySourcesStable']
        python_after = {p:sha(Path(p).read_bytes()) for p in python_inputs}
        save(args.evidence/'driver-source-after.json', python_after)
        report['driverSourcesStable'] = python_inputs == python_after
        report['complete'] = report['complete'] and report['driverSourcesStable']
        auxiliary_path = args.evidence/'auxiliary-source-before.json'
        if auxiliary_path.exists():
            auxiliary_before = strict_json(auxiliary_path.read_bytes())
            auxiliary_after = {p:sha(Path(p).read_bytes()) for p in auxiliary_before}
            save(args.evidence/'auxiliary-source-after.json', auxiliary_after)
            report['auxiliarySourcesStable'] = auxiliary_before == auxiliary_after
            report['complete'] = report['complete'] and report['auxiliarySourcesStable']
        probe_path = args.evidence/'probe-compile.json'
        if probe_path.exists():
            probe = strict_json(probe_path.read_bytes())
            probe_after = sha(Path(probe['source']).read_bytes())
            save(args.evidence/'probe-source-after.json', dict(source=probe['source'], sourceSha256=probe_after))
            report['probeSourceStable'] = probe['sourceSha256'] == probe_after
            report['complete'] = report['complete'] and report['probeSourceStable']
        report['elapsedSeconds'] = time.monotonic()-started
        report['endedAtUtc'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
        save(args.evidence/'result.json', report)
    return 0 if report['complete'] else 1


if __name__ == '__main__': raise SystemExit(main())
