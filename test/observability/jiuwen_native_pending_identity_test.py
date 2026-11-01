"""Offline acceptance-oracle negatives; fake I/O never counts as native evidence."""
import importlib.util
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).with_name('jiuwen_native_pending_identity.py')


class NativeIdentityOracleTest(unittest.TestCase):
    def exercise(self, source_drift=False, result_state='AVAILABLE', scope='DEMO'):
        spec = importlib.util.spec_from_file_location('native_identity_oracle', SCRIPT)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        root = Path(directory.name)
        source = root / 'owned-source.py'
        source.write_text('# initial source\n', encoding='utf-8')
        database = root / 'outbox.db'
        with closing(sqlite3.connect(database)) as connection, connection:
            connection.execute('create table session_event_outbox(session_id text,status text,event_json text,sequence_no integer)')
        args = SimpleNamespace(evidence=root / 'case', sid='owned-oracle', outbox=database, existing_waiting=False,
                               redis_port=1, gateway='http://127.0.0.1:1/api/bank/chat', java=Path('not-executed-java'),
                               reader_args=root / 'not-executed.args')
        original = dict(toolCallId='call-original', operationId='op-original', toolName='execute_transfer', attempt=1)
        capture = dict(version='1', agentId='transfer-agent', conversationId=args.sid, parentTaskId='original-task',
                       toolCallId='call-original', operations=[original], claimed=[], frozen=[], accumulator=[])
        calls = {'sent': 0}

        def redis(port, command, key):
            if key.endswith('_dump_type'):
                return b'java'
            if key.startswith('a2a:task:'):
                return json.dumps({'task': dict(id='original-task', contextId=args.sid,
                                               status={'state': 'TASK_STATE_INPUT_REQUIRED'})}).encode()
            return b'owned-opaque-blob' if calls['sent'] >= 2 else None

        def readback(command, input, **kwargs):
            if command[-1].endswith('-wrong'):
                return subprocess.CompletedProcess(command, 1, b'', b'PENDING_IDENTITY_MISMATCH')
            if input == b'\x00\x01\x02':
                return subprocess.CompletedProcess(command, 1, b'', b'PENDING_STATE_UNREADABLE')
            return subprocess.CompletedProcess(command, 0, json.dumps(capture).encode(), b'')

        class Response:
            status = 200
            def __enter__(self): return self
            def __exit__(self, *args): return False
            def read(self):
                terminal = 'COMPLETE' if calls['sent'] == 3 else 'INTERRUPTED'
                return ('data: ' + json.dumps({'type': terminal}) + '\n\n').encode()

        def urlopen(*args_, **kwargs):
            calls['sent'] += 1
            if calls['sent'] == 3:
                operation = dict(operation_id='op-original', tool_call_id='call-original', attempt=1,
                                 outcome='CANCELLED', result_code='CANCELLED', code_source='CONFIRMATION_STATUS',
                                 confirmation_decision='CANCELLED', receipt_kind=None, receipt={})
                final = {'status': 'COMPLETED', 'trace_id': 'owned-trace',
                         'safe_projection': {'business_result_state': result_state,
                                             'business_result': {'scope': scope, 'operations': [operation]}}}
                with closing(sqlite3.connect(database)) as connection, connection:
                    for number, event in enumerate([{'status': 'WAITING_USER'}, {'status': 'WAITING_USER'}, final], 1):
                        connection.execute('insert into session_event_outbox values(?,?,?,?)',
                                           (args.sid, 'SENT', json.dumps(event), number))
                if source_drift:
                    source.write_text('# changed during oracle\n', encoding='utf-8')
            return Response()

        error = None
        with patch.object(module, '__file__', str(source)), patch.object(module, 'redis', side_effect=redis), \
                patch.object(module.subprocess, 'run', side_effect=readback), \
                patch.object(module.urllib.request, 'urlopen', side_effect=urlopen):
            try:
                module.run(args)
            except RuntimeError as failure:
                error = str(failure)
        return error, json.loads((args.evidence / 'summary.json').read_text(encoding='utf-8')), args.evidence

    def test_valid_oracle_control_saves_original_task_evidence(self):
        error, result, evidence = self.exercise()
        self.assertIsNone(error)
        self.assertEqual('PASS_IDENTITY_SCOPE_ONLY', result['state'])
        before = json.loads((evidence / 'before-decision.json').read_text(encoding='utf-8'))
        self.assertEqual('TASK_STATE_INPUT_REQUIRED', before['leaf_task_state'])
        self.assertEqual('original-task', before['leaf_task_id'])
        self.assertEqual('owned-oracle', before['leaf_context_id'])
        self.assertEqual(64, len(before['leaf_task_payload_sha256']))

    def test_source_drift_is_failed_in_saved_summary_too(self):
        error, result, _ = self.exercise(source_drift=True)
        self.assertEqual('SOURCE_DRIFT', error)
        self.assertEqual('FAIL', result['state'])
        self.assertEqual('SOURCE_DRIFT', result['reason'])
        self.assertFalse(result['sources_unchanged'])

    def test_waiting_source_with_leftover_operation_cannot_pass(self):
        error, result, _ = self.exercise(result_state='WAITING_SOURCE')
        self.assertEqual('FINAL_VERIFIED_RESULT_REQUIRED', error)
        self.assertEqual('FAIL', result['state'])

    def test_wrong_deployment_scope_cannot_pass(self):
        error, result, _ = self.exercise(scope='LIVE')
        self.assertEqual('FINAL_VERIFIED_RESULT_REQUIRED', error)
        self.assertEqual('FAIL', result['state'])


if __name__ == '__main__':
    unittest.main()
