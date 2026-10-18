// EVT-02 controlled upstream fixture -> REAL gateway HTTP -> REAL mobile UI.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createWriteStream, mkdirSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { chromium } from '@playwright/test';

const out = resolve(process.argv[2] || 'tmp/test/jiuwen-empty-reply');
mkdirSync(out, { recursive: true });
const children = [], logs = [], results = [];
let browser;
function start(executable, args, cwd, env, name) {
  const child = spawn(executable, args, { cwd, env: { ...process.env, ...env }, windowsHide: true });
  const log = createWriteStream(resolve(out, `${name}.log`));
  child.stdout.pipe(log); child.stderr.pipe(log); children.push(child); logs.push(log);
  child.on('error', (error) => log.write(String(error)));
  return child;
}
try {
  const fixture = start(process.env.FE04_PYTHON || 'C:/Python312/python.exe',
    [resolve('test/observability/jiuwen_empty_reply_fixture_server.py')], process.cwd(), {}, 'fixture');
  const info = await new Promise((resolveInfo, reject) => {
    let pending = '';
    const timer = setTimeout(() => reject(new Error('Fixture readiness timed out')), 10000);
    fixture.once('error', reject); fixture.once('exit', () => reject(new Error('Fixture exited before readiness')));
    fixture.stdout.on('data', (chunk) => {
      pending += chunk.toString();
      if (pending.includes('\n')) { clearTimeout(timer); resolveInfo(JSON.parse(pending.split('\n')[0])); }
    });
  });
  assert.equal(info.fixtureOnly, true);
  start(process.execPath, [resolve('../mobile-ai-bank-ui/node_modules/vite/bin/vite.js'),
    '--host', '127.0.0.1', '--port', '5174', '--strictPort', '--mode', 'balance'],
  resolve('../mobile-ai-bank-ui'), { VITE_BACKEND_PORT: String(info.gatewayPort) }, 'mobile-ui');
  const base = 'http://127.0.0.1:5174'; let ready = false;
  for (let attempt = 0; attempt < 100; attempt++) {
    if (children.some((child) => child.exitCode !== null)) throw new Error('Owned process exited early');
    try { if ((await fetch(`${base}/api/bank/runtime-info`, { signal: AbortSignal.timeout(1000) })).ok) { ready = true; break; } } catch { }
    await delay(200);
  }
  assert.ok(ready, 'Owned UI/gateway proxy must become ready');
  browser = await chromium.launch({ headless: true });
  for (const message of ['EVT02_BODY_CONTROL', 'EVT02_EMPTY']) {
    const context = await browser.newContext({ viewport: { width: 1280, height: 900 } });
    // No synthetic public events reach the shared observability database.
    await context.route('**/obs-api/**', (route) => route.abort());
    try {
      const page = await context.newPage(); await page.goto(base, { waitUntil: 'domcontentloaded' });
      await page.getByRole('status', { name: '业务系统归属', exact: true }).waitFor();
      const responsePromise = page.waitForResponse((response) => response.url().includes('/api/bank/chat?') && response.request().method() === 'POST');
      await page.locator('textarea').fill(message); await page.locator('textarea').press('Enter');
      const response = await responsePromise; assert.equal(response.status(), 200);
      const raw = await response.text();
      const events = raw.split(/\r?\n/).filter((line) => line.startsWith('data: ') && !line.includes('[DONE]'))
        .map((line) => JSON.parse(line.slice(6)));
      if (message === 'EVT02_EMPTY') {
        assert.deepEqual(events.map((event) => event.type), ['ERROR']);
        assert.equal(events[0].outcomeReason, 'UNABLE_TO_ANSWER');
        assert.equal(events[0].outcome, 'error'); assert.equal(events[0].terminal, true);
        await page.getByText(events[0].errorMessage, { exact: true }).waitFor();
        assert.equal(await page.getByText('EVT02-BODY-CONTROL', { exact: true }).count(), 0);
      } else {
        assert.ok(events.some((event) => event.type === 'CHUNK'));
        assert.ok(events.some((event) => event.type === 'COMPLETE'));
        assert.equal(events.filter((event) => event.type === 'ERROR').length, 0);
        await page.getByText('EVT02-BODY-CONTROL', { exact: true }).waitFor();
      }
      await page.screenshot({ path: resolve(out, `${message}.png`), fullPage: true });
      writeFileSync(resolve(out, `${message}-frames.json`), JSON.stringify(events, null, 2));
      results.push({ scenario: message, pass: true, eventTypes: events.map((event) => event.type) });
    } finally { await context.close(); }
  }
} finally {
  if (browser) await browser.close();
  for (const child of children) if (child.exitCode === null) { child.kill(); await Promise.race([new Promise((done) => child.once('exit', done)), delay(3000)]); }
  for (const log of logs) log.end();
  writeFileSync(resolve(out, 'result.json'), JSON.stringify({ case: 'EVT-02', fixtureOnly: true,
    originalMobileUi: true, realGatewayHttp: true, modelCalled: false, sharedTelemetryWritesSuppressed: true, results }, null, 2));
}
assert.equal(results.length, 2, 'Both real-page positive and zero-chunk legs must finish');
console.log('EVT-02 controlled fixture + real gateway + original mobile UI: 2/2 PASS (not a native model run).');
