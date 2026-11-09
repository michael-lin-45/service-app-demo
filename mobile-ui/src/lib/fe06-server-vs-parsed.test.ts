import { describe, expect, it } from 'vitest'
import { splitContentAndCards } from './richParse'
import type { RichCard } from '../types/chat'

/**
 * `FE-06` 的"同句两路"离线对照（详设 79 §14.1 的 A1、§13-P-87/P-97）。
 *
 * 要证的不是"解析器能用"，而是**同一份正文、同一个 intent 下，两条来源互斥且可分别断言**：
 *   带 serverCards → 卡片字段取自结构量，正文一字不消费；
 *   不带 serverCards → 走既有 parser，卡片字段取自正文，且这两条**永远不会同时成立**。
 *
 * 两条腿用**两个不同的金额**（结构里 12,800.50 / 正文里 328,650.00），
 * 这样"取错来源"一定会红，而不是靠 `toBeDefined()` 空转。
 *
 * 边界（如实写着，别让后人误读）：本文件只补 A1 这一半组件证据。
 * `FE-06` 整行仍要 §14.1 的 A2 页面腿（真实打开业务 UI + 预检通过）才算签掉。
 */

/** 与 richParse.test.ts 的 BACKEND.accountQuery 同一段：后端账户综合查询原文（逐字）。 */
const BALANCE_TEXT =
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
  '- 2026年08月：收入 15000.00元（工资15,000+奖金200），支出 8560.00元，净收入 7310.00元'

/** 载体（Jiuwen 高码）这一路下发的结构卡形状：`source` 由后端给出与否都要能落定。 */
const SERVER_CARD = {
  kind: 'account',
  title: '当前账户',
  account: { total: '12,800.50', totalLabel: '当前账户（CNY）' },
  actions: [{ label: '刷新余额', send: '查我的余额' }],
} as unknown as RichCard

describe('FE-06 同句两路：server 结构卡 与 前端解析 互斥', () => {
  it('带 serverCards：卡片字段取自结构量，来源一律 server', () => {
    const { text, cards } = splitContentAndCards(BALANCE_TEXT, {
      intent: 'account',
      serverCards: [SERVER_CARD],
    })
    expect(cards).toHaveLength(1)
    expect(cards[0].source).toBe('server')
    expect(cards[0].account?.total).toBe('12,800.50')
    expect(text).toBe(BALANCE_TEXT)
  })

  it('不带 serverCards：走既有 parser，卡片字段取自正文，来源一律 parsed', () => {
    const { text, cards } = splitContentAndCards(BALANCE_TEXT, { intent: 'account' })
    const account = cards.find((c) => c.kind === 'account')
    expect(account).toBeDefined()
    expect(account!.source).toBe('parsed')
    expect(account!.account?.total).toBe('328,650.00')
    // 解析路径必然吃掉被卡片消费的行，否则就是"卡片没渲染出来"的空转断言
    expect(text).not.toBe(BALANCE_TEXT)
    expect(text).not.toContain('328650.00元')
  })

  it('两路来源互斥：同一句正文里不会同时出现 server 与 parsed 两种卡', () => {
    const withServer = splitContentAndCards(BALANCE_TEXT, { intent: 'account', serverCards: [SERVER_CARD] })
    const without = splitContentAndCards(BALANCE_TEXT, { intent: 'account' })
    const src = (r: { cards: RichCard[] }) => Array.from(new Set(r.cards.map((c) => c.source ?? 'parsed')))
    expect(src(withServer)).toEqual(['server'])
    expect(src(without)).toEqual(['parsed'])
    // 金额不同 = 两条腿各自真的取自自己的来源，不是同一份卡被复制两遍
    expect(withServer.cards[0].account?.total).not.toBe(
      without.cards.find((c) => c.kind === 'account')?.account?.total,
    )
  })

  it('反向控制：serverCards 给空数组必须落回 parser（分支看的是非空，不是键在不在）', () => {
    const { cards } = splitContentAndCards(BALANCE_TEXT, { intent: 'account', serverCards: [] })
    expect(cards.length).toBeGreaterThan(0)
    expect(cards.every((c) => c.source === 'parsed')).toBe(true)
  })

  it('反向控制：结构卡不得被正文重复渲染成第二张同 kind 卡', () => {
    const { cards } = splitContentAndCards(BALANCE_TEXT, { intent: 'account', serverCards: [SERVER_CARD] })
    expect(cards.filter((c) => c.kind === 'account')).toHaveLength(1)
    expect(cards[0].actions).toEqual([{ label: '刷新余额', send: '查我的余额' }])
  })
})
