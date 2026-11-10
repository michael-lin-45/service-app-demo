// EVT-07/08 ordinary-entry fixture: gateway and mobile UI with a synthetic upstream.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { createServer } from 'node:http';
import { spawn } from 'node:child_process';
import { createWriteStream, mkdirSync, writeFileSync } from 'node:fs';
import { resolve, join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { chromium, expect } from '@playwright/test';

const out=resolve(process.argv[2]);mkdirSync(out,{recursive:true});
const ui=resolve(process.env.JIUWEN_MOBILE_UI || 'D:/GitHub/mobile-ai-bank-ui');
const children=[],logs=[];let browser;
const providerMarker = 'TEST_ONLY_PROVIDER_RAW_BROWSER_1111';
const visibleAnswer = '相同正文：下面是推理和规划文本，但这句话本身不是思考信号。';
const sha256 = (text) => createHash('sha256').update(text, 'utf8').digest('hex');
const result = {
  caseIds: ['EVT-07', 'EVT-08'],
  fixture: true,
  nativeModel: false,
  publicEventsMocked: true,
  mockedPublicRequests: 0,
  publicRawMarkerHits: 0,
  foreignRequests: [],
  pass: false,
  legs: [],
};
let calls=0;
const upstream=createServer(async (req,res)=>{
  if(req.method!=='POST'){res.writeHead(200);res.end('fixture ready');return;}
  let raw='';for await(const chunk of req)raw+=chunk;
  const withSyntheticRaw = raw.includes('with-synthetic-provider-raw');
  calls++;
  res.writeHead(200,{'Content-Type':'text/event-stream'});
  if (withSyntheticRaw) {
    res.write('data: ' + JSON.stringify({ type: 'llm_reasoning', payload: { content: providerMarker } }) + '\n\n');
  }
  // The same answer mentions reasoning, proving answer text alone does not create THINK.
  res.write('data: '+JSON.stringify({type:'llm_output',payload:{content:visibleAnswer}})+'\n\n');
  res.end('data: [DONE]\n\n');
});
function start(name,exe,args,cwd,env={}){
  const log=createWriteStream(join(out,name+'.log'));logs.push(log);
  const child=spawn(exe,args,{cwd,windowsHide:true,env:{...process.env,...env},stdio:['ignore','pipe','pipe']});
  child.stdout.pipe(log);child.stderr.pipe(log);children.push(child);return child;
}
async function ready(url,child){
  const until=Date.now()+45000;
  while(Date.now()<until){assert.equal(child.exitCode,null,'Owned process exited');try{if((await fetch(url,{signal:AbortSignal.timeout(800)})).ok)return;}catch{}await delay(200);}
  throw Error('Owned service not ready');
}
async function ephemeralPort() {
  const listener = createServer();
  await new Promise((done, reject) => {
    listener.once('error', reject);
    listener.listen(0, '127.0.0.1', done);
  });
  const port = listener.address().port;
  await new Promise(done => listener.close(done));
  return port;
}

try{
  await new Promise((done,reject)=>{upstream.once('error',reject);upstream.listen(0,'127.0.0.1',done);});
  const gatewayPort = await ephemeralPort();
  const uiPort = await ephemeralPort();
  assert.notEqual(uiPort, gatewayPort, 'Fixture listeners must use distinct ports');
  const gatewayOrigin = 'http://127.0.0.1:' + gatewayPort;
  const uiOrigin = 'http://127.0.0.1:' + uiPort;
  result.ports = { gateway: gatewayPort, ui: uiPort, upstream: upstream.address().port };
  const gateway=start('gateway','C:/Python312/python.exe',['-X','utf8','demo/mobile-bank-jiuwen-java/adapter/chat-gateway/gateway.py',
    '--upstream','http://127.0.0.1:'+upstream.address().port+'/query','--port',String(gatewayPort)],process.cwd());
  await ready(gatewayOrigin + '/api/bank/runtime-info',gateway);
  const vite=start('mobile-ui',process.execPath,[join(ui,'node_modules/vite/bin/vite.js'),'--host','127.0.0.1','--port',String(uiPort),'--strictPort','--mode','balance'],ui,
    {VITE_BACKEND_HOST:'127.0.0.1',VITE_BACKEND_PORT:String(gatewayPort),VITE_OBS_BASE:'/obs-api'});
  await ready(uiOrigin + '/',vite);
  browser=await chromium.launch({headless:true});
  for (const withSyntheticRaw of [false, true]) {
    const context=await browser.newContext({viewport:{width:1280,height:900}});
    try{
      await context.route('**/*',route=>{
        const url=new URL(route.request().url());
        if(url.origin!==uiOrigin){
          result.foreignRequests.push({origin:url.origin,path:url.pathname});return route.abort();
        }
        if(url.pathname.startsWith('/obs-api/')){
          result.mockedPublicRequests++;
          if (url.href.includes(providerMarker) || route.request().postData()?.includes(providerMarker)) {
            result.publicRawMarkerHits++;
          }
          return route.fulfill({status:202,contentType:'application/json',body:'{"code":0,"data":null}'});
        }
        return route.continue();
      });
      const page=await context.newPage();await page.goto(uiOrigin + '/',{waitUntil:'domcontentloaded'});
      const responsePromise=page.waitForResponse(r=>r.url().includes('/api/bank/chat?')&&r.request().method()==='POST');
      await page.locator('textarea').fill(withSyntheticRaw ? 'with-synthetic-provider-raw' : 'plain-fixture');
      await page.locator('textarea').press('Enter');
      const response=await responsePromise;assert.equal(response.status(),200);const raw=await response.text();
      assert.ok(!raw.includes(providerMarker), 'The ordinary SSE must not contain the synthetic raw marker');
      assert.ok(raw.trimEnd().endsWith('data: [DONE]'), 'Both legs must finish the SSE stream');
      const events=raw.split(/\r?\n/).filter(s=>s.startsWith('data:')&&!s.includes('[DONE]')).map(s=>JSON.parse(s.slice(5)));
      assert.deepEqual(events.filter(e=>['COMPLETE','ERROR'].includes(e.type)).map(e=>e.type),['COMPLETE']);
      const thinkEvents = events.filter(event => event.type === 'THINK').length;
      assert.equal(thinkEvents, 0);
      await expect(page.getByText(visibleAnswer, { exact: true })).toBeVisible();
      await expect(page.getByText(providerMarker, { exact: false })).toHaveCount(0);
      const thinking=page.getByRole('button').filter({hasText:/已深度思考|正在思考|深度思考/});
      await expect(thinking).toHaveCount(0);
      const debugKey = 'mb_debug_logs';
      await page.waitForFunction(key => {
        const turns = JSON.parse(localStorage.getItem(key) || '[]');
        return turns.some(turn => turn.events?.some(item => item.event?.type === 'COMPLETE'));
      }, debugKey);
      const debugStorage = await page.evaluate(({ key, marker }) => {
        const debug = localStorage.getItem(key) || '[]';
        const turns = JSON.parse(debug);
        const rawMarkerHits = Object.keys(localStorage)
          .filter(name => name.includes(marker) || localStorage.getItem(name)?.includes(marker)).length;
        return {
          key,
          turnCount: turns.length,
          thinkEvents: turns.flatMap(turn => turn.events || []).filter(item => item.event?.type === 'THINK').length,
          rawMarkerHits,
        };
      }, { key: debugKey, marker: providerMarker });
      assert.ok(debugStorage.turnCount > 0, 'The UI must actually persist the debug turn');
      assert.equal(debugStorage.thinkEvents, 0);
      assert.equal(debugStorage.rawMarkerHits, 0);
      const session = new URL(response.url()).searchParams.get('sessionId');
      const turn = response.request().postDataJSON().turnId ?? null;
      assert.ok(session, 'The actual bank request must carry a session');
      result.legs.push({
        withSyntheticRaw,
        session,
        turn,
        attempt: events.find(event => event.attempt_id)?.attempt_id ?? null,
        trace: events.find(event => event.trace_id)?.trace_id ?? null,
        thinkEvents,
        visibleThinkingBlocks: await thinking.count(),
        rawMarkerHits: 0,
        debugStorage,
        answerVisible: true,
        terminal: 'COMPLETE',
        done: true,
        responseSha256: sha256(raw),
        responseBytes: Buffer.byteLength(raw, 'utf8'),
      });
    }finally{await context.close();}
  }
  assert.equal(calls, 2);
  assert.equal(result.legs[0].responseSha256, result.legs[1].responseSha256);
  assert.ok(result.mockedPublicRequests > 0);
  assert.equal(result.publicRawMarkerHits, 0);
  assert.equal(result.foreignRequests.length, 0);
  result.pass = true;
}finally{
  if(browser)await browser.close();
  for(const child of children.reverse())if(child.exitCode===null){child.kill();await Promise.race([new Promise(done=>child.once('exit',done)),delay(3000)]);}
  upstream.closeAllConnections();await new Promise(done=>upstream.close(done));
  for(const log of logs)log.end();
  writeFileSync(join(out,'result.json'),JSON.stringify(result,null,2));
}
assert.ok(result.pass);console.log('EVT-07/08 ordinary mobile fixture passed both synthetic upstream legs');
