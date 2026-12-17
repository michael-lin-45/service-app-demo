import { getActiveLocale } from '../lib/locale'

/**
 * 产品展示字典 —— **只放视觉信息，不放数字**。
 *
 * 设计约束（重要）：
 *  后端是产品事实的唯一来源。本文件提供的东西限于：
 *   - 产品类型（理财/基金/…）与图标字符
 *   - 风险标签 → 等级与配色的映射
 *   - 关键词 → 底层资产标签（国债/金融债/股票…）
 *   - 少量知名产品的**名称与代码**（来自后端种子库，用于把
 *     `- 沪深300指数基金: 年化收益4.5%` 补上类型与代码）
 *
 *  **绝不在此维护收益率、期限、起购金额等数字** —— 那些一律来自后端文本解析，
 *  否则一旦后端调整数据，前端卡片就会显示过期数字（静默错误最难查）。
 */

// ============================================================
// 风险等级
// ============================================================

export type RiskTone = 'mint' | 'brand' | 'warm' | 'coral'

export interface RiskMeta {
  /** R1–R5 */
  level: string
  /** 徽章配色语义 */
  tone: RiskTone
}

const RISK_MAP: Record<string, RiskMeta> = {
  极低风险: { level: 'R1', tone: 'mint' },
  低风险: { level: 'R1', tone: 'mint' },
  中低风险: { level: 'R2', tone: 'brand' },
  中风险: { level: 'R3', tone: 'warm' },
  中高风险: { level: 'R4', tone: 'coral' },
  高风险: { level: 'R5', tone: 'coral' },
  'Very low risk': { level: 'R1', tone: 'mint' },
  'Low risk': { level: 'R1', tone: 'mint' },
  'Medium-low risk': { level: 'R2', tone: 'brand' },
  'Medium risk': { level: 'R3', tone: 'warm' },
  'Medium-high risk': { level: 'R4', tone: 'coral' },
  'High risk': { level: 'R5', tone: 'coral' },
}

/**
 * 查风险标签对应的等级与配色。
 * 传入已是 `R2` 这类等级时原样返回等级，配色按等级推定。
 */
export function riskMeta(label?: string): RiskMeta {
  if (!label) return { level: '', tone: 'brand' }
  const direct = RISK_MAP[label]
  if (direct) return direct
  const levelMatch = label.match(/R([1-5])/)
  if (levelMatch) {
    const lv = Number(levelMatch[1])
    const tone: RiskTone = lv <= 2 ? 'mint' : lv === 3 ? 'brand' : lv === 4 ? 'warm' : 'coral'
    return { level: `R${lv}`, tone }
  }
  return { level: '', tone: 'brand' }
}

/**
 * 风险徽章的显示文案（抽成纯函数以便单测 —— 本仓库 vitest 是 node 环境，没有 jsdom，
 * 组件渲染测不了）。
 *
 * 入参有两种形态，必须分开处理：
 *  - **纯中文风险词**（`中低风险`）→ 补等级前缀 → `R2 中低风险`
 *  - **已含等级的写法**（`R1`、`R2(中低风险)`）→ 原样返回
 *
 * 早先一律拼 `${meta.level} ${label}`，于是后一种形态会重复成
 * 「R1 R1」/「R2 R2(中低风险)」。交易确认卡里后端给的正是裸 `R1`，一测就暴露。
 */
export function riskBadgeText(label?: string, level?: string): string {
  const meta = riskMeta(label ?? level)
  const raw = (label ?? level ?? '').trim()
  return !/R[1-5]/.test(raw) && meta.level ? `${meta.level} ${raw}` : raw || meta.level
}

/** 徽章样式（避免在组件里写长长的三元表达式） */
export const RISK_BADGE_CLASS: Record<RiskTone, string> = {
  mint: 'bg-mint-tint text-mint-dark',
  brand: 'bg-brand-tint text-brand-dark',
  warm: 'bg-warm-tint text-warm-dark',
  coral: 'bg-coral-tint text-coral',
}

// ============================================================
// 产品类型
// ============================================================

export type ProductType = '理财' | '基金' | '股票' | '保险' | '黄金' | '存款' | '其他'

export interface TypeMeta {
  type: ProductType
  /** 卡片左上角图标字符 */
  icon: string
  /** 图标底色渐变 class */
  gradient: string
  /** 收益率数字的强调色 class */
  accent: string
}

const TYPE_MAP: Record<ProductType, TypeMeta> = {
  理财: { type: '理财', icon: '财', gradient: 'grad-warm', accent: 'text-warm' },
  基金: { type: '基金', icon: '基', gradient: 'grad-brand', accent: 'text-warm' },
  股票: { type: '股票', icon: '股', gradient: 'grad-mint', accent: 'text-warm' },
  保险: { type: '保险', icon: '保', gradient: 'grad-mint', accent: 'text-warm' },
  黄金: { type: '黄金', icon: '金', gradient: 'grad-warm', accent: 'text-warm' },
  存款: { type: '存款', icon: '存', gradient: 'grad-mint', accent: 'text-warm' },
  其他: { type: '其他', icon: '理', gradient: 'grad-brand', accent: 'text-warm' },
}

const TYPE_ALIAS: Record<string, ProductType> = {
  Fund: '基金',
  'Wealth Product': '理财',
  Stock: '股票',
  Insurance: '保险',
  Gold: '黄金',
}

export function typeMeta(type?: string): TypeMeta {
  const canonical = type && type in TYPE_ALIAS ? TYPE_ALIAS[type] : type
  if (canonical && canonical in TYPE_MAP) return TYPE_MAP[canonical as ProductType]
  return TYPE_MAP['其他']
}

/** Display resources for system-owned visual metadata; original card values stay intact. */
const VISUAL_TAG_EN: Record<string, string> = {
  债券: 'Bonds', 同业存单: 'Interbank certificates of deposit', 国债: 'Government bonds',
  多策略: 'Multi-strategy', 央行票据: 'Central bank bills', 存款: 'Deposits',
  实物黄金: 'Physical gold', 指数型: 'Index', 政策性金融债: 'Policy bank bonds',
  景气行业股票: 'Growth-sector stocks', 沪深300成分股: 'CSI 300 constituents', 白酒板块: 'Spirits sector',
  短债: 'Short-duration bonds', 私募: 'Private fund', 股票: 'Stocks', 蓝筹股: 'Blue-chip stocks',
  货币市场工具: 'Money market instruments', 金融债: 'Financial bonds',
}

export function productTagLabel(tag: string, locale = getActiveLocale()): string {
  return locale === 'en-US' ? VISUAL_TAG_EN[tag] ?? tag : tag
}

// ============================================================
// 关键词字典：产品名 → 类型 / 代码 / 资产标签
//
// 类型判定优先级：显式类型 > 名称含代码（6 位数字）> 名称关键词
// ============================================================

interface ProductHint {
  type: ProductType
  code?: string
  /** 底层资产标签，展示在卡片底部 */
  tags?: string[]
}

/** 精确命中表 —— 这些名字与代码来自后端种子库，属于"已知产品" */
const EXACT_HINTS: Record<string, ProductHint> = {
  // 后端种子公募基金（scripts/wealth/db/init_db.py）
  华夏现金宝货币基金: { type: '基金', code: '001051', tags: ['货币市场工具', '同业存单'] },
  鹏华安盈增新货币A: { type: '基金', code: '003171', tags: ['货币市场工具', '同业存单'] },
  汇添富蓝筹稳健混合: { type: '基金', code: '519066', tags: ['蓝筹股', '债券'] },
  易方达蓝筹精选混合: { type: '基金', code: '005827', tags: ['蓝筹股', '债券'] },
  华夏行业景气混合: { type: '基金', code: '002340', tags: ['景气行业股票'] },
  招商中证白酒指数LOF: { type: '基金', code: '161725', tags: ['白酒板块'] },
  广发中证白酒指数A: { type: '基金', code: '004854', tags: ['白酒板块'] },
  沪深300指数基金: { type: '基金', tags: ['沪深300成分股'] },
  高净值专享私募1号: { type: '基金', code: 'P00001', tags: ['私募', '多策略'] },
  已停售债券基金A: { type: '基金', code: '006327', tags: ['债券'] },

  // 四款基础理财
  稳利宝: { type: '理财', tags: ['国债', '金融债'] },
  稳利宝稳健版: { type: '理财', tags: ['国债', '金融债'] },
  稳利宝保本版: { type: '理财', tags: ['国债', '政策性金融债'] },
  稳利宝货币基金: { type: '基金', tags: ['国债', '同业存单'] },
  汇添富: { type: '基金', tags: ['债券', '股票'] },
  汇添富稳健债券: { type: '基金', tags: ['债券', '股票'] },
  汇添富精选混合: { type: '基金', tags: ['股票', '债券'] },
  天天利: { type: '理财', tags: ['同业存单', '央行票据'] },
  天天利进取版: { type: '理财', tags: ['同业存单', '短债'] },
  安心宝: { type: '理财', tags: ['存款', '国债'] },
  安心宝定期: { type: '理财', tags: ['存款', '国债'] },
}

/** 关键词兜底 —— 只有 EXACT_HINTS 未命中时才生效 */
const KEYWORD_RULES: Array<{ test: RegExp; hint: ProductHint }> = [
  { test: /货币|现金宝|增新/, hint: { type: '基金', tags: ['货币市场工具'] } },
  { test: /私募|专享/, hint: { type: '基金', tags: ['私募'] } },
  { test: /指数|LOF|ETF联接|沪深300|中证/, hint: { type: '基金', tags: ['指数型'] } },
  { test: /基金|混合|债基/, hint: { type: '基金' } },
  { test: /寿险|年金|投连险|保险/, hint: { type: '保险' } },
  { test: /黄金|积存金/, hint: { type: '黄金', tags: ['实物黄金'] } },
  { test: /龙头股|蓝筹股|成长股|股票/, hint: { type: '股票', tags: ['股票'] } },
  { test: /逆回购|国债/, hint: { type: '理财', tags: ['国债'] } },
  { test: /理财|稳利宝|天天利|安心宝|组合/, hint: { type: '理财' } },
]

/**
 * 查产品展示信息。
 *
 * @param name 产品名（来自后端文本，可能带「（001051）」这类后缀）
 */
const CODE_HINTS: Record<string, ProductHint> = {}
for (const hint of Object.values(EXACT_HINTS)) {
  if (hint.code) CODE_HINTS[hint.code] = hint
}

export function metaForProduct(name: string, code?: string): {
  type?: ProductType
  code?: string
  tags?: string[]
  icon: string
  gradient: string
  accent: string
} {
  const cleaned = name
    .replace(/[（(]\d{6}[）)]/g, '')
    .replace(/\s+/g, '')
    .trim()

  // 名称里直接带了 6 位代码
  const inlineCode = name.match(/[（(](\d{6})[）)]/)?.[1]

  let hint = (code && CODE_HINTS[code]) || EXACT_HINTS[cleaned]
  if (!hint) {
    for (const rule of KEYWORD_RULES) {
      if (rule.test.test(cleaned)) {
        hint = rule.hint
        break
      }
    }
  }
  if (!hint) {
    const visual = typeMeta(undefined)
    return { icon: visual.icon, gradient: visual.gradient, accent: visual.accent }
  }

  const tm = typeMeta(hint.type)
  return {
    type: hint.type,
    code: inlineCode ?? hint.code,
    tags: hint.tags,
    icon: tm.icon,
    gradient: tm.gradient,
    accent: tm.accent,
  }
}

// ============================================================
// 常用短语
// ============================================================

/** 产品卡片上的操作文案 */
export const PRODUCT_ACTIONS = {
  buy: '买入',
  interpret: (name: string, locale = getActiveLocale()) => locale === 'en-US' ? `Explain ${name}.` : `解读一下${name}`,
  buyWithAmount: (name: string, amount: number | string, locale = getActiveLocale()) =>
    locale === 'en-US' ? `I want to buy ${name} for CNY ${amount}.` : `我要购买${name}，金额${amount}元`,
} as const

/** 买入金额档位（元） */
export const BUY_AMOUNT_PRESETS = [10000, 20000, 50000, 100000] as const

// ============================================================
// 产品卡指标格
// ============================================================

export interface ProductMetric {
  value: string
  unit?: string
  label: string
}

/**
 * 决定产品卡的指标格要渲染哪几格。
 *
 * 规则：**只渲染后端真的给了值的字段**。
 *
 * 后端 `wealthFilter()` 的推荐行是
 * `- 稳利宝稳健版: 年化收益3.5%, 中低风险, 灵活申赎`，本来就不含起购金额；
 * 固定占满三格会把「起购金额」渲染成「—」，用户会以为数据丢了一格。
 * 起购金额只在「解读产品」（走 SpecCard）里出现。
 */
export function productMetrics(p: {
  yieldText?: string
  yieldLabel?: string
  nav?: string
  term?: string
  minInvest?: string
}, locale = getActiveLocale()): ProductMetric[] {
  const english = locale === 'en-US'
  const yieldLabel = english ? 'Annualized Return' : '年化收益'
  const navLabel = english ? 'NAV' : '净值'
  const termLabel = english ? 'Term' : '投资期限'
  const minLabel = english ? 'Minimum Investment' : '起购金额'
  const out: ProductMetric[] = []

  if (p.yieldText) {
    const ym = p.yieldText.match(/^([\d.~]+)(%?)$/)
    out.push(
      ym
        ? { value: ym[1], unit: ym[2] || undefined, label: p.yieldLabel ?? yieldLabel }
        : // 万一是「3.0%~4.5%」这类非单一数值，原样展示也比显示「—」强
          { value: p.yieldText, label: p.yieldLabel ?? yieldLabel },
    )
  }

  if (p.nav) out.push({ value: p.nav, label: navLabel })
  if (p.term) out.push({ value: p.term, label: termLabel })

  if (p.minInvest) {
    out.push({
      value: p.minInvest.replace(/起$/, ''),
      unit: english ? undefined : '起',
      label: minLabel,
    })
  }

  return out
}
