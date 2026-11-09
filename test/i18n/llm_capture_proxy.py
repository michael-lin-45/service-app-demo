"""Owned loopback LLM capture proxy for i18n prompt evidence.

Routes `/<role>/<upstream-path>` to the real model upstream and records one JSON
line per request: role, prompt hash, model, temperature, system-message head,
and (since r23) the OpenAI `tools` array so tool-description language can be
measured. It never rewrites the request body; it is test infrastructure, not
deployment.
"""
import argparse
import hashlib
import http.client
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import threading
import time
from urllib.parse import urlsplit


def cjk_count(text):
    return sum(1 for ch in text if '\u3400' <= ch <= '\u9fff' or '\uf900' <= ch <= '\ufaff')


def text_fields(text, full_cap=20000):
    return {'sha256': hashlib.sha256(text.encode('utf-8')).hexdigest(),
            'chars': len(text),
            'cjk': cjk_count(text),
            'head': text[:600].replace('\n', ' '),
            'full': text if len(text) <= full_cap else None}


def parameter_descriptions(schema, path=''):
    """Collect every `description` inside an OpenAI parameters JSON schema."""
    rows = []
    if isinstance(schema, dict):
        if isinstance(schema.get('description'), str):
            rows.append({'path': path or '/', 'text': schema['description']})
        for key, value in (schema.get('properties') or {}).items():
            rows.extend(parameter_descriptions(value, path + '/' + key))
        items = schema.get('items')
        if isinstance(items, dict):
            rows.extend(parameter_descriptions(items, path + '[]'))
        for combinator in ('anyOf', 'oneOf', 'allOf'):
            for index, branch in enumerate(schema.get(combinator) or []):
                rows.extend(parameter_descriptions(branch, path + '/' + combinator + '[' + str(index) + ']'))
    return rows


def tool_record(tool):
    function = tool.get('function') if isinstance(tool, dict) else None
    function = function if isinstance(function, dict) else (tool if isinstance(tool, dict) else {})
    description = function.get('description') or ''
    parameters = function.get('parameters') or {}
    parameter_text = json.dumps(parameters, ensure_ascii=False, sort_keys=True)
    descriptions = parameter_descriptions(parameters)
    rows = [{'path': row['path'], 'chars': len(row['text']), 'cjk': cjk_count(row['text']),
             'head': row['text'][:200].replace('\n', ' ')}
            for row in descriptions]
    record = {'name': function.get('name'),
              'description': text_fields(description),
              'parameters': text_fields(parameter_text),
              'parameter_descriptions': rows}
    record['tool_cjk'] = record['description']['cjk'] + record['parameters']['cjk']
    record['tool_chars'] = record['description']['chars'] + record['parameters']['chars']
    return record


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--upstream', required=True, help='Real model origin, e.g. https://token.sensenova.cn')
    parser.add_argument('--out', type=Path, required=True, help='JSONL capture file inside tmp/test')
    parser.add_argument('--port', type=int, default=0)
    parser.add_argument('--max-seconds', type=int, default=900)
    args = parser.parse_args()
    upstream = urlsplit(args.upstream)
    if upstream.scheme != 'https' or not upstream.hostname or upstream.path not in ('', '/'):
        parser.error('--upstream must be an https origin without path')
    args.out.parent.mkdir(parents=True, exist_ok=True)
    lock = threading.Lock()

    class Handler(BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'

        def log_message(self, *_):
            pass

        def read_body(self):
            if self.headers.get('Transfer-Encoding', '').lower() == 'chunked':
                data = b''
                while True:
                    size = int(self.rfile.readline().strip().split(b';')[0] or b'0', 16)
                    if size == 0:
                        self.rfile.readline()
                        break
                    data += self.rfile.read(size)
                    self.rfile.readline()
                return data
            return self.rfile.read(int(self.headers.get('Content-Length', 0)))

        def handle_request(self):
            path = urlsplit(self.path).path
            parts = path.lstrip('/').split('/', 1)
            role, forward = (parts[0], '/' + parts[1]) if len(parts) == 2 else ('unknown', path)
            payload = self.read_body()
            record = {'ts': time.time(), 'role': role, 'forward': forward,
                      'body_sha256': hashlib.sha256(payload).hexdigest(), 'body_bytes': len(payload)}
            try:
                body = json.loads(payload) if payload else {}
                record['model'] = body.get('model')
                record['temperature'] = body.get('temperature')
                record['stream'] = body.get('stream')
                messages = body.get('messages') or []
                record['message_roles'] = [m.get('role') for m in messages]
                record['messages'] = [
                    {'role': m.get('role'),
                     'sha256': hashlib.sha256((m.get('content') or '').encode('utf-8')).hexdigest(),
                     'chars': len(m.get('content') or ''),
                     'cjk': sum(1 for ch in (m.get('content') or '') if '\u3400' <= ch <= '\u9fff'
                                or '\uf900' <= ch <= '\ufaff'),
                     'head': (m.get('content') or '')[:600].replace('\n', ' ')}
                    for m in messages
                ]
                system = next((m.get('content') for m in messages if m.get('role') == 'system'), None)
                if system:
                    record['system_sha256'] = hashlib.sha256(system.encode('utf-8')).hexdigest()
                    record['system_head'] = system[:160].replace('\n', ' ')
                    record['system_full'] = system
                tools = body.get('tools') or []
                record['tools'] = [tool_record(tool) for tool in tools]
                record['tool_names'] = [row['name'] for row in record['tools']]
                record['tools_cjk'] = sum(row['tool_cjk'] for row in record['tools'])
                record['tools_chars'] = sum(row['tool_chars'] for row in record['tools'])
            except Exception as exc:  # capture must never block the real call
                record['parse_error'] = str(exc)
            with lock:
                with args.out.open('a', encoding='utf-8') as sink:
                    sink.write(json.dumps(record, ensure_ascii=False) + '\n')

            headers = {k: v for k, v in self.headers.items()
                       if k.lower() not in ('host', 'connection', 'content-length',
                                            'transfer-encoding', 'accept-encoding')}
            connection = http.client.HTTPSConnection(upstream.hostname, timeout=300)
            try:
                connection.request(self.command, forward, payload, headers)
                response = connection.getresponse()
                data = response.read()
                self.send_response(response.status)
                for key, value in response.getheaders():
                    if key.lower() in ('transfer-encoding', 'connection', 'content-length'):
                        continue
                    self.send_header(key, value)
                self.send_header('Content-Length', str(len(data)))
                self.end_headers()
                self.wfile.write(data)
                self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError):
                pass
            except Exception as exc:
                try:
                    self.send_error(502, 'upstream error: %s' % exc)
                except Exception:
                    pass
            finally:
                connection.close()

        do_GET = handle_request
        do_POST = handle_request

    server = ThreadingHTTPServer(('127.0.0.1', args.port), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    print('LLM_PROXY_READY ' + json.dumps({'port': server.server_port}), flush=True)
    started = time.monotonic()
    try:
        while time.monotonic() - started < args.max_seconds:
            time.sleep(.25)
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


if __name__ == '__main__':
    main()
