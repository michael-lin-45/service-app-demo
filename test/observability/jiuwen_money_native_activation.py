"""Read-only production PREPARED proof after two real gateway inputs.

No permit mutation, confirmation, cancellation, or body-count claim.
"""
import argparse
from contextlib import closing
import hashlib
import json
from pathlib import Path
import sqlite3
import subprocess
import time
import urllib.parse
import urllib.request

from jiuwen_money_http import redis


def require(value,code):
    if not value:raise RuntimeError(code)


def prepared_verdict(sid,capture,task,permit,ttl,events):
    require(capture.get('version')=='1' and capture.get('agentId')=='transfer-agent'
            and capture.get('conversationId')==sid and capture.get('parentTaskId') and capture.get('toolCallId'),'CORE_IDENTITY_INVALID')
    operations=capture.get('operations');require(isinstance(operations,list) and len(operations)==1,'ORIGINAL_OPERATION_MISSING')
    operation=operations[0]
    require(operation.get('toolCallId')==capture['toolCallId'] and operation.get('toolName')=='execute_transfer'
            and operation.get('operationId') and type(operation.get('attempt')) is int and operation['attempt']>=1
            and 'confirmationDecision' not in operation,'ORIGINAL_OPERATION_DECIDED_OR_CHANGED')
    require(all(capture.get(key)==[] for key in ('claimed','frozen','accumulator')),'PENDING_ALREADY_RESOLVED')
    require(task.get('id')==capture['parentTaskId'] and task.get('contextId')==sid
            and (task.get('status') or {}).get('state')=='TASK_STATE_INPUT_REQUIRED','SDK_TASK_NOT_ORIGINAL_WAITING')
    require(set(permit)=={'version','state','owner','binding'} and type(permit.get('version')) is int and permit['version']==1
            and permit.get('state')=='PREPARED' and isinstance(permit.get('owner'),str) and permit['owner'].strip()
            and type(ttl) is int and ttl==-1,'PERMIT_NOT_DURABLE_PREPARED')
    try:binding=json.loads(permit['binding'])
    except (ValueError,TypeError):raise RuntimeError('PERMIT_BINDING_INVALID') from None
    expected=['mobile-bank-jiuwen-java','transfer-agent',sid,capture['parentTaskId'],capture['toolCallId'],operation['operationId'],operation['attempt'],'execute_transfer']
    require(isinstance(binding,list) and len(binding)==8 and type(binding[6]) is int and binding==expected,'PERMIT_BINDING_MISMATCH')
    require(len(events)==2 and all(event.get('event_type')=='TURN_WAITING_USER' and event.get('status')=='WAITING_USER' for event in events),'TWO_WAITING_FACTS_REQUIRED')
    require(all(type(event.get('sequence')) is int and event['sequence']>0 and event.get('event_id') and event.get('turn_id') for event in events)
            and events[1]['sequence']==events[0]['sequence']+1 and events[1]['event_id']!=events[0]['event_id']
            and events[1]['turn_id']!=events[0]['turn_id'],'INPUT_IDENTITY_REUSED')
    require(all(isinstance(event.get('safe_projection'),dict) and not (event['safe_projection'].get('business_result') or {}).get('operations') for event in events),'WAITING_FORGED_BUSINESS_RESULT')


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence',required=True,type=Path)
    parser.add_argument('--native',required=True,type=Path)
    parser.add_argument('--reader-args',required=True,type=Path)
    parser.add_argument('--redis-port',required=True,type=int)
    parser.add_argument('--sid',required=True)
    args=parser.parse_args();args.evidence.mkdir(parents=True,exist_ok=False)
    out=args.evidence;record={'complete':False,'bodyCount':'NOT_PROVEN','scope':'D1 actual policy preparation only'}
    sources=[Path(__file__),Path(__file__).with_name('jiuwen_money_http.py'),Path(__file__).with_name('fixtures')/'NativeBankPendingCaptureReadback.java',args.reader_args]
    fingerprint=lambda:{str(p.resolve()):hashlib.sha256(p.read_bytes()).hexdigest() for p in sources}
    record['sourceBefore']=fingerprint()
    try:
        require(1<=args.redis_port<=65535 and args.sid.isascii() and args.sid.isalnum() and len(args.sid)<=80,'OWNED_INPUT_INVALID')
        state=json.loads((args.native/'supervisor-state.json').read_text(encoding='utf-8'))
        require(state['money_profile']['enabled_roles']==['transfer'],'MONEY_PROFILE_NOT_ACTIVE')
        server=redis(args.redis_port,'INFO','server')
        require(b'process_id:'+str(state['processes']['redis']['pid']).encode() in server.splitlines(),'REDIS_OWNER_MISMATCH')
        require(redis(args.redis_port,'CONFIG','GET','appendfsync')==[b'appendfsync',b'always']
                and redis(args.redis_port,'CONFIG','GET','appendonly')==[b'appendonly',b'yes'],'REDIS_NOT_DURABLE')
        core_key=args.sid+':agent:transfer-agent:agent_state_blobs'
        require(redis(args.redis_port,'GET',core_key) is None,'SID_ALREADY_USED')
        deadline=time.monotonic()+100
        while "Discovered remote agent 'transfer-agent'" not in (args.native/'agents/intent.log').read_text(encoding='utf-8',errors='replace'):
            require(time.monotonic()<deadline,'ROOT_TRANSFER_NOT_DISCOVERED');time.sleep(.2)
        for number,text in enumerate(('我想转账','转给赵六100元'),1):
            url='http://127.0.0.1:18310/api/bank/chat?'+urllib.parse.urlencode({'sessionId':args.sid})
            request=urllib.request.Request(url,data=json.dumps({'message':text,'userId':'anonymous'}).encode(),headers={'Content-Type':'application/json'})
            with urllib.request.urlopen(request,timeout=180) as response:
                require(response.status==200,'GATEWAY_HTTP_FAILED');raw=response.read().decode('utf-8')
            (out/f'turn{number}.txt').write_text(raw,encoding='utf-8')
            frames=[json.loads(line[5:].strip()) for line in raw.splitlines() if line.startswith('data:') and line[5:].strip()!='[DONE]']
            terminals=[frame.get('type') for frame in frames if frame.get('type') in ('INTERRUPTED','ERROR','COMPLETE')]
            require(terminals==['INTERRUPTED'],'NOT_EXACT_WAITING_INPUT')
        blob=redis(args.redis_port,'GET',core_key);require(blob is not None,'CORE_PENDING_ABSENT')
        require(redis(args.redis_port,'GET',core_key+'_dump_type')==b'java','CORE_TYPE_MISMATCH')
        run=subprocess.run(['C:/Program Files/Java/jdk-17/bin/java.exe','@'+str(args.reader_args),'NativeBankPendingCaptureReadback',args.sid],input=blob,capture_output=True,timeout=30)
        (out/'reader.exit.json').write_text(json.dumps({'actualExit':run.returncode}),encoding='utf-8')
        (out/'reader.log').write_bytes(run.stdout+run.stderr);require(run.returncode==0,'PENDING_READBACK_FAILED')
        capture=json.loads(run.stdout)
        key='bank:money-execution:v1:'+hashlib.sha256(json.dumps(['mobile-bank-jiuwen-java','transfer-agent',args.sid,capture['parentTaskId'],'execute_transfer'],separators=(',',':')).encode()).hexdigest()
        raw=redis(args.redis_port,'GET',key);require(raw is not None,'REAL_PERMIT_ABSENT');permit=json.loads(raw)
        task_raw=redis(args.redis_port,'GET','a2a:task:'+capture['parentTaskId']);require(task_raw is not None,'REAL_TASK_ABSENT')
        task=json.loads(task_raw)['task'];ttl=redis(args.redis_port,'TTL',key)
        deadline=time.monotonic()+40
        while True:
            with closing(sqlite3.connect((args.native/'agents/root-outbox.db').resolve().as_uri()+'?mode=ro',uri=True)) as connection:
                rows=connection.execute('select status,event_json from session_event_outbox where session_id=? order by sequence_no',(args.sid,)).fetchall()
            require(len(rows)<=2,'EXTRA_INPUT_SETTLEMENT')
            if len(rows)==2 and all(row[0]=='SENT' for row in rows):break
            require(time.monotonic()<deadline,'TWO_WAITING_SENT_TIMEOUT');time.sleep(.2)
        events=[json.loads(row[1]) for row in rows]
        record.update(sid=args.sid,originalCapture=capture,originalTask=task,permit=permit,ttl=ttl,events=events,redisPid=state['processes']['redis']['pid'],coreBlobSha256=hashlib.sha256(blob).hexdigest())
        prepared_verdict(args.sid,capture,task,permit,ttl,events)
        require(redis(args.redis_port,'GET',key)==raw,'PERMIT_CHANGED_DURING_READBACK')
        record['complete']=True
    except BaseException as failure:
        record['failureType']=type(failure).__name__;record['failureCode']=str(failure) if isinstance(failure,RuntimeError) else 'OWNED_IO_FAILURE';raise
    finally:
        record['sourceAfter']=fingerprint()
        if record['sourceBefore']!=record['sourceAfter']:record['complete']=False
        (out/'summary.json').write_text(json.dumps(record,indent=2),encoding='utf-8')
    require(record['complete'],'SOURCE_DRIFT')
    print('D1_NATIVE_ORIGINAL_PREPARED_PROVEN',flush=True)


if __name__=='__main__':main()
