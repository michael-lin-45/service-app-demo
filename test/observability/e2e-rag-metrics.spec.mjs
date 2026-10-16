import { test, expect } from './legacy.auth.setup.mjs';

/**
 * Real RAG evidence contract for the WEALTH_INTERPRET path.
 *
 * The mobile UI suite intentionally uses deterministic chat routes for UI
 * rendering. This file is the complementary live contract: it reads traces
 * produced by business_seed.py (or can trigger one explicitly) and then
 * checks the governed metric query path. It must never seed metric values or
 * use page.route() to fake the Agent/RAG response.
 */
const api = process.env.OBS_API_BASE_URL || 'http://127.0.0.1:9090/api/v1';
const agent = process.env.MOBILE_AGENT_URL || 'http://127.0.0.1:8080';
// The repaired WEALTH_INTERPRET RAG path currently owns these governed
// retrieval metrics. RUN-008 is intentionally absent until it is added to the
// authoritative Excel -> TSV -> YAML catalog chain.
const RAG_METRIC_IDS = ['RUN-006', 'RUN-007', 'QLT-011'];

function flattenSpans(nodes, output = []) {
  for (const node of nodes || []) {
    output.push(node);
    flattenSpans(node.children, output);
  }
  return output;
}

function hasRagEvidence(detail) {
  const spans = flattenSpans(detail?.spanTree);
  const operations = new Set(spans.map((span) => String(span?.operationName || '')));
  return operations.has('RAG:retrieve') && operations.has('RAG:rerank');
}

async function findRecentRagTrace(request, since) {
  const response = await request.get(`${api}/traces?size=100`);
  expect(response.ok()).toBeTruthy();
  const body = await response.json();
  const traces = body?.data?.content || [];
  for (const summary of traces) {
    const timestamp = Date.parse(String(summary.timestamp || ''));
    if (!Number.isNaN(timestamp) && timestamp < since) continue;
    const intent = `${summary.intent || ''} ${summary.agentChain || ''}`;
    if (!/WEALTH|WealthInterpret/i.test(intent)) continue;
    const detailResponse = await request.get(`${api}/traces/${summary.traceId}`);
    if (!detailResponse.ok()) continue;
    const detailBody = await detailResponse.json();
    if (detailBody.code === 0 && hasRagEvidence(detailBody.data)) {
      return { summary, detail: detailBody.data };
    }
  }
  return null;
}

async function queryRagMetrics(request, from, to) {
  const response = await request.post(`${api}/metrics/query/batch`, {
    data: {
      metricIds: RAG_METRIC_IDS,
      from: new Date(from).toISOString(),
      to: new Date(to).toISOString(),
      step: '5m',
    },
  });
  let body = null;
  try {
    body = await response.json();
  } catch (_error) {
    // The query endpoint may briefly return a non-JSON gateway response while
    // Prometheus/H2 data is converging. Treat that attempt as retryable; the
    // final assertion below still reports the governed response if it never
    // converges.
  }
  return {
    ok: response.ok() && body?.code === 0,
    data: body?.data || {},
    body,
  };
}

function hasObservedPoint(item, minTimestamp = 0) {
  return (item?.points || []).some((point) => point?.value !== null
    && point?.value !== undefined
    && Date.parse(String(point?.timestamp || '')) >= minTimestamp
    && (point?.count ?? 0) > 0);
}

function hasUsableMetric(item, requireFresh, minTimestamp = 0) {
  const statusOkay = requireFresh
    ? item?.status === 'FRESH'
    : ['FRESH', 'STALE'].includes(item?.status);
  return statusOkay && hasObservedPoint(item, minTimestamp);
}

test.describe('E2E-RAG 理财产品解读指标闭环', () => {
  test('WEALTH_INTERPRET 真实链路产生 RAG Span 与 RUN-006/RUN-007/QLT-011 值', async ({ request, page }) => {
    const triggerEnabled = process.env.RAG_E2E_TRIGGER === '1';
    // The recording rules use 5-minute rate windows. A triggered request may
    // therefore need one complete window plus a scrape/evaluation interval
    // before its point becomes FRESH; the default seeded path stays short.
    test.setTimeout(triggerEnabled ? 480000 : 120000);
    const startedAt = Date.now();

    // 默认复用 full_e2e_seed.py 已产生的真实产品解读请求；设置该开关时
    // 才额外发送一轮真实 Agent 请求，便于单独刷新一套证据。
    if (process.env.RAG_E2E_TRIGGER === '1') {
      const sessionId = `e2e-rag-${Date.now()}`;
      const response = await request.post(`${agent}/api/bank/chat?sessionId=${sessionId}`, {
        headers: { Accept: 'application/json' },
        data: {
          message: '解读一下朝朝盈这款产品',
          userId: 'e2e-rag',
        },
        timeout: 120000,
      });
      expect(response.ok()).toBeTruthy();
      const body = await response.json();
      expect(body.status).toBe('COMPLETED');
      expect(body.intent).toBe('WEALTH_INTERPRET');
      expect(String(body.content || body.question || '').trim().length).toBeGreaterThan(0);
    }

    const since = process.env.RAG_E2E_TRIGGER === '1'
      ? startedAt - 30_000
      : Date.now() - 24 * 60 * 60 * 1000;
    await expect.poll(
      async () => Boolean(await findRecentRagTrace(request, since)),
      { timeout: 60000, intervals: [1000, 2500, 5000] },
    ).toBe(true);
    const trace = await findRecentRagTrace(request, since);
    expect(trace).toMatchObject({ summary: expect.any(Object), detail: expect.any(Object) });
    expect(trace.detail.traceId).toBeTruthy();
    expect(flattenSpans(trace.detail.spanTree)
      .filter((span) => ['RAG:retrieve', 'RAG:rerank'].includes(span.operationName)))
      .toHaveLength(2);

    // The governed endpoint rejects ranges strictly wider than 24 hours. Keep
    // a small margin because polling can cross the 24-hour boundary while the
    // test is waiting for Prometheus's scrape/bucket convergence.
    const from = process.env.RAG_E2E_TRIGGER === '1'
      ? since - 5 * 60 * 1000
      : Date.now() - (23 * 60 * 60 * 1000 + 55 * 60 * 1000);
    await expect.poll(
      async () => {
        const result = await queryRagMetrics(request, from, Date.now());
        return result.ok && RAG_METRIC_IDS.every((id) => hasUsableMetric(
          result.data[id], triggerEnabled, triggerEnabled ? startedAt : 0));
      },
      {
        timeout: triggerEnabled ? 360000 : 60000,
        intervals: triggerEnabled ? [10000, 15000, 30000] : [5000, 8000, 10000],
      },
    ).toBe(true);
    const result = await queryRagMetrics(request, from, Date.now());
    expect(result.ok, JSON.stringify(result.body)).toBeTruthy();
    const metrics = result.data;
    for (const metricId of RAG_METRIC_IDS) {
      expect(['FRESH', 'STALE'], metricId).toContain(metrics[metricId].status);
      if (triggerEnabled) {
        expect(metrics[metricId].status, metricId).toBe('FRESH');
      }
      expect(hasObservedPoint(metrics[metricId], triggerEnabled ? startedAt : 0), metricId)
        .toBeTruthy();
    }

    // The API result alone is not enough: the user-facing card must consume
    // the same governed point and must not fall back to the empty placeholder.
    await page.goto(`${process.env.OBS_UI_BASE_URL || 'http://127.0.0.1:8765'}/dashboard`, {
      waitUntil: 'domcontentloaded',
      timeout: 90000,
    });
    // The label is rendered both in the diagnosis strip and in the card. The
    // card root has the catalog hint as its title attribute; use it to avoid
    // strict-mode collisions with the diagnosis copy.
    const qltCard = page.locator('div[title]').filter({ hasText: '检索空结果占比' }).first();
    await expect(qltCard).toBeVisible({ timeout: 20000 });
    // The non-triggered contract reuses a real RAG trace from the last 24h, so
    // the dashboard window must cover it. The topbar default is 24h, but select
    // it explicitly so this contract never silently depends on that default.
    // Scope the click to the dropdown option: once 24h is the selected value the
    // trigger itself also carries the same title, which makes a bare
    // getByTitle('最近24小时') resolve to two nodes and fail strict mode.
    if (!triggerEnabled) {
      const selector = page.locator('.app-topbar-select:not([data-testid="system-scope-select"])').first();
      await selector.click();
      await page.getByRole('option', { name: '最近24小时' }).click({ timeout: 10000 });
      await expect(qltCard.getByTestId('card-spark')).toHaveCount(1, { timeout: 30000 });
    } else {
      await expect(qltCard.getByTestId('card-spark')).toHaveCount(1, { timeout: 30000 });
    }
    await expect(qltCard).not.toContainText('暂无数据', { timeout: 5000 });
  });
});
