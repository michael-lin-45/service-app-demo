/* 可观测验收用：直连真实 bank /api/bank/chat，按顺序跑一组真实轮次并保存原始 SSE。
   不 mock、不改写响应；仅用于产生会话/Trace/指标数据。 */
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const args = Object.fromEntries(process.argv.slice(2).map((v, i, a) => v.startsWith('--') ? [v.slice(2), a[i + 1]] : []).filter(v => v.length));
if (!args.base || !args.out || !args.session || !args.turns) throw new Error('--base --out --session --turns required');
const locale = args.locale || 'zh-CN';
const userId = args.user || 'obs-accept';
const turns = JSON.parse(fs.readFileSync(args.turns, 'utf8'));
fs.mkdirSync(args.out, { recursive: true });

async function send(message, turnId) {
  const response = await fetch(`${args.base}/api/bank/chat?sessionId=${encodeURIComponent(args.session)}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
    body: JSON.stringify({ message, locale, userId, turnId }),
  });
  const raw = await response.text();
  const events = raw.split('\n').filter(l => l.startsWith('data:'))
    .map(l => l.slice(5).trim()).filter(v => v && v !== '[DONE]').map(v => JSON.parse(v));
  return { message, turnId, status: response.status, done: raw.includes('[DONE]'), events, raw };
}

(async () => {
  const out = { base: args.base, session: args.session, locale, status: 'FAIL', turns: [] };
  for (let i = 0; i < turns.length; i++) {
    const turnId = `${args.session}-t${i + 1}`;
    const turn = await send(turns[i], turnId);
    out.turns.push(turn);
    fs.writeFileSync(path.join(args.out, `turn-${i + 1}.sse`), turn.raw, 'utf8');
    assert.equal(turn.status, 200, `turn ${i + 1} status`);
    assert.ok(turn.done, `turn ${i + 1} missing [DONE]`);
    assert.ok(!turn.events.some(e => e.type === 'ERROR'), `turn ${i + 1} server error`);
    const terminal = turn.events.filter(e => ['COMPLETE', 'INTERRUPTED'].includes(e.type));
    assert.ok(terminal.length > 0, `turn ${i + 1} no terminal event`);
  }
  out.status = 'PASS';
  fs.writeFileSync(path.join(args.out, 'session.json'), JSON.stringify(out, null, 2));
  console.log(JSON.stringify({ status: out.status, turns: out.turns.map(t => t.events.at(-1)?.type) }));
})().catch(error => {
  console.error(error.message);
  process.exit(1);
});
