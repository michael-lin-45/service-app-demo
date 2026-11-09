"""Owned loopback gateway for frozen bank / and observability /obs/ builds.

Optional API upstreams must be explicitly supplied loopback origins. No shared
process is started/stopped. This gateway is test infrastructure, not deployment.
"""
import argparse
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import mimetypes
from pathlib import Path
import threading
import time
from urllib.parse import unquote, urlsplit


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--bank-dir', type=Path, required=True)
    parser.add_argument('--obs-dir', type=Path, required=True)
    parser.add_argument('--bank-api')
    parser.add_argument('--obs-api')
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--port', type=int, default=0)
    parser.add_argument('--max-seconds', type=int, default=1200)
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=False)
    directories = [args.bank_dir.resolve(strict=True), args.obs_dir.resolve(strict=True)]
    for folder in directories:
        if not (folder / 'index.html').is_file():
            parser.error('Both built index.html files are required')
    upstreams = []
    for origin in [args.bank_api, args.obs_api]:
        url = urlsplit(origin) if origin else None
        if url and (url.scheme != 'http' or url.hostname not in ('127.0.0.1', 'localhost')
                    or url.path not in ('', '/') or url.query or url.username or url.password):
            parser.error('API upstream must be a credential-free loopback HTTP origin')
        upstreams.append(url)
    manifest = {'bank_dir': str(directories[0]), 'obs_dir': str(directories[1]),
                'bank_api': args.bank_api, 'obs_api': args.obs_api,
                'files': [{'app': app, 'path': str(p.relative_to(folder)),
                           'sha256': hashlib.sha256(p.read_bytes()).hexdigest()}
                          for app, folder in zip(['bank', 'obs'], directories)
                          for p in folder.rglob('*') if p.is_file()]}
    (args.out / 'source.json').write_text(json.dumps(manifest, indent=2), encoding='utf-8')

    class Handler(BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.0'

        def log_message(self, *_):
            pass

        def handle_request(self):
            path = urlsplit(self.path).path
            is_obs = path.startswith('/obs/') or path.startswith('/obs-api/')
            if (path.startswith('/api/') or path.startswith('/obs-api/')
                    or path.startswith('/obs/api/') or path == '/health'):
                # Banking API is deliberately disjoint from observability /api/v1.
                index = 0 if path.startswith('/api/bank/') else 1
                url = upstreams[index]
                if not url:
                    self.send_error(503, 'No test upstream configured')
                    return
                connection = http.client.HTTPConnection(url.hostname, url.port, timeout=360)
                if path.startswith('/obs/api/'):
                    # /obs/ build candidate uses VITE_API_BASE=/obs/api/v1; strip the app prefix.
                    forward = self.path.removeprefix('/obs')
                elif path.startswith('/obs-api/'):
                    forward = self.path.removeprefix('/obs-api')
                else:
                    forward = self.path
                try:
                    payload = self.rfile.read(int(self.headers.get('Content-Length', 0)))
                    # Browser-origin headers describe the gateway origin, while the upstream
                    # sees a different loopback port. Real same-origin deployments would send
                    # the backend's own origin, so strip them to avoid a false 403 from the
                    # observability backend's cross-origin POST guard.
                    headers = {k: v for k, v in self.headers.items()
                               if k.lower() not in ('host', 'connection', 'transfer-encoding',
                                                    'origin', 'referer')}
                    connection.request(self.command, forward, payload, headers)
                    response = connection.getresponse()
                    self.send_response(response.status)
                    for key, value in response.getheaders():
                        if key.lower() not in ('transfer-encoding', 'connection'):
                            self.send_header(key, value)
                    self.end_headers()
                    while chunk := response.read1(8192):
                        self.wfile.write(chunk)
                        self.wfile.flush()
                except (BrokenPipeError, ConnectionResetError):
                    pass
                finally:
                    connection.close()
                return
            if self.command not in ('GET', 'HEAD'):
                self.send_error(405)
                return
            folder = directories[1 if is_obs else 0]
            relative = unquote(path[5:] if is_obs else path.lstrip('/'))
            candidate = (folder / relative).resolve()
            if not candidate.is_relative_to(folder):
                self.send_error(403)
                return
            if not candidate.is_file():
                if Path(relative).suffix:
                    self.send_error(404)
                    return
                candidate = folder / 'index.html'
            data = candidate.read_bytes()
            self.send_response(200)
            self.send_header('Content-Type', mimetypes.guess_type(candidate)[0] or 'application/octet-stream')
            self.send_header('Content-Length', str(len(data)))
            self.send_header('Cache-Control', 'no-store')
            self.end_headers()
            if self.command != 'HEAD':
                self.wfile.write(data)

        do_GET = handle_request
        do_HEAD = handle_request
        do_POST = handle_request
        do_PUT = handle_request
        do_PATCH = handle_request
        do_DELETE = handle_request

    server = ThreadingHTTPServer(('127.0.0.1', args.port), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    ready = {'port': server.server_port, 'url': 'http://127.0.0.1:%s' % server.server_port}
    (args.out / 'ready.json').write_text(json.dumps(ready), encoding='utf-8')
    print('GATEWAY_READY ' + json.dumps(ready), flush=True)
    started = time.monotonic()
    try:
        while not (args.out / 'STOP').exists() and time.monotonic() - started < args.max_seconds:
            time.sleep(.25)
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)
        (args.out / 'exit.json').write_text(json.dumps({'stopped': True, 'seconds': time.monotonic() - started}), encoding='utf-8')


if __name__ == '__main__':
    main()
