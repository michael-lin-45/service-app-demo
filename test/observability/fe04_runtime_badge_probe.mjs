/** FE-04 real mobile UI. No model call; page telemetry writes are disabled for this UI-only probe. */
import { chromium } from '@playwright/test';
import { createWriteStream, mkdirSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { setTimeout as delay } from 'node:timers/promises';

const isolated = process.env.FE04_ISOLATED === '1';
const base = process.env.BANK_UI_BASE_URL || (isolated ? 'http://127.0.0.1:5174' : 'http://127.0.0.1:5173');
const expected = process.env.BANK_EXPECTED_SYSTEM_KEY || 'mobile-bank-jiuwen-java';
const output = resolve(process.argv[2] || 'tmp/test/fe04-runtime-badge');
mkdirSync(output, { recursive: true });
const owned = [];
const logs = [];
let browser;
const results = [];
try {
  if (isolated) {
    const start = (name, executable, args, cwd, env) => {
      const child = spawn(executable, args, { cwd, env: { ...process.env, ...env }, windowsHide: true });
      const log = createWriteStream(resolve(output, name + '.log'));
      child.stdout.pipe(log); child.stderr.pipe(log);
      owned.push(child); logs.push(log);
      child.on('error', error => log.write(String(error)));
    };
    // Own only these new children; never stop or reconfigure an existing shared process.
    start('gateway', process.env.FE04_PYTHON || 'C:/Python312/python.exe', [
      resolve('demo/mobile-bank-jiuwen-java/adapter/chat-gateway/gateway.py'),
      '--port', '18302', '--system-key', expected,
      '--upstream', 'http://127.0.0.1:18201/query',
    ], process.cwd(), {});
    start('mobile-ui', process.execPath, [resolve('../mobile-ai-bank-ui/node_modules/vite/bin/vite.js'),
      '--host', '127.0.0.1', '--port', '5174', '--strictPort', '--mode', 'balance'],
    resolve('../mobile-ai-bank-ui'), { VITE_BACKEND_PORT: '18302' });
    const deadline = Date.now() + 30000;
    let ready = false;
    while (Date.now() < deadline) {
      if (owned.some(child => child.exitCode !== null)) throw new Error('owned service exited before ready');
      try {
        const response = await fetch(new URL('/api/bank/runtime-info', base), { signal: AbortSignal.timeout(1500) });
        if (response.ok && (await response.json()).system_key === expected) { ready = true; break; }
      } catch { /* bounded startup retry */ }
      await delay(200);
    }
    assert.ok(ready, 'owned UI proxy and gateway must be ready');
  }
  browser = await chromium.launch({ headless: true });
  const context = await browser.newContext({ viewport: { width: 1280, height: 900 } });
  // This probe validates metadata and rendering only, not business-event delivery.
  await context.route('**/obs-api/**', route => route.abort());
  const page = await context.newPage();
  await page.goto(base, { waitUntil: 'domcontentloaded' });
  const badge = page.getByRole('status', { name: '业务系统归属', exact: true });
  await badge.filter({ hasText: expected }).waitFor();
  const metadata = await page.request.get(new URL('/api/bank/runtime-info', base).href);
  assert.equal(metadata.status(), 200);
  assert.equal((await metadata.json()).system_key, expected);
  assert.equal((await badge.innerText()).trim(), expected);
  assert.equal(await badge.locator('button,select,input,[role="combobox"]').count(), 0);
  assert.equal(await badge.evaluate(el => el.closest('button,select') !== null), false);
  assert.ok(Number.parseFloat(await badge.evaluate(el => getComputedStyle(el).fontSize)) >= 13);
  await badge.click();
  assert.equal((await badge.innerText()).trim(), expected);
  await page.screenshot({ path: resolve(output, 'confirmed.png'), fullPage: true });
  results.push({ check: 'real-backend-identity-readonly-badge', pass: true });

  await page.route('**/api/bank/runtime-info', route => route.fulfill({
    status: 503, contentType: 'application/json', body: '{"error":"controlled-unavailable"}',
  }));
  await page.reload({ waitUntil: 'domcontentloaded' });
  await badge.filter({ hasText: '归属未确认' }).waitFor();
  assert.equal(await page.getByText(expected, { exact: true }).count(), 0);
  // The original chat input remains usable: metadata failure must not block business UI.
  assert.ok(await page.locator('textarea,input').count() > 0);
  await page.screenshot({ path: resolve(output, 'unconfirmed.png'), fullPage: true });
  results.push({ check: 'controlled-metadata-failure-no-default-identity', pass: true });

  // Controlled request-shape assertion only. No invented transaction, span or receipt evidence.
  let submitted;
  await page.route('**/api/bank/chat?*', async route => {
    submitted = route.request().postDataJSON();
    await route.fulfill({ status: 200, contentType: 'text/event-stream',
      body: 'data: [DONE]\n\n' });
  });
  await page.locator('textarea').fill('FE04 request shape control');
  await page.locator('textarea').press('Enter');
  const deadline = Date.now() + 5000;
  while (!submitted && Date.now() < deadline) await delay(50);
  assert.ok(submitted, 'original chat input must submit with unconfirmed metadata');
  assert.ok(Object.keys(submitted).every(key => ['message', 'userId', 'turnId'].includes(key)));
  assert.equal(submitted.message, 'FE04 request shape control');
  assert.equal(typeof submitted.userId, 'string');
  assert.equal(submitted.systemKey, undefined);
  assert.equal(submitted.traceId, undefined);
  results.push({ check: 'controlled-business-post-shape-no-client-identity', pass: true });
  await context.close();
} finally {
  if (browser) await browser.close();
  for (const child of owned) {
    if (child.exitCode === null) child.kill();
    await Promise.race([new Promise(resolve => child.once('exit', resolve)), delay(3000)]);
  }
  for (const log of logs) log.end();
  writeFileSync(resolve(output, 'result.json'), JSON.stringify({ base, expected,
    telemetryWritesSuppressed: true, results }, null, 2));
}
assert.equal(results.length, 3, 'metadata positive/negative and controlled request-shape legs must finish');
console.log('FE-04 real UI 3/3 PASS (request-shape control is not a real transaction)');
