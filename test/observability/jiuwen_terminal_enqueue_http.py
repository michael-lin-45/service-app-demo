"""149 real Root HTTP producer enqueue faults; no business/Task/permit writer in fixture."""
import argparse
import concurrent.futures
import datetime
import json
import os
import sys
import time
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path

import jiuwen_candidate_build as build
from jiuwen_bank_sdk_durable_push import DurableNode, Relay, require_archive_ready, verify_dependency_source_lock
from jiuwen_confirmation_joint_recovery import free_port, request, task_state
from jiuwen_money_http import OwnedRedis, redis, send, task_updates, await_pending, await_events
from jiuwen_restricted_recovery import require, frozen_event_payloads, body_observation
from jiuwen_sdk_terminal_store_fault import validate_stream_diagnostic
from jiuwen_sdk_terminal_store_http import current_journal, wire_call
from jiuwen_shadow_first_create import argfile, dependency_snapshot, normalize_classpath, strict_json
from jiuwen_terminal_enqueue_fault import validate_trace, validate_at_fault, validate_final, validate_source_receipts
from jiuwen_terminal_response_fault import require_qualified_inputs, terminal_frame

CASES = ('before-query','before-stream','after-query','after-stream',
         'healthy-query','healthy-stream','default-query','default-stream')
MODULE = Path('demo/mobile-bank-jiuwen-java/adapter/business-result')
CARRIER = 'src/test/java/bankjoint/testsupport/BankJointRecoveryProcess.java'
HELPER = 'test/observability/fixtures/OwnedTerminalEnqueueFault.java'
JDK17_APP_SKIPS = {
    ('com.openjiuwen.service.app.autoconfigure.A2AExecutionResourcesCapacityTest',name)
    for name in ('virtualCapacityDoesNotDependOnPlatformPoolSize(int)[1]',
                 'virtualCapacityDoesNotDependOnPlatformPoolSize(int)[2]',
                 'virtualExecutorAllowsAdmissionLimitAbovePlatformPoolSize',
                 'virtualExecutorsStartTasksBeyondPlatformPoolSize')}


def save(path, value): build.write(path, value)
def now(): return datetime.datetime.now(datetime.timezone.utc).isoformat()


def current_build_inputs(args, lock, current):
    """Explicit new-closure mode; old 149 qualification remains immutable below."""
    qualification=args.current_build_qualification
    q=strict_json(qualification.read_bytes())
    require(q['scope']=='149-R01-current-closure','ENQUEUE_CURRENT_SCOPE')
    resolved={}
    for name in ('appFull','appArtifact','bankResult','bankActual'):
        ref=q[name];path=Path(ref['path'])
        require(build.sha(path)==ref['sha256'],'ENQUEUE_CURRENT_RECEIPT_DRIFT')
        resolved[name]=strict_json(path.read_bytes())
    app=resolved['appFull'];bank=resolved['bankResult'];actual=resolved['bankActual']
    artifact=resolved['appArtifact'];installed=Path(artifact['installed']['path'])
    require(artifact['sourceMatchesBuild'] and artifact['sourceCommit']==lock['sources']['runtime']['head']
            and artifact['freshResult']==q['appFull'] and installed.resolve().is_relative_to(args.repository.resolve())
            and build.sha(installed)==artifact['installed']['sha256']==artifact['artifact']['sha256']
            and lock['jars'].get(installed.resolve().relative_to(args.repository.resolve()).as_posix())==build.sha(installed),
            'ENQUEUE_CURRENT_APP_ARTIFACT')
    require(app['actual']['actual_exit']==0 and app['sourceStable'] and app['originStable'] and app['parentStable']
            and not app['actual']['cleanupErrors'] and not app['actual']['ownedStillRunning']
            and app['xml'] and all(not (r['failures'] or r['errors']) for r in app['xml']),
            'ENQUEUE_CURRENT_APP_FULL')
    # Existing Java-21 virtual-thread cases remain SKIP under this Java-17 closure.
    # They never count as PASS, and a new/missing skip cannot silently replace them.
    require({(r['suite'],name) for r in app['xml'] for name in r['skipCases']}==JDK17_APP_SKIPS,
            'ENQUEUE_CURRENT_APP_SKIP_DRIFT')
    command=app['actual']['command']
    require('clean' in command and 'install' in command and 'service/agent-service-app/pom.xml' in command
            and not any(x.startswith('-Dtest=') for x in command),'ENQUEUE_CURRENT_APP_NOT_FULL')
    require(bank['complete'] and bank['sourceStable'] and bank['dependenciesStable'] and bank['dependencySourcesStable']
            and actual['actual_exit']==0 and not actual['cleanupErrors'] and not actual['ownedStillRunning']
            and all(v['status']=='PASS' for v in bank['cases'].values()) and len(bank['cases'])==6,
            'ENQUEUE_CURRENT_BANK_MATRIX')
    require(Path(q['module']).resolve()==args.module.resolve(),'ENQUEUE_CURRENT_MODULE')
    expected=strict_json((args.module.parent/'source-before.json').read_bytes())
    require(current==expected==build.source_manifest(args.module),'ENQUEUE_CURRENT_SOURCE_DRIFT')
    main=q['mainClassSha256']
    from jiuwen_bank_sdk_durable_push import hashes
    require(main=={n:d for n,d in hashes(args.module/'target/classes').items() if n.endswith('.class')},'ENQUEUE_CURRENT_MAIN_CLASS_DRIFT')
    xml=args.module/'target/surefire-reports/TEST-com.bankdemo.jiuwen.result.BankSdkConfirmationDeliveryTest.xml'
    reports=list((args.module/'target/surefire-reports').glob('TEST-*.xml'))
    require(reports and all(not any(build.inspect_report('bank',p)[k] for k in ('failures','errors','skipped')) for p in reports),
            'ENQUEUE_CURRENT_BANK_XML')
    props={p.get('name'):p.get('value') for p in ET.parse(xml).getroot().find('properties')}
    cp=normalize_classpath(props.get('surefire.test.class.path') or props['java.class.path'],args.module)
    for path in cp:
        if path.suffix=='.jar':
            require(path.resolve().is_relative_to(args.repository.resolve()),'ENQUEUE_CURRENT_FOREIGN_JAR')
            relative=path.resolve().relative_to(args.repository.resolve()).as_posix()
            require(lock['jars'].get(relative)==build.sha(path),'ENQUEUE_CURRENT_UNLOCKED_JAR')
        else:require(path.resolve() in {(args.module/'target/classes').resolve(),(args.module/'target/test-classes').resolve()},
                     'ENQUEUE_CURRENT_FOREIGN_CLASSES')
    inputs=[*cp,xml,qualification,*[Path(q[k]['path']) for k in resolved],*reports]
    return expected,[],main,xml,cp,qualification,dependency_snapshot(inputs)


def prepare(args):
    root = Path(__file__).resolve().parents[2]
    bank = args.module.parent
    lock = verify_dependency_source_lock(args)
    for name, entry in lock['sources'].items():
        require(build.git(getattr(args,name),'rev-parse','HEAD') == entry['head']
                and not build.git(getattr(args,name),'status','--porcelain'), 'ENQUEUE_SOURCE_ROOT_DRIFT')
    current = build.source_manifest(root/MODULE)
    if getattr(args,'current_build_qualification',None):
        expected,diff,main,xml,cp,qualification,baseline=current_build_inputs(args,lock,current)
    else:
        parent = strict_json((args.repository.parent/'evidence/final-app-fresh-v3/result.json').read_bytes())
        require(parent['actual']['actual_exit'] == 0 and parent['sourceStable']
                and strict_json((bank/'result.json').read_bytes())['complete'], 'ENQUEUE_PARENT_QUALIFICATION')
        expected = strict_json((bank/'source-before.json').read_bytes())
        require(build.source_manifest(args.module) == expected, 'ENQUEUE_PARENT_MODULE_DRIFT')
        diff = sorted(n for n in set(current) | set(expected) if current.get(n) != expected.get(n))
        require(diff == [CARRIER], 'ENQUEUE_CARRIER_ONLY_DELTA_REQUIRED')
        qualification = root/'docs/tests/observability/evidence/jiuwen-p03-body-144-1105/source-class-closure.json'
        main = strict_json(qualification.read_bytes())['mainClassSha256']
        require(all(build.sha(args.module/'target/classes'/n)==d for n,d in main.items()), 'ENQUEUE_MAIN_CLASS_DRIFT')
        xml = args.module/'target/surefire-reports/TEST-com.bankdemo.jiuwen.result.BankSdkConfirmationDeliveryTest.xml'
        props = {p.get('name'):p.get('value') for p in ET.parse(xml).getroot().find('properties')}
        cp = normalize_classpath(props.get('surefire.test.class.path') or props['java.class.path'],args.module)
        old = strict_json((args.repository.parent/'fault-five/summary.json').read_bytes())
        qualified_roots = [*cp, xml, qualification]
        baseline = dependency_snapshot(qualified_roots)
        require_qualified_inputs(baseline,old['inputSha256'],qualified_roots)
    source = args.evidence/'source'; source.mkdir()
    for name, origin in [('BankJointRecoveryProcess.java',root/MODULE/CARRIER),
                         ('OwnedTerminalEnqueueFault.java',root/HELPER)]:
        with (source/name).open('xb') as output: output.write(origin.read_bytes())
        require(build.sha(source/name)==build.sha(origin),'ENQUEUE_SOURCE_COPY')
    temp = args.evidence/'temp'; temp.mkdir()
    args.classes = {}; args.java_args = {}; args.compiled = {}
    for variant in ('active','default'):
        classes = args.evidence/('fixture-classes' if variant=='active' else 'default-classes'); classes.mkdir()
        stage = args.evidence/('compile-'+variant); stage.mkdir()
        sources = [source/'BankJointRecoveryProcess.java']
        if variant == 'active': sources.append(source/'OwnedTerminalEnqueueFault.java')
        file = stage/'javac.args'
        argfile(file,['-parameters','-encoding','UTF-8','-cp',os.pathsep.join(map(str,cp)),
                      '-d',str(classes),*map(str,sources)])
        argv = [str(args.java.with_name('javac.exe')),'@'+str(file)]
        save(stage/'command.json',dict(argv=argv,cwd=str(root)))
        actual = build.owned_command(argv,root,dict(os.environ),stage/'stdout.log')
        save(stage/'result.json',actual)
        require(actual['actual_exit']==0 and not actual['cleanupErrors'] and not actual['ownedStillRunning'],
                'ENQUEUE_FRESH_JAVAC_'+variant)
        args.classes[variant] = classes
        args.compiled[variant] = {p.relative_to(classes).as_posix():build.sha(p) for p in classes.rglob('*.class')}
        java_args = stage/'java.args'
        argfile(java_args,['-Downed.callback-loopback=true','-Dfile.encoding=UTF-8','-Djava.io.tmpdir='+str(temp),
                          '-cp',os.pathsep.join(map(str,[classes,*cp]))])
        args.java_args[variant] = java_args
    bank_classes = {n:d for n,d in args.compiled['active'].items() if n.startswith('bankjoint/')}
    require(bank_classes == args.compiled['default'], 'ENQUEUE_DEFAULT_CARRIER_CLASS_DIFF')
    helper = 'com/openjiuwen/service/app/controller/a2a/OwnedTerminalEnqueueFault.class'
    require(helper not in args.compiled['default'], 'ENQUEUE_DEFAULT_HELPER_PRESENT')
    for path in cp:
        if path.is_dir(): require(not (path/helper).exists(), 'ENQUEUE_OLD_HELPER_PRESENT')
        elif path.suffix=='.jar':
            import zipfile
            with zipfile.ZipFile(path) as z:require(helper not in z.namelist(),'ENQUEUE_OLD_HELPER_PRESENT')
    save(args.evidence/'qualified-inputs.json',dict(parentLockSha256=build.sha(args.repository.parent/'bank-dependency-source-lock.json'),
         actualClasspath=list(map(str,cp)),originalCpBaseline=baseline,carrierDelta=diff,
         mainClasses=main,compiled=args.compiled,defaultHasNoHelper=True,
         currentA1Source=current,parentA1Source=expected,sourceHeads={k:v['head'] for k,v in lock['sources'].items()}))
    inputs = [*cp,xml,qualification,source,*args.classes.values(),*args.java_args.values(),
              root/MODULE/CARRIER,root/HELPER,args.java,args.redis]
    if getattr(args,'current_build_qualification',None):
        q=strict_json(qualification.read_bytes())
        inputs += [Path(q[k]['path']) for k in ('appFull','appArtifact','bankResult','bankActual')]
        inputs += list((args.module/'target/surefire-reports').glob('TEST-*.xml'))
    inputs += [Path(m.__file__).resolve() for n,m in sys.modules.copy().items()
               if n.startswith('jiuwen_') and getattr(m,'__file__',None)]
    inputs.append(Path(__file__).resolve())
    return inputs


def loaded(args,ready,variant):
    from urllib.parse import urlparse,unquote
    import zipfile
    result=[]
    for name,item in ready['loadedClasses'].items():
        value=unquote(urlparse(item['source']).path)
        if os.name=='nt' and value.startswith('/') and value[2:3]==':':value=value[1:]
        path=Path(value).resolve();resource=name.replace('.','/')+'.class'
        if path.suffix=='.jar':
            require(path.is_relative_to(args.repository.resolve()),'ENQUEUE_FOREIGN_JAR')
            with zipfile.ZipFile(path) as z:digest=__import__('hashlib').sha256(z.read(resource)).hexdigest()
        else:
            require(path==args.classes[variant].resolve() or path==(args.module/'target/classes').resolve(),
                    'ENQUEUE_FOREIGN_CLASSES')
            digest=build.sha(path/resource)
            expected=(args.compiled[variant] if path==args.classes[variant].resolve() else args.main)[resource]
            require(digest==expected,'ENQUEUE_UNQUALIFIED_CLASS')
        require(digest==item['sha256'],'ENQUEUE_LOADED_DIGEST')
        result.append(dict(className=name,origin=str(path),classSha256=digest))
    return result


class QueueNode(DurableNode):
    def __init__(self,folder,role,port,leaf,root,relay,redis_port,args,mode,sid,variant):
        self.root,self.role,self.stage,self.port=folder,role,1,port
        self.ready=folder/f'{role}-1-ready.json'
        workspace=folder/role;workspace.mkdir()
        config=folder/f'{role}-1-config.json'
        settings=dict(durablePush=True,strictDelivery=True,streamArchiveVersion='BUSINESS_ARTIFACTS_V2',
                      role=role,port=port,leafPort=leaf,rootPort=root,relayPort=relay,redisPort=redis_port,
                      enableEpoch='owned-bank-133',restored=False,moneyEnabled=role=='leaf',workspace=str(workspace),
                      checkpoint=str(workspace/'core.db'),outbox=str(workspace/'outbox.db'),ready=str(self.ready),
                      identities=str(folder/'identities.json'),counter=str(folder/'body.jsonl'))
        if role=='root':
            settings.update(sdkWriteFault='healthy',sdkWriteFaultSid=sid)
            if getattr(args,'current_build_qualification',None):settings['sourceSettlementObservation']=True
            if mode!='default':settings.update(sdkEnqueueFault=mode,sdkEnqueueFaultSid=sid)
        save(config,settings)
        save(folder/f'{role}-1-launch.json',dict(configSha256=build.sha(config),variant=variant,
             argv=[str(args.java),'@'+str(args.java_args[variant]),'bankjoint.testsupport.BankJointRecoveryProcess',str(config)]))
        self.log=(folder/f'{role}-1.log').open('xb');self.started=time.monotonic()
        import subprocess
        self.process=subprocess.Popen([str(args.java),'@'+str(args.java_args[variant]),
                'bankjoint.testsupport.BankJointRecoveryProcess',str(config)],cwd=args.module,stdout=self.log,stderr=subprocess.STDOUT)


def records(path):return [strict_json(s) for s in path.read_bytes().splitlines()] if path.exists() else []


def stable_snapshot(port,task,writes):
    deadline=time.monotonic()+5
    while True:
        first=current_journal(port,task)
        raw=strict_json(redis(port,'GET','a2a:task:'+task))['task']
        last=current_journal(port,task)
        if first==last:return dict(journal=last,task=raw,writes=records(writes))
        require(time.monotonic()<deadline,'ENQUEUE_SNAPSHOT_UNSTABLE');time.sleep(.01)


def run_case(args,name):
    mode,leg=name.split('-');variant='default' if mode=='default' else 'active'
    folder=args.evidence/name;folder.mkdir();nodes=[];server=push=None;primary=None
    d=dict(case=name,status='RUNNING',complete=False,cleanupErrors=[],startedAtUtc=now());started=time.monotonic()
    try:
        server=OwnedRedis(folder,args.redis);rp,lp=free_port(),free_port();push=Relay(rp,folder,server.port)
        sid='enqueue-149-'+uuid.uuid4().hex[:12];d['sid']=sid
        def node(role,port):
            n=QueueNode(folder,role,port,lp,rp,push.port,server.port,args,mode,sid,variant);nodes.append(n)
            ready=n.await_ready();require_archive_ready('BUSINESS_ARTIFACTS_V2',ready);d[role+'Ready']=ready;d[role+'Loaded']=loaded(args,ready,variant)
            expected='com.openjiuwen.service.app.controller.a2a.OwnedTerminalEnqueueFault$ObservedExecutor' if role=='root' and mode!='default' else 'com.openjiuwen.service.app.controller.a2a.A2AAgentExecutor'
            require(ready['sdkExecutorClass']==expected,'ENQUEUE_EXECUTOR_NOT_ACTUAL');return n
        leaf=node('leaf',lp);node('root',rp)
        raw,frames=send(rp,sid,'向张三转账100元',False);(folder/'initial-wire.txt').write_text(raw,encoding='utf-8')
        task=task_updates(frames)[-1];require(task_state(task)=='input-required','ENQUEUE_INITIAL_WAIT')
        rt=task['id'];d['rootTask']=rt
        shadow=request(f'http://127.0.0.1:{rp}/owned/state?task={rt}')['shadow'];lt=shadow['metadata']['_remote_batch']['members'][0]['remoteTaskId'];d['leafTask']=lt;d['leafBefore']=await_pending(lp,lt)
        save(folder/'identities.json',dict(rootTask=rt,leafTask=lt))
        keys=redis(server.port,'KEYS','bank:money-execution:v1:*');require(len(keys)==1,'ENQUEUE_PERMISSION_COUNT');key=keys[0].decode();permit=redis(server.port,'GET',key)
        require(strict_json(permit)['state']=='PREPARED','ENQUEUE_PREPARED_REQUIRED');d.update(moneyKey=key,permitBefore=permit.decode())
        await_events(folder/'root/outbox.db',sid,1);d['waitingBytes']=frozen_event_payloads(folder/'root/outbox.db',sid)
        require(request(f'http://127.0.0.1:{rp}/owned/sdk-write-fault/arm',dict(sid=sid,task=rt))=={'armed':True},'ENQUEUE_SDK_COUNTER_NOT_ARMED')
        if mode!='default':require(request(f'http://127.0.0.1:{rp}/owned/sdk-enqueue-fault/arm',dict(sid=sid,task=rt))=={'armed':True},'ENQUEUE_NOT_ARMED')
        leaf.stop();nodes.remove(leaf)
        queue_log=folder/'root/sdk-enqueue-fault.jsonl';sdk_log=folder/'root/sdk-write-fault.jsonl'
        with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
            call=pool.submit(wire_call,rp,sid,rt,leg=='stream',folder)
            if mode!='default':
                wanted='REJECT_BEFORE' if mode=='before' else 'DROP_RETURN' if mode=='after' else 'FORWARDED'
                deadline=time.monotonic()+45
                while True:
                    rows=records(queue_log)
                    if any(r['phase']==wanted for r in rows):break
                    require(time.monotonic()<deadline,'ENQUEUE_ACTUAL_POINT_NOT_HIT');time.sleep(.01)
                snapshot=stable_snapshot(server.port,rt,sdk_log)
                d['enqueueTrace']=rows;d['atFault']=snapshot;save(folder/'at-fault.json',snapshot)
                validate_at_fault(mode,sid,rt,d['rootReady']['pid'],rows,snapshot)
            d['wire']=call.result(timeout=20)
        deadline=time.monotonic()+90
        while True:
            final=current_journal(server.port,rt)
            if final['entry']['state']=='ACKNOWLEDGED':break
            require(time.monotonic()<deadline,'ENQUEUE_PRODUCTION_RECOVERY_NOT_ACK');time.sleep(.05)
        snapshot=stable_snapshot(server.port,rt,sdk_log);validate_final(snapshot,sid,rt,d['rootReady']['pid'])
        # Preserve actual recovery independently of later source-settlement assertions.
        # A recovered SDK Task alone never establishes a Root/Core source receipt.
        d.update(finalTask=snapshot['task'],finalJournal=snapshot['journal'],finalSdkWrites=snapshot['writes'])
        save(folder/'sdk-recovered.json',snapshot)
        d['rootAfterRecovery']=request(f'http://127.0.0.1:{rp}/owned/state?task={rt}')
        save(folder/'root-after-recovery.json',d['rootAfterRecovery'])
        if mode!='default':
            validate_trace(records(queue_log),mode,sid,rt,d['rootReady']['pid'])
            original=d['atFault']['journal'];require(final['head']==original['head'] and all(final['entry'][k]==original['entry'][k] for k in ['binding','source','generation','event','fingerprint','checksum']),'ENQUEUE_CHANGED_ORIGINAL_EVENT')
        rid=uuid.uuid4().hex;get=request(f'http://127.0.0.1:{rp}/a2a/',dict(jsonrpc='2.0',id=rid,method='GetTask',params=dict(id=rt)))
        require(terminal_frame(get,rid,rt,sid),'ENQUEUE_GET_TASK_ORIGINAL_FAILURE')
        wire=(folder/'fault-wire.txt').read_bytes();save(folder/'get-task.json',get)
        frames=([strict_json(s[5:].strip()) for s in wire.splitlines() if s.startswith(b'data:') and s[5:].strip()!=b'[DONE]'] if leg=='stream' else [strict_json(wire)] if wire else [])
        if mode in ('healthy','default'):
            require(sum(terminal_frame(f,d['wire']['requestId'],rt,sid) for f in frames)==1,'ENQUEUE_HEALTHY_CLIENT_TERMINAL')
        elif any('error' in f for f in frames):
            if leg=='stream':d['clientDiagnostic']=validate_stream_diagnostic(frames,d['wire']['requestId'])
            else:require(len(frames)==1 and frames[0]['id']==d['wire']['requestId'] and frames[0]['error']['code']==-32603,'ENQUEUE_QUERY_DIAGNOSTIC')
        else:
            d['clientTerminals']=[f for f in frames if terminal_frame(f,d['wire']['requestId'],rt,sid)]
            require(bool(d['clientTerminals']) or d['wire']['diagnostic'] is not None,'ENQUEUE_EMPTY_UNDIAGNOSED_RESPONSE')
        require(redis(server.port,'GET',key)==permit and redis(server.port,'TTL',key)==-1 and redis(server.port,'KEYS','bank:money-execution:v1:*')==keys,'ENQUEUE_PERMISSION_CHANGED')
        d['permitAfter']=redis(server.port,'GET',key).decode()
        d['counts']=body_observation(records(folder/'body.jsonl'),[d['leafReady']['pid']],0)
        d['observedEventBytes']=frozen_event_payloads(folder/'root/outbox.db',sid)
        save(folder/'source-observed.json',dict(rootState=d['rootAfterRecovery'],eventBytes=d['observedEventBytes'],
             permitBefore=d['permitBefore'],permitAfter=d['permitAfter'],permitTtl=redis(server.port,'TTL',key),counts=d['counts']))
        facts=await_events(folder/'root/outbox.db',sid,2);events=frozen_event_payloads(folder/'root/outbox.db',sid)
        require(len(events)==2 and all(events.get(k)==v for k,v in d['waitingBytes'].items()),'ENQUEUE_ORIGINAL_FACTS_CHANGED')
        if getattr(args,'current_build_qualification',None):
            observed=records(folder/'root/source-settlement-observed.jsonl')
            matching=validate_source_receipts(facts,observed,snapshot['journal']['entry'],d['rootReady']['pid'],sid,rt)
            d['sourceReceiptObservations']=matching;d['sourceFacts']=facts
        d['counts']=body_observation(records(folder/'body.jsonl'),[d['leafReady']['pid']],0)
        d.update(finalTask=snapshot['task'],finalJournal=snapshot['journal'],finalSdkWrites=snapshot['writes'],
                 permitAfter=redis(server.port,'GET',key).decode(),finalEventBytes=events,complete=True)
    except BaseException as error:primary=error;d.update(failureType=type(error).__name__,failureCode=str(error))
    finally:
        for n in reversed(nodes):
            try:n.stop()
            except BaseException as error:d['cleanupErrors'].append(type(error).__name__)
        if push:
            try:push.close()
            except BaseException as error:d['cleanupErrors'].append(type(error).__name__)
        if server:
            try:server.close(folder)
            except BaseException as error:d['cleanupErrors'].append(type(error).__name__)
        if d['cleanupErrors']:d['complete']=False
        d.update(status='PASS' if d['complete'] else 'FAIL',seconds=round(time.monotonic()-started,3),endedAtUtc=now());save(folder/'summary.json',d)
    if primary:raise primary
    require(d['complete'],'ENQUEUE_RESOURCE_CLEANUP');return d


def main():
    p=argparse.ArgumentParser(description=__doc__)
    for name in ('runtime','solution','core','module','repository','evidence','java','redis'):p.add_argument('--'+name,type=Path,required=True)
    p.add_argument('--current-build-qualification',type=Path,help='Explicit qualified current App Full and six-bank-matrix receipts; preserves historical mode.')
    p.add_argument('--case',choices=('all',*CASES),default='all');args=p.parse_args();args.evidence.mkdir(parents=True)
    report=dict(complete=False,startedAtUtc=now(),cases={n:dict(status='NOT_RUN') for n in CASES});started=time.monotonic();inputs=before=None
    save(args.evidence/'command.json',dict(argv=[sys.executable,*sys.argv],cwd=str(Path.cwd())))
    try:
        inputs=prepare(args);args.main=strict_json((args.evidence/'qualified-inputs.json').read_bytes())['mainClasses']
        before=dependency_snapshot(inputs);save(args.evidence/'input-before.json',before)
        # Each owned case has independent identities, data and cleanup. Preserve all
        # eight actual outcomes even if an earlier source boundary is still broken.
        for name in (CASES if args.case=='all' else (args.case,)):
            try:report['cases'][name]=run_case(args,name)
            except BaseException:
                path=args.evidence/name/'summary.json'
                if path.exists():report['cases'][name]=strict_json(path.read_bytes())
                else:raise
        report['complete']=all(report['cases'][n]['status']=='PASS' for n in (CASES if args.case=='all' else (args.case,)))
    except BaseException as error:
        report.update(failureType=type(error).__name__,failureCode=str(error))
        for n in CASES:
            f=args.evidence/n/'summary.json'
            if f.exists():report['cases'][n]=strict_json(f.read_bytes())
    finally:
        if before is not None:
            try:
                after=dependency_snapshot(inputs);save(args.evidence/'input-after.json',after);report['sourceStable']=before==after
                q=strict_json((args.evidence/'qualified-inputs.json').read_bytes());report['a1SourceStable']=build.source_manifest(Path(__file__).resolve().parents[2]/MODULE)==q['currentA1Source']
                report['sourceRootsStable']=all(build.git(getattr(args,k),'rev-parse','HEAD')==v and not build.git(getattr(args,k),'status','--porcelain') for k,v in q['sourceHeads'].items())
                report['complete']=report['complete'] and report['sourceStable'] and report['a1SourceStable'] and report['sourceRootsStable']
            except BaseException as error:report.update(complete=False,inputCheckError=type(error).__name__+':'+str(error))
        report.update(seconds=round(time.monotonic()-started,3),endedAtUtc=now());save(args.evidence/'summary.json',report)
    return 0 if report['complete'] else 1


if __name__=='__main__':raise SystemExit(main())
