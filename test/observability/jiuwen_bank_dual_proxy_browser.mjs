// FE-02/03/09 routing evidence through the original mobile UI. No fulfilled business responses.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { createWriteStream, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { chromium } from '@playwright/test';

const out = resolve(process.argv[2]);
mkdirSync(out, { recursive: true });
const manifestBytes = readFileSync(resolve('demo/mobile-bank-jiuwen-java/scenarios/bank-e2e.json'));
const manifestSha256 = createHash('sha256').update(manifestBytes).digest('hex');
const scenario = JSON.parse(manifestBytes).scenarios.find(row => row.id === 'balance-read');
const connections = [{ id: 'spring', backend: 8080 }, { id: 'jiuwen', backend: 18502 }];
const result = { manifestSha256, sameMobileUiDirectory: resolve('../mobile-ai-bank-ui'), connections: [], pass: false };
const browser = await chromium.launch({ headless: true });
try {
  for (const connection of connections) {
    const stream = createWriteStream(resolve(out, connection.id + '-vite.log'));
    const child = spawn(process.execPath, [resolve('../mobile-ai-bank-ui/node_modules/vite/bin/vite.js'),
      '--host', '127.0.0.1', '--port', '5174', '--strictPort', '--mode', 'balance'], {
      cwd: resolve('../mobile-ai-bank-ui'), windowsHide: true,
      env: { ...process.env, VITE_BACKEND_HOST: '127.0.0.1', VITE_BACKEND_PORT: String(connection.backend) },
    });
    child.stdout.pipe(stream); child.stderr.pipe(stream);
    const context = await browser.newContext({ viewport: { width: 1280, height: 900 } });
    try {
      let ready = false;
      for (let n = 0; n < 100; n++) {
        assert.equal(child.exitCode, null, 'Owned Vite must remain alive');
        try { if ((await fetch('http://127.0.0.1:5174/', { signal: AbortSignal.timeout(1000) })).ok) { ready = true; break; } } catch { }
        await delay(200);
      }
      assert.ok(ready);
      const page = await context.newPage();
      const publicResponses = [];
      page.on('response', response => {
        if (response.url().includes('/obs-api/') && response.request().method() === 'POST') {
          publicResponses.push({ pathname: new URL(response.url()).pathname, status: response.status() });
        }
      });
      await page.goto('http://127.0.0.1:5174/', { waitUntil: 'domcontentloaded' });
      const pending = page.waitForResponse(response => response.url().includes('/api/bank/chat?')
        && response.request().method() === 'POST', { timeout: 180000 });
      await page.locator('textarea').fill(scenario.steps[0].message);
      await page.locator('textarea').press('Enter');
      const response = await pending;
      assert.equal(response.status(), 200);
      const body = await response.text();
      writeFileSync(resolve(out, connection.id + '-business.sse'), body);
      const events = body.split(/\r?\n/).filter(line => line.startsWith('data:') && !line.includes('[DONE]'))
        .map(line => JSON.parse(line.slice(5).trim()));
      const terminal = events.filter(event => ['COMPLETE', 'ERROR', 'INTERRUPTED', 'DISAMBIGUATION'].includes(event.type));
      assert.equal(terminal.length, 1);
      for (let n = 0; n < 50 && publicResponses.length === 0; n++) await delay(100);
      assert.ok(publicResponses.length > 0, 'Actual public-event proxy requests must be observed');
      assert.ok(publicResponses.every(row => row.status === 202), 'Public events must reach the platform intake');
      const sid = new URL(response.url()).searchParams.get('sessionId');
      await page.screenshot({ path: resolve(out, connection.id + '-routing.png'), fullPage: true });
      result.connections.push({ id: connection.id, backendPort: connection.backend, sessionId: sid,
        businessPath: new URL(response.url()).pathname, businessHttpStatus: response.status(),
        terminalType: terminal[0].type, outcome: terminal[0].outcome ?? null,
        manifestSha256, publicResponses, businessResponseMocked: false,
        bankBusinessPassClaimed: false, screenshot: connection.id + '-routing.png' });
    } finally {
      await context.close();
      if (child.exitCode === null) { child.kill(); await Promise.race([new Promise(done => child.once('exit', done)), delay(3000)]); }
      stream.end();
    }
  }
  result.pass = true;
} finally {
  await browser.close();
  writeFileSync(resolve(out, 'result.json'), JSON.stringify(result, null, 2));
}
assert.ok(result.pass);
console.log('Original mobile UI two-target routing/public-event proxy checks passed; individual business outcomes are recorded separately.');
