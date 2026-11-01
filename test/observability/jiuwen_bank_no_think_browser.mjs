// EVT-07 fixture only: real gateway + original mobile UI; no native model/receipt claims.
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { spawn } from 'node:child_process';
import { createWriteStream, mkdirSync, writeFileSync } from 'node:fs';
import { resolve, join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { chromium, expect } from '@playwright/test';

const out=resolve(process.argv[2]);mkdirSync(out,{recursive:true});
const ui=resolve(process.env.JIUWEN_MOBILE_UI || 'D:/GitHub/mobile-ai-bank-ui');
const children=[],logs=[];let browser;
const result={caseId:'EVT-07',fixture:true,nativeModel:false,publicEventsMocked:true,mockedPublicRequests:0,foreignRequests:[],pass:false,legs:[]};
let calls=0;
const upstream=createServer(async (req,res)=>{
  if(req.method!=='POST'){res.writeHead(200);res.end('fixture ready');return;}
  let raw='';for await(const chunk of req)raw+=chunk;
  const hooked=raw.includes('with-hooks');calls++;
  res.writeHead(200,{'Content-Type':'text/event-stream'});
  if(hooked)res.write('data: '+JSON.stringify({type:'llm_reasoning',payload:{content:'HOOK_ONLY_CANARY'}})+'\n\n');
  // The same answer mentions reasoning, proving answer text alone does not create THINK.
  res.write('data: '+JSON.stringify({type:'llm_output',payload:{content:'相同正文：下面是推理和规划文本，但这句话本身不是思考信号。'}})+'\n\n');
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
try{
  await new Promise((done,reject)=>{upstream.once('error',reject);upstream.listen(0,'127.0.0.1',done);});
  const gateway=start('gateway','C:/Python312/python.exe',['-X','utf8','demo/mobile-bank-jiuwen-java/adapter/chat-gateway/gateway.py',
    '--upstream','http://127.0.0.1:'+upstream.address().port+'/query','--port','19612'],process.cwd());
  await ready('http://127.0.0.1:19612/api/bank/runtime-info',gateway);
  const vite=start('mobile-ui',process.execPath,[join(ui,'node_modules/vite/bin/vite.js'),'--host','127.0.0.1','--port','18476','--strictPort','--mode','balance'],ui,
    {VITE_BACKEND_HOST:'127.0.0.1',VITE_BACKEND_PORT:'19612',VITE_OBS_BASE:'/obs-api'});
  await ready('http://127.0.0.1:18476/',vite);
  browser=await chromium.launch({headless:true});
  for(const hooked of [false,true]){
    const context=await browser.newContext({viewport:{width:1280,height:900}});
    try{
      await context.route('**/*',route=>{
        const url=new URL(route.request().url());
        if(url.origin!=='http://127.0.0.1:18476'){
          result.foreignRequests.push({origin:url.origin,path:url.pathname});return route.abort();
        }
        if(url.pathname.startsWith('/obs-api/')){
          result.mockedPublicRequests++;return route.fulfill({status:202,contentType:'application/json',body:'{"code":0,"data":null}'});
        }
        return route.continue();
      });
      const page=await context.newPage();await page.goto('http://127.0.0.1:18476/',{waitUntil:'domcontentloaded'});
      const responsePromise=page.waitForResponse(r=>r.url().includes('/api/bank/chat?')&&r.request().method()==='POST');
      await page.locator('textarea').fill(hooked?'with-hooks':'without-hooks');await page.locator('textarea').press('Enter');
      const response=await responsePromise;assert.equal(response.status(),200);const raw=await response.text();
      writeFileSync(join(out,hooked?'positive.sse':'no-hooks.sse'),raw);
      const events=raw.split(/\r?\n/).filter(s=>s.startsWith('data:')&&!s.includes('[DONE]')).map(s=>JSON.parse(s.slice(5)));
      assert.deepEqual(events.filter(e=>['COMPLETE','ERROR'].includes(e.type)).map(e=>e.type),['COMPLETE']);
      assert.equal(events.filter(e=>e.type==='THINK').length,hooked?1:0);
      await expect(page.getByText('相同正文：下面是推理和规划文本，但这句话本身不是思考信号。',{exact:true})).toBeVisible();
      const thinking=page.getByRole('button').filter({hasText:/已深度思考|正在思考|深度思考/});
      if(hooked)await expect(thinking).toHaveCount(1);else await expect(thinking).toHaveCount(0);
      await page.screenshot({path:join(out,hooked?'positive.png':'no-hooks.png'),fullPage:true});
      result.legs.push({hooked,thinkEvents:hooked?1:0,visibleThinkingBlocks:await thinking.count(),answerVisible:true});
    }finally{await context.close();}
  }
  assert.equal(calls,2);assert.ok(result.mockedPublicRequests>0);assert.equal(result.foreignRequests.length,0);result.pass=true;
}finally{
  if(browser)await browser.close();
  for(const child of children.reverse())if(child.exitCode===null){child.kill();await Promise.race([new Promise(done=>child.once('exit',done)),delay(3000)]);}
  upstream.closeAllConnections();await new Promise(done=>upstream.close(done));
  for(const log of logs)log.end();
  writeFileSync(join(out,'result.json'),JSON.stringify(result,null,2));
}
assert.ok(result.pass);console.log('EVT-07 no-hook and positive-control original UI fixture legs PASS');
