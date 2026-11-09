// UI-only contract check using the real app and deterministic SSE fixtures.
// The bank API is intercepted; this is not native Graph/model/purchase acceptance.
async (page) => {
  const assert = (ok, message) => { if (!ok) throw new Error(message); };
  const requests = [];
  await page.route('**/api/bank/chat**', async route => {
    const body = route.request().postDataJSON();
    requests.push(body);
    const event = body.message === 'fixture-product-question'
      ? { type: 'INTERRUPTED', intent: 'WEALTH_INTERPRET', question: '请问您要解读哪个理财产品？(如:稳利宝、汇添富等)', terminal: true }
      : body.message === 'fixture-products'
        ? { type: 'COMPLETE', intent: 'WEALTH_RECOMMEND', content: '- Steady Gain Balanced: Code WLB-WJ, Annualized Return 3.5%, Medium-low risk, Flexible subscription\n\nNote: Wealth products involve risk.', streamingComplete: true }
        : { type: 'COMPLETE', intent: 'WEALTH_INTERPRET', content: 'UI fixture response only.', streamingComplete: true };
    await route.fulfill({ status: 200, contentType: 'text/event-stream', body: 'data: ' + JSON.stringify(event) + '\n\ndata: [DONE]\n\n' });
  });
  await page.goto('http://127.0.0.1:5173/?lang=en-US');
  await page.getByRole('textbox', { name: 'Message the AI banking assistant…' }).fill('fixture-products');
  await page.getByRole('button', { name: 'Send', exact: true }).click();
  await page.getByRole('button', { name: 'Buy', exact: true }).click();
  const amount = page.getByRole('textbox', { name: 'Or enter another amount' });
  await amount.fill('12345');
  await page.getByRole('button', { name: 'Change language', exact: true }).click();
  await page.getByRole('button', { name: '中文', exact: true }).click();
  assert(await page.getByRole('textbox', { name: '或输入其他金额' }).inputValue() === '12345', 'Chinese switch lost the draft');
  await page.getByRole('button', { name: '切换语言', exact: true }).click();
  await page.getByRole('button', { name: 'English', exact: true }).click();
  assert(await amount.inputValue() === '12345', 'English switch lost the draft');
  await page.screenshot({ path: 'tmp/test/i18n/wealth-visible-20261102/wealth-real-app-fixture.png' });
  await page.getByRole('button', { name: 'Confirm', exact: true }).click();
  await page.getByText('UI fixture response only.', { exact: true }).first().waitFor();
  assert(requests[1].code === 'WLB-WJ', 'Product code was lost before the actual fetch');
  assert(requests[1].message.includes('12345'), 'Purchase amount changed');
  assert(requests[1].locale === 'en-US', 'Purchase request locale changed');
  await page.getByRole('textbox', { name: 'Message the AI banking assistant…' }).fill('fixture-product-question');
  await page.getByRole('button', { name: 'Send', exact: true }).click();
  await page.getByRole('button', { name: '1 Steady Gain', exact: true }).waitFor();
  assert(await page.getByText('2 options', { exact: true }).isVisible(), 'Option count is not English');
  await page.screenshot({ path: 'tmp/test/i18n/wealth-visible-20261102/product-question-real-app-fixture.png' });
  await page.getByRole('button', { name: '1 Steady Gain', exact: true }).click();
  await page.getByText('UI fixture response only.', { exact: true }).nth(1).waitFor();
  assert(requests[3].message === '稳利宝', 'Product option changed its canonical value');
  await page.evaluate(result => { window.__wealthBrowserEvidence = result; }, {
    layer: 'real app with SSE fixture, not native business acceptance',
    draftPreserved: true, purchaseCode: requests[1].code, amount: 12345,
    locale: requests[1].locale, canonicalProductOption: requests[3].message,
  });
  await page.unroute('**/api/bank/chat**');
}
