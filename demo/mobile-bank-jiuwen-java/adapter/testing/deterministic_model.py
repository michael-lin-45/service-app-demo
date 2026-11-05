"""CAR-13 mode A: loopback-only deterministic model dependency, never banking truth.

Only selects existing read-only tools, then returns their actual result. It does not
execute tools, emit observability events, use real credentials or contact a provider.
Unknown tools/models fail closed. Never log prompts, headers or model results.

工具名白名单覆盖两侧已声明的只读工具：
  - Python 适配器（CAR-13）：intent_match / query_balance
  - workflow-bank agent 模式：run_balance_workflow / run_wealth_workflow
工具清单由服务端在请求里声明，模型只能从中选择；因此这两套名字都属于服务端契约，
本夹具按请求里实际出现的名字选择，不偏向任何一侧。理财工具不在本夹具支持范围。
审计文件只记状态码、错误码、请求声明的工具名与输入类别，不记 prompt、header 或模型结果。
"""
import argparse
import json
import threading
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MODEL = 'bank-fixture-a'
LIMIT = 1048576
BALANCE_INPUTS = ('查我的余额', '再查一次余额', '查询余额', '再查余额', '余额')
SELECTABLE_TOOLS = ('intent_match', 'query_balance', 'run_balance_workflow')


def build_reply(request):
    if request.get('model') != MODEL:
        raise ValueError('TEST_MODEL_REQUIRED')
    messages = request.get('messages') or []
    last_user = max((index for index, message in enumerate(messages) if message.get('role') == 'user'), default=-1)
    query = messages[last_user].get('content') if last_user >= 0 else None
    if not isinstance(query, str) or not query.strip():
        raise ValueError('USER_INPUT_REQUIRED')
    # intent_match can route writes too: a tool-name allowlist alone is not a
    # read-only boundary. This fixture supports only its explicit balance probes.
    if query.strip() not in BALANCE_INPUTS:
        raise LookupError('READ_ONLY_BALANCE_INPUT_REQUIRED')
    tools = {item.get('function', {}).get('name') for item in request.get('tools') or []}
    selected = next((name for name in SELECTABLE_TOOLS if name in tools), None)
    if not selected:
        raise LookupError('READ_ONLY_TOOL_REQUIRED')
    results = [message for message in messages[last_user + 1:] if message.get('role') == 'tool']
    if results:
        content = results[-1].get('content')
        if not isinstance(content, str) or not content.strip():
            raise ValueError('TOOL_RESULT_REQUIRED')
        return {'role': 'assistant', 'content': content}, 'stop', selected
    arguments = {'query': query} if selected == 'intent_match' else {}
    return {'role': 'assistant', 'content': None, 'tool_calls': [
        {'id': 'fixture-read-only', 'type': 'function', 'function': {
            'name': selected, 'arguments': json.dumps(arguments, ensure_ascii=False)}}]}, 'tool_calls', selected


def request_facts(request):
    """只取可公开的判定事实：请求声明的工具名与输入类别，不取输入文本。"""
    tools = sorted({str(item.get('function', {}).get('name')) for item in request.get('tools') or []})
    messages = request.get('messages') or []
    last_user = max((index for index, message in enumerate(messages) if message.get('role') == 'user'), default=-1)
    query = messages[last_user].get('content') if last_user >= 0 else None
    if not isinstance(query, str) or not query.strip():
        query_class = 'missing'
    elif query.strip() in BALANCE_INPUTS:
        query_class = 'balance_allowed'
    else:
        query_class = 'not_balance'
    return {'toolNames': tools, 'queryClass': query_class}


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply_json(self, status, value):
        body = json.dumps(value, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path != '/health':
            self.reply_json(404, {'error': 'NOT_FOUND'})
            return
        with self.server.audit_lock:
            counts = dict(self.server.tool_requests)
        self.reply_json(200, {'status': 'UP', 'modelMode': 'A', 'model': MODEL,
                              'modelSource': 'injected-deterministic', 'toolRequests': counts,
                              'realModelQualityClaimed': False})

    def audit(self, facts, status, error=None, tool=None, finish=None, body=None):
        """原始响应摘要落盘：状态码 + 原始响应体 + 请求声明的工具名 + 输入类别，不含 prompt。"""
        record = {
            'at': datetime.now(timezone.utc).isoformat(),
            'path': self.path,
            'status': status,
            'error': error,
            'tool': tool,
            'finish': finish,
            'responseBody': body,
            **(facts or {'toolNames': [], 'queryClass': 'unknown'}),
        }
        if not self.server.audit_file:
            return
        try:
            with self.server.audit_lock:
                with open(self.server.audit_file, 'a', encoding='utf-8') as handle:
                    handle.write(json.dumps(record, ensure_ascii=False) + '\n')
        except OSError:
            pass

    def do_POST(self):
        if self.path not in ('/v1/chat/completions', '/chat/completions'):
            self.reply_json(404, {'error': 'NOT_FOUND'})
            self.audit(None, 404, 'NOT_FOUND')
            return
        try:
            length = int(self.headers.get('Content-Length', '0'))
        except ValueError:
            self.reply_json(400, {'error': 'INVALID_LENGTH'})
            self.audit(None, 400, 'INVALID_LENGTH')
            return
        if not 0 < length <= LIMIT:
            self.reply_json(413, {'error': 'BODY_LIMIT'})
            self.audit(None, 413, 'BODY_LIMIT')
            return
        facts = None
        try:
            request = json.loads(self.rfile.read(length))
            facts = request_facts(request)
            message, finish, tool = build_reply(request)
        except LookupError as error:
            code = str(error) or 'READ_ONLY_TOOL_REQUIRED'
            body = {'error': 'READ_ONLY_TOOL_REQUIRED', 'detail': code}
            self.reply_json(422, body)
            self.audit(facts, 422, 'READ_ONLY_TOOL_REQUIRED', None, None, body)
            return
        except (ValueError, TypeError, AttributeError) as error:
            code = str(error) or 'INVALID_TEST_REQUEST'
            body = {'error': 'INVALID_TEST_REQUEST', 'detail': code}
            self.reply_json(400, body)
            self.audit(facts, 400, 'INVALID_TEST_REQUEST', None, None, body)
            return
        with self.server.audit_lock:
            self.server.tool_requests[tool] = self.server.tool_requests.get(tool, 0) + 1
        self.audit(facts, 200, None, tool, finish)
        common = {'id': 'bank-fixture-a', 'model': MODEL, 'created': 1792281600}
        if request.get('stream'):
            self.send_response(200)
            self.send_header('Content-Type', 'text/event-stream')
            self.end_headers()
            delta = {**message}
            if message.get('tool_calls'):
                delta['tool_calls'] = [{**call, 'index': index} for index, call in enumerate(message['tool_calls'])]
            for item in ({'index': 0, 'delta': delta, 'finish_reason': None},
                         {'index': 0, 'delta': {}, 'finish_reason': finish}):
                chunk = {**common, 'object': 'chat.completion.chunk', 'choices': [item]}
                self.wfile.write(('data: ' + json.dumps(chunk, ensure_ascii=False) + '\n\n').encode())
                self.wfile.flush()
            self.wfile.write(b'data: [DONE]\n\n')
        else:
            self.reply_json(200, {**common, 'object': 'chat.completion', 'choices': [
                {'index': 0, 'message': message, 'finish_reason': finish}]})


def make_server(port, audit_file=None):
    server = ThreadingHTTPServer(('127.0.0.1', port), Handler)
    server.audit_lock = threading.Lock()
    server.tool_requests = {}
    server.audit_file = audit_file
    return server


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--port', type=int, required=True)
    parser.add_argument('--audit-file', default=None, help='原始响应摘要 NDJSON 路径（不含 prompt）')
    args = parser.parse_args()
    make_server(args.port, args.audit_file).serve_forever()
