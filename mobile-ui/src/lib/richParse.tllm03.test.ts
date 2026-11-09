import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { afterEach, describe, expect, test } from 'vitest'
import { RichCardRenderer } from '../components/cards/RichCardRenderer'
import { setActiveLocale } from './locale'
import { buildQuestionCards, splitContentAndCards } from './richParse'

/**
 * T-LLM-03 卡片协议双语解析。
 *
 * 输入全部来自真实模型输出（批次 `tmp/test/iso-20261107-r10`，候选 `e76151ad…`）。
 * 后续候选 `9a75c20d…` 只改 `ChatService` 英文闲聊出口与 `chat-service.en.st`，
 * 不经过 WEALTH_FILTER / WEALTH_INTERPRET / BILL_ACCOUNT_QUERY / ORCHESTRATION，
 * 故按 D-04 复用这些真实输出（不是静态编造的夹具）。
 */
const REAL_EN = {
  productList:
    'Based on your risk preference (Aggressive), focus (New Energy), recommended products:\n' +
    '- New Energy Theme Wealth Product: Code WL-XNY-JJ, Type Wealth Product, Catalog focus New Energy, Annualized Return 5.8%, High risk, 1-year lockup\n' +
    '- New Energy Aggressive Fund: Code JJ-XNY-JQ, Type Fund, Catalog focus New Energy, Annualized Return 6.2%, High risk, 1-year lockup\n' +
    '- New Energy Leading Stock: Code GP-XNY-LT, Type Stock, Catalog focus New Energy, Annualized Return 7.8%, High risk, Flexible trading\n' +
    '\nNote: Wealth products involve risk. Past performance does not guarantee future results.',
  interpret:
    '- New Energy Theme Wealth Product: Code WL-XNY-JJ, Type Wealth Product, Catalog focus New Energy, Annualized Return 5.8%, High risk, 1-year lockup\n' +
    '[New Energy Theme Wealth Product product details]\n' +
    '- Code: WL-XNY-JJ\n' +
    '- Type: Wealth Product (New Energy)\n' +
    '- Risk: R5 (High risk)\n' +
    '- Annualized Return: 5.8%\n' +
    '- Term: 1-year lockup\n' +
    '- Fee: 0\n' +
    '- Minimum Investment: $10,000 (demo symbol, not the order currency)\n' +
    '- Assets: New-energy stocks and convertible bonds\n' +
    '- NAV per Unit: CNY 1.0000 / unit\n' +
    '\nThe New Energy Theme Wealth Product (Code WL-XNY-JJ) is a Wealth Management Product belonging to the Stable Wealth family. Its investment direction is New Energy, with underlying assets consisting of New Energy industry chain stocks and convertible bonds. The product carries a High Risk rating (R5), reflecting the volatility of equity and bond markets. It offers a displayed annualized yield of 5.8%, which is a demo catalog value and not a guaranteed return. The investment term features a 1-year lock-in period, meaning liquidity is limited as funds cannot be withdrawn during this time. There are no fees (0), and the minimum investment amount is 10,000. Given the high risk and lock-in period, this product is suitable for aggressive investors with a high risk tolerance and a long-term horizon, who can withstand significant principal fluctuations. It is not suitable for conservative investors or those needing short-term liquidity. The product alias is Not available.',
  account:
    'Account overview:\n\n[Balances]\n' +
    '- Total assets: CNY 328650.00\n' +
    '- Available balance: CNY 78650.00\n' +
    '- Frozen or invested amount: CNY 250000.00\n\n' +
    '[Holdings]\n' +
    '- Stock value: CNY 85000.00\n' +
    '- Wealth products: CNY 120000.00\n' +
    '- Funds: CNY 35000.00\n' +
    '- Insurance: CNY 10000.00\n\n' +
    'The currency of these balances remains CNY. A product-card dollar sign is only a demo symbol.',
  question: 'What is your risk preference? (Aggressive/Balanced/Conservative)',
}

const REAL_ZH = {
  productList:
    '根据您的风险偏好（激进）、投资方向（新能源），为您推荐以下产品：\n' +
    '- 新能源主题理财: 产品代码 WL-XNY-JJ, 年化收益5.8%, 高风险, 新能源赛道, 锁定1年\n' +
    '- 新能源进取基金: 产品代码 JJ-XNY-JQ, 年化收益6.2%, 高风险, 新能源赛道, 锁定1年\n' +
    '- 新能源龙头股: 产品代码 GP-XNY-LT, 年化收益7.8%, 高风险, 新能源赛道, 灵活交易\n' +
    '\n温馨提示: 理财有风险,投资需谨慎。过往收益不代表未来表现。',
  interpret:
    '【新能源主题理财 产品解读】\n' +
    '- 产品代码: WL-XNY-JJ\n' +
    '- 产品类型: 理财（新能源方向）\n' +
    '- 风险等级: R5(高风险)\n' +
    '- 年化收益率: 5.8%\n' +
    '- 投资期限: 锁定1年\n' +
    '- 起购金额: 1万\n' +
    '- 申购费率: 0\n' +
    '- 底层资产: 新能源产业链股票、可转债\n' +
    '- 适合人群: 风险承受能力强、追求高收益的进取型投资者，可接受1年的资金占用\n' +
    '温馨提示: 以上信息仅供参考,具体以产品说明书为准。\n\n' +
    '1. 产品类型及定位：理财，投资方向为新能源，属“稳利宝”产品族。  \n' +
    '2. 风险等级评估：R5（高风险标签）。  \n' +
    '3. 历史年化收益率范围：该信息暂未获取。  \n' +
    '4. 投资期限及流动性：锁定1年，期间不可赎回。  \n' +
    '5. 起购金额：1万元。  \n' +
    '6. 底层资产配置：新能源产业链股票、可转债。  \n' +
    '7. 适合的投资者类型：高风险承受能力的激进型投资者，需理解新能源行业波动。  \n' +
    '8. 投资建议和注意事项：R5级高风险，不保本，净值波动大，建议匹配风险承受能力后谨慎参与。',
  account:
    '您的账户综合信息：\n\n【账户余额】\n' +
    '- 总资产：328650.00元\n' +
    '- 可用余额：78650.00元\n' +
    '- 冻结/持仓金额：250000.00元\n\n' +
    '【持仓明细】\n' +
    '- 股票市值：85000.00元（持仓：科技成长500股、新能源300股）\n' +
    '- 理财产品：120000.00元（稳利宝5万、汇添富7万）\n' +
    '- 基金：35000.00元（沪深300指数基金2万、消费主题基金1.5万）\n' +
    '- 保险：10000.00元（年金险现金价值）\n\n' +
    '【近3个月应收情况】\n' +
    '- 2026年08月：收入 15200.00元（工资15,000+理财收益200），支出 7890.00元，净收入 7310.00元\n' +
    '- 2026年09月：收入 15000.00元（工资15,000），支出 9230.00元，净收入 5770.00元\n' +
    '- 2026年10月：收入 15000.00元（工资15,000+奖金200），支出 8560.00元，净收入 6440.00元\n' +
    '- 3个月合计：收入 45200.00元，支出 25680.00元，净收入 19520.00元\n' +
    '- 月均收入：15066.67元\n' +
    '- 月均支出：8560.00元\n' +
    '- 储蓄率：43.2%',
  question: '请问您的风险偏好是什么？(激进/稳健/保守)',
}

afterEach(() => setActiveLocale('zh-CN'))

describe('产品列表：真实中英输出都成富卡片', () => {
  test('en', () => {
    setActiveLocale('en-US')
    const { cards, text } = splitContentAndCards(REAL_EN.productList, { intent: 'WEALTH_FILTER' })
    const products = cards.find((c) => c.kind === 'products')
    expect(products?.products?.map((p) => p.code)).toEqual(['WL-XNY-JJ', 'JJ-XNY-JQ', 'GP-XNY-LT'])
    expect(products?.products?.[0]).toMatchObject({ name: 'New Energy Theme Wealth Product', riskLabel: 'High risk' })
    expect(products?.actions?.[0].send).toContain('Compare')
    expect(text).not.toContain('Code WL-XNY-JJ')
  })

  test('zh', () => {
    const { cards, text } = splitContentAndCards(REAL_ZH.productList, { intent: 'WEALTH_FILTER' })
    const products = cards.find((c) => c.kind === 'products')
    expect(products?.products?.map((p) => p.code)).toEqual(['WL-XNY-JJ', 'JJ-XNY-JQ', 'GP-XNY-LT'])
    expect(products?.products?.[0]).toMatchObject({ name: '新能源主题理财', riskLabel: '高风险' })
    expect(text).not.toContain('产品代码 WL-XNY-JJ')
  })
})

describe('产品解读：真实中英输出都成规格卡且 code 保留', () => {
  test('en', () => {
    setActiveLocale('en-US')
    const { cards } = splitContentAndCards(REAL_EN.interpret, { intent: 'WEALTH_INTERPRET' })
    const specs = cards.filter((c) => c.kind === 'spec')
    expect(specs).toHaveLength(1)
    expect(specs[0].title).toBe('Product details')
    expect(specs[0].fields?.find((f) => f.label === 'Code')?.value).toBe('WL-XNY-JJ')
    expect(specs[0].fields?.find((f) => f.label === 'Annualized Return')?.value).toContain('5.8%')
  })

  test('zh', () => {
    const { cards } = splitContentAndCards(REAL_ZH.interpret, { intent: 'WEALTH_INTERPRET' })
    const specs = cards.filter((c) => c.kind === 'spec')
    expect(specs).toHaveLength(1)
    expect(specs[0].fields?.find((f) => f.label === '产品代码')?.value).toBe('WL-XNY-JJ')
    expect(specs[0].fields?.find((f) => f.label === '年化收益率')?.value).toContain('5.8%')
  })

  test('重复段落来自后端正文（规格块 + 模型说明），不是前端二次渲染', () => {
    // 原始 API 正文同时包含确定性规格块与模型解释段；前端只生成 1 张规格卡。
    expect(REAL_EN.interpret).toContain('[New Energy Theme Wealth Product product details]')
    expect(REAL_EN.interpret).toContain('The New Energy Theme Wealth Product (Code WL-XNY-JJ) is a Wealth')
    expect(REAL_ZH.interpret).toContain('【新能源主题理财 产品解读】')
    expect(REAL_ZH.interpret).toContain('1. 产品类型及定位')
    for (const [content, locale, productCards] of [
      [REAL_EN.interpret, 'en-US', 1],
      [REAL_ZH.interpret, 'zh-CN', 0],
    ] as const) {
      setActiveLocale(locale)
      const { cards } = splitContentAndCards(content, { intent: 'WEALTH_INTERPRET' })
      expect(cards.filter((c) => c.kind === 'spec')).toHaveLength(1)
      expect(cards.filter((c) => c.kind === 'products')).toHaveLength(productCards)
    }
  })
})

describe('账户：真实中英输出都成富卡片', () => {
  test('en：余额 + 4 条持仓明细，且正文不再重复', () => {
    setActiveLocale('en-US')
    const { cards, text } = splitContentAndCards(REAL_EN.account, { intent: 'BILL_ACCOUNT_QUERY' })
    const account = cards.find((c) => c.kind === 'account')
    expect(account?.account?.total).toBe('328,650.00')
    expect(account?.account?.available).toBe('78,650.00')
    expect(account?.account?.frozen).toBe('250,000.00')
    expect(account?.account?.breakdowns?.map((b) => b.label)).toEqual([
      'Stock value',
      'Wealth products',
      'Funds',
      'Insurance',
    ])
    expect(account?.account?.breakdowns?.map((b) => b.value)).toEqual([
      '85,000.00',
      '120,000.00',
      '35,000.00',
      '10,000.00',
    ])
    expect(text).not.toContain('Total assets')
    expect(text).not.toContain('[Holdings]')
    expect(text).toContain('The currency of these balances remains CNY')
  })

  test('zh：余额 + 持仓 + 3 个月收支', () => {
    const { cards } = splitContentAndCards(REAL_ZH.account, { intent: 'BILL_ACCOUNT_QUERY' })
    const account = cards.find((c) => c.kind === 'account')
    expect(account?.account?.total).toBe('328,650.00')
    expect(account?.account?.breakdowns).toHaveLength(4)
    expect(account?.account?.cashflow).toHaveLength(3)
    expect(account?.account?.kpis?.length).toBeGreaterThanOrEqual(4)
  })
})

describe('展示类选项：真实中英追问都成选项卡', () => {
  test('en', () => {
    setActiveLocale('en-US')
    const cards = buildQuestionCards(REAL_EN.question)
    const option = cards.find((c) => c.kind === 'option')
    expect(option?.options?.map((o) => o.label)).toEqual(['Aggressive', 'Balanced', 'Conservative'])
    expect(JSON.stringify(option)).not.toMatch(/[\u4e00-\u9fff]/)
  })

  test('zh', () => {
    const cards = buildQuestionCards(REAL_ZH.question)
    const option = cards.find((c) => c.kind === 'option')
    expect(option?.options?.map((o) => o.label)).toEqual(['激进', '稳健', '保守'])
    expect(JSON.stringify(option)).toMatch(/[\u4e00-\u9fff]/)
  })
})

describe('四类卡片在英文渲染层不留中文，中文渲染层保留中文', () => {
  test('en 渲染 chrome 无 CJK，数据与 code 保留', () => {
    setActiveLocale('en-US')
    const { cards } = splitContentAndCards(REAL_EN.productList, { intent: 'WEALTH_FILTER' })
    const productsHtml = renderToStaticMarkup(createElement(RichCardRenderer, { cards }))
    expect(productsHtml).toContain('WL-XNY-JJ')
    expect(productsHtml).not.toMatch(/[\u3400-\u9fff]/)

    const interpret = splitContentAndCards(REAL_EN.interpret, { intent: 'WEALTH_INTERPRET' }).cards
    const specHtml = renderToStaticMarkup(createElement(RichCardRenderer, { cards: interpret }))
    expect(specHtml).toContain('Product details')
    expect(specHtml).toContain('WL-XNY-JJ')
    expect(specHtml).not.toMatch(/[\u3400-\u9fff]/)

    const account = splitContentAndCards(REAL_EN.account, { intent: 'BILL_ACCOUNT_QUERY' }).cards
    const accountHtml = renderToStaticMarkup(createElement(RichCardRenderer, { cards: account }))
    expect(accountHtml).toContain('Total assets (CNY)')
    expect(accountHtml).toContain('Allocation')
    expect(accountHtml).toContain('85,000.00')
    expect(accountHtml).not.toMatch(/[\u3400-\u9fff]/)
  })

  test('zh 渲染保留中文', () => {
    setActiveLocale('zh-CN')
    const products = splitContentAndCards(REAL_ZH.productList, { intent: 'WEALTH_FILTER' }).cards
    const html = renderToStaticMarkup(createElement(RichCardRenderer, { cards: products }))
    expect(html).toContain('新能源主题理财')
    expect(html).toContain('WL-XNY-JJ')
    expect(html).toMatch(/[\u4e00-\u9fff]/)
  })
})
