/**
 * richParse —— 把后端的**纯文本**答复解析成结构化富卡片。
 *
 * 背景：后端（`MockBankingService` / LangGraph L2 子图）当前只下发文本，
 * 例如推荐列表长这样：
 * ```
 * 根据您的风险偏好（稳健），为您推荐以下产品：
 * - 稳利宝稳健版: 年化收益3.5%, 中低风险, 灵活申赎
 * - 汇添富稳健债券: 年化收益3.8%, 中低风险, 锁定3个月
 * ```
 * 账户查询长这样：
 * ```
 * 【账户余额】
 * - 总资产：328650.00元
 * - 可用余额：78650.00元
 * ```
 *
 * 本模块负责把这些文本**就地升级**成卡片，同时把已被卡片消费掉的行从
 * Markdown 正文里剔除，避免"文字 + 卡片"重复展示同一份信息。
 *
 * 设计约束：
 *  1. **不编造事实**。所有数字（收益率、金额、期限）一律来自后端文本；
 *     前端字典（`data/productMeta.ts`）只补视觉层（配色、图标、标签）。
 *  2. **失败即降级**。任何一段解析不出来，就原样保留文本，绝不吞掉内容。
 *  3. **可被协议取代**。若后端在事件里直接带 `cards`，调用方应优先使用，
 *     本模块自动让位（见 `splitContentAndCards` 的 `serverCards` 参数）。
 */

import type {
  AccountSummary,
  CardAction,
  OptionItem,
  ProductItem,
  RichCard,
} from '../types/chat'
import { findAccountByLast4 } from './accountsApi'
import { BUY_AMOUNT_PRESETS, metaForProduct, riskMeta } from '../data/productMeta'
import { getActiveLocale } from './locale'

function englishUi(): boolean {
  return getActiveLocale() === 'en-US'
}

/** 产品类型的中英文展示；英文 UI 下不把「基金/理财」等中文类型混进界面 */
const TYPE_LABEL_EN: Record<string, string> = {
  理财: 'Wealth',
  基金: 'Fund',
  股票: 'Stock',
  保险: 'Insurance',
  黄金: 'Gold',
  存款: 'Deposit',
  其他: 'Other',
}

function productTypeLabel(type: string | undefined, en: boolean): string | undefined {
  if (!type) return undefined
  return en ? TYPE_LABEL_EN[type] ?? type : type
}

// ============================================================
// 文本工具
// ============================================================

/** 去掉 Markdown 行内标记，便于纯文本匹配 */
function stripMdInline(s: string): string {
  return s
    .replace(/\*\*(.+?)\*\*/g, '$1')
    .replace(/__(.+?)__/g, '$1')
    .replace(/`([^`]+)`/g, '$1')
    .trim()
}

/** `328650.00元` → `328,650.00`（保留单位后缀以外的部分），并剥离后缀 */
function splitUnit(raw: string): { num: string; unit: string } {
  const m = raw.match(/^([\d,]+(?:\.\d+)?)\s*(.*)$/)
  if (!m) return { num: raw, unit: '' }
  return { num: m[1].replace(/,/g, ''), unit: m[2].trim() }
}

/** 给数字加千分位；非数字原样返回 */
export function formatNumber(raw: string): string {
  const { num } = splitUnit(raw)
  const n = Number(num)
  if (!Number.isFinite(n)) return raw
  const [int, dec] = num.split('.')
  const withSep = int.replace(/\B(?=(\d{3})+(?!\d))/g, ',')
  return dec ? `${withSep}.${dec}` : withSep
}

/** `年化收益3.5%` → `{ value: '3.5', unit: '%' }`；区间保留为 `3.0~3.8` */
function splitYield(text: string): { value: string; unit: string } {
  const m = text.match(/([\d.]+(?:\s*~\s*[\d.]+)?)\s*%/)
  if (!m) return { value: text, unit: '' }
  return { value: m[1].replace(/\s*~\s*/, '~'), unit: '%' }
}

// ============================================================
// 词表
// ============================================================

/** 风险标签必须按长度降序匹配，否则「中低风险」会被「低风险」抢先命中 */
const RISK_LABELS = [
  '中低风险',
  '中高风险',
  '极低风险',
  '低风险',
  '中风险',
  '高风险',
  'R1',
  'R2',
  'R3',
  'R4',
  'R5',
  'Medium-high risk',
  'Medium-low risk',
  'Very low risk',
  'High risk',
  'Medium risk',
  'Low risk',
] as const

/** 期限 / 流动性表达 */
const TERM_PATTERNS = [
  /灵活申赎/,
  /灵活交易/,
  /随时可取/,
  /长期持有/,
  /定投/,
  /隔夜/,
  /锁定\s*\d+\s*[个月年日]/,
  /已停售/,
  /暂停申购/,
  /T\+\d+\s*到账/,
  /^\d+\s*[个月年日]+$/,
  /Flexible subscription and redemption/,
  /Flexible trading/,
  /Long-term holding/,
  /Regular investment plan/,
  /Redeem anytime/,
  /Overnight/,
  /\d+-month lockup/,
  /\d+-year lockup/,
  /3-to-6-month lockup/,
  /Closed to new subscriptions/,
]

/**
 * 规格字段名（产品解读 / 风险评估结果里的「键」）。
 * 用后缀匹配以覆盖后端可能新增的字段，同时避免把产品名误判成规格键
 * —— 产品名不会以「代码/类型/等级/收益率/期限/金额/费率/资产/人群/机制/评分」结尾。
 */
const SPEC_KEY_SUFFIX = /(代码|类型|等级|收益率|期限|金额|费率|资产|人群|机制|评分|稳定性|经验|承受力|建议|定位|标的|净值|水平|评估|特征)$/
const SPEC_KEY_EN = /(?:^Code$|^Type$|^Risk$|Return$|^Term$|^Fee$|Investment$|^Assets$|Unit$|Level$|Assessment$|Characteristics$)/i

/** 后端 `wealthFilter` 里出现过的收益率表达式前缀 */
const YIELD_PREFIX = /年化(?:收益|股息|利率|回报)|Annualized Return/i
/** db-truth 真目录产品行收益口径：值内含 `净值2.3456` 段（真源库无年化列，2026-11-10 裁决3） */
const NAV_PREFIX = /净值\s*[\d.]+/

// ============================================================
// 行级识别
// ============================================================

interface BulletLine {
  /** 在原文中的行号 */
  index: number
  /** 键（冒号左侧） */
  key: string
  /** 值（冒号右侧） */
  value: string
}

/** 匹配 `- 键: 值` / `- 键：值`（也接受 * + 与缩进） */
const BULLET_RE = /^\s*[-*+•]\s*(.+?)\s*[：:]\s*(.+?)\s*$/

function asBullet(rawLine: string, index: number): BulletLine | null {
  const m = stripMdInline(rawLine).match(BULLET_RE)
  if (!m) return null
  return { index, key: m[1].trim(), value: m[2].trim() }
}

function isSpecBullet(b: BulletLine): boolean {
  return SPEC_KEY_SUFFIX.test(b.key) || SPEC_KEY_EN.test(b.key)
}

/** 产品行：键不是规格字段，且值里含「年化收益/股息」这类收益率表达或净值口径 */
function isProductBullet(b: BulletLine): boolean {
  if (isSpecBullet(b)) return false
  if (YIELD_PREFIX.test(b.value)) return true
  if (NAV_PREFIX.test(b.value.trim())) return true
  // 无「年化」但值里同时出现风险等级与期限，也认为是产品行
  const hasRisk = RISK_LABELS.some((r) => b.value.includes(r))
  const hasTerm = TERM_PATTERNS.some((re) => re.test(b.value))
  return hasRisk && hasTerm
}

// ============================================================
// 产品行 → ProductItem
// ============================================================

/**
 * 对比按钮载荷：可读名称 + 稳定代码列表。
 *
 * - 文本供人阅读/模型理解；`productCodes` 是结构化身份，供两个后端确定性消费（代码不参与翻译）。
 * - 选择范围固定为**最多两款**（与后端契约一致）；超出时文本显式提示「已取前两款」。
 */
function buildComparePayload(products: ProductItem[]): { text: string; productCodes?: string[] } {
  const picked = products.slice(0, 2)
  const identity = (p: ProductItem) => (p.code ? `${p.name}(${p.code})` : p.name)
  const joined = picked.map(identity)
  const note = products.length > picked.length ? (englishUi() ? ' (first two selected)' : '（已取前两款）') : ''
  const text = (englishUi() ? `Compare ${joined.join(' and ')}.` : `对比一下${joined.join('和')}`) + note
  const productCodes = picked.map((p) => p.code).filter((c): c is string => !!c)
  return { text, productCodes: productCodes.length ? productCodes : undefined }
}

/** 购买能力文案 → 稳定代码（兼容只下发文案的旧后端；代码优先，不做类型推导）。 */
const CAPABILITY_BY_LABEL: Record<string, string> = {
  可在线购买: 'PURCHASABLE',
  仅展示: 'DISPLAY_ONLY',
  停售: 'OFF_SALE',
  停售或暂停申购: 'OFF_SALE',
  需进一步选择: 'NEED_CHOICE',
  不支持在线购买: 'NOT_SUPPORTED_ONLINE',
  'Available online': 'PURCHASABLE',
  'Display only': 'DISPLAY_ONLY',
  'Off sale': 'OFF_SALE',
  'Off sale or suspended': 'OFF_SALE',
  'Needs selection': 'NEED_CHOICE',
  'Not available online': 'NOT_SUPPORTED_ONLINE',
}

function parseProductBullet(b: BulletLine): ProductItem | null {
  // 键形如 `稳健增利A（P-001）` / `华夏现金宝（001051）`：括号里是后端给出的产品代码。
  // 后端代码优先于前端本地字典（metaForProduct）——双栈同一套展示，代码以答案文本为准。
  const keyMatch = b.key.match(/^(.+?)\s*[（(]([^（）()]+)[）)]$/)
  const name = (keyMatch ? keyMatch[1] : b.key).trim()
  const backendCode = keyMatch ? keyMatch[2].trim() : undefined
  if (!name) return null

  const segments = b.value
    .split(/[,，;；]/)
    .map((s) => s.trim())
    .filter(Boolean)

  const product: ProductItem = { name, tags: [], onSale: true }

  for (const seg of segments) {
    // 收益率
    const codeMatch = seg.match(/^(?:产品代码|代码|Code)\s*:?\s*([A-Za-z0-9_-]+)$/i)
    if (codeMatch && !product.code) {
      product.code = codeMatch[1]
      continue
    }
    // 购买能力（后端下发 `CODE(本地化文案)`，前端只按字段显示入口；不再按类型自行推导）
    const capabilityMatch = seg.match(/^(?:购买能力|购买状态|Purchase availability)\s*:?\s*(.+)$/i)
    if (capabilityMatch && !product.purchaseCapability) {
      const raw = capabilityMatch[1].trim()
      const coded = raw.match(/^([A-Z_]+)(?:\((.+)\))?$/)
      if (coded) {
        product.purchaseCapability = coded[1]
        product.purchaseCapabilityLabel = coded[2]?.trim() ?? CAPABILITY_BY_LABEL[coded[1]] ?? coded[1]
      } else {
        product.purchaseCapability = CAPABILITY_BY_LABEL[raw]
        product.purchaseCapabilityLabel = raw
      }
      if (product.purchaseCapability) {
        product.buyEnabled = product.purchaseCapability === 'PURCHASABLE'
      }
      continue
    }
    const typeMatch = seg.match(/^Type\s+(.+)$/i)
    if (typeMatch && !product.type) {
      product.type = typeMatch[1] as ProductItem['type']
      continue
    }

    const yieldMatch = seg.match(/(年化(?:收益|股息|利率|回报)|Annualized Return)\s*([\d.]+\s*%?(?:\s*~\s*[\d.]+\s*%?)?[^,，]*)/i)
    if (yieldMatch && !product.yieldText) {
      const { value, unit } = splitYield(seg)
      product.yieldText = unit ? `${value}${unit}` : value
      product.yieldLabel = yieldMatch[1]
      if (/浮动/.test(seg)) product.tags!.push('浮动收益')
      continue
    }

    // 单位净值（db-truth 真目录口径，2026-11-10 裁决3）：`净值2.3456` —— 数值原样保留
    const navMatch = seg.match(/^净值\s*([\d.]+)$/)
    if (navMatch && !product.yieldText) {
      product.yieldText = navMatch[1]
      product.yieldLabel = '净值'
      continue
    }

    // 起购金额：`起购10000.00元 CNY`（后端产品行标准段；值必须原样保留，不得改写单位）
    const minInvestMatch = seg.match(/^起购\s*([\d,]+(?:\.\d+)?)\s*元?\s*(CNY|USD|EUR|GBP|JPY|HKD)?$/)
    if (minInvestMatch && !product.minInvest) {
      product.minInvest = formatNumber(minInvestMatch[1]) + (minInvestMatch[2] ? ` ${minInvestMatch[2]}` : '')
      continue
    }

    // 币种：独立 `CNY` 段（无「起购」前缀时也认）
    if (/^(CNY|USD|EUR|GBP|JPY|HKD)$/.test(seg) && !product.currency) {
      product.currency = seg
      continue
    }

    // 风险等级
    const risk = RISK_LABELS.find((r) => seg.includes(r))
    if (risk && !product.riskLabel) {
      if (/^R\d$/.test(risk)) {
        product.riskLevel = risk
      } else {
        product.riskLabel = risk
        product.riskLevel = riskMeta(risk).level
      }
      continue
    }

    // 期限 / 流动性
    const term = TERM_PATTERNS.find((re) => re.test(seg))
    if (term && !product.term) {
      if (/停售|暂停申购/.test(seg)) {
        product.onSale = false
        product.tags!.push(seg)
        continue
      }
      product.term = seg
      continue
    }

    // 其余段落视为赛道 / 卖点标签
    const cleaned = seg.replace(/(赛道|板块|方向)$/, '')
    if (cleaned) product.tags!.push(cleaned)
  }

  // 用前端字典补视觉层：类型、图标、资产标签（不覆盖后端给的任何数字）
  const meta = metaForProduct(name, product.code)
  if (meta.type && !product.type) product.type = meta.type
  if (meta.tags?.length) {
    product.tags = Array.from(new Set([...product.tags!, ...meta.tags]))
  }
  // 后端括号代码优先，其次本地字典
  if (backendCode && !product.code) product.code = backendCode
  if (meta.code && !product.code) product.code = meta.code

  return product
}

// ============================================================
// 账户概览
// ============================================================

/** `【板块名】` / `[Section]` 切段（英文模板用方括号） */
function splitSections(text: string): Array<{ title: string | null; lines: string[] }> {
  const out: Array<{ title: string | null; lines: string[] }> = []
  let current: { title: string | null; lines: string[] } = { title: null, lines: [] }
  for (const raw of text.split('\n')) {
    const line = raw.trim()
    const heading = line.match(/^(?:【(.+?)】|\[(.+?)\])$/)
    if (heading) {
      if (current.lines.length || current.title) out.push(current)
      current = { title: heading[1] ?? heading[2], lines: [] }
      continue
    }
    current.lines.push(line)
  }
  if (current.lines.length || current.title) out.push(current)
  return out
}

function parseAccountSummary(text: string): { account: AccountSummary; consumedIndexes: number[]; english: boolean } | null {
  const chinese = text.includes('总资产') || text.includes('可用余额')
  const english = /total assets|available balance/i.test(text)
  if (!chinese && !english) return null

  const account: AccountSummary = {}
  const consumed: number[] = []
  const rawLines = text.split('\n')

  const pick = (labelPattern: RegExp) => {
    for (let i = 0; i < rawLines.length; i++) {
      const b = asBullet(rawLines[i], i)
      if (!b) continue
      if (!labelPattern.test(b.key)) continue
      const { num, unit } = splitUnit(b.value.replace(/^CNY\s+/i, ''))
      const money = unit.includes('元') || !unit || /^CNY\s+/i.test(b.value)
      if (!money) continue
      return { num, i }
    }
    return null
  }

  const total = pick(english && !chinese ? /^total assets$/i : /^总资产$/)
  const available = pick(english && !chinese ? /^available balance$/i : /^可用余额$/)
  const frozen = pick(english && !chinese ? /^frozen/i : /^(冻结\/持仓金额|冻结金额|持仓金额)$/)

  // 币种行：`- 币种：CNY`（2026-11-10 双栈展示一致性：账户区显式输出币种）
  const currencyMatch = rawLines.map((l, i) => ({ b: asBullet(l, i), i })).find(
    ({ b }) => b && /^币种$/.test(b.key),
  )
  if (currencyMatch?.b) {
    account.currency = currencyMatch.b.value
    consumed.push(currencyMatch.i)
  }

  // 账户行：`- 账户：尾号****1234 储蓄卡`（非金额 bullet，单独取）
  const accountLineMatch = rawLines.map((l, i) => ({ b: asBullet(l, i), i })).find(
    ({ b }) => b && /^(账户|account)$/i.test(b.key),
  )
  if (accountLineMatch?.b) {
    account.accountLabel = accountLineMatch.b.value
    consumed.push(accountLineMatch.i)
  }

  if (total) {
    account.total = formatNumber(total.num)
    account.totalLabel = english && !chinese ? 'Total assets (CNY)' : '总资产 (元)'
    consumed.push(total.i)
  }
  if (available) {
    account.available = formatNumber(available.num)
    // 后端只对「当前演示默认账户」产出可用余额，标签写清范围，不能被读成全部账户
    account.availableLabel = englishUi() ? 'Default debit card available balance' : '默认储蓄卡可用余额'
    consumed.push(available.i)
  }
  if (frozen) {
    account.frozen = formatNumber(frozen.num)
    consumed.push(frozen.i)
  }

  // ---- 持仓明细 ----
  const sections = splitSections(text)
  const holdingSection = sections.find((s) => s.title && /(持仓|holdings)/i.test(s.title))
  if (holdingSection) {
    const breakdowns: AccountSummary['breakdowns'] = []
    for (const line of holdingSection.lines) {
      if (!line) continue
      const b = asBullet(line, -1)
      if (!b) continue
      // 英文模板写成 `CNY 85000.00`，数值前有币种前缀
      const { num, unit } = splitUnit(b.value.replace(/^CNY\s+/i, ''))
      if (!Number.isFinite(Number(num))) continue
      // 括号内的补充说明（如「稳利宝5万、汇添富7万」）变成 hint
      const hintMatch = b.value.match(/[（(](.+?)[）)]/)
      breakdowns.push({
        label: b.key,
        value: formatNumber(num) + (unit.includes('元') ? '' : ''),
        hint: hintMatch ? hintMatch[1] : undefined,
      })
      consumed.push(rawLines.findIndex((l) => l.trim() === line))
    }
    if (breakdowns.length) account.breakdowns = breakdowns
  }

  // ---- 近 N 月收支 ----
  const cashflowSection = sections.find((s) => s.title && /(应收|收支|现金流|账单|cash flow|cashflow)/i.test(s.title))
  if (cashflowSection) {
    const cashflow: NonNullable<AccountSummary['cashflow']> = []
    for (const line of cashflowSection.lines) {
      if (!line) continue
      const b = asBullet(line, -1)
      if (!b) continue
      // 形如 `2026年06月：收入 15000.00元（...），支出 8560.00元，净收入 6440.00元`
      const income = b.value.match(/收入\s*([\d,]+(?:\.\d+)?)/)
      const expense = b.value.match(/支出\s*([\d,]+(?:\.\d+)?)/)
      const net = b.value.match(/净收入\s*([\d,]+(?:\.\d+)?)/)
      if (!income || !expense) continue
      if (/合计|月均|储蓄率/.test(b.key)) continue
      cashflow.push({
        label: b.key,
        income: formatNumber(income[1]),
        expense: formatNumber(expense[1]),
        net: net ? formatNumber(net[1]) : formatNumber(String(Number(income[1].replace(/,/g, '')) - Number(expense[1].replace(/,/g, '')))),
      })
      consumed.push(rawLines.findIndex((l) => l.trim() === line))
    }
    if (cashflow.length) account.cashflow = cashflow
  }

  // ---- 汇总 KPI：3个月合计 / 月均 / 储蓄率 ----
  const kpis: NonNullable<AccountSummary['kpis']> = []
  for (let i = 0; i < rawLines.length; i++) {
    const b = asBullet(rawLines[i], i)
    if (!b) continue
    if (/^(3个月合计|近3个月合计)$/.test(b.key)) {
      const net = b.value.match(/净收入\s*(-?[\d,]+(?:\.\d+)?)/)
      if (net) {
        kpis.push({ label: '3个月净收入', value: formatNumber(net[1]), tone: net[1].startsWith('-') ? 'down' : 'up' })
        consumed.push(i)
      }
    } else if (/^月均收入$/.test(b.key)) {
      kpis.push({ label: '月均收入', value: formatNumber(splitUnit(b.value).num), tone: 'up' })
      consumed.push(i)
    } else if (/^月均支出$/.test(b.key)) {
      kpis.push({ label: '月均支出', value: formatNumber(splitUnit(b.value).num), tone: 'down' })
      consumed.push(i)
    } else if (/^储蓄率$/.test(b.key)) {
      kpis.push({ label: '储蓄率', value: b.value.replace(/^[^\d.]+/, '') })
      consumed.push(i)
    }
  }
  if (kpis.length) account.kpis = kpis

  // 只要拿到了总资产或可用余额，就认为解析成功
  if (!account.total && !account.available) return null
  return { account, consumedIndexes: consumed.filter((i) => i >= 0), english: english && !chinese }
}

// ============================================================
// 无列表符的「键：值」块 —— 交易确认 / 交易回执
// ============================================================

/**
 * 匹配**行首没有列表符**的 `键：值` 行，例如：
 * ```
 * 基金名称：华夏现金宝货币基金
 * **购买金额**: 10000.0 元
 * ```
 *
 * 后端在「交易确认」与「交易回执」两处用的是这种形态（不是 `- 键: 值`），
 * `BULLET_RE` 要求行首有 `[-*+•]`，因此这两段此前**完全没被卡片化**。
 *
 * 收紧条件以避免误伤普通句子：键长 2–12、不含标点与强调符、冒号后必须真有值。
 * 另外调用方还会要求「同一段里至少 3 行 + 命中回执信号」才成卡。
 */
const BARE_KV_RE = /^(?:\*\*|__)?([^：:，。；、!?！？*_]{2,24})(?:\*\*|__)?\s*[：:]\s*(\S.*)$/

/**
 * 还原「字面量的转义换行」。
 *
 * 后端的确认追问文案来自 prompt 模板 `"请确认…：\n{字段}\n请完整复述…"`，
 * 而大模型**有时候会把模板里的 `\n` 原样抄出来**（真的反斜杠 + n，而不是换行符）。
 * 一旦如此，按行切分的解析全部失效 —— 确认卡认不出来，还会连累兜底规则
 * 从「请完整复述基金名称、购买金额…」里抠出两个不存在的选项。
 *
 * ⚠️ 只在「整段不含真换行」时才动手（说明它确实是被压平的一行），
 * 否则正文里正常的 `C:\notes` 这类路径会被误改成换行。
 */
export function normalizeEscapedNewlines(s: string): string {
  if (!s || s.includes('\n')) return s
  return s.replace(/\\+r\\+n|\\+n|\\+r/g, '\n')
}

/**
 * 行首装饰符 —— LLM 生成确认文案时爱加的花样，实测出现过：
 * `• 基金名称:` / `✅ 基金名称：` / `- 基金名称:` / `1. 基金名称：`
 *
 * 这些不是「列表项」，而是**同一份键值表的装饰**，解析前必须剥掉：
 * 不剥的话标签会变成「✅ 基金名称」渲染到卡片上，
 * 或者（`• ` 这种）整行被当成列表项跳过，一路导致确认卡完全不成卡。
 */
const LEADING_DECOR_RE = /^\s*(?:[-*+•·▪◦‣]|✅|✔️?|☑️?|🔹|🔸|🔸|👉|⭐|\d{1,2}\s*[.、)）])\s*/

/** 抽出所有 `键：值` 行（保留行号，便于调用方消费原文） */
function parseBareKV(lines: string[]): Array<{ label: string; value: string; line: number }> {
  const out: Array<{ label: string; value: string; line: number }> = []
  lines.forEach((raw, i) => {
    // 先剥 Markdown 强调（`**名称**`），再剥行首装饰符，最后才做键值匹配
    const t = stripMdInline(raw).replace(LEADING_DECOR_RE, '')
    if (!t) return
    const m = t.match(BARE_KV_RE)
    if (!m) return
    const label = m[1].trim()
    const value = m[2].trim()
    if (label && value) out.push({ label, value, line: i })
  })
  return out
}

function purchaseLabel(label: string): string {
  if (/基金名称|产品名称|^fund(?:\s+name)?$/i.test(label)) return 'Fund'
  if (/基金代码|^fund code$/i.test(label)) return 'Fund code'
  if (/预计份额|^estimated units$/i.test(label)) return 'Estimated units'
  if (/购买金额|^amount$|^purchase amount$/i.test(label)) return 'Amount'
  if (/扣款账户|^debit account$/i.test(label)) return 'Debit account'
  if (/申购费率|fee rate/i.test(label)) return 'Subscription fee rate'
  if (/^申购费$|^subscription fee$/i.test(label)) return 'Subscription fee'
  if (/订单(编号|号)$|^order id$/i.test(label)) return 'Order ID'
  if (/订单状态|^status$/i.test(label)) return 'Status'
  if (/净值|^nav$/i.test(label)) return 'NAV'
  if (/风险等级|^risk$/i.test(label)) return 'Risk'
  return label
}

/**
 * 英文 UI 下的基金引用。后端确认预览有时仍下发中文品名（LLM 生成的那句 `_question`
 * 会绕过 `projectPurchasePreview`），此时按代码投影成 `fund <code>`，
 * 避免中文品名混进英文句子；没有代码时保留原文，不编造英文名。
 */
function englishFundRef(name: string): string {
  const cleaned = name.replace(/[（(][^）)]*[）)]/g, '').replace(/\s+/g, ' ').trim()
  if (!/[\u4e00-\u9fff]/.test(cleaned)) return cleaned
  const code = metaForProduct(cleaned).code
  return code ? `fund ${code}` : cleaned
}

function purchaseValue(label: string, value: string): string {
  if (/基金名称|产品名称|^fund(?:\s+name)?$/i.test(label) && /[\u4e00-\u9fff]/.test(value)) {
    const code = metaForProduct(value).code
    if (code) return `Fund ${code}`
  }
  const last4 = value.match(/(\d{4})/)?.[1]
  if (/储蓄卡/.test(value) && last4) return `Debit card ****${last4}`
  if (/理财户/.test(value) && last4) return `Wealth account ****${last4}`
  if (/金额|amount|费/i.test(label) && /元/.test(value)) return `CNY ${value.replace(/元/g, '').trim()}`
  return value.replace(/黄金/g, 'Gold').replace(/稳利宝稳健版/g, 'Steady Gain Balanced')
}

function purchaseProse(text: string): string {
  if (!englishUi()) return text
  return text
    .replace('您的基金购买申请已受理。', 'Your fund purchase request has been accepted.')
    .replace('份额将在 T+1 确认，您可以在持仓中查看该基金。', 'Units are confirmed on T+1. You can view this fund in your holdings.')
    .replace(/黄金/g, 'Gold')
    .replace(/稳利宝稳健版/g, 'Steady Gain Balanced')
}

/** 订单状态 → 中文徽章 */
export const ORDER_STATUS_LABELS: Record<string, string> = {
  ACCEPTED: '已受理',
  PROCESSING: '处理中',
  COMPLETED: '已完成',
  FAILED: '未成功',
  CANCELLED: '已撤销',
}

/** 从 `尾号****5678 理财户` / `****1234` 里抠出后四位 */
function last4Of(raw: string): string | null {
  const m = raw.match(/(\d{3,4})(?!.*\d)/)
  return m ? m[1] : null
}

export interface ReceiptParse {
  card: RichCard
  /** 已被卡片消费的行号 */
  consumed: number[]
}

/**
 * 解析**交易回执**（`formatResultNode` 的成交输出）。
 *
 * 原文：
 * ```
 * 您的基金购买申请已受理。
 *
 * 基金名称：华夏现金宝货币基金
 * 购买金额：10000.0 元
 * 扣款账户：尾号****5678 理财户
 * 申购费率：12.0
 * 订单编号：ORD-edee24ea
 * 订单状态：ACCEPTED
 *
 * 份额将在 T+1 确认，您可以在持仓中查看该基金。
 * ```
 *
 * 首句成为卡片副标题、末句成为脚注、中间键值行进字段表，正文整段收起。
 * 认定条件收紧为「同时出现订单编号与订单状态」，避免把普通键值段落误判成回执。
 */
export function parseReceipt(content: string): ReceiptParse | null {
  const lines = normalizeEscapedNewlines(content).split('\n')
  const fields = parseBareKV(lines)
  if (fields.length < 3) return null

  const labels = fields.map((f) => f.label)
  const hasOrderId = labels.some((l) => /订单(编号|号)$|^order id$/i.test(l))
  const hasStatus = labels.some((l) => /状态$|^status$/i.test(l))
  if (!hasOrderId || !hasStatus) return null

  const first = fields[0].line
  const last = fields[fields.length - 1].line

  // 字段块紧邻的上一行 / 下一行非空文本，分别是结论句与后续说明
  let head = -1
  for (let i = first - 1; i >= 0; i--) if (lines[i].trim()) { head = i; break }
  let tail = -1
  for (let i = last + 1; i < lines.length; i++) if (lines[i].trim()) { tail = i; break }

  const consumed = [...fields.map((f) => f.line), ...[head, tail].filter((i) => i >= 0)]

  return {
    consumed,
    card: {
      kind: 'spec',
      title: englishUi() ? 'Transaction receipt' : '交易回执',
      subtitle: head >= 0 ? purchaseProse(stripMdInline(lines[head])) : undefined,
      fields: fields.map((f) => ({
        label: englishUi() ? purchaseLabel(f.label) : f.label,
        value: englishUi() ? purchaseValue(f.label, f.value) : f.value,
      })),
      footnote: tail >= 0 ? purchaseProse(stripMdInline(lines[tail])) : undefined,
      source: 'parsed',
    },
  }
}

/** 确认类追问的信号词 —— 命中后优先走确认卡，避免被「金额」规则抢走 */
const CONFIRM_SIGNAL = /(请确认|确认以下|核对|复述|please confirm|confirm this purchase)/i

/**
 * 解析**交易确认**追问（`buildConfirmationPrompt` 的输出）→ 确认卡。
 *
 * 后端要求用户「**完整复述**基金名称、购买金额和扣款账户尾号」，即让用户手打一串
 * 基金全名 + 金额 + 卡号。本函数把复述文本**直接拼好**挂到按钮上，
 * 用户点一下即可提交 —— 这正是「枚举/可确定的值不该让用户手输」的落地。
 *
 * @returns 确认卡；非确认类追问返回 null
 */
export function parseConfirmation(question: string): RichCard | null {
  if (!CONFIRM_SIGNAL.test(question)) return null

  // 上游可能把模板里的 `\n` 按字面发过来，先还原成真换行再按行解析
  const lines = normalizeEscapedNewlines(question).split('\n')
  const fields = parseBareKV(lines)
  if (fields.length < 2) return null

  const pick = (re: RegExp) => fields.find((f) => re.test(f.label))?.value
  const en = englishUi()

  // Demo transfers have an explicit binary decision from the bank workflow.
  // Keep this narrow so a purchase confirmation still uses its existing
  // three-field repeat-and-submit contract.
  const recipientRaw = pick(/收款人|^recipient$/i)
  const transferAmountRaw = pick(/转账金额|^transfer amount$/i)
  const demoTransferPrompt = /demo\s+transfer|模拟转账/i.test(question)
  const plainTransferPrompt = /(?:this|the)\s+transfer|本次转账/i.test(question)
  if ((demoTransferPrompt || plainTransferPrompt) && recipientRaw?.trim() && transferAmountRaw?.trim()) {
    return {
      kind: 'spec',
      title: en
        ? demoTransferPrompt
          ? 'Confirm demo transfer'
          : 'Confirm transfer'
        : demoTransferPrompt
          ? '确认模拟转账'
          : '确认转账',
      subtitle: en
        ? demoTransferPrompt
          ? 'Review the recipient and amount, then confirm or cancel this demo transfer.'
          : 'Review the recipient and amount, then confirm or cancel this transfer.'
        : demoTransferPrompt
          ? '请核对收款人和转账金额，再确认或取消此笔模拟转账。'
          : '请核对收款人和转账金额，再确认或取消此笔转账。',
      fields: fields.map((f) => ({
        label: en
          ? /收款人|^recipient$/i.test(f.label)
            ? 'Recipient'
            : /转账金额|^transfer amount$/i.test(f.label)
              ? 'Transfer amount'
              : f.label
          : f.label,
        value: f.value,
      })),
      absorbsQuestion: true,
      source: 'parsed',
      actions: [
        { label: en ? 'Confirm transfer' : '确认转账', send: en ? 'Confirm' : '确认', style: 'primary' },
        { label: en ? 'Cancel transfer' : '取消转账', send: en ? 'Cancel' : '取消', style: 'secondary' },
      ],
    }
  }

  /**
   * 模板变体里出现过「**只有基金名加粗、没有『基金名称：』标签**」的写法：
   * ```
   * 请确认以下交易信息：
   * **华夏现金宝货币基金**
   * 购买金额：**10000.0 元**
   * 扣款账户：**尾号****5678 理财户**
   * ```
   * 收紧到「全篇**恰好一行**是纯加粗且不含冒号」时才认，其余情况一律不猜 ——
   * 宁可让用户手打，也不能把金额/账户错当成基金名拼进复述文本。
   */
  const boldOnly = lines
    .map((l) => l.trim())
    .filter((l) => /^\*\*[^*]+\*\*$/.test(l))
    .map((l) => l.replace(/\*\*/g, '').trim())
    .filter(Boolean)

  const fundName =
    // 精确标签优先；`/基金/` 兜底时排掉「基金代码」这类同前缀字段
    pick(/基金名称|产品名称|^fund(?:\s+name)?$/i) ??
    fields.find((f) => /基金|产品|^fund(?:\s+name)?$/i.test(f.label) && !/代码|费率|类型|编号|code|rate|type|order/i.test(f.label))?.value ??
    (boldOnly.length === 1 ? boldOnly[0] : undefined)

  const amountRaw = pick(/购买金额|^amount$|^purchase amount$/i)
  const accountRaw = pick(/扣款账户|^debit account$/i)

  /**
   * 字段表是给用户**核对**用的。
   *
   * 当基金名是从「纯加粗行」里捞出来的（上面第三级回退），字段表里天然没有
   * 这一项 —— 用户盯着卡片却看不到自己买的是哪只基金，就要按「确认无误，提交」，
   * 这是实质性缺陷。所以此处补一行「基金名称」放到最前面。
   *
   * 判据与上面取 fundName 的兜底保持一致，避免「标签本就存在却又补一行」的重复。
   */
  const hasFundLabel = fields.some(
    (f) => /基金|产品|^fund(?:\s+name)?$/i.test(f.label) && !/代码|费率|类型|编号|code|rate|type|order/i.test(f.label),
  )
  const displayFields: Array<{ label: string; value: string }> =
    fundName && !hasFundLabel ? [{ label: '基金名称', value: fundName }, ...fields] : fields

  // 拼出后端要的复述文本；缺料就不给按钮，退回自由输入（绝不拼半句假话）
  const shownFields = displayFields.map((f) => ({
    label: en ? purchaseLabel(f.label) : f.label,
    value: en ? purchaseValue(f.label, f.value) : f.value,
  }))
  let send: string | undefined
  if (fundName && amountRaw && accountRaw) {
    const cleanFund = (en ? englishFundRef(fundName) : fundName)
      .replace(/[（(][^）)]*[）)]/g, '')
      .replace(/\s+/g, ' ')
      .trim()
    const amountMatch = amountRaw.match(/^\s*(?:CNY|RMB|¥|￥)?\s*((?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d{1,2})?)\s*元?\s*$/i)
    const amount = amountMatch?.[1].replace(/,/g, '').replace(/\.0+$/, '')
    const last4 = last4Of(accountRaw)
    if (cleanFund && amount && last4) {
      send = en
        ? `Buy ${cleanFund} for CNY ${amount}, debit account ending ${last4}`
        : `${cleanFund.replace(/\s+/g, '')}，购买${amount}元，扣款账户尾号${last4}`
    }
  }

  /**
   * 副标题优先用追问里那句「请完整复述…以完成确认」。
   *
   * 这句**不能丢**：LLM 生成确认文案时不一定把三要素都写全（实测漏过「基金名称」），
   * 那种情况下前端按规矩不给按钮，用户就只剩这句话能告诉他该输入什么。
   * 若追问里没有这句指引（只有开场白），退回通用提示。
   */
  const nonKv = lines
    .map((l) => l.trim())
    .filter((l) => l && !BARE_KV_RE.test(stripMdInline(l)))
  const instruction = nonKv.length > 1 ? stripMdInline(nonKv[nonKv.length - 1]) : ''
  const subtitle = en
    ? 'Check the fund, amount, and debit account, then submit.'
    : /复述|确认/.test(instruction) && instruction.length <= 40
      ? instruction
      : '核对无误后提交，无需手动输入'

  return {
    kind: 'spec',
    title: en ? 'Confirm this transaction' : '请确认交易信息',
    subtitle,
    fields: shownFields,
    absorbsQuestion: true,
    source: 'parsed',
    actions: send ? [{ label: en ? 'Confirm and submit' : '确认无误，提交', send, style: 'primary' }] : undefined,
  }
}

// ============================================================
// 主入口：切分正文与卡片
// ============================================================

export interface SplitResult {
  /** 剔除已卡片化内容后的 Markdown 正文 */
  text: string
  /** 解析出的卡片 */
  cards: RichCard[]
}

export interface SplitOptions {
  /** 后端直接下发的卡片（优先使用） */
  serverCards?: RichCard[]
  /** 后端 intent，用于给卡片补充上下文 */
  intent?: string
}

/**
 * 把一段 AI 答复切成「正文 + 卡片」。
 *
 * 已被卡片消费的行会从正文中删除，避免同一份信息重复出现两次。
 */
export function splitContentAndCards(content: string, opts: SplitOptions = {}): SplitResult {
  if (!content || !content.trim()) return { text: content ?? '', cards: [] }

  // 后端已给结构 → 直接用，正文保持原样（后端负责不再重复下发文本）
  if (opts.serverCards?.length) {
    return { text: content, cards: opts.serverCards.map((c) => ({ ...c, source: 'server' })) }
  }

  const lines = content.split('\n')
  const consumed = new Set<number>()
  const cards: RichCard[] = []

  // ---------- 0. 交易回执（整段识别，优先级最高） ----------
  // 回执里的 `基金名称：xxx` 行没有行首列表符，逐行扫描认不出来，必须整段匹配。
  // 它也不会与账户概览同时出现（回执没有「总资产/可用余额」），故顺序无冲突。
  const receipt = parseReceipt(content)
  if (receipt) {
    receipt.consumed.forEach((i) => consumed.add(i))
    cards.push(receipt.card)
  }

  // ---------- 1. 账户概览（整段识别，优先级最高） ----------
  const accountResult = parseAccountSummary(content)
  if (accountResult) {
    // 账户卡会吃掉标题行与【】分节标题，需要一并消费
    lines.forEach((line, i) => {
      const t = line.trim()
      if (/^(?:【(.+?)】|\[(.+?)\])$/.test(t) && /(账户余额|持仓明细|应收|收支|现金流|balances|holdings|cash flow|cashflow)/i.test(t)) consumed.add(i)
      if (/^您的账户综合信息/.test(t)) consumed.add(i)
      if (/^Account overview:/.test(t)) consumed.add(i)
      if (/账户余额|持仓明细/.test(t) && /^【/.test(t)) consumed.add(i)
    })
    accountResult.consumedIndexes.forEach((i) => consumed.add(i))
    cards.push({
      kind: 'account',
      title: accountResult.english ? 'Account overview' : '账户总览',
      account: accountResult.account,
      source: 'parsed',
      actions: accountResult.english
        ? [
            { label: 'View cash flow', send: 'Show my cash flow for the last three months' },
            { label: 'Review my assets', send: 'Review my asset allocation' },
          ]
        : [
            { label: '看收支明细', send: '查一下我近三个月的收支情况' },
            { label: '让 AI 做资产诊断', send: '帮我做一次资产配置诊断' },
          ],
    })
  }

  // ---------- 2. 逐行扫描：产品行 / 规格行 ----------
  const productRun: { line: number; product: ProductItem }[] = []
  const specFields: { line: number; label: string; value: string }[] = []

  const flushProducts = () => {
    if (!productRun.length) return
    // 单独一行「名称: 年化收益X%」更像是在描述某个产品，仍值得成卡
    cards.push({
      kind: 'products',
      title: `为您找到 ${productRun.length} 款产品`,
      subtitle: '点击「买入」直接下单，点卡片可让 AI 解读',
      products: productRun.map((r) => r.product),
      source: 'parsed',
      actions: productRun.length > 1
        ? [(() => {
            const payload = buildComparePayload(productRun.map((r) => r.product))
            return {
              label: '对比这几款',
              send: payload.text,
              productCodes: payload.productCodes,
              style: 'secondary' as const,
            }
          })()]
        : undefined,
    })
    productRun.forEach((r) => consumed.add(r.line))
    productRun.length = 0
  }

  const flushSpec = () => {
    if (specFields.length < 3) {
      // 字段太少不成卡（避免把普通的 `- 提示: xxx` 变成卡片）
      specFields.forEach((f) => {
        if (f.line >= 0) consumed.delete(f.line)
      })
      specFields.length = 0
      return
    }
    cards.push({
      kind: 'spec',
      title: specTitleFrom(specFields.map((f) => f.label)),
      fields: specFields.map((f) => ({ label: f.label, value: f.value })),
      source: 'parsed',
    })
    specFields.forEach((f) => {
      if (f.line >= 0) consumed.add(f.line)
    })
    specFields.length = 0
  }

  for (let i = 0; i < lines.length; i++) {
    if (consumed.has(i)) continue
    const b = asBullet(lines[i], i)
    if (!b) {
      // 非列表行出现时，收束前面累积的两类结构
      flushProducts()
      flushSpec()
      continue
    }
    if (isProductBullet(b)) {
      const product = parseProductBullet(b)
      if (product) {
        flushSpec()
        productRun.push({ line: i, product })
        continue
      }
    }
    if (isSpecBullet(b)) {
      flushProducts()
      // 纯数字/单位之外的说明也照收
      specFields.push({ line: i, label: b.key, value: b.value })
      continue
    }
    // 普通列表项 → 收束
    flushProducts()
    flushSpec()
  }
  flushProducts()
  flushSpec()

  // ---------- 3. 重组正文 ----------
  // 连同被消费行附近的孤立空行一起清掉，避免留下成片空白
  const kept = lines.filter((_, i) => !consumed.has(i))
  const text = collapseBlankLines(kept.join('\n'))

  // 有卡片时按「账户 → 产品 → 规格」的顺序，读数优先
  const ordered = [
    ...cards.filter((c) => c.kind === 'account'),
    ...cards.filter((c) => c.kind === 'products'),
    ...cards.filter((c) => c.kind !== 'account' && c.kind !== 'products'),
  ]

  return { text, cards: ordered }
}

function collapseBlankLines(s: string): string {
  return s
    .replace(/[ \t]+$/gm, '')
    .replace(/\n{3,}/g, '\n\n')
    .replace(/^\n+/, '')
    .replace(/\n+$/, '')
}

/** 从字段集合推断规格卡标题 */
function specTitleFrom(labels: string[]): string {
  if (labels.includes('Risk') && labels.includes('Annualized Return')) return 'Product details'
  if (labels.includes('风险等级') && labels.includes('年化收益率')) return '产品解读'
  if (labels.some((l) => /年龄段|收入稳定性|投资经验|亏损承受力/.test(l))) return '风险评估结果'
  if (labels.some((l) => /净值|标的/.test(l))) return '产品详情'
  return englishUi() ? 'Details' : '详细信息'
}

// ============================================================
// 追问 → 选项卡片
// ============================================================

/** 金额追问的快捷档位（元）。稳利宝默认从实际起购金额10000元开始。 */
const AMOUNT_CHIPS = BUY_AMOUNT_PRESETS

/** 从后端金额追问文案读取产品起购金额，避免不同产品共用错误的低档位。 */
function purchaseMinimumFromQuestion(question: string): number | null {
  const chinese = question.match(/(?:起购金额|最低购买金额)\s*[:：]?\s*([\d,]+(?:\.\d+)?)\s*(万|元)?/)
  const english = question.match(/\bMinimum purchase\s+([\d,]+(?:\.\d+)?)\s+CNY\b/i)
  const amount = chinese?.[1] ?? english?.[1]
  if (!amount) return null
  const value = Number(amount.replace(/,/g, ''))
  if (!Number.isFinite(value) || value <= 0) return null
  return Math.round(value * (chinese?.[2] === '万' ? 10000 : 1) * 100) / 100
}

function purchaseAmountPresets(question: string): number[] {
  const minimum = purchaseMinimumFromQuestion(question)
  if (!minimum) return [...AMOUNT_CHIPS]
  const cents = Math.round(minimum * 100)
  return [1, 2, 5, 10].map(multiplier => cents * multiplier / 100)
}

const PURCHASE_AMOUNT_RE = /(?:金额|^How much would you like to invest\?|\bPlease enter the purchase amount again\.)/i

/**
 * 转账金额追问的信号词。转账金额仍支持任意自定义值，同时给演示场景提供
 * 少量常用档位；档位只回填表单，不会跳过备注填写或提前提交。
 *
 * ⚠️ 别拿宽泛的「要转」当信号：`请问您要转给谁？` 也含「要转」，
 * 那是**问收款人**的开放问题（应交给自由输入），误判会让它冒出一张转账表单。
 */
const TRANSFER_AMOUNT_RE = /转多少|转账金额|转出金额|how much would you like to transfer|transfer amount/i
const TRANSFER_AMOUNT_QUICK_OPTIONS = [
  { label: '¥500', value: '500' },
  { label: '¥1,000', value: '1000' },
  { label: '¥5,000', value: '5000' },
  { label: '¥10,000', value: '10000' },
]

/** 投资期限 / 风险偏好的常见枚举，用于兜底识别 */
const KNOWN_ENUMS: string[][] = [
  ['短期', '中期', '长期'],
  ['保守型', '稳健型', '激进型'],
  ['保守', '稳健', '激进'],
  ['理财', '基金', '股票', '保险', '黄金'],
  ['是', '否'],
]

/**
 * 从 INTERRUPTED / DISAMBIGUATION 的 question 构造选项卡。
 *
 * 覆盖的场景（都来自后端真实提问文案）：
 *  - `请选择扣款账户：\n1. 尾号****1234 储蓄卡\n2. ...`  → 账户选择卡
 *  - `找到多只基金，请选择：\n1. 华夏现金宝货币基金（001051）\n2. ...` → 基金选择卡
 *  - `请问您要购买多少金额？` → 金额档位卡
 *  - `您想了解哪方面的产品？...（理财/基金/股票/保险/黄金）` → 枚举 chip 卡
 *  - `请问您要转给谁？` → 演示预置人名卡，同时保留输入框承接其他名字
 */
export function buildQuestionCards(question: string, serverOptions?: string[]): RichCard[] {
  if (!question) return []

  // ---- a. 后端候选意图（DISAMBIGUATION）优先 ----
  if (serverOptions?.length) {
    const en = englishUi()
    return [{
      kind: 'option',
      title: en ? 'Which one do you mean?' : '您指的是哪一类？',
      subtitle: en ? 'Choose one to continue' : '选一个继续',
      options: serverOptions.map((label, i) => ({ index: i + 1, label })),
      source: 'server',
    }]
  }

  // ---- a2. 转账收款人 → 演示预置人名 + 自由输入 ----
  // 后端仍保留开放式收款人输入，卡片只是给演示提供稳定的低摩擦入口。
  if (/(请问您要转给谁|请提供.*(?:收款人|收款方)|(?:收款人|收款方).*(?:是谁|姓名)|转给谁|who would you like to transfer to)/i.test(question)) {
    const en = englishUi()
    const receivers = en ? ['Tom', 'Jerry', 'James'] : ['李小白', '张小黑', '宋小江']
    return [{
      kind: 'option',
      title: en ? 'Select a recipient' : '选择收款人',
      subtitle: en ? 'Choose a saved name, or enter another name below' : '点击预置人名，也可以在下方输入其他名字',
      options: receivers.map((label, i) => ({ index: i + 1, label, value: label })),
      customInput: {
        placeholder: en ? 'Enter another recipient' : '输入其他收款人姓名',
        submitLabel: en ? 'Send' : '发送',
        label: en ? 'Or enter another recipient' : '或输入其他收款人',
        ariaLabel: en ? 'Custom recipient name' : '自定义收款人姓名',
      },
      absorbsQuestion: true,
      source: 'parsed',
    }]
  }

  const numbered = parseNumberedList(question)

  // ---- b. 账户 / 卡号选择 ----
  if (numbered.length && /(账户|卡号|银行卡|转出|扣款|付款|还款|debit account|account to debit)/i.test(question)) {
    const en = englishUi()
    return [{
      kind: 'option',
      title: en ? 'Select a debit account' : extractPromptTitle(question, '请选择账户'),
      subtitle: en ? 'Select a card. No need to type the account.' : '点击卡片直接选定，无需手动输入',
      options: numbered.map((item) => enrichAccountOption(item)),
      source: 'parsed',
    }]
  }

  // ---- c. 基金 / 产品选择 ----
  if (numbered.length && /(基金|产品|理财)/.test(question)) {
    const en = englishUi()
    return [{
      kind: 'option',
      title: en ? 'Select a fund' : extractPromptTitle(question, '请选择产品'),
      subtitle: en ? 'Select a card, or enter a name' : '点击卡片选择，或输入名称',
      options: numbered.map((item) => {
        const codeMatch = item.text.match(/[（(](\d{6})[）)]/)
        const nameOnly = item.text.replace(/[（(]\d{6}[）)]/, '').trim()
        const meta = metaForProduct(nameOnly)
        const typeLabel = productTypeLabel(meta.type, en)
        return {
          index: item.index,
          label: nameOnly || item.text,
          sublabel: codeMatch
            ? (en ? `Fund code ${codeMatch[1]}` : `基金代码 ${codeMatch[1]}`)
            : typeLabel,
          badge: typeLabel || undefined,
          icon: meta.icon,
          // 回传完整原文（含代码），后端 matchFundFromCandidates 靠「包含代码」命中
          value: item.text,
        }
      }),
      source: 'parsed',
    }]
  }

  // ---- d. 其它编号列表 → 通用选项卡 ----
  if (numbered.length >= 2) {
    return [{
      kind: 'option',
      title: englishUi() ? 'Choose one' : extractPromptTitle(question, '请选择'),
      options: numbered.map((item) => ({ index: item.index, label: item.text })),
      source: 'parsed',
    }]
  }

  // ---- e. 交易确认 → 确认卡 ----
  // ⚠️ 必须排在金额规则之前。后端确认文案形如
  //    `请确认以下交易信息：… **购买金额**: 10000.0 元 … 请完整复述…以完成确认。`
  // 其中「购买金额」会命中下面的金额规则，导致用户在「确认」这一步看到
  // 一排 ¥1,000/5,000/10,000/50,000 档位卡 —— 那是要重选金额的意思，属于功能性误导。
  const confirmation = parseConfirmation(question)
  if (confirmation) return [confirmation]

  // ---- e2. 确认类文案但解析不出结构 → 一律不成卡 ----
  // 宁可退回到「请直接在输入框回复」，也绝不能编选项。踩过的坑：
  // 上游把换行发成字面 `\n` 时确认卡认不出来，一路滑到枚举兜底规则，
  // 从「请完整复述**基金名称、购买金额和扣款账户尾号**」里抠出两个假选项
  //（「完整复述基金名称」/「购买金额和扣款账户尾号」），用户点了也没意义。
  if (CONFIRM_SIGNAL.test(question)) return []

  // ---- f1. 转账金额 → 表单卡（常用档位 + 自定义金额 + 备注） ----
  // 档位回填 amount 字段，仍通过同一张表单填写备注并一次提交。
  // 转账还带一个「用途/备注」选填项 —— 后端 `TransferGraphConfig.buildExtractPrompt`
  // 明确提取 `purpose` 字段，所以收进同一张卡，一次填完。
  if (TRANSFER_AMOUNT_RE.test(question) && !CONFIRM_SIGNAL.test(question)) {
    const en = englishUi()
    return [{
      kind: 'form',
      title: en ? 'Enter the transfer amount' : '填写转账金额',
      subtitle: en ? 'Choose a common amount, or enter your own' : '可选常用金额，也可以直接输入自定义金额',
      formFields: [
        {
          key: 'amount',
          placeholder: en ? 'Enter the transfer amount' : '请输入转账金额',
          numeric: true,
          unit: en ? 'CNY' : '元',
          quickOptions: en
            ? [
                { label: 'CNY 500', value: '500' },
                { label: 'CNY 1,000', value: '1000' },
                { label: 'CNY 5,000', value: '5000' },
                { label: 'CNY 10,000', value: '10000' },
              ]
            : TRANSFER_AMOUNT_QUICK_OPTIONS,
        },
        { key: 'purpose', placeholder: en ? 'Note (optional)' : '备注（选填）', required: false },
      ],
      submitTemplate: en ? 'Transfer CNY {amount}[, note: {purpose}]' : '转账{amount}元[，备注：{purpose}]',
      submitLabel: en ? 'Confirm transfer' : '确认转账',
      absorbsQuestion: true,
      source: 'parsed',
    }]
  }

  // ---- f2. 其它金额追问（如基金购买）→ 档位 + 自定义 ----
  // 再加一道防线：确认/复述类文案里的「购买金额」只是在复述已知值，不是在问金额。
  if (PURCHASE_AMOUNT_RE.test(question.trim())) {
    const en = englishUi()
    return [{
      kind: 'option',
      title: en ? 'Choose an amount' : '选择金额',
      subtitle: en ? 'You can also type any amount below' : '也可以直接在下方输入任意金额',
      options: purchaseAmountPresets(question).map((amount, i) => ({
        index: i + 1,
        label: `¥${formatNumber(String(amount))}`,
        sublabel: i === 0 ? (en ? 'Min investment' : '起购') : undefined,
        badge: i === 0 ? (en ? 'Min investment' : '起购') : undefined,
        icon: '¥',
        // 机器值：回传给后端解析的金额文本，不随界面语言改动
        value: `${amount}元`,
      })),
      customInput: {
        placeholder: en ? 'Enter a custom amount' : '输入自定义金额',
        submitLabel: en ? 'Confirm amount' : '确认金额',
        label: en ? 'Or enter another amount' : '或输入其他金额',
        ariaLabel: en ? 'Custom amount' : '自定义金额',
      },
      source: 'parsed',
    }]
  }


  // ---- g. 括号 / 顿号里的枚举 ----
  const { items: enums, hinted } = extractEnums(question)
  if (enums.length >= 2) {
    const en = englishUi()
    return [{
      kind: 'option',
      title: en ? 'Choose one' : extractPromptTitle(question, '请选择'),
      // 上游只是「举例」时，别让用户误以为只能在这两项里选
      subtitle: hinted
        ? (en ? 'Common examples; you can also type another name' : '常见示例，也可直接输入其他名称')
        : (en ? 'Pick one to continue' : '选一个即可继续'),
      options: enums.map((label, i) => ({ index: i + 1, label })),
      source: 'parsed',
    }]
  }

  return []
}

/** 解析 `1. xxx` / `1）xxx` / `①xxx` 形式的编号列表 */
function parseNumberedList(text: string): Array<{ index: number; text: string }> {
  const out: Array<{ index: number; text: string }> = []
  for (const raw of text.split('\n')) {
    const line = stripMdInline(raw)
    const m = line.match(/^\s*(\d{1,2})\s*[.、)）]\s*(.+?)\s*$/)
    if (m) {
      out.push({ index: Number(m[1]), text: m[2] })
      continue
    }
    const circled = line.match(/^\s*([①-⑨])\s*(.+?)\s*$/)
    if (circled) {
      out.push({ index: '①②③④⑤⑥⑦⑧⑨'.indexOf(circled[1]) + 1, text: circled[2] })
    }
  }
  return out
}

/**
 * 追问卡片上方「问题原文」还要不要展示 —— 返回需要保留的残余文本（空串 = 不必展示）。
 *
 * 卡片已经把标题和全部选项都画出来了，而问题原文通常是
 * `请选择扣款账户：\n1. 尾号****1234 储蓄卡\n2. 尾号****5678 理财户`。
 * 剔掉编号清单行、再剔掉已被卡片标题覆盖的前缀后，若什么都不剩，
 * 就把原文整段收起来（否则卡片上下会出现同一份内容，读起来像重复渲染）。
 *
 * 反过来，若问题里还有卡片承载不了的补充说明（例如「金额需为 100 的整数倍」），
 * 剩余文本非空，就保留展示。
 */
export function residualQuestion(question: string, cardTitle?: string): string {
  const withoutList = question
    .split('\n')
    .filter((line) => !/^\s*\d{1,2}\s*[.、)）]/.test(line))
    .join(' ')
    .replace(/[：:]/g, '')
    .trim()

  const title = (cardTitle ?? '').trim()
  const stripped =
    title && withoutList.startsWith(title) ? withoutList.slice(title.length) : withoutList

  // 残余只剩「问号 + 举例括号」时收起。
  // 例如 `请问您要解读哪个理财产品？(如:稳利宝、汇添富等)` 剥掉标题后剩
  // `？(如稳利宝、汇添富等)` —— 而卡片的副标题已经写了「常见示例，也可直接
  // 输入其他名称」，再挂这一行纯属重复，还以问号开头，读起来像渲染残渣。
  //
  // ⚠️ 守卫：必须是**举例形态**（括号内有顿号枚举且以「等」收尾）才收。
  // 像 `请选择投资期限（仅支持R1-R2产品）` 这种括号是实质性限制条款，
  // 剥掉标题后同样只剩括号，但它绝不能消失。
  const rest = stripped.trim()
  const hintOnly =
    /^[\s？?。.！!，,、；;]*[（(][^）)]*[）)][\s？?。.！!，,、；;]*$/.test(rest) &&
    /[、][^）)]*等/.test(rest)
  return hintOnly ? '' : rest
}

/** 取问题里第一句作为卡片标题 */
function extractPromptTitle(question: string, fallback: string): string {
  const firstLine = question.split('\n')[0].replace(/[：:]\s*$/, '').trim()
  if (!firstLine) return fallback
  const firstSentence = firstLine.split(/[。？！?]/)[0]
  return firstSentence.length > 20 ? fallback : firstSentence
}

/** 给账户选项补上余额、默认标记等展示信息（数据源：后端账户列表，见 accountsApi） */
function enrichAccountOption(item: { index: number; text: string }): OptionItem {
  const last4 = item.text.match(/\*{2,}(\d{2,4})/)
  const account = last4 ? findAccountByLast4(last4[1]) : undefined
  const en = englishUi()
  const wealth = account ? account.type !== 'DEBIT_CARD' : /理财|wealth/i.test(item.text)
  const label = en && last4 ? (wealth ? 'Wealth account ****' : 'Debit card ****') + last4[1] : item.text
  return {
    index: item.index,
    label,
    sublabel: account ? (en ? 'Available ' + account.currency + ' ' : '可用余额 ¥') + formatNumber(account.availableBalance) : undefined,
    badge: account?.isDefault ? (en ? 'Default' : '默认') : undefined,
    icon: en ? (wealth ? 'W' : 'D') : (wealth ? '财' : '卡'),
    value: item.text,
  }
}

/**
 * 举例引导词 —— **必须紧跟分隔符**（`如：` / `例如：`）。
 *
 * 这个 lookahead 不是洁癖：真有一个理财产品叫「如意宝」。若允许裸剥，
 * 「如意宝、稳利宝」会被砍成「意宝、稳利宝」，凭空造出一个不存在的产品名。
 * 宁可漏剥（选项里多带个「如」字），也不能剥错。
 */
const ENUM_LEAD_RE = /^(?:例如|比如|譬如|诸如|如|例)(?=[：:、\s])/

/** 举例收尾词（「汇添富等」里的「等」） */
const ENUM_TAIL_RE = /(?:等等|之类|云云|等)$/

/**
 * 剥离「举例说明」的语法外壳。
 *
 * 追问文案常写成 `请问您要解读哪个理财产品？（如：稳利宝、汇添富等）` ——
 * 这里的括号是**举例**，不是待选项枚举。直接按顿号切分，会得到
 * 「如：稳利宝」「汇添富等」两个假选项，用户点下去等于把「如：」和「等」
 * 当成产品名回给后端（实测截图就是这个 bug）。
 *
 * 本函数只留产品名，并回报「这是不是举例」，好让卡片提示用户还能输入别的。
 *
 * @returns items 清洗后的候选项；hinted 是否真的剥掉了举例外壳
 */
function stripEnumHints(parts: string[]): { items: string[]; hinted: boolean } {
  const out = parts.map((s) => s.trim()).filter(Boolean)
  let hinted = false
  if (!out.length) return { items: out, hinted }

  // 首项：「如：稳利宝」→「稳利宝」
  const lead = out[0].match(ENUM_LEAD_RE)
  if (lead) {
    const rest = out[0].slice(lead[0].length).replace(/^[：:\s]+/, '').trim()
    if (rest) out[0] = rest
    else out.shift() // 「如：」自己单独成项
    hinted = true
  }

  // 末项：「汇添富等」→「汇添富」
  const last = out.length - 1
  if (last >= 0 && ENUM_TAIL_RE.test(out[last])) {
    const stripped = out[last].replace(ENUM_TAIL_RE, '').trim()
    if (stripped) out[last] = stripped
    else out.pop() // 「等」自己单独成项
    hinted = true
  }

  return { items: out.filter(Boolean), hinted }
}

/**
 * 从括号或顿号枚举里提取候选项。
 *
 * @returns items 候选项（已剥离举例外壳）；hinted 这些项是否只是「举例」而非穷举
 */
function extractEnums(question: string): { items: string[]; hinted: boolean } {
  // 1. 括号内以 / 、 分隔
  const bracket = question.match(/[（(]([^）)]+)[）)]/)
  if (bracket) {
    const inner = bracket[1]
    if (/[\/／|｜,，、]/.test(inner)) {
      const { items, hinted } = stripEnumHints(
        inner
          .split(/[\/／|｜,，、]/)
          .map((s) => s.replace(/^[A-Za-z0-9]\s*[.、:：]\s*/, '').trim()),
      )
      if (items.length >= 2) return { items, hinted }
    }
  }
  // 2. 命中已知枚举组合
  for (const group of KNOWN_ENUMS) {
    if (group.every((g) => question.includes(g))) return { items: group, hinted: false }
  }
  // 3. 顿号枚举（形如「可以选短期、中期、长期」）
  const dunhao = question.match(/([\u4e00-\u9fa5A-Za-z0-9]{1,8}(?:、[\u4e00-\u9fa5A-Za-z0-9]{1,8}){1,6})/)
  if (dunhao) {
    const { items, hinted } = stripEnumHints(dunhao[1].split('、'))
    if (items.length >= 2 && items.length <= 6) return { items, hinted }
  }
  return { items: [], hinted: false }
}

// ============================================================
// 调试 / 测试辅助
// ============================================================

/** 概要描述一张卡片，用于调试面板与单测断言 */
export function describeCard(card: RichCard): string {
  switch (card.kind) {
    case 'products':
      return `products(${card.products?.length ?? 0}): ${card.products?.map((p) => p.name).join(' / ') ?? ''}`
    case 'option':
      return `option(${card.options?.length ?? 0}): ${card.options?.map((o) => o.label).join(' / ') ?? ''}`
    case 'spec':
      return `spec(${card.fields?.length ?? 0}): ${card.fields?.map((f) => f.label).join(' / ') ?? ''}`
    case 'account':
      return `account: total=${card.account?.total ?? '-'} available=${card.account?.available ?? '-'}`
    case 'compare':
      return `compare(${card.compareRows?.length ?? 0} 行)`
    default:
      return card.kind
  }
}
