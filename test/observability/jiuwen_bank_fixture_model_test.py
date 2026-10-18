"""CAR-13's shipped test dependency: fail closed, no fabricated banking result."""
import importlib.util
import json
import pathlib
import threading
import unittest
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor

FILE = pathlib.Path(__file__).parents[2] / 'demo/mobile-bank-jiuwen-java/adapter/testing/deterministic_model.py'


class FixtureModelTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        spec = importlib.util.spec_from_file_location('bank_fixture_model', FILE)
        cls.fixture = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.fixture)
        cls.server = cls.fixture.make_server(0)
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()
        cls.base = 'http://127.0.0.1:' + str(cls.server.server_port)

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join(2)

    def request(self, tools, messages=None, stream=False, model='bank-fixture-a', path='/v1/chat/completions'):
        body = {'model': model, 'stream': stream, 'tools': [
            {'type': 'function', 'function': {'name': name}} for name in tools],
            'messages': messages or [{'role': 'user', 'content': '查我的余额'}]}
        req = urllib.request.Request(self.base + path, data=json.dumps(body).encode(),
                                     headers={'Content-Type': 'application/json'})
        return urllib.request.urlopen(req, timeout=3)

    def test_health_identifies_injected_test_mode_and_binds_only_loopback(self):
        with urllib.request.urlopen(self.base + '/health', timeout=3) as response:
            body = json.load(response)
        self.assertEqual(self.server.server_address[0], '127.0.0.1')
        self.assertEqual(body['modelMode'], 'A')
        self.assertFalse(body['realModelQualityClaimed'])

    def test_entry_requests_real_intent_tool_not_invented_balance(self):
        with self.request(['intent_match', 'execute_transfer']) as response:
            message = json.load(response)['choices'][0]['message']
        self.assertEqual(message['tool_calls'][0]['function']['name'], 'intent_match')
        self.assertEqual(json.loads(message['tool_calls'][0]['function']['arguments']), {'query': '查我的余额'})
        self.assertIsNone(message['content'])

    def test_leaf_requests_read_only_tool_before_answering(self):
        with self.request(['query_balance']) as response:
            choice = json.load(response)['choices'][0]
        self.assertEqual(choice['message']['tool_calls'][0]['function']['name'], 'query_balance')
        self.assertEqual(choice['finish_reason'], 'tool_calls')
        self.assertIsNone(choice['message']['content'])

    def test_answer_uses_actual_tool_result_not_hardcoded_fixture_balance(self):
        messages = [{'role': 'user', 'content': '查我的余额'},
                    {'role': 'tool', 'content': '{"balance":42.25,"currency":"CNY"}'}]
        with self.request(['query_balance'], messages) as response:
            choice = json.load(response)['choices'][0]
        self.assertEqual(choice['message']['content'], '{"balance":42.25,"currency":"CNY"}')
        self.assertEqual(choice['finish_reason'], 'stop')

    def test_old_tool_result_cannot_answer_new_user_input(self):
        messages = [{'role': 'user', 'content': '查我的余额'}, {'role': 'tool', 'content': 'OLD'},
                    {'role': 'user', 'content': '再查一次余额'}]
        with self.request(['query_balance'], messages) as response:
            message = json.load(response)['choices'][0]['message']
        self.assertIsNone(message['content'])
        self.assertEqual(message['tool_calls'][0]['function']['name'], 'query_balance')

    def test_stream_carries_tool_and_finish_then_done_without_reasoning(self):
        with self.request(['query_balance'], stream=True) as response:
            text = response.read().decode()
        data = [line[6:] for line in text.splitlines() if line.startswith('data: ')]
        self.assertEqual(data[-1], '[DONE]')
        chunks = [json.loads(line) for line in data[:-1]]
        self.assertEqual(chunks[0]['choices'][0]['delta']['tool_calls'][0]['function']['name'], 'query_balance')
        self.assertEqual(chunks[-1]['choices'][0]['finish_reason'], 'tool_calls')
        self.assertNotIn('reasoning_content', text)

    def test_unsupported_tools_model_and_path_fail_instead_of_success(self):
        for options, expected in [({'tools': ['execute_transfer']}, 422),
                                  ({'tools': ['query_balance'], 'model': 'real-provider-model'}, 400),
                                  ({'tools': ['query_balance'], 'path': '/elsewhere'}, 404)]:
            with self.subTest(options=options), self.assertRaises(urllib.error.HTTPError) as error:
                self.request(**options)
            self.assertEqual(error.exception.code, expected)

    def test_intent_tool_cannot_be_used_to_route_an_arbitrary_write_request(self):
        with self.assertRaises(urllib.error.HTTPError) as error:
            self.request(['intent_match'], [{'role': 'user', 'content': '转账100元给别人'}])
        self.assertEqual(error.exception.code, 422)

    def test_body_limit_rejects_before_parsing_or_logging(self):
        req = urllib.request.Request(self.base + '/v1/chat/completions', data=b'x' * 1048577)
        with self.assertRaises(urllib.error.HTTPError) as error:
            urllib.request.urlopen(req, timeout=3)
        self.assertEqual(error.exception.code, 413)

    def test_parallel_users_never_receive_another_requests_tool_result(self):
        def answer(marker):
            messages = [{'role': 'user', 'content': '余额'}, {'role': 'tool', 'content': marker}]
            with self.request(['query_balance'], messages) as response:
                return json.load(response)['choices'][0]['message']['content']
        with ThreadPoolExecutor(max_workers=4) as pool:
            observed = list(pool.map(answer, ['account-a', 'account-b', 'account-c', 'account-d']))
        self.assertEqual(observed, ['account-a', 'account-b', 'account-c', 'account-d'])


if __name__ == '__main__':
    unittest.main()
