"""Launch a private, seeded bank runtime from an explicit jar and current YAML.
No default ports/shared databases; credential values never emitted.
This harness does not drive or decide confirmation, auth or order submission.
Read ready.json, call the real API, then create OUT/STOP to stop only its child.
Requires Python PyYAML, Java and the ignored config/application-local.yml.
"""
import contextlib, hashlib, importlib.util, io, json, os, re, shutil, socket, subprocess, sys, threading, time, urllib.request
from pathlib import Path
import yaml

import argparse
parser=argparse.ArgumentParser(description='Owned isolated real-bank runtime; no telemetry acceptance. Stop via OUT/STOP.')
parser.add_argument('--jar',type=Path,required=True)
parser.add_argument('--run-id',required=True)
parser.add_argument('--system-dns',action='store_true')
args=parser.parse_args()
if not re.fullmatch(r'[A-Za-z0-9_-]+',args.run_id): parser.error('run-id must contain only letters, digits, underscore or hyphen')
ROOT=Path(__file__).resolve().parents[2]
OUT=ROOT/'tmp/test/i18n'/args.run_id
OUT.mkdir(parents=True,exist_ok=False)
SANDBOX=OUT/'sandbox'
assert SANDBOX.resolve().is_relative_to((ROOT/'tmp/test').resolve())
for sub in ['scripts/wealth','skills','src/main/resources']:
 source=(ROOT if sub.startswith('scripts/') else ROOT/'demo/mobile-bank-spring-ai')/sub; target=SANDBOX/sub
 if target.exists(): raise RuntimeError('Refusing to reuse an existing native test sandbox')
 shutil.copytree(source,target,ignore=shutil.ignore_patterns('*.db','*.db-*','__pycache__','*.pyc'))
spec=importlib.util.spec_from_file_location('native_init',SANDBOX/'scripts/wealth/db/init_db.py')
module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
with contextlib.redirect_stdout(io.StringIO()): module.init_db(SANDBOX/'scripts/wealth/db/customer_risk.db')
risk=subprocess.run([sys.executable,'-X','utf8',str(SANDBOX/'scripts/wealth/FUND_PURCHASE/fund_purchase.py'),'--action','calculate_risk_score','--customer-id','沈砚','--age-range','30-45','--income-stability','稳定','--investment-exp','3年以上','--loss-tolerance','10%-20%'],capture_output=True,text=True,encoding='utf-8',env={**os.environ,'PYTHONUTF8':'1'})
assert risk.returncode==0 and json.loads(risk.stdout)['success'] is True
(OUT/'risk-precondition.json').write_text(risk.stdout,encoding='utf-8')
jar=args.jar.resolve(strict=True)
local=ROOT/'config/application-local.yml'
config=yaml.safe_load(local.read_text(encoding='utf-8'))
secrets=[]
def values(v):
 if isinstance(v,dict):
  for k,x in v.items():
   if 'key' in k.lower() and isinstance(x,str) and len(x)>6: secrets.append(x)
   else: values(x)
values(config)
def scrub(s):
 for secret in secrets: s=s.replace(secret,'[REDACTED]')
 return re.sub(r'(?i)(bearer\s+)[^\s]+',r'\1[REDACTED]',s)
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
class RejectTelemetry(BaseHTTPRequestHandler):
 def do_POST(self):
  self.send_response(503);self.end_headers()
 def log_message(self,*args): pass
reject_server=ThreadingHTTPServer(('127.0.0.1',0),RejectTelemetry)
threading.Thread(target=reject_server.serve_forever,daemon=True).start()
memory=OUT/'memory.db'
argv=[shutil.which('java'),'-Dfile.encoding=UTF-8','-Dapp.project-root='+str(SANDBOX),'-jar',str(jar),
 '--models.http.system-dns='+str(args.system_dns).lower(),'--server.address=127.0.0.1','--server.port=0',
 '--spring.config.import=optional:file:'+local.as_posix(),
 '--spring.config.additional-location=file:'+(ROOT/'demo/mobile-bank-spring-ai/src/main/resources/application.yml').as_posix(),
 '--memory.sqlite.url=jdbc:sqlite:'+memory.as_posix(),
 '--observability.session.enabled=true','--observability.session.poll-interval-ms=3600000','--observability.session.backend-url=http://127.0.0.1:'+str(reject_server.server_port),'--observability.payload.enabled=false',
 '--management.otlp.metrics.export.enabled=false',
 '--logging.level.root=INFO','--logging.level.com.mobileagent=INFO',
 '--logging.level.org.springframework.web.client=OFF','--logging.level.org.springframework.web.reactive.function.client=OFF']
(OUT/'source.json').write_text(json.dumps({'jar':str(jar),'jar_sha256':hashlib.sha256(jar.read_bytes()).hexdigest(),
 'application_yml_sha256':hashlib.sha256((ROOT/'demo/mobile-bank-spring-ai/src/main/resources/application.yml').read_bytes()).hexdigest(),
 'skill_sha256':{p.relative_to(ROOT).as_posix():hashlib.sha256(p.read_bytes()).hexdigest() for p in (ROOT/'demo/mobile-bank-spring-ai/skills').rglob('SKILL.md')},
 'credential_source':'ignored config/application-local.yml; values omitted','argv':argv,
 'layer':'real bank Graph/model test; telemetry export is outside this isolated run'},ensure_ascii=False,indent=2),encoding='utf-8')
probe_dir=ROOT/'test/i18n/python-observer'
probe_env={**os.environ, 'PYTHONPATH':str(probe_dir), 'I18N_PYTHON_PROBE_DIR':str(OUT/'native-script-stdout')}
proc=subprocess.Popen(argv,env=probe_env,cwd=SANDBOX,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,encoding='utf-8',errors='replace',creationflags=subprocess.CREATE_NO_WINDOW)
(OUT/'owned-process.json').write_text(json.dumps({'pid':proc.pid,'sandbox':str(SANDBOX),'java':argv[0]}),encoding='utf-8')
port=None
def read():
 global port
 with (OUT/'bank-redacted.log').open('w',encoding='utf-8') as log:
  for line in proc.stdout:
   safe=scrub(line);log.write(safe);log.flush()
   match=re.search(r'Tomcat started on port (\d+)',line)
   if match: port=int(match.group(1))
threading.Thread(target=read,daemon=True).start()
try:
 tick=time.monotonic()
 while time.monotonic()-tick<180:
  if proc.poll() is not None: raise RuntimeError('Bank exited during startup; inspect redacted log')
  if port:
   try:
    opener=urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open('http://127.0.0.1:%d/actuator/health'%port,timeout=2) as response:
     healthy=json.load(response).get('status')=='UP'
    if healthy: break
   except Exception: pass
  time.sleep(.5)
 else: raise RuntimeError('Bank readiness timed out')
 (OUT/'ready.json').write_text(json.dumps({'pid':proc.pid,'port':port,'health':'UP','started_seconds':round(time.monotonic()-tick,3)}),encoding='utf-8')
 print('BANK_READY port=%d pid=%d'%(port,proc.pid),flush=True)
 while not (OUT/'STOP').exists() and proc.poll() is None: time.sleep(1)
finally:
 if proc.poll() is None:
  proc.terminate()
  try: proc.wait(timeout=20)
  except subprocess.TimeoutExpired: proc.kill();proc.wait(timeout=10)
 reject_server.shutdown()
 (OUT/'exit.json').write_text(json.dumps({'pid':proc.pid,'native_exit':proc.returncode,'owned_process_stopped':True}),encoding='utf-8')
