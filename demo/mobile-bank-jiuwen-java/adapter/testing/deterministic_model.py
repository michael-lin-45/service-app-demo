"""CAR-13 mode A: loopback-only deterministic model dependency, never banking truth.

Only selects existing demo tools, then returns their actual result. It does not
execute tools, emit observability events, use real credentials or contact a provider.
Unknown tools/models/inputs fail closed. Never log prompts, headers or model results.

工具名白名单覆盖两侧已声明的工具：
  - Python 适配器（CAR-13）：intent_match / query_balance
  - workflow-bank agent 模式：run_balance_workflow / run_wealth_workflow /
    run_product_workflow / run_transfer_workflow
固定四场景的输入→工具映射在 FIXED_TOOL_SCENARIOS；其余输入一律拒绝，不做猜意图。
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
# 固定演示场景：输入必须逐字匹配，缺省不扩展。值为 (工具名, 参数)，参数只含该工具声明的字段。
FIXED_TOOL_SCENARIOS = (
    ('推荐理财产品', 'run_wealth_workflow', {'query': '推荐理财产品', 'risk': 'R2'}),
    ('产品解读 稳利宝', 'run_product_workflow', {'query': '产品解读 稳利宝', 'product': '稳利宝'}),
    # 负向用例：目录里没有的产品名，用于验证产品域走可读兜底而不是报错/空响应/串工作流。
    ('解读 活钱A ETF的收益', 'run_product_workflow', {'query': '解读 活钱A ETF的收益', 'product': '活钱A ETF的收益'}),
    ('给张三转账100元', 'run_transfer_workflow', {'recipient': '张三', 'amount': '100'}),
)


def select_tool(query, tools):
    """返回 (工具名, 参数, 输入类别)；不支持即 (None, {}, 'not_demo')，由调用方 fail closed。"""
    stripped = query.strip()
    if stripped in BALANCE_INPUTS:
        selected = next((name for name in SELECTABLE_TOOLS if name in tools), None)
        return selected, ({'query': query} if selected == 'intent_match' else {}), 'balance_allowed'
    for text, tool, arguments in FIXED_TOOL_SCENARIOS:
        if stripped == text and tool in tools:
            return tool, dict(arguments), 'fixed_demo'
    return None, {}, 'not_demo'


def build_reply(request):
    if request.get('model') != MODEL:
        raise ValueError('TEST_MODEL_REQUIRED')
    messages = request.get('messages') or []
    last_user = max((index for index, message in enumerate(messages) if message.get('role') == 'user'), default=-1)
    query = messages[last_user].get('content') if last_user >= 0 else None
    if not isinstance(query, str) or not query.strip():
        raise ValueError('USER_INPUT_REQUIRED')
    tools = {item.get('function', {}).get('name') for item in request.get('tools') or []}
    selected, arguments, category = select_tool(query, tools)
    if not selected:
        raise LookupError('READ_ONLY_TOOL_REQUIRED' if category == 'balance_allowed' else 'UNSUPPORTED_DEMO_INPUT')
    results = [message for message in messages[last_user + 1:] if message.get('role') == 'tool']
    if results:
        content = results[-1].get('content')
        if not isinstance(content, str) or not content.strip():
            raise ValueError('TOOL_RESULT_REQUIRED')
        return {'role': 'assistant', 'content': content}, 'stop', selected
    return {'role': 'assistant', 'content': None, 'tool_calls': [
        {'id': 'fixture-demo', 'type': 'function', 'function': {
            'name': selected, 'arguments': json.dumps(arguments, ensure_ascii=False)}}]}, 'tool_calls', selected


def request_facts(request):
    """只取可公开的判定事实：请求声明的工具名与输入类别，不取输入文本。"""
    tools = sorted({str(item.get('function', {}).get('name')) for item in request.get('tools') or []})
    messages = request.get('messages') or []
    last_user = max((index for index, message in enumerate(messages) if message.get('role') == 'user'), default=-1)
    query = messages[last_user].get('content') if last_user >= 0 else None
    if not isinstance(query, str) or not query.strip():
        query_class = 'missing'
    else:
        query_class = select_tool(query, set(tools))[2]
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
            code = str(error) or 'UNSUPPORTED_DEMO_INPUT'
            body = {'error': 'DEMO_INPUT_UNSUPPORTED', 'detail': code}
            self.reply_json(422, body)
            self.audit(facts, 422, 'DEMO_INPUT_UNSUPPORTED', None, None, body)
            return
        except (ValueError, TypeError, AttributeError) as error:
            code = str(error) or 'INVALID_TEST_REQUEST'
            body = {'error': 'INVALID_TEST_REQUEST', 'detail': code}
            self.reply_json(400, body)
            self.audit(facts, 400, 'INVALID_TEST_REQUEST', None, None, body)
            return
        # 工具体调用计数只记“模型要求执行工具”的响应（finish=tool_calls）；
        # 工具结果回填后的收尾响应仍会选中同一工具名，但它不触发任何执行，不能重复计数。
        if finish == 'tool_calls':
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
