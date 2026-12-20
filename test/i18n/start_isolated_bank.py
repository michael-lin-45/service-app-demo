"""Own a fresh local bank process and disposable purchase database; never touches the shared stack."""
import argparse
import contextlib
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import threading
import time
import urllib.request
from urllib.parse import urlsplit
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import yaml

ROOT = Path(__file__).resolve().parents[2]

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--jar', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--max-runtime-seconds', type=int, default=1200)
    parser.add_argument('--model-override', nargs=2, action='append', default=[], metavar=('ROLE', 'MODEL'))
    parser.add_argument('--obs-backend', help='Owned loopback backend for real session outbox acceptance')
    parser.add_argument('--otlp-endpoint', help='Owned Collector HTTP origin; enables the real Java agent')
    parser.add_argument('--system-dns', choices=['true', 'false'], help='Explicit diagnostic override; absent uses application.yml')
    parser.add_argument('--llm-proxy', help='Owned loopback capture proxy origin; routes every model role through it')
    parser.add_argument('--debug-rag', action='store_true',
                        help='Raise the RAG adapter logger to DEBUG for candidate/score evidence')
    parser.add_argument('--redis-database', type=int, default=10,
                        help='Dedicated logical DB for this run (shared stacks use DB0/DB6)')
    parser.add_argument('--enable-otlp-logs', action='store_true',
                        help='Enable the real OTLP log pipeline (agent logs exporter + logback otel profile); '
                             'default off keeps telemetry acceptance trace-only like previous batches')
    parser.add_argument('--enable-otlp-metrics', action='store_true',
                        help='Export governed application metrics to the owned loopback Collector')
    args = parser.parse_args()
    if args.enable_otlp_metrics and not args.otlp_endpoint:
        parser.error('--enable-otlp-metrics requires --otlp-endpoint')
    for endpoint in [args.obs_backend, args.otlp_endpoint, args.llm_proxy]:
        if endpoint:
            parsed = urlsplit(endpoint)
            if parsed.scheme != 'http' or parsed.hostname not in ['127.0.0.1', 'localhost'] or parsed.username or parsed.password or parsed.path not in ['', '/']:
                parser.error('Telemetry upstream must be an explicit loopback HTTP origin')

    allowed_roles = {'domain','context','intent','param-extract','chat','wealth-interpret','wealth-purchase','orch-planner','orch','decompose'}
    allowed_models = {'qwen3.5-flash-2026-02-23','qwen3.6-flash','qwen3.6-flash-2026-04-16','qwen3.7-plus-2026-05-26','qwen-plus-2025-12-01'}
    overrides = {}
    for role, model in args.model_override:
        if role not in allowed_roles or model not in allowed_models or role in overrides:
            parser.error('Invalid or duplicate authorized model override')
        overrides[role] = model
    jar = args.jar.resolve(strict=True)
    folder = args.out.resolve()
    if not folder.is_relative_to((ROOT / 'tmp/test').resolve()):
        raise ValueError('Output must be within this checkout tmp/test')
    folder.mkdir(parents=True, exist_ok=False)
    sandbox = folder / 'sandbox'
    for name in ['scripts/wealth', 'skills', 'src/main/resources']:
        shutil.copytree((ROOT if name.startswith("scripts/") else ROOT / "demo/mobile-bank-spring-ai") / name, sandbox / name,
                        ignore=shutil.ignore_patterns('*.db', '*.db-*', '*.pyc', '__pycache__'))
    market_script = sandbox / 'scripts/seed/market_insight.py'
    market_script.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(ROOT / 'scripts/seed/market_insight.py', market_script)
    market_alias = sandbox / 'scripts/market_insight.py'
    shutil.copy2(ROOT / 'scripts/market_insight.py', market_alias)
    spec = importlib.util.spec_from_file_location('native_purchase_seed', sandbox / 'scripts/wealth/db/init_db.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    with contextlib.redirect_stdout(io.StringIO()):
        module.init_db(sandbox / 'scripts/wealth/db/customer_risk.db')
    risk = subprocess.run([sys.executable, '-X', 'utf8', str(sandbox / 'scripts/wealth/FUND_PURCHASE/fund_purchase.py'),
                           '--action', 'calculate_risk_score', '--customer-id', '沈砚', '--age-range', '30-45',
                           '--income-stability', '稳定', '--investment-exp', '3年以上', '--loss-tolerance', '10%-20%'],
                          capture_output=True, text=True, encoding='utf-8', timeout=30,
                          env={**os.environ, 'PYTHONUTF8': '1'})
    if risk.returncode != 0 or json.loads(risk.stdout).get('success') is not True:
        raise RuntimeError('Isolated risk precondition failed')
    (folder / 'risk-precondition.json').write_text(risk.stdout, encoding='utf-8')
    local = ROOT / 'config/application-local.yml'
    secrets = []
    def collect(value):
        if isinstance(value, dict):
            for key, item in value.items():
                if 'key' in str(key).lower() and isinstance(item, str) and len(item) > 6: secrets.append(item)
                else: collect(item)
        elif isinstance(value, list):
            for item in value: collect(item)
    collect(yaml.safe_load(local.read_text(encoding='utf-8')))
    def scrub(text):
        for secret in secrets: text = text.replace(secret, '[REDACTED]')
        return re.sub(r'(?i)(bearer\s+)[^\s]+', r'\1[REDACTED]', text)
    class NoExternalTelemetry(BaseHTTPRequestHandler):
        def do_POST(self): self.send_response(503); self.end_headers()
        def log_message(self, *args): pass
    telemetry = ThreadingHTTPServer(('127.0.0.1', 0), NoExternalTelemetry)
    threading.Thread(target=telemetry.serve_forever, daemon=True).start()
    argv = [shutil.which('java'), '-Xmx512m', '-Dfile.encoding=UTF-8', '-Dapp.project-root=' + str(sandbox), '-jar', str(jar),
            '--server.address=127.0.0.1', '--server.port=0',
            '--spring.config.import=optional:file:' + local.as_posix(),
            '--spring.config.additional-location=file:' + (ROOT / 'demo/mobile-bank-spring-ai/src/main/resources/application.yml').as_posix(),
            '--memory.sqlite.url=jdbc:sqlite:' + (folder / 'memory.db').as_posix(),
            '--observability.session.enabled=true', '--observability.session.poll-interval-ms=' + ('200' if args.obs_backend else '3600000'),
            '--observability.session.backend-url=' + (args.obs_backend or ('http://127.0.0.1:' + str(telemetry.server_port))),
            '--observability.payload.enabled=false',
            '--management.otlp.metrics.export.enabled=' + ('true' if args.enable_otlp_metrics else 'false'),
            '--management.endpoints.web.exposure.include=health,metrics',
            '--logging.level.root=INFO', '--logging.level.com.mobileagent=INFO',
            '--logging.level.org.springframework.web.client=OFF',
            '--logging.level.org.springframework.web.reactive.function.client=OFF']
    if args.enable_otlp_metrics:
        argv.extend(['--management.otlp.metrics.export.url=' + args.otlp_endpoint.rstrip('/') + '/v1/metrics',
                     '--management.otlp.metrics.export.step=5s'])
    if args.system_dns is not None:
        argv.append('--models.http.system-dns=' + args.system_dns)
    if args.debug_rag:
        argv.append('--logging.level.com.mobileagent.app.rag.adapter=DEBUG')
    # Redis 隔离：本运行的一切潜在写入（memory.storage.hot=REDIS 时的 checkpoint/session-state）
    # 必须落在专有逻辑库；关闭 Redis 健康探针，避免仅为探活就连上游共享 Redis。
    argv.extend(['--spring.data.redis.database=' + str(args.redis_database),
                 '--management.health.redis.enabled=false'])
    if args.otlp_endpoint:
        agent = ROOT / 'observability/opentelemetry-javaagent.jar'
        if not agent.is_file():
            raise RuntimeError('Real Java agent missing')
        argv[1:1] = ['-javaagent:' + str(agent), '-Dotel.exporter.otlp.endpoint=' + args.otlp_endpoint,
                     '-Dotel.exporter.otlp.protocol=http/protobuf', '-Dotel.metrics.exporter=none',
                     '-Dotel.logs.exporter=' + ('otlp' if args.enable_otlp_logs else 'none'),
                     '-Dotel.bsp.schedule.delay=1000',
                     '-Dotel.resource.attributes=deployment.environment.name=i18n-closeout']
    argv.extend('--models.' + role + '.model=' + model for role, model in overrides.items())
    MODEL_ROLES = ['domain', 'context', 'intent', 'param-extract', 'chat', 'wealth-interpret',
                   'wealth-recommend', 'wealth-purchase', 'orch-planner', 'orch', 'decompose']
    if args.llm_proxy:
        # 每个角色走独立前缀，代理据此把请求体归属到角色；不改写请求内容。
        argv.extend('--models.' + role + '.base-url=' + args.llm_proxy + '/' + role for role in MODEL_ROLES)
    inputs = [p for name in ['scripts/wealth', 'skills', 'src/main/resources']
              for p in (sandbox / name).rglob('*') if p.is_file() and '.db' not in p.name and '__pycache__' not in p.parts]
    inputs.extend([market_script, market_alias])
    source = {'runtime_model_overrides': overrides, 'jar': str(jar), 'jar_sha256': hashlib.sha256(jar.read_bytes()).hexdigest(),
              'application_yml_sha256': hashlib.sha256((ROOT / 'demo/mobile-bank-spring-ai/src/main/resources/application.yml').read_bytes()).hexdigest(),
              'credential_source': 'ignored config/application-local.yml; values omitted', 'argv': argv,
              'inputs': [{'path': str(p.relative_to(sandbox)), 'sha256': hashlib.sha256(p.read_bytes()).hexdigest()} for p in inputs],
              'layer': 'real isolated Graph/model and local seeded scripts; ' + ('owned Collector/session upstream' if args.obs_backend and args.otlp_endpoint else 'no telemetry acceptance'),
              'system_dns_override': args.system_dns,
              'llm_proxy_capture': args.llm_proxy,
              'otlp_logs_enabled': bool(args.enable_otlp_logs),
              'javaagent_sha256': hashlib.sha256(agent.read_bytes()).hexdigest() if args.otlp_endpoint else None}
    (folder / 'source.json').write_text(json.dumps(source, ensure_ascii=False, indent=2), encoding='utf-8')
    env = {**os.environ, 'PYTHONUTF8': '1',
           'PYTHONPATH': str(ROOT / 'test/i18n/fixtures/purchase_stdout_observer'),
           'I18N_PYTHON_PROBE_DIR': str(folder / 'native-script-stdout')}
    if args.enable_otlp_logs:
        # logback-spring.xml 的 OTLP appender 只在 otel profile 下挂到 root。
        env['SPRING_PROFILES_ACTIVE'] = 'otel'
    started = time.monotonic()
    process = subprocess.Popen(argv, cwd=sandbox, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                               text=True, encoding='utf-8', errors='replace', creationflags=subprocess.CREATE_NO_WINDOW)
    (folder / 'owned-process.json').write_text(json.dumps({'pid': process.pid, 'sandbox': str(sandbox)}), encoding='utf-8')
    ports = []
    def read_log():
        with (folder / 'bank-redacted.log').open('w', encoding='utf-8') as log:
            for line in process.stdout:
                log.write(scrub(line)); log.flush()
                match = re.search(r'Tomcat started on port (\d+)', line)
                if match: ports.append(int(match.group(1)))
    reader = threading.Thread(target=read_log, daemon=True); reader.start()
    try:
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        while time.monotonic() - started < 180:
            if process.poll() is not None: raise RuntimeError('Bank exited during startup; inspect redacted log')
            if ports:
                try:
                    with opener.open('http://127.0.0.1:%d/actuator/health' % ports[-1], timeout=2) as response:
                        if json.load(response).get('status') == 'UP': break
                except Exception: pass
            time.sleep(.5)
        else: raise RuntimeError('Bank startup timed out')
        ready = {'pid': process.pid, 'port': ports[-1], 'health': 'UP', 'startup_seconds': round(time.monotonic()-started, 3)}
        (folder / 'ready.json').write_text(json.dumps(ready), encoding='utf-8')
        print('BANK_READY ' + json.dumps(ready), flush=True)
        while not (folder / 'STOP').exists() and process.poll() is None and time.monotonic()-started < args.max_runtime_seconds:
            time.sleep(.5)
    finally:
        if process.poll() is None:
            process.terminate()
            try: process.wait(timeout=20)
            except subprocess.TimeoutExpired: process.kill(); process.wait(timeout=10)
        reader.join(timeout=5); telemetry.shutdown(); telemetry.server_close()
        (folder / 'exit.json').write_text(json.dumps({'pid': process.pid, 'native_exit': process.returncode,
                'owned_process_stopped': process.poll() is not None, 'elapsed_seconds': round(time.monotonic()-started,3)}), encoding='utf-8')

if __name__ == '__main__':
    try: main()
    except Exception as error:
        # Never echo configuration-parser input lines or arbitrary provider exceptions containing credentials.
        print('ISOLATED_START_FAILED ' + type(error).__name__, file=sys.stderr)
        raise SystemExit(1)
