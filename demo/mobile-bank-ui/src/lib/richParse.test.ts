import { afterEach, describe, expect, it } from 'vitest'
import { setActiveLocale } from './locale'
import {
  ORDER_STATUS_LABELS,
  buildQuestionCards,
  describeCard,
  normalizeEscapedNewlines,
  residualQuestion,
  splitContentAndCards,
} from './richParse'
import { renderTemplate } from './formInput'
import { setAccountDirectory } from './accountsApi'
import { ACCOUNT_LIST_FIXTURE } from '../test/fixtures/accountList'

// 账户选项卡的展示信息来自后台账户目录；测试注入后端契约夹具
setAccountDirectory(ACCOUNT_LIST_FIXTURE.accounts)

afterEach(() => setActiveLocale('zh-CN'))

/**
 * 富卡片解析器的**契约测试**。
 *
 * 下面每一条 BACKEND 报文都是用 curl 从**运行中的后端**抓下来的原文，逐字复制，
 * 请勿凭记忆改写 —— 这个文件的全部价值就在于「前端解析逻辑」与「后端真实文案」
 * 之间的那层契约。后端一旦改了提问/输出的措辞，这里会先红，而不是等演示时才发现
 * 卡片渲染成了空壳。
 *
 * 抓取方式（body 必须走文件，Git Bash 直接 -d 中文会按 GBK 送出而被后端判 400）：
 *   curl -s -X POST 'http://127.0.0.1:8080/api/bank/chat?sessionId=xxx' \
 *        -H 'Content-Type: application/json; charset=utf-8' \
 *        -H 'Accept: text/event-stream' --data-binary @req.json
 */
const BACKEND = {
  /** 转账首问：后端开放提问，前端补充演示预置人名 */
  askPayee: '请问您要转给谁？',

  /** 基金购买 — 扣款账户选择（WealthPurchaseGraphConfig.formatAccountChoiceQuestion） */
  askDebitAccount: '请选择扣款账户：\n1. 尾号****1234 储蓄卡\n2. 尾号****5678 理财户\n',

  /** 基金购买 — 模糊基金名命中多只 */
  askFund: '找到多只基金，请选择：\n1. 华夏现金宝货币基金（001051）\n2. 华夏行业景气混合（002340）\n',

  /** 基金购买 — 金额追问（带稳利宝起购金额） */
  askAmount: '请问您要购买多少金额？（起购金额10000元）',

  /** 理财推荐（wealthFilter）—— 注意产品行里**没有**起购金额 */
  wealthFilter:
    '根据您的风险偏好（稳健）、产品类型（理财），为您推荐以下产品：\n' +
    '- 稳利宝稳健版: 年化收益3.5%, 中低风险, 灵活申赎\n' +
    '\n温馨提示: 理财有风险,投资需谨慎。过往收益不代表未来表现。',

  /** 多产品推荐（稳健 + 全部方向） */
  wealthFilterMulti:
    '根据您的风险偏好（稳健）、产品类型（全部），为您推荐以下产品：\n' +
    '- 稳利宝稳健版: 年化收益3.5%, 中低风险, 灵活申赎\n' +
    '- 汇添富稳健债券: 年化收益3.8%, 中低风险, 锁定3个月\n' +
    '- 优选理财组合A: 年化收益4.0%, 中风险, 锁定6个月\n' +
    '\n温馨提示: 理财有风险,投资需谨慎。过往收益不代表未来表现。',

  /** 带浮动说明的收益（正则要能保留「(浮动)」后缀） */
  wealthFilterFloat:
    '为您推荐以下产品：\n- 黄金 ETF 联接: 年化收益8.2%(浮动), 高风险, 灵活申赎\n',

  /** 后端补齐产品代码/购买能力后的推荐输出（对比动作契约用） */
  wealthFilterMultiWithCodes:
    '根据您的风险偏好（稳健）、产品类型（全部），为您推荐以下产品：\n' +
    '- 稳利宝稳健版: 产品代码 WLB-WJ, 购买能力 PURCHASABLE(可在线购买), 年化收益3.5%, 中低风险, 灵活申赎\n' +
    '- 汇添富稳健债券: 产品代码 HTF-WJ, 购买能力 PURCHASABLE(可在线购买), 年化收益3.8%, 中低风险, 锁定3个月\n' +
    '- 优选理财组合A: 产品代码 YX-A, 购买能力 NEED_CHOICE(需进一步选择), 年化收益4.0%, 中风险, 锁定6个月\n',

  /** 账户综合查询（accountBalanceQuery） */
  accountQuery:
    '您的账户综合信息：\n\n【账户余额】\n' +
    '- 总资产：328650.00元\n- 可用余额：78650.00元\n- 冻结/持仓金额：250000.00元\n\n' +
    '【持仓明细】\n' +
    '- 股票市值：85000.00元（持仓：科技成长500股、新能源300股）\n' +
    '- 理财产品：120000.00元（稳利宝5万、汇添富7万）\n' +
    '- 基金：35000.00元（沪深300指数基金2万、消费主题基金1.5万）\n' +
    '- 保险：10000.00元（年金险现金价值）\n\n' +
    '【近3个月应收情况】\n' +
    '- 2026年06月：收入 15200.00元（工资15,000+理财收益200），支出 7890.00元，净收入 7310.00元\n' +
    '- 2026年07月：收入 15000.00元（工资15,000），支出 9230.00元，净收入 5770.00元\n' +
    '- 2026年08月：收入 15000.00元（工资15,000+奖金200），支出 8560.00元，净收入 6440.00元\n' +
    '- 3个月合计：收入 45200.00元，支出 25680.00元，净收入 19520.00元\n' +
    '- 月均收入：15066.67元\n- 月均支出：8560.00元\n- 储蓄率：43.2%',

  /** 产品解读（wealthInterpret）—— 起购金额只在这里出现 */
  interpret:
    '【稳利宝稳健版】产品解读\n' +
    '- 产品代码: WLB-WJ\n' +
    '- 产品类型: 理财（全部方向）\n' +
    '- 风险等级: R2(中低风险)\n' +
    '- 年化收益率: 3.5%\n' +
    '- 投资期限: 灵活申赎\n' +
    '- 起购金额: 1万\n' +
    '- 申购费率: 0\n' +
    '- 底层资产: 国债、政策性金融债、银行存款\n' +
    '- 适合人群: 追求稳健收益、能承受极小波动的投资者',

  /**
   * 基金购买 — 交易确认追问（WealthPurchaseGraphConfig.buildConfirmationPrompt）。
   *
   * 抓取于 2026-09-11（后端重启后）。注意这段此前**不可达** —— 后端在
   * 「选完扣款账户」这一步会抛「恢复执行暂时不可用」，前端从没渲染过它。
   * 后端修好后一测就暴露了：文案里的「购买金额」命中了金额规则，
   * 于是「请确认为完成交易」这一步弹出了一排 ¥1,000/5,000/10,000/50,000 档位卡。
   *
   * ⚠️ 这段文案是 **LLM 生成的**（`confirmation/SKILL.md` 只说「展示 previewContent 关键字段」），
   *    所以「风险等级 / 预计份额」这两项在不在、有几项，每次运行都可能不同 ——
   *    下面这份是其中一次的真实原文，断言时只锁三要素，不锁全集。
   */
  askConfirm:
    '请确认以下交易信息：\n\n' +
    '**基金名称**: 华夏现金宝货币基金\n' +
    '**购买金额**: 10000.0 元\n' +
    '**扣款账户**: 尾号****5678 理财户\n' +
    '**风险等级**: R1\n' +
    '**预计份额**: 9771.35 份\n\n' +
    '请完整复述**基金名称、购买金额和扣款账户尾号**以完成确认。',

  /**
   * 基金购买 — 成交回执（WealthPurchaseGraphConfig.formatResultNode）。
   * 同样抓取于 2026-09-11。字段行**没有行首列表符**，逐行扫描认不出来，
   * 此前整段按纯文本渲染、一张卡都不成。
   */
  receipt:
    '您的基金购买申请已受理。\n\n' +
    '基金名称：华夏现金宝货币基金\n' +
    '购买金额：10000.0 元\n' +
    '扣款账户：尾号****5678 理财户\n' +
    '申购费率：12.0\n' +
    '订单编号：ORD-edee24ea\n' +
    '订单状态：ACCEPTED\n\n' +
    '份额将在 T+1 确认，您可以在持仓中查看该基金。',

  /**
   * 后端修掉「费率/费用」标签错误**之后**的回执格式。
   *
   * 修前：`fundPurchase.subscriptionFee`（= 12.00 **元**的费用金额）被标成
   * 「申购费率：12.0」→ 读起来是 12%，而真实费率是 0.12%。
   * 修后：费率与费用各自成行、各带正确单位。
   */
  receiptAfterFeeFix:
    '您的基金购买申请已受理。\n\n' +
    '基金名称：华夏现金宝货币基金\n' +
    '购买金额：10000.0 元\n' +
    '扣款账户：尾号****5678 理财户\n' +
    '申购费率：0.12%\n' +
    '申购费：12.0 元\n' +
    '订单编号：ORD-edee24ea\n' +
    '订单状态：ACCEPTED\n\n' +
    '份额将在 T+1 确认，您可以在持仓中查看该基金。',
}

describe('追问 → 选项卡（枚举值必须变成可点的卡片，而不是一串文字）', () => {
  it('扣款账户题渲染成带余额与默认标记的账户选择卡', () => {
    const [card] = buildQuestionCards(BACKEND.askDebitAccount)

    expect(card.kind).toBe('option')
    expect(card.title).toBe('请选择扣款账户')
    expect(card.options).toHaveLength(2)

    const [first, second] = card.options!
    expect(first.label).toBe('尾号****1234 储蓄卡')
    expect(second.label).toBe('尾号****5678 理财户')

    // 余额来自后台账户列表（契约 mock 注入），前端不再保留静态账户副本
    expect(first.sublabel).toContain('85,300.50')
    expect(second.sublabel).toContain('200,000.00')
    expect(first.badge).toBe('默认')
    expect(second.badge).toBeUndefined()

    // 回传值必须是完整原文：后端 matchAccountFromList 按 last4 匹配
    expect(first.value).toBe('尾号****1234 储蓄卡')
    expect(second.value).toBe('尾号****5678 理财户')
  })

  it('多只基金题把代码从名称里剥出来，但回传值仍带代码', () => {
    const [card] = buildQuestionCards(BACKEND.askFund)

    expect(card.kind).toBe('option')
    expect(card.options).toHaveLength(2)

    const [first, second] = card.options!
    expect(first.label).toBe('华夏现金宝货币基金')
    expect(first.sublabel).toBe('基金代码 001051')
    expect(first.badge).toBe('基金')
    expect(second.label).toBe('华夏行业景气混合')
    expect(second.sublabel).toBe('基金代码 002340')

    // 后端 matchFundFromCandidates 靠「包含代码」命中，回传值丢了代码就选不中
    expect(first.value).toBe('华夏现金宝货币基金（001051）')
    expect(second.value).toContain('002340')
  })

  it('金额追问给出10000元起的档位，并保留自定义输入', () => {
    const [card] = buildQuestionCards(BACKEND.askAmount)

    expect(card.kind).toBe('option')
    expect(card.options!.map((o) => o.value)).toEqual(['10000元', '20000元', '50000元', '100000元'])
    expect(card.customInput).toEqual({
      placeholder: '输入自定义金额',
      submitLabel: '确认金额',
      label: '或输入其他金额',
      ariaLabel: '自定义金额',
    })
  })

  it('转账收款人追问提供预置人名，同时保留自由输入提示', () => {
    const [card] = buildQuestionCards(BACKEND.askPayee)

    expect(card.kind).toBe('option')
    expect(card.title).toBe('选择收款人')
    expect(card.subtitle).toContain('下方输入')
    expect(card.absorbsQuestion).toBe(true)
    expect(card.options?.map((option) => option.label)).toEqual(['李小白', '张小黑', '宋小江'])
    expect(card.options?.map((option) => option.value)).toEqual(['李小白', '张小黑', '宋小江'])
  })

  it('后端下发的候选意图走 server 通道，原文即选项', () => {
    const [card] = buildQuestionCards('您指的是？', ['转账', '理财推荐'])
    expect(card.source).toBe('server')
    expect(card.options?.map((o) => o.label)).toEqual(['转账', '理财推荐'])
  })

  it('举例型括号剥掉举例外壳，不把「如:」「等」当成产品名', () => {
    // 2026-09-11 实测的理财解读追问原文 —— 注意后端发的是**半角**括号与冒号。
    // 修前按顿号硬切，得到「如:稳利宝」「汇添富等」两个假选项 ——
    // 用户点一下，等于把「如:」和「等」当成产品名发回后端。
    // 全角写法一并覆盖：LLM 生成的括号/冒号全半角不固定。
    const VARIANTS = [
      '请问您要解读哪个理财产品？(如:稳利宝、汇添富等)',
      '请问您要解读哪个理财产品？（如：稳利宝、汇添富等）',
    ]

    for (const q of VARIANTS) {
      const [card] = buildQuestionCards(q)
      expect(card.kind).toBe('option')
      expect(card.options!.map((o) => o.label)).toEqual(['稳利宝', '汇添富'])
      // 这里不设 value，渲染层按 `opt.value ?? opt.label` 兜底 →
      // 标签干净就等于「点下去发出去的内容」干净，所以标签是这个 bug 的唯一风险点。
      card.options!.forEach((o) => {
        expect(o.label).not.toMatch(/^如[：:]|^例如|等$|等等$/)
      })
      // 既然是举例，就别让用户以为只有这两项可选
      expect(card.subtitle).toContain('其他')
    }
  })

  it('真正的穷举枚举不误报「举例」', () => {
    const [card] = buildQuestionCards('请选择投资期限：短期、中期、长期')
    expect(card.options!.map((o) => o.label)).toEqual(['短期', '中期', '长期'])
    // 没剥过外壳 → 副标题保持原样，不吓唬用户说「还能选别的」
    expect(card.subtitle).toBe('选一个即可继续')
  })

  it('裸「如」开头不剥 —— 保住「如意宝」这类真实产品名', () => {
    // 守卫的回归测试：若把 ENUM_LEAD_RE 的 lookahead 去掉，
    // 「如意宝」会被砍成「意宝」，凭空造出一个不存在的产品名。
    const [card] = buildQuestionCards('请选择产品：如意宝、稳利宝')
    expect(card.options!.map((o) => o.label)).toEqual(['如意宝', '稳利宝'])
  })

  it('举例只剩一项时不硬造卡片（「等」意味着还有别的，给一个选项没意义）', () => {
    expect(buildQuestionCards('请问您要解读哪个理财产品？（如：稳利宝等）')).toHaveLength(0)
  })
})

describe('追问卡片上方的问题原文：不与卡片重复', () => {
  it('「标题 + 编号清单」型问题在成卡后不再重复展示', () => {
    const [card] = buildQuestionCards(BACKEND.askDebitAccount)
    // 卡片标题已覆盖「请选择扣款账户」，两个选项也都在卡片里 → 原文整段收起
    expect(residualQuestion(BACKEND.askDebitAccount, card.title)).toBe('')

    const [fundCard] = buildQuestionCards(BACKEND.askFund)
    expect(residualQuestion(BACKEND.askFund, fundCard.title)).toBe('')
  })

  it('问题里另有补充说明时，说明部分要保留', () => {
    const q = '请选择扣款账户：\n1. 尾号****1234 储蓄卡\n2. 尾号****5678 理财户\n单笔限额 5 万元'
    const [card] = buildQuestionCards(q)
    expect(residualQuestion(q, card.title)).toBe('单笔限额 5 万元')
  })

  it('不是编号清单的问题原样保留（没有卡片标题可抵消）', () => {
    expect(residualQuestion('请问您要转给谁？', undefined)).toBe('请问您要转给谁？')
  })

  it('残余只剩「问号 + 举例括号」时收起（副标题已说过还能输入别的）', () => {
    // 不收起的话，卡片上方会挂一行 `？(如稳利宝、汇添富等)`：
    // 与副标题「常见示例，也可直接输入其他名称」语义重复，还以问号开头像残渣。
    const q = '请问您要解读哪个理财产品？(如:稳利宝、汇添富等)'
    expect(residualQuestion(q, '请问您要解读哪个理财产品')).toBe('')
  })

  it('同一个位置若是实质性限制条款，绝不能收起', () => {
    // 对照测试：形态完全相同（剥掉标题后只剩括号），但括号内不是举例而是硬性限制。
    // 判据放在「有没有顿号枚举 + 等」，而不是「长得像不像括号」。
    const q = '请选择投资期限（仅支持R1-R2产品）'
    expect(residualQuestion(q, '请选择投资期限')).toBe('（仅支持R1-R2产品）')
  })
})

describe('回答 → 富卡片', () => {
  it('推荐列表渲染成产品卡，且不会渲染后端没给的起购金额', () => {
    const { text, cards } = splitContentAndCards(BACKEND.wealthFilter)

    const products = cards.find((c) => c.kind === 'products')
    expect(products).toBeDefined()
    expect(products!.products).toHaveLength(1)

    const p = products!.products![0]
    expect(p.name).toBe('稳利宝稳健版')
    expect(p.yieldText).toBe('3.5%')
    expect(p.riskLabel).toBe('中低风险')
    expect(p.riskLevel).toBe('R2')
    expect(p.term).toBe('灵活申赎')
    expect(p.type).toBe('理财')

    // 关键：后端推荐行本来就没有起购金额，前端不得凭空补一个数字
    expect(p.minInvest).toBeUndefined()

    // 被卡片消费掉的产品行要从正文里剔除，避免同一信息出现两遍
    expect(text).not.toContain('稳利宝稳健版: 年化收益')
  })

  it('英文推荐行保留英文名、代码和原收益率', () => {
    setActiveLocale('en-US')
    const { cards } = splitContentAndCards(
      'Based on your risk preference (Aggressive), focus (New Energy), recommended products:\n' +
      '- New Energy Theme Wealth Product: Code WL-XNY-JJ, Type Wealth Product, Catalog focus New Energy, Annualized Return 5.8%, High risk, 1-year lockup\n' +
      '- New Energy Aggressive Fund: Code JJ-XNY-JQ, Type Fund, Catalog focus New Energy, Annualized Return 6.2%, High risk, 1-year lockup\n',
    )
    const products = cards.find((c) => c.kind === 'products')
    expect(products?.products?.[0]).toMatchObject({
      name: 'New Energy Theme Wealth Product',
      code: 'WL-XNY-JJ',
      yieldText: '5.8%',
      riskLabel: 'High risk',
      term: '1-year lockup',
      type: 'Wealth Product',
    })
    expect(products?.products?.[1].code).toBe('JJ-XNY-JQ')
    // 对比动作携带结构化身份：可读名称 + 稳定代码（代码不参与翻译）。
    expect(products?.actions?.[0].send).toBe(
      'Compare New Energy Theme Wealth Product(WL-XNY-JJ) and New Energy Aggressive Fund(JJ-XNY-JQ).',
    )
    // 结构化身份：动作同时下发代码数组，供后端确定性消费。
    expect(products?.actions?.[0].productCodes).toEqual(['WL-XNY-JJ', 'JJ-XNY-JQ'])
    setActiveLocale('zh-CN')
  })

  it('中文对比动作携带前两只产品的名称与代码', () => {
    setActiveLocale('zh-CN')
    const { cards } = splitContentAndCards(BACKEND.wealthFilterMultiWithCodes)
    const products = cards.find((c) => c.kind === 'products')
    // 三款产品 → 契约固定取前两款，并在文本里显式提示。
    expect(products?.actions?.[0].send).toBe('对比一下稳利宝稳健版(WLB-WJ)和汇添富稳健债券(HTF-WJ)（已取前两款）')
    expect(products?.actions?.[0].productCodes).toEqual(['WLB-WJ', 'HTF-WJ'])
  })

  it('产品行解析后端下发的购买能力字段（代码 + 文案 + buyEnabled）', () => {
    setActiveLocale('zh-CN')
    const { cards } = splitContentAndCards(
      '- 稳利宝稳健版: 年化收益3.5%, 中低风险, 灵活申赎, 产品代码 WLB-WJ, 购买能力 PURCHASABLE(可在线购买)\n' +
      '- 积存金: 年化收益2.8%, 黄金, 灵活交易, 产品代码 HJ-JCJ, 购买能力 DISPLAY_ONLY(仅展示)\n',
    )
    const products = cards.find((c) => c.kind === 'products')
    // 代码不翻译，文案仅展示；买入入口由 buyEnabled 决定。
    expect(products?.products?.[0]).toMatchObject({
      purchaseCapability: 'PURCHASABLE',
      purchaseCapabilityLabel: '可在线购买',
      buyEnabled: true,
    })
    expect(products?.products?.[1]).toMatchObject({
      purchaseCapability: 'DISPLAY_ONLY',
      purchaseCapabilityLabel: '仅展示',
      buyEnabled: false,
    })
  })

  it('购买能力仅下发文案时按文案映射稳定代码（兼容旧后端）', () => {
    setActiveLocale('zh-CN')
    const { cards } = splitContentAndCards(
      '- 积存金: 年化收益2.8%, 黄金, 灵活交易, 产品代码 HJ-JCJ, 购买能力 仅展示\n',
    )
    const products = cards.find((c) => c.kind === 'products')
    expect(products?.products?.[0]).toMatchObject({
      purchaseCapability: 'DISPLAY_ONLY',
      purchaseCapabilityLabel: '仅展示',
      buyEnabled: false,
    })
  })

  it('多产品推荐逐条成卡', () => {
    const { cards } = splitContentAndCards(BACKEND.wealthFilterMulti)
    const products = cards.find((c) => c.kind === 'products')
    expect(products!.products!.map((p) => p.name)).toEqual([
      '稳利宝稳健版',
      '汇添富稳健债券',
      '优选理财组合A',
    ])
    expect(describeCard(products!)).toContain('products(3)')
  })

  it('推荐方案里的「组合特征」指标不渲染成产品卡', () => {
    const { cards } = splitContentAndCards(
      '## 投资建议\n\n### 推荐配置方案\n' +
      '- 稳利宝稳健版: 年化收益3.5%, 中低风险, 灵活申赎, 产品代码 WLB-WJ, 配置比例 40%\n' +
      '- 汇添富稳健债券: 年化收益3.8%, 中低风险, 锁定3个月, 产品代码 HTF-WJ, 配置比例 35%\n\n' +
      '### 组合特征\n' +
      '- 预期收益水平：组合加权年化收益约 3.7%\n' +
      '- 整体风险等级：中低风险\n' +
      '- 流动性评估：约 55% 的资产支持灵活申赎\n',
    )
    const products = cards.find((c) => c.kind === 'products')
    expect(products!.products!.map((p) => p.name)).toEqual(['稳利宝稳健版', '汇添富稳健债券'])
    expect(products!.products![0].code).toBe('WLB-WJ')
  })

  it('英文组合特征（Expected return level）不渲染成产品卡', () => {
    setActiveLocale('en-US')
    const { cards } = splitContentAndCards(
      '### Recommended allocation\n' +
      '- Steady Growth Plan: Code WLB-WJ, Annualized Return 3.5%, Medium-low risk, Flexible redemption, Share 40%\n\n' +
      '### Portfolio characteristics\n' +
      '- Expected return level: about 3.7% annualized\n' +
      '- Overall risk level: medium-low\n' +
      '- Liquidity assessment: about 55% of assets can be redeemed flexibly\n',
    )
    const products = cards.find((c) => c.kind === 'products')
    expect(products!.products!.map((p) => p.name)).toEqual(['Steady Growth Plan'])
    setActiveLocale('zh-CN')
  })

  it('带「(浮动)」说明的收益不丢信息', () => {
    const { cards } = splitContentAndCards(BACKEND.wealthFilterFloat)
    const p = cards.find((c) => c.kind === 'products')!.products![0]
    expect(p.name).toBe('黄金 ETF 联接')
    expect(p.yieldText).toBe('8.2%')
    // 浮动说明以标签形式保留
    expect(p.tags).toContain('浮动收益')
  })

  it('账户综合查询渲染成账户卡：三项余额 + 三个月的收支', () => {
    const { cards } = splitContentAndCards(BACKEND.accountQuery)
    const account = cards.find((c) => c.kind === 'account')

    expect(account).toBeDefined()
    expect(account!.account!.total).toBe('328,650.00')
    expect(account!.account!.available).toBe('78,650.00')
    expect(account!.account!.frozen).toBe('250,000.00')
    expect(account!.account!.breakdowns).toHaveLength(4)
    expect(account!.account!.cashflow).toHaveLength(3)
    expect(describeCard(account!)).toContain('total=328,650.00')
  })

  it('英文账户卡保留人民币原值，并给出英文动作', () => {
    setActiveLocale('en-US')
    const { cards } = splitContentAndCards(
      'Account overview:\n\n[Balances]\n' +
      '- Total assets: CNY 328650.00\n' +
      '- Available balance: CNY 78650.00\n' +
      '- Frozen or invested amount: CNY 250000.00\n',
    )
    const account = cards.find((c) => c.kind === 'account')
    expect(account?.title).toBe('Account overview')
    expect(account?.account?.total).toBe('328,650.00')
    expect(account?.account?.available).toBe('78,650.00')
    expect(account?.account?.frozen).toBe('250,000.00')
    expect(account?.account?.totalLabel).toBe('Total assets (CNY)')
    expect(account?.actions?.[0].send).toBe('Show my cash flow for the last three months')
    expect(JSON.stringify(account)).not.toContain('$')
    setActiveLocale('zh-CN')
  })

  it('总资产缺失时只凭「可用余额」也渲染账户卡，且不补占位值', () => {
    const text =
      '您的账户信息：\n\n【账户余额】\n' +
      '- 可用余额：85300.50元\n'

    const { cards } = splitContentAndCards(text)
    const account = cards.find((c) => c.kind === 'account')

    expect(account).toBeDefined()
    expect(account!.account!.available).toBe('85,300.50')
    expect(account!.account!.total).toBeUndefined()
    // 缺省就是缺省：不补 0、不补「—」，只如实反映 available
    expect(describeCard(account!)).toBe('account: total=- available=85,300.50')
  })

  it('产品解读渲染成规格卡并高亮收益率 / 起购金额', () => {
    const { cards } = splitContentAndCards(BACKEND.interpret)
    const spec = cards.find((c) => c.kind === 'spec')

    expect(spec).toBeDefined()
    const labels = spec!.fields!.map((f) => f.label)
    expect(labels).toContain('年化收益率')
    expect(labels).toContain('起购金额')
    expect(spec!.fields!.find((f) => f.label === '起购金额')!.value).toBe('1万')
  })

  it('英文解读卡用演示美元标出同一个 10000，单位净值仍是人民币', () => {
    setActiveLocale('en-US')
    const { cards } = splitContentAndCards(
      '[Steady Gain Balanced product details]\n' +
      '- Code: WLB-WJ\n' +
      '- Risk: R2 (Medium-low risk)\n' +
      '- Annualized Return: 3.5%\n' +
      '- Minimum Investment: $10,000 (demo symbol, not the order currency)\n' +
      '- NAV per Unit: CNY 1.0000 / unit\n',
    )
    const spec = cards.find((c) => c.kind === 'spec')
    expect(spec?.title).toBe('Product details')
    expect(spec?.fields?.find((f) => f.label === 'Code')?.value).toBe('WLB-WJ')
    expect(spec?.fields?.find((f) => f.label === 'Minimum Investment')?.value).toContain('$10,000')
    expect(spec?.fields?.find((f) => f.label === 'NAV per Unit')?.value).toContain('CNY')
    expect(spec?.fields?.find((f) => f.label === 'Minimum Investment')?.value).not.toContain('CNY')
    setActiveLocale('zh-CN')
  })
})

// ============================================================
// 交易确认 / 交易回执 —— 2026-09-11 后端重启后才走得到的两个状态
// ============================================================

describe('交易确认：确认卡 + 一键复述，绝不再弹金额档位', () => {
  it('确认追问渲染成确认卡，而不是「选择金额」档位卡', () => {
    const cards = buildQuestionCards(BACKEND.askConfirm)

    // 回归护栏：这段文案里有「购买金额」四个字，早先会被金额规则抢先命中，
    // 于是一排 ¥1,000/5,000/10,000/50,000 档位卡出现在「请确认交易信息」这一步。
    expect(cards).toHaveLength(1)
    expect(cards[0].kind).toBe('spec')
    expect(cards[0].title).toBe('请确认交易信息')
    expect(cards[0].options).toBeUndefined()

    // ⚠️ 这里**不锁定完整字段集合**：`skills/wealth/FUND_PURCHASE/confirmation/SKILL.md`
    //    给的是 `{展示 previewContent 关键字段}`，具体展示哪几项由 LLM 每次自选
    //    —— 实测出现过 5 项（含风险等级/预计份额）和 3 项两种。锁死会导致随机红。
    //    真正稳定的契约是：三要素必须都在，且**排在最前**（后端按这三项做复述匹配）。
    const labels = cards[0].fields!.map((f) => f.label)
    expect(labels.slice(0, 3)).toEqual(['基金名称', '购买金额', '扣款账户'])
    expect(labels.length).toBeGreaterThanOrEqual(3)
  })

  it('字段数变化不影响「一键复述」——只有三要素在场就够', () => {
    // 上面那份 5 项文案已经验证过；这里再喂一份 LLM 只给三项的变体
    const threeField =
      '请确认以下交易信息：\n\n**基金名称**: 华夏现金宝货币基金\n' +
      '**购买金额**: 10000.0 元\n**扣款账户**: 尾号****5678 理财户\n\n' +
      '请完整复述基金名称、购买金额和扣款账户尾号以完成确认。'
    const [card] = buildQuestionCards(threeField)

    expect(card.kind).toBe('spec')
    expect(card.fields).toHaveLength(3)
    expect(card.actions?.[0].send).toBe('华夏现金宝货币基金，购买10000元，扣款账户尾号5678')
  })

  it('自动拼出后端要求的「完整复述」文本，用户点一下即可提交', () => {
    const [card] = buildQuestionCards(BACKEND.askConfirm)
    const action = card.actions?.[0]

    expect(action).toBeDefined()
    expect(action!.style).toBe('primary')
    // 后端 buildConfirmationPrompt 要求复述「基金名称 + 购买金额 + 扣款账户尾号」
    expect(action!.send).toBe('华夏现金宝货币基金，购买10000元，扣款账户尾号5678')
  })

  it('确认卡自行承载问题原文，上方不再重复展示一遍', () => {
    const [card] = buildQuestionCards(BACKEND.askConfirm)
    expect(card.absorbsQuestion).toBe(true)
  })

  it('「请完整复述…」这句行动指引要进副标题 —— 不能随原文一起被吞掉', () => {
    const [card] = buildQuestionCards(BACKEND.askConfirm)
    expect(card.subtitle).toContain('复述')
    expect(card.subtitle).not.toContain('**')
  })

  it('LLM 漏写「基金名称」时不按钮，但副标题仍告诉用户该输入什么', () => {
    // 2026-09-11 实测：同一流程重跑，LLM 只给了金额与账户两行
    const missingFund =
      '请确认以下交易信息：\n\n**购买金额**: 10000.0 元\n**扣款账户**: 尾号****5678 理财户\n\n' +
      '请完整复述基金名称、购买金额和扣款账户尾号以完成确认。'
    const [card] = buildQuestionCards(missingFund)

    expect(card.title).toBe('请确认交易信息')
    expect(card.fields).toHaveLength(2)
    // 三要素不全 → 绝不拼半句假话，按钮必须缺席
    expect(card.actions).toBeUndefined()
    // 但指令句子要留着，否则用户不知道下一步干什么
    expect(card.subtitle).toContain('复述')
  })

  // ---- 字面量 \n：上游偶尔把模板里的 `\n` 原样发过来（2026-09-11 实测踩到） ----
  it('换行被发成字面 `\\n` 时仍能认出确认卡（否则会滑到假枚举）', () => {
    // 把真换行全部换成字面反斜杠+n，模拟被压平的一行
    const flattened = BACKEND.askConfirm.replace(/\n/g, '\\n')
    const cards = buildQuestionCards(flattened)

    expect(cards).toHaveLength(1)
    expect(cards[0].kind).toBe('spec')
    expect(cards[0].title).toBe('请确认交易信息')
    expect(cards[0].fields!.map((f) => f.label).slice(0, 3)).toEqual([
      '基金名称',
      '购买金额',
      '扣款账户',
    ])
    expect(cards[0].actions?.[0].send).toBe('华夏现金宝货币基金，购买10000元，扣款账户尾号5678')
  })

  it('确认类文案若结构解析不出来，一律不成卡 —— 绝不编选项', () => {
    // 只有「请完整复述基金名称、购买金额和扣款账户尾号」这句复述要求，
    // 没有任何键值行。早先会命中顿号枚举兜底，抠出「完整复述基金名称」这种假选项。
    const noStructure = '请确认以下交易信息。请完整复述基金名称、购买金额和扣款账户尾号以完成确认。'
    expect(buildQuestionCards(noStructure)).toHaveLength(0)
  })

  it('还原字面换行只在「整段没有真换行」时动手，不误伤正文里的路径', () => {
    // 已含真换行的文本原样返回（否则 `C:\notes` 会被改成换行）
    const withRealNewlines = '路径 C:\\notes\n第二行'
    expect(normalizeEscapedNewlines(withRealNewlines)).toBe(withRealNewlines)

    expect(normalizeEscapedNewlines('A\\nB')).toBe('A\nB')
    expect(normalizeEscapedNewlines('A\\r\\nB')).toBe('A\nB')
    // 已经有真换行 → 一个字都不动
    expect(normalizeEscapedNewlines('A\nB\\nC')).toBe('A\nB\\nC')
  })

  it('缺料时不硬造按钮（宁可不给，也不拼半句假话）', () => {
    const incomplete = '请确认以下交易信息：\n\n**基金名称**: 华夏现金宝货币基金\n**购买金额**: 10000 元'
    const [card] = buildQuestionCards(incomplete)
    expect(card.title).toBe('请确认交易信息')
    expect(card.actions).toBeUndefined()
  })

  it('普通金额追问使用稳利宝新的四档起购金额', () => {
    const [card] = buildQuestionCards(BACKEND.askAmount)
    expect(card.kind).toBe('option')
    expect(card.options!.map((o) => o.value)).toEqual(['10000元', '20000元', '50000元', '100000元'])
  })
})

// ============================================================
// 确认文案的「真实变体语料」
//
// 这段文案由 LLM 生成，同一流程重跑 8 次采到 7 份形态各异的报文（2026-09-11 实测）。
// 每一条都必须能出一张确认卡 + 同一个一键复述文本 —— 少一种形态，用户就会在
// 「确认」这一步掉进自由输入，或更糟：看到一堆与当前问题无关的假选项。
// 语料采集脚本：反复跑买基金五步，收集每个含「请确认」的 INTERRUPTED.question。
// ============================================================
const CONFIRM_VARIANTS: Array<{ name: string; question: string }> = [
  {
    name: '全字面 \\n（模板里的 \\n 被原样抄出来，且带基金代码/风险等级）',
    question:
      '请确认以下交易信息：\\n基金名称: 华夏现金宝货币基金\\n基金代码: 001051\\n风险等级: R1\\n购买金额: 10000.0 元\\n扣款账户: 尾号****5678 理财户\\n\\n请完整复述基金名称、购买金额和扣款账户尾号以完成确认',
  },
  {
    name: '全字面 \\n（最简三要素）',
    question:
      '请确认以下交易信息：\\n基金名称：华夏现金宝货币基金\\n购买金额：10000.0 元\\n扣款账户：尾号****5678 理财户\\n请完整复述以上三项以完成确认',
  },
  {
    name: '真换行 + 「✅」装饰前缀',
    question:
      '请确认以下交易信息：\n✅ 基金名称：华夏现金宝货币基金\n✅ 购买金额：10000.0 元\n✅ 扣款账户：尾号****5678 理财户\n✅ 净值：1.0234\n✅ 预计份额：9771.35\n\n请完整复述基金名称、购买金额和扣款账户尾号以完成确认。三个值必须与上面完全匹配。',
  },
  {
    name: '真换行 + 「•」列表符（曾被当成列表项整行跳过，导致完全不成卡）',
    question:
      '请确认以下交易信息：\n• 基金名称: 华夏现金宝货币基金 (代码: 001051)\n• 购买金额: 10000.0 元\n• 扣款账户: 尾号****5678 理财户\n• 预计份额: 9771.35 份\n\n请完整复述**基金名称、购买金额和扣款账户尾号**以完成确认。三个值必须与上面完全匹配。',
  },
  {
    name: '真换行 + 基金名只有加粗、没有标签',
    question:
      '请确认以下交易信息：\n\n**华夏现金宝货币基金**  \n购买金额：**10000.0 元**  \n扣款账户：**尾号****5678 理财户**  \n\n为完成确认，请您完整复述以上三要素（基金名称、购买金额、扣款账户尾号）。',
  },
  {
    name: '真换行 + 最简三要素',
    question:
      '请确认以下交易信息：\n基金名称: 华夏现金宝货币基金\n购买金额: 10000.0 元\n扣款账户: 尾号****5678 理财户\n\n请完整复述基金名称、购买金额和扣款账户尾号以完成确认（三个值必须与上方完全匹配）',
  },
  {
    // 2026-09-11 重启后实测抓取（sessionId=repro-01f388f4 的 STEP 5）。
    // 特征是「只有基金名加粗、金额和账户是裸文本」，所以 KV 行只有 2 条 ——
    // 基金名必须靠三级回退捞出来，且要补一行「基金名称」进字段表，用户才能核对。
    name: '真换行 + 仅基金名加粗、金额与账户无强调（KV 行只有 2 条）',
    question:
      '请确认以下交易信息：\n\n**华夏现金宝货币基金**\n购买金额：10000.0 元\n扣款账户：尾号****5678 理财户\n\n请完整复述以上三个关键信息以完成确认。',
  },
]

describe('确认文案的 8 种真实变体：一律出确认卡 + 同一个一键复述', () => {
  CONFIRM_VARIANTS.forEach(({ name, question }) => {
    it(name, () => {
      const cards = buildQuestionCards(question)

      expect(cards).toHaveLength(1)
      expect(cards[0].kind).toBe('spec')
      expect(cards[0].title).toBe('请确认交易信息')

      // 三要素齐全 → 必须给按钮，且复述文本逐字一致
      expect(cards[0].actions?.[0].send).toBe('华夏现金宝货币基金，购买10000元，扣款账户尾号5678')

      // 字段标签不能被装饰符污染（「✅ 基金名称」这种）
      const labels = cards[0].fields!.map((f) => f.label)
      expect(labels).toContain('基金名称')
      expect(labels).toContain('购买金额')
      expect(labels).toContain('扣款账户')
      labels.forEach((l) => expect(l).not.toMatch(/[✅•✔☑]/))

      // 行动指引必须在副标题里
      expect(cards[0].subtitle).toMatch(/复述|确认/)
    })
  })

  it('英文确认预览的「Fund name」标签也要出一键提交（真机 2026-11-08 抓到的标签）', () => {
    setActiveLocale('en-US')
    // 后端英文确认文案里的标签是「Fund name」，此前只认 `^fund$`，
    // 三要素取不到基金名 → 不生成按钮，用户只能手打，链路停在确认卡。
    const cards = buildQuestionCards(
      'Please confirm this purchase:\n' +
        'Fund name: Steady Gain Balanced\n' +
        'Amount: CNY 10000.0\n' +
        'Debit account: Debit card ****1234\n' +
        '\nReply with the fund name, amount, and the last four digits of the debit account.',
    )

    expect(cards).toHaveLength(1)
    expect(cards[0].title).toBe('Confirm this transaction')
    expect(cards[0].fields!.map((f) => f.label)).toEqual(['Fund', 'Amount', 'Debit account'])
    expect(cards[0].actions?.[0].label).toBe('Confirm and submit')
    expect(cards[0].actions?.[0].send).toBe('Buy Steady Gain Balanced for CNY 10000, debit account ending 1234')
  })

  it('英文确认预览的「Purchase amount」标签也要出一键提交（真机 2026-11-08 抓到的另一组标签）', () => {
    setActiveLocale('en-US')
    // 同一后端文案的另一组英文标签：Fund name / Fund code / Purchase amount / Debit account。
    // 只放宽基金名标签不够 —— 金额标签写成 Purchase amount 时三要素仍缺一，按钮照样不出。
    const cards = buildQuestionCards(
      'Please confirm the following transaction details:\n\n' +
        'Fund name: Steady Gain Balanced\n' +
        'Fund code: WLB-WJ\n' +
        'Purchase amount: CNY 10000.0\n' +
        'Debit account: Debit card ****1234\n\n' +
        'To complete the confirmation, please repeat the fund name, the purchase amount, and the last four digits of the debit account (for example: "Steady Gain Balanced, 10000.0, 1234").',
    )

    expect(cards).toHaveLength(1)
    expect(cards[0].title).toBe('Confirm this transaction')
    expect(cards[0].fields!.map((f) => f.label)).toEqual(['Fund', 'Fund code', 'Amount', 'Debit account'])
    expect(cards[0].actions?.[0].label).toBe('Confirm and submit')
    expect(cards[0].actions?.[0].send).toBe('Buy Steady Gain Balanced for CNY 10000, debit account ending 1234')
  })

  it('语料里最简的三要素变体字段数就是 3（不是靠别的字段凑出来的）', () => {
    const q = CONFIRM_VARIANTS[1].question
    expect(buildQuestionCards(q)[0].fields).toHaveLength(3)
  })

  it('基金名只在加粗行、没有标签时，也要补一行「基金名称」让用户能核对', () => {
    // 这条变体上游只给了 2 条 KV（购买金额 / 扣款账户），基金名在纯加粗行里。
    // 若不补，卡片上就没有基金名 —— 用户看不到自己买的是什么却要按提交，是实质缺陷。
    const q = CONFIRM_VARIANTS[CONFIRM_VARIANTS.length - 1].question
    const card = buildQuestionCards(q)[0]

    expect(card.fields!.map((f) => f.label)).toEqual(['基金名称', '购买金额', '扣款账户'])
    expect(card.fields![0].value).toBe('华夏现金宝货币基金')
    // 补出来的这一行不能是空壳
    expect(card.fields!.every((f) => f.value.trim().length > 0)).toBe(true)
  })
})

describe('交易回执：整段收进回执卡', () => {
  it('无列表符的「键：值」块被整段识别成回执卡', () => {
    const { cards } = splitContentAndCards(BACKEND.receipt)
    const receipt = cards.find((c) => c.title === '交易回执')

    expect(receipt).toBeDefined()
    expect(receipt!.kind).toBe('spec')
    expect(receipt!.fields!.map((f) => f.label)).toEqual([
      '基金名称',
      '购买金额',
      '扣款账户',
      '申购费率',
      '订单编号',
      '订单状态',
    ])
    // 首句做副标题、末句做脚注，正文一个字符不剩（气泡不再画空气泡）
    expect(receipt!.subtitle).toBe('您的基金购买申请已受理。')
    expect(receipt!.footnote).toBe('份额将在 T+1 确认，您可以在持仓中查看该基金。')
  })

  it('回执正文被卡片吃干净，不残留重复文本', () => {
    const { text } = splitContentAndCards(BACKEND.receipt)
    expect(text.trim()).toBe('')
  })

  it('订单状态是英文枚举，渲染层负责中文化（ORDER_STATUS_LABELS）', () => {
    const { cards } = splitContentAndCards(BACKEND.receipt)
    const status = cards[0].fields!.find((f) => f.label === '订单状态')!.value
    expect(status).toBe('ACCEPTED')
    expect(ORDER_STATUS_LABELS[status]).toBe('已受理')
  })

  it('英文回执保留订单号和人民币金额，不用演示美元', () => {
    setActiveLocale('en-US')
    const { cards } = splitContentAndCards(
      'Your fund purchase request has been accepted.\n\n' +
      'Fund: China Universal Blue-chip Steady Blend\n' +
      'Amount: CNY 10000.00\n' +
      'Debit account: Debit card ****1234\n' +
      'Subscription fee rate: 0.12%\n' +
      'Subscription fee: CNY 12.00\n' +
      'Order ID: WP1001\n' +
      'Status: ACCEPTED\n\n' +
      'Units are confirmed on T+1. You can view this fund in your holdings.',
    )
    const receipt = cards.find((c) => c.title === 'Transaction receipt')
    expect(receipt?.fields?.map((f) => f.label)).toEqual([
      'Fund', 'Amount', 'Debit account', 'Subscription fee rate', 'Subscription fee', 'Order ID', 'Status',
    ])
    expect(receipt?.fields?.find((f) => f.label === 'Amount')?.value).toBe('CNY 10000.00')
    expect(receipt?.fields?.find((f) => f.label === 'Order ID')?.value).toBe('WP1001')
    expect(receipt?.fields?.find((f) => f.label === 'Status')?.value).toBe('ACCEPTED')
    expect(receipt?.fields?.find((f) => f.label === 'Subscription fee')?.value).toBe('CNY 12.00')
    setActiveLocale('zh-CN')
  })

  it('产品解读不会被误判成回执（它带列表符且没有订单号）', () => {
    const { cards } = splitContentAndCards(BACKEND.interpret)
    expect(cards.some((c) => c.title === '交易回执')).toBe(false)
    expect(cards.filter((c) => c.kind === 'spec')).toHaveLength(1)
  })

  it('后端修掉费率标签后，费率与费用各自成行、互不串味', () => {
    const { cards } = splitContentAndCards(BACKEND.receiptAfterFeeFix)
    const fields = cards.find((c) => c.title === '交易回执')!.fields!

    const rate = fields.find((f) => f.label === '申购费率')!.value
    const fee = fields.find((f) => f.label === '申购费')!.value

    // 修前这里只有一个「申购费率：12.0」——把 12 元的费用标成 12% 的费率
    expect(rate).toBe('0.12%')
    expect(fee).toBe('12.0 元')
    // 两行都要在，不能只剩一行
    expect(fields.map((f) => f.label)).toContain('申购费率')
    expect(fields.map((f) => f.label)).toContain('申购费')
  })
})

describe('转账金额 → 表单卡（常用档位 + 自定义金额 + 备注）', () => {
  /** 后端原文：`TransferGraphConfig.paramRouterNode` 里那句 */
  const ASK_TRANSFER_AMOUNT = '请问您要转多少金额？'

  it('出 form 卡，而不是独立金额档位卡', () => {
    const [card] = buildQuestionCards(ASK_TRANSFER_AMOUNT)

    expect(card.kind).toBe('form')
    // 关键：档位属于金额输入项，不会把备注字段和一次提交表单拆掉
    expect(card.options).toBeUndefined()
    expect(card.formFields!.map((f) => f.key)).toEqual(['amount', 'purpose'])
  })

  it('金额输入项提供500/1000/5000/10000四个常用档位，同时保留自定义输入', () => {
    const [card] = buildQuestionCards(ASK_TRANSFER_AMOUNT)
    const [amount] = card.formFields!

    expect(amount.quickOptions).toEqual([
      { label: '¥500', value: '500' },
      { label: '¥1,000', value: '1000' },
      { label: '¥5,000', value: '5000' },
      { label: '¥10,000', value: '10000' },
    ])
    expect(amount.placeholder).toBe('请输入转账金额')
    expect(amount.numeric).toBe(true)
  })

  it('金额项带灰色占位提示与「元」单位；备注是选填', () => {
    const [card] = buildQuestionCards(ASK_TRANSFER_AMOUNT)
    const [amount, purpose] = card.formFields!

    expect(amount.placeholder).toBe('请输入转账金额')
    expect(amount.numeric).toBe(true)
    expect(amount.unit).toBe('元')
    expect(amount.required).not.toBe(false)

    expect(purpose.placeholder).toContain('备注')
    expect(purpose.required).toBe(false)
  })

  it('提交模板：不填备注时不会发出一个悬空的冒号', () => {
    const [card] = buildQuestionCards(ASK_TRANSFER_AMOUNT)
    const tpl = card.submitTemplate!

    // 后端 `buildExtractPrompt` 认 amount / purpose 两个字段，发一句话即可
    expect(renderTemplate(tpl, { amount: '500' })).toBe('转账500元')
    expect(renderTemplate(tpl, { amount: '3200', purpose: '房租' })).toBe(
      '转账3200元，备注：房租',
    )
  })

  it('追问原文由卡片标题承载，不再在卡片上方重复一遍', () => {
    const [card] = buildQuestionCards(ASK_TRANSFER_AMOUNT)
    expect(card.title).toBe('填写转账金额')
    expect(card.absorbsQuestion).toBe(true)
  })

  it('「请问您要转给谁？」走收款人卡，不会误判成金额卡', () => {
    const [card] = buildQuestionCards('请问您要转给谁？')
    expect(card.kind).toBe('option')
    expect(card.title).toBe('选择收款人')
    expect(card.customInput).toEqual({
      placeholder: '输入其他收款人姓名',
      submitLabel: '发送',
      label: '或输入其他收款人',
      ariaLabel: '自定义收款人姓名',
    })
  })

  it('基金购买金额给10000元起的档位，并保留自定义输入', () => {
    const [card] = buildQuestionCards(BACKEND.askAmount)

    expect(card.kind).toBe('option')
    expect(card.options!.map((o) => o.value)).toEqual(['10000元', '20000元', '50000元', '100000元'])
    expect(card.options!.map((o) => o.label)).not.toContain('¥1,000')
    expect(card.customInput).toEqual({
      placeholder: '输入自定义金额',
      submitLabel: '确认金额',
      label: '或输入其他金额',
      ariaLabel: '自定义金额',
    })
  })

  it('转账确认环节不受影响（仍走确认卡，不被转账表单抢走）', () => {
    const [card] = buildQuestionCards(
      '请确认以下交易信息：\n转账金额：3200.0 元\n收款人：李*\n\n请完整复述以完成确认',
    )
    expect(card.kind).toBe('spec')
    expect(card.title).toBe('请确认交易信息')
  })

  // 英文界面下，金额档位卡与枚举卡不得混入中文展示文案（机器值 value 保持中文单位）。
  it('英文界面：金额追问卡的标题/副标题/档位角标/自定义输入均为英文，value 仍是机器值', () => {
    setActiveLocale('en-US')
    const [card] = buildQuestionCards(BACKEND.askAmount)
    expect(card.title).toBe('Choose an amount')
    expect(card.subtitle).toBe('You can also type any amount below')
    expect(card.options![0].sublabel).toBe('Min investment')
    expect(card.options![0].badge).toBe('Min investment')
    expect(card.options![0].value).toBe('10000元')
    expect(card.customInput).toEqual({
      placeholder: 'Enter a custom amount',
      submitLabel: 'Confirm amount',
      label: 'Or enter another amount',
      ariaLabel: 'Custom amount',
    })
  })

  it('英文后端的真实基金金额问题按起购金额给档位并支持自定义输入', () => {
    setActiveLocale('en-US')
    const [card] = buildQuestionCards('How much would you like to invest? (Minimum purchase 100 CNY)')
    expect(card.kind).toBe('option')
    expect(card.options?.map(option => option.label)).toEqual(['¥100', '¥200', '¥500', '¥1,000'])
    expect(card.options?.map(option => option.value)).toEqual(['100元', '200元', '500元', '1000元'])
    expect(card.customInput).toMatchObject({ ariaLabel: 'Custom amount', submitLabel: 'Confirm amount' })
    const [retry] = buildQuestionCards('The amount did not pass validation: amount too low. Please enter the purchase amount again.')
    expect(retry.kind).toBe('option')
  })

  it('购买金额档位保留小数起购金额', () => {
    setActiveLocale('en-US')
    const [card] = buildQuestionCards('How much would you like to invest? (Minimum purchase 1,234.56 CNY)')
    expect(card.options?.map(option => option.value)).toEqual(['1234.56元', '2469.12元', '6172.8元', '12345.6元'])
  })

  it('英文界面：枚举卡的中文兜底标题与副标题替换为英文', () => {
    setActiveLocale('en-US')
    const [card] = buildQuestionCards('请选择投资期限：短期、中期、长期')
    expect(card.title).toBe('Choose one')
    expect(card.subtitle).toBe('Pick one to continue')
    const [numbered] = buildQuestionCards('请选择：\n1. 尾号****1234 储蓄卡\n2. 尾号****5678 理财户')
    expect(numbered.title === 'Choose one' || !/[\u4e00-\u9fa5]/.test(numbered.title ?? '')).toBe(true)
  })
})

// ============================================================
// 2026-11-10 双栈展示一致性：后端产品行标准段与账户概览新行
// ============================================================
describe('双栈展示一致性：产品行代码/起购/币种 + 账户行/币种行', () => {
  /** legacy MockBankingService.wealthFilter 夹具分支与 jiuwen renderPayload 的统一行格式 */
  const fixtureWealthLine =
    '为您推荐以下产品：\n' +
    '- 稳健增利A（P-001）: 年化收益3.25%, 风险R2, 起购10000.00元 CNY\n' +
    '- 现金管理B（P-002）: 年化收益1.85%, 风险R1, 起购1.00元 CNY\n'

  it('产品行括号代码优先于本地字典', () => {
    const { cards } = splitContentAndCards(fixtureWealthLine)
    const card = cards.find((c) => c.kind === 'products')
    expect(card).toBeDefined()
    const [p1, p2] = card!.products!
    expect(p1.name).toBe('稳健增利A')
    expect(p1.code).toBe('P-001')
    expect(p2.code).toBe('P-002')
  })

  it('起购金额原样保留（数字归一化千分位，不改单位）', () => {
    const { cards } = splitContentAndCards(fixtureWealthLine)
    const [p1, p2] = cards.find((c) => c.kind === 'products')!.products!
    expect(p1.minInvest).toBe('10,000.00 CNY')
    expect(p2.minInvest).toBe('1.00 CNY')
  })

  it('独立 CNY 段进币种字段', () => {
    const { cards } = splitContentAndCards(
      '- 某产品（P-009）: 年化收益2.00%, 风险R1, 起购100.00元, CNY\n',
    )
    const p = cards.find((c) => c.kind === 'products')!.products![0]
    expect(p.currency).toBe('CNY')
  })

  it('账户概览解析「- 账户：」「- 币种：」两行', () => {
    const text =
      '您的账户综合信息：\n\n【账户余额】\n' +
      '- 账户：尾号****1234 储蓄卡\n- 可用余额：85,300.50元\n- 币种：CNY\n'
    const { cards } = splitContentAndCards(text)
    const card = cards.find((c) => c.kind === 'account')
    expect(card).toBeDefined()
    expect(card!.account!.accountLabel).toBe('尾号****1234 储蓄卡')
    expect(card!.account!.currency).toBe('CNY')
    expect(card!.account!.available).toBe('85,300.50')
  })
})

describe('db-truth 真目录口径（2026-11-10 裁决3）：净值行解析', () => {
  /** db-truth 数据集产品行：真源库无年化列 → 净值口径（后端两栈同一行格式） */
  const truthWealthLine =
    '根据您的风险偏好（稳健），为您推荐以下产品：\n' +
    '- 华夏现金宝货币基金（001051）: 净值1.0234, 风险R1, 起购100.00元 CNY\n' +
    '- 汇添富蓝筹稳健混合（519066）: 净值2.3456, 风险R2, 起购100.00元 CNY\n'

  it('净值段进 yieldText/yieldLabel（数值原样保留）', () => {
    const { cards } = splitContentAndCards(truthWealthLine)
    const card = cards.find((c) => c.kind === 'products')
    expect(card).toBeDefined()
    const [p1] = card!.products!
    expect(p1.name).toBe('华夏现金宝货币基金')
    expect(p1.yieldLabel).toBe('净值')
    expect(p1.yieldText).toBe('1.0234')
    expect(p1.riskLevel).toBe('R1')
    expect(p1.minInvest).toBe('100.00 CNY')
    expect(p1.currency).toBeUndefined()
  })

  it('净值行被识别为产品行（无年化前缀也成立）', () => {
    const { cards } = splitContentAndCards(truthWealthLine)
    const card = cards.find((c) => c.kind === 'products')
    expect(card!.products!.length).toBe(2)
    expect(card!.products![1].code).toBe('519066')
  })
})
