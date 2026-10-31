"""Strict CONSUME before/after wire evidence; all mutations must fail closed."""
import copy
import hashlib
import json
from pathlib import Path
import unittest

import jiuwen_money_write_fault as subject
from jiuwen_restricted_recovery import ContractFailure

SOURCE=Path(__file__).resolve().parents[2]/'demo/mobile-bank-jiuwen-java/adapter/business-result/src/main/java/com/bankdemo/jiuwen/result/BankMoneyExecutionStore.java'
BINDING=['mobile-bank-jiuwen-java','transfer-agent','owned-sid','owned-task','call','op',1,'execute_transfer']
KEY='bank:money-execution:v1:'+'a'*64
OWNER='11111111-2222-4333-8444-555555555555'

def sample(mode):
    script=subject.read_store_script(SOURCE);binding=json.dumps(BINDING,separators=(',',':')).encode()
    events=[]
    for phase,action in [('HEALTHY','PREPARE'),('HEALTHY' if mode=='healthy' else 'FAULT','CONSUME')]:
        event=subject.transition_info([b'EVAL',script,b'1',KEY.encode(),action.encode(),binding,OWNER.encode()],script)
        target=action=='CONSUME' and mode!='healthy';event.update(phase=phase,forwarded=not target or mode=='after',clientReply=not target,
                dropped=target,backendReplyCode=1 if not target or mode=='after' else None)
        events.append(event)
    return dict(schemaVersion=1,mode=mode,phases=['HEALTHY'] if mode=='healthy' else ['HEALTHY','FAULT','RECOVERED'],events=events,closed=True,
                threadStopped=True,remainingHandlers=0,errors=[],port=12345),script,binding


class MoneyWriteFaultTest(unittest.TestCase):
    def verify(self,value,mode,script,binding):return subject.validate_write_transcript(value,mode,script,KEY,binding)
    def test_two_windows_are_distinct_and_literal_source_is_complete(self):
        for mode in ['before','after','healthy']:
            value,script,binding=sample(mode)
            self.assertTrue(script.startswith(b'local action = ARGV[1]\n'))
            self.assertTrue(script.endswith(b'return 1\n'))
            self.assertTrue(self.verify(value,mode,script,binding))

    def test_prepare_must_precede_consume_even_when_every_phase_is_healthy(self):
        for mode in ['before','after','healthy']:
            for mutation in ['reverse','late-prepare','late-verify','late-handshake']:
                value,script,binding=sample(mode)
                if mutation=='reverse':value['events'].reverse()
                elif mutation=='late-handshake':
                    if mode=='healthy':continue
                    value['events'].append(dict(phase='HEALTHY',kind='OTHER',command='PING',handshake='PING',forwarded=True,clientReply=True,dropped=False))
                else:
                    event=copy.deepcopy(value['events'][0]);event['action']='VERIFY' if mutation=='late-verify' else 'PREPARE'
                    value['events'].append(event)
                with self.subTest(mode=mode,mutation=mutation),self.assertRaises(ContractFailure):self.verify(value,mode,script,binding)
        value,script,binding=sample('healthy');verify=copy.deepcopy(value['events'][0]);verify['action']='VERIFY'
        value['events'].insert(1,verify)
        self.assertTrue(self.verify(value,'healthy',script,binding),'healthy verify before consume remains legal')
    def test_no_target_or_duplicate_target_never_proves_window(self):
        for duplicate in [False,True]:
            value,script,binding=sample('after');value['events']=value['events']*2 if duplicate else value['events'][:1]
            with self.assertRaises(ContractFailure):self.verify(value,'after',script,binding)
    def test_false_commit_false_reply_and_wrong_mode_are_rejected(self):
        for field,data in [('forwarded',False),('backendReplyCode',2),('backendReplyCode',True),('clientReply',True),('dropped',False)]:
            value,script,binding=sample('after');value['events'][-1][field]=data
            with self.subTest(field=field),self.assertRaises(ContractFailure):self.verify(value,'after',script,binding)
        value,script,binding=sample('after')
        with self.assertRaises(ContractFailure):self.verify(value,'before',script,binding)
    def test_before_cannot_have_reached_authority(self):
        for field,data in [('forwarded',True),('backendReplyCode',1),('clientReply',True)]:
            value,script,binding=sample('before');value['events'][-1][field]=data
            with self.subTest(field=field),self.assertRaises(ContractFailure):self.verify(value,'before',script,binding)
    def test_binding_script_key_or_owner_mutation_is_not_original(self):
        for field,data in [('keySha256','b'*64),('bindingSha256','b'*64),('scriptSha256','b'*64),('ownerSha256','b'*64)]:
            value,script,binding=sample('after');value['events'][-1][field]=data
            with self.subTest(field=field),self.assertRaises(ContractFailure):self.verify(value,'after',script,binding)
    def test_chronology_health_cleanup_and_unknown_commands_are_strict(self):
        for mutation in ['reverse','errors','not-closed','unknown','recovered-consume','no-health']:
            value,script,binding=sample('after')
            if mutation=='reverse':value['events'].reverse()
            elif mutation=='errors':value['errors']=['OSError']
            elif mutation=='not-closed':value['closed']=False
            elif mutation=='unknown':value['events'].append(dict(kind='OTHER',command='EVAL',phase='HEALTHY',forwarded=True,clientReply=True,dropped=False))
            elif mutation=='recovered-consume':value['events'][-1]['phase']='RECOVERED'
            else:value['events']=value['events'][1:]
            with self.subTest(mutation=mutation),self.assertRaises(ContractFailure):self.verify(value,'after',script,binding)
    def test_hidden_eval_and_invalid_parameters_are_not_connection_metadata(self):
        script=subject.read_store_script(SOURCE)
        for words in [[b'EVAL',b"return redis.call('SET','bank:money-execution:v1:foreign','CONSUMED')",b'0'],
                      [b'EVALSHA',b'a'*40,b'0'],[b'CLIENT',b'KILL',b'ID',b'7']]:
            self.assertEqual(subject.transition_info(words,script)['kind'],'UNSUPPORTED')
        for owner,binding in [(b'not-a-uuid',json.dumps(BINDING).encode()),(OWNER.encode(),b'[true]')]:
            with self.assertRaises(ContractFailure):subject.transition_info([b'EVAL',script,b'1',KEY.encode(),b'CONSUME',binding,owner],script)


if __name__=='__main__':unittest.main()
