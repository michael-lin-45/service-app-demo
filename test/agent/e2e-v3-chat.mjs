#!/usr/bin/env node
/**
 * Replayable Agent HTTP checks for v3 major-path E2E.
 * Usage: node test/agent/e2e-v3-chat.mjs
 * Env: AGENT_BASE_URL (default http://127.0.0.1:8080)
 */
import { mkdir, writeFile } from 'node:fs/promises';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const agentBase = process.env.AGENT_BASE_URL || 'http://127.0.0.1:8080';
const outDir = process.env.E2E_OUT_DIR || join(
  dirname(fileURLToPath(import.meta.url)),
  '..',
  '..',
  'tmp',
  'test',
  'v3-0906',
);

async function postJson(sessionId, message) {
  const url = `${agentBase}/api/bank/chat?sessionId=${encodeURIComponent(sessionId)}`;
  const res = await fetch(url, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json',
    },
    body: JSON.stringify({ message, userId: 'e2e-v3' }),
  });
  const text = await res.text();
  let body;
  try {
    body = JSON.parse(text);
  } catch {
    body = { raw: text };
  }
  return { status: res.status, body, text };
}

async function postSse(sessionId, message) {
  const url = `${agentBase}/api/bank/chat?sessionId=${encodeURIComponent(sessionId)}`;
  const res = await fetch(url, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
    },
    body: JSON.stringify({ message, userId: 'e2e-v3' }),
  });
  const text = await res.text();
  return { status: res.status, text, hasDone: /data:\s*\[DONE\]/.test(text) };
}

function looksUnsupported(json) {
  const intent = String(json?.intent || '');
  const content = String(json?.content || json?.raw || '');
  return intent === 'UNSUPPORTED'
    || /功能暂不支持/.test(content)
    || /暂不支持/.test(content);
}

function intentMatches(actual, prefixes) {
  const intent = String(actual || '').toUpperCase();
  return prefixes.some((pfx) => intent.startsWith(pfx) || pfx.startsWith(intent));
}

const stamp = Date.now();
const loan = await postJson(`e2e-v3-loan-${stamp}`, '我想贷款');
const transferSse = await postSse(`e2e-v3-transfer-${stamp}`, '我要转账');
const bill = await postJson(`e2e-v3-bill-${stamp}`, '查一下这个月的账单');
const wealth = await postJson(`e2e-v3-wealth-${stamp}`, '有哪些稳健型的理财产品？');
const chat = await postJson(`e2e-v3-chat-${stamp}`, '你好呀，今天天气真不错');

await mkdir(outDir, { recursive: true });
await writeFile(join(outDir, 'e2e-002-loan.json'), JSON.stringify(loan, null, 2), 'utf8');
await writeFile(join(outDir, 'e2e-003-transfer.sse.txt'), transferSse.text, 'utf8');
await writeFile(join(outDir, 'e2e-005-bill.json'), JSON.stringify(bill, null, 2), 'utf8');
await writeFile(join(outDir, 'e2e-006-wealth.json'), JSON.stringify(wealth, null, 2), 'utf8');
await writeFile(join(outDir, 'e2e-007-chat.json'), JSON.stringify(chat, null, 2), 'utf8');

const checks = {
  loan: loan.status === 200 && looksUnsupported(loan.body),
  transfer: transferSse.status === 200 && transferSse.hasDone,
  bill: bill.status === 200 && intentMatches(bill.body?.intent, ['BILL', 'DISAMBIGUATION']),
  wealth: wealth.status === 200 && intentMatches(wealth.body?.intent, ['WEALTH', 'DISAMBIGUATION']),
  chat: chat.status === 200 && intentMatches(chat.body?.intent, ['CHAT']),
};

const summary = {
  agentBase,
  loan: {
    pass: checks.loan,
    httpStatus: loan.status,
    intent: loan.body?.intent ?? null,
    unsupported: looksUnsupported(loan.body),
    contentPreview: String(loan.body?.content || '').slice(0, 160),
  },
  transfer: {
    pass: checks.transfer,
    httpStatus: transferSse.status,
    hasDone: transferSse.hasDone,
    bytes: transferSse.text.length,
  },
  bill: {
    pass: checks.bill,
    httpStatus: bill.status,
    intent: bill.body?.intent ?? null,
    status: bill.body?.status ?? null,
    contentPreview: String(bill.body?.content || '').slice(0, 160),
  },
  wealth: {
    pass: checks.wealth,
    httpStatus: wealth.status,
    intent: wealth.body?.intent ?? null,
    status: wealth.body?.status ?? null,
    contentPreview: String(wealth.body?.content || '').slice(0, 160),
  },
  chat: {
    pass: checks.chat,
    httpStatus: chat.status,
    intent: chat.body?.intent ?? null,
    status: chat.body?.status ?? null,
    contentPreview: String(chat.body?.content || '').slice(0, 160),
  },
};
await writeFile(join(outDir, 'e2e-chat-summary.json'), JSON.stringify(summary, null, 2), 'utf8');
console.log(JSON.stringify(summary, null, 2));

const failed = Object.entries(checks).filter(([, ok]) => !ok).map(([name]) => name);
if (failed.length) {
  console.error(`FAILED: ${failed.join(', ')}`);
  process.exit(3);
}
