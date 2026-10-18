// Real built Java bank leaf + real gateway + original mobile UI. No fulfilled business response.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createWriteStream, mkdirSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { chromium } from '@playwright/test';

const out=resolve(process.argv[2] || 'tmp/test/jiuwen-compatible-bank-browser');
mkdirSync(out,{recursive:true});
const children=[], streams=[]; let browser; let result={pass:false};
const expectedFailure = process.argv[3] === 'error';
const expectedAmbiguity = process.argv[3] === 'disambiguation';
const nativePort = Number(process.env.JIUWEN_BANK_NATIVE_PORT || 18601);
const modelMode = process.env.JIUWEN_BANK_MODEL_MODE || 'B';
assert.ok(['A','B'].includes(modelMode));
assert.ok(Number.isInteger(nativePort) && nativePort > 0 && nativePort < 65536);
function start(name,command,args,cwd,env={}) {
 const child=spawn(command,args,{cwd,env:{...process.env,...env},windowsHide:true});
 const stream=createWriteStream(resolve(out,name+'.log')); child.stdout.pipe(stream);child.stderr.pipe(stream);
 child.on('error',error=>stream.write(error.name)); children.push(child);streams.push(stream);
}
try {
 start('gateway','C:/Python312/python.exe',[resolve('demo/mobile-bank-jiuwen-java/adapter/chat-gateway/gateway.py'),
   '--upstream',`http://127.0.0.1:${nativePort}/query`,'--port','18302','--system-key','mobile-bank-jiuwen-java'],process.cwd());
 start('mobile-ui',process.execPath,[resolve('../mobile-ai-bank-ui/node_modules/vite/bin/vite.js'),
   '--host','127.0.0.1','--port','5174','--strictPort','--mode','balance'],resolve('../mobile-ai-bank-ui'),{VITE_BACKEND_PORT:'18302'});
 const base='http://127.0.0.1:5174';let ready=false;
 for(let n=0;n<120;n++) {
  if(children.some(child=>child.exitCode!==null))throw new Error('Owned UI/gateway exited before ready');
  try { const response=await fetch(base+'/api/bank/runtime-info',{signal:AbortSignal.timeout(1000)});
    if(response.ok&&(await response.json()).system_key==='mobile-bank-jiuwen-java'){ready=true;break;}
  } catch { }
  await delay(250);
 }
 assert.ok(ready);
 browser=await chromium.launch({headless:true});
 const context=await browser.newContext({viewport:{width:1280,height:900}});
 // This round signs neither frontend public-event attribution nor funnel delivery.
 await context.route('**/obs-api/**',route=>route.abort());
 const page=await context.newPage();page.setDefaultTimeout(30000);
 await page.goto(base,{waitUntil:'domcontentloaded'});
 await page.getByRole('status',{name:'业务系统归属',exact:true}).filter({hasText:'mobile-bank-jiuwen-java'}).waitFor();
 const received=page.waitForResponse(response=>response.url().includes('/api/bank/chat?')&&response.request().method()==='POST',{timeout:180000});
 await page.locator('textarea').fill(expectedAmbiguity ? '我想换卡' : '查我的余额');await page.locator('textarea').press('Enter');
 const response=await received;assert.equal(response.status(),200);
 const sid=new URL(response.url()).searchParams.get('sessionId');assert.ok(sid);
 const raw=await response.text();writeFileSync(resolve(out,'native-ui.sse'),raw);
 const events=raw.split(/\r?\n/).filter(line=>line.startsWith('data:')&&!line.includes('[DONE]'))
  .map(line=>JSON.parse(line.slice(5).trim()));
 const terminals=events.filter(event=>['COMPLETE','ERROR','INTERRUPTED','DISAMBIGUATION'].includes(event.type));
 assert.deepEqual(terminals.map(event=>event.type),[expectedFailure?'ERROR':expectedAmbiguity?'DISAMBIGUATION':'COMPLETE']);
 if(expectedAmbiguity) {
  const ids=['a2a:debit-agent:replace_debit_card','a2a:credit-agent:replace_credit_card'];
  assert.deepEqual(terminals[0].candidateIntents,ids);
  const option=terminals[0].cards?.find(item=>item.kind==='option');
  assert.equal(option?.source,'server');assert.deepEqual(option.options.map(item=>item.value),ids);
  assert.ok(terminals[0].confirmationId);
  await page.getByText('您指的是哪一类？',{exact:true}).waitFor();
  await page.getByText('2 个可选',{exact:true}).waitFor();
  const bodyText=await page.locator('body').innerText();
  assert.equal(bodyText.split('Replace debit card').length-1,1,'Multiline debit source label must not repeat above its card');
  assert.equal(bodyText.split('Replace credit card').length-1,1,'Multiline credit source label must not repeat above its card');
 } else if(expectedFailure) {
  assert.equal(terminals[0].outcomeReason,'UPSTREAM_ERROR');assert.equal(terminals[0].cards,undefined);
  assert.ok(!raw.includes('Model stream failed after retries'));
  await page.getByText(terminals[0].errorMessage,{exact:true}).waitFor();
 } else {
  const card=terminals[0].cards?.find(item=>item.kind==='account');
  assert.equal(card?.source,'server');assert.equal(card?.account?.total,'12,800.50');
  await page.getByText('12,800.50',{exact:false}).first().waitFor();
 }
 await page.screenshot({path:resolve(out,expectedFailure?'native-bank-error.png':expectedAmbiguity?'native-bank-disambiguation.png':'native-bank-account.png'),fullPage:true});
 let continuation;
 if(expectedAmbiguity) {
  const next=page.waitForResponse(item=>item.url().includes('/api/bank/chat?')&&item.request().method()==='POST',{timeout:180000});
  await page.getByRole('button').filter({hasText:'debit-agent'}).first().click();
  const resumed=await next;assert.equal(resumed.status(),200);
  assert.equal(new URL(resumed.url()).searchParams.get('sessionId'),sid);
  assert.equal(resumed.request().postDataJSON().message,terminals[0].candidateIntents[0]);
  const rawNext=await resumed.text();writeFileSync(resolve(out,'native-choice.sse'),rawNext);
  const nextEvents=rawNext.split(/\r?\n/).filter(line=>line.startsWith('data:')&&!line.includes('[DONE]')).map(line=>JSON.parse(line.slice(5).trim()));
  const nextTerminal=nextEvents.filter(event=>['COMPLETE','ERROR','INTERRUPTED','DISAMBIGUATION'].includes(event.type));
  assert.deepEqual(nextTerminal.map(event=>event.type),['COMPLETE']);
  continuation={sameSession:true,submittedOriginalIntentId:true,terminalType:'COMPLETE'};
  await page.screenshot({path:resolve(out,'native-bank-choice-complete.png'),fullPage:true});
 }
 assert.equal(Object.hasOwn(response.request().postDataJSON(),'systemKey'),false);
 assert.equal(Object.hasOwn(response.request().postDataJSON(),'traceId'),false);
 result={pass:true,sessionId:sid,terminalTypes:terminals.map(event=>event.type),expectedFailure,
  ...(expectedFailure?{outcomeReason:'UPSTREAM_ERROR'}:expectedAmbiguity?{source:'server',candidateIntents:terminals[0].candidateIntents,confirmationId:terminals[0].confirmationId}:{source:'server',accountTotal:'12,800.50'}),
  ...(continuation?{continuation}:{}),nativeJavaPort:nativePort,originalMobileUi:true,businessResponseMocked:false,frontendPublicEventsDisabled:true,
  modelMode,modelInjected:modelMode==='A',realModelQualityEligible:modelMode==='B',
  realFinancialReceiptClaimed:false,fullBankAcceptanceClaimed:false};
} finally {
 if(browser)await browser.close();
 for(const child of children)if(child.exitCode===null){child.kill();await Promise.race([new Promise(done=>child.once('exit',done)),delay(3000)]);}
 for(const stream of streams)stream.end();
 writeFileSync(resolve(out,'result.json'),JSON.stringify(result,null,2));
}
assert.ok(result.pass);console.log(`Compatible native Java + original mobile UI ${expectedFailure?'structured-failure':expectedAmbiguity?'candidate-and-continuation':'account-success'} leg PASS; platform reconciliation still required.`);
