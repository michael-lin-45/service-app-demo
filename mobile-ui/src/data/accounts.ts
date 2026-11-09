/**
 * 账户展示字典。
 *
 * 数据来源：后端种子库 `scripts/wealth/db/init_db.py` 中客户「沈砚」的
 * `customer_account` 记录。这里**只做展示层补全** —— 账户余额、尾号、默认标记
 * 都与后端一致，用于把 `请选择扣款账户：\n1. 尾号****1234 储蓄卡`
 * 这类纯文本追问渲染成带余额的卡片。
 *
 * 注意：账户的**权威数据仍在后端**。这里只是一份用于美化 UI 的只读镜像，
 * 不参与任何计算。若后端种子数据变更，同步更新本文件即可。
 */

export interface DemoAccount {
  accountId: string
  /** 账户类型：DEBIT_CARD / WEALTH_ACCOUNT / SAVINGS_PASSBOOK … */
  type: string
  /** 后端 `account_label` 原文，如 `尾号****1234 储蓄卡` */
  label: string
  last4: string
  /** 可用余额（元），字符串保留原始精度 */
  balance: string
  isDefault: boolean
  /** 卡片图标字符 */
  icon: string
  /** 一句话说明，展示在卡片副标题 */
  hint: string
}

/** 与后端 `customer_account`（customer_id = 沈砚）保持一致 */
export const DEMO_ACCOUNTS: DemoAccount[] = [
  {
    accountId: 'ACC_SHEN_01',
    type: 'DEBIT_CARD',
    label: '尾号****1234 储蓄卡',
    last4: '1234',
    balance: '85,300.50',
    isDefault: true,
    icon: '卡',
    hint: '日常收支主账户',
  },
  {
    accountId: 'ACC_SHEN_02',
    type: 'WEALTH_ACCOUNT',
    label: '尾号****5678 理财户',
    last4: '5678',
    balance: '200,000.00',
    isDefault: false,
    icon: '财',
    hint: '理财产品专用账户',
  },
]

/** 按卡号后四位查找账户 */
export function findDemoAccount(last4: string): DemoAccount | undefined {
  return DEMO_ACCOUNTS.find((a) => a.last4 === last4)
}

/** 按后端 label 原文查找账户 */
export function findDemoAccountByLabel(label: string): DemoAccount | undefined {
  return DEMO_ACCOUNTS.find((a) => label.includes(a.last4) || label.includes(a.label))
}

/**
 * Tab 页「账户」用到的卡片级聚合视图。
 * 数值取自后端 `MockBankingService.accountBalanceQuery()` 的口径，
 * 便于静态 Tab 页与对话里的账户卡在数字上保持一致。
 *
 * ⚠️ 口径提示：本组数字来自 `accountBalanceQuery()`（综合资产视角，总资产 32.865 万），
 * 而 `DEMO_ACCOUNTS` 来自 `customer_account`（扣款账户视角，两张卡合计 28.53 万）。
 * 后端这两个 MOCK 数据集本身不闭合，前端只做忠实镜像、不做换算。
 * 展示时请勿把两者并排放在同一屏做加法，否则会出现「可用余额小于单卡余额」的观感矛盾。
 */
export const ACCOUNT_OVERVIEW = {
  total: '328,650.00',
  available: '78,650.00',
  frozen: '250,000.00',
  holdings: [
    { label: '理财产品', value: '120,000.00', hint: '稳利宝 5 万、汇添富 7 万', tone: 'brand' as const },
    { label: '股票市值', value: '85,000.00', hint: '科技成长 500 股、新能源 300 股', tone: 'warm' as const },
    { label: '基金', value: '35,000.00', hint: '沪深300 2 万、消费主题 1.5 万', tone: 'violet' as const },
    { label: '保险', value: '10,000.00', hint: '年金险现金价值', tone: 'mint' as const },
  ],
}

// ============================================================
// 持仓明细
// ============================================================

export interface HoldingPosition {
  name: string
  /** 持仓市值（元） */
  amount: string
  /** 换算占比展示，如 `20.0%` */
  share: string
  /** 后端括号内的原始持仓描述 */
  detail: string
  tone: 'brand' | 'warm' | 'violet' | 'mint'
  icon: string
}

/**
 * 6 项持仓明细 —— 取自后端 `accountBalanceQuery()` 的【持仓明细】段落。
 * 合计 250,000.00 元，与 `ACCOUNT_OVERVIEW.frozen` 对齐（每一项都可追溯到后端原文）。
 */
export const HOLDING_POSITIONS: HoldingPosition[] = [
  {
    name: '稳利宝稳健版',
    amount: '50,000.00',
    share: '20.0%',
    detail: '理财产品 · R2 中低风险',
    tone: 'brand',
    icon: '财',
  },
  {
    name: '汇添富稳健债券',
    amount: '70,000.00',
    share: '28.0%',
    detail: '理财产品 · R2 中低风险',
    tone: 'brand',
    icon: '财',
  },
  {
    name: '科技成长 / 新能源',
    amount: '85,000.00',
    share: '34.0%',
    detail: '股票 500 股 + 300 股',
    tone: 'warm',
    icon: '股',
  },
  {
    name: '沪深300指数基金',
    amount: '20,000.00',
    share: '8.0%',
    detail: '基金 · 指数型',
    tone: 'violet',
    icon: '基',
  },
  {
    name: '消费主题基金',
    amount: '15,000.00',
    share: '6.0%',
    detail: '基金 · 消费赛道',
    tone: 'violet',
    icon: '基',
  },
  {
    name: '年金险',
    amount: '10,000.00',
    share: '4.0%',
    detail: '保险 · 现金价值',
    tone: 'mint',
    icon: '保',
  },
]

// ============================================================
// 近 3 个月收支
// ============================================================

/**
 * 后端 `accountBalanceQuery()` 按 `LocalDate.now()` 逐月回推生成月份标题，
 * 所以前端也用同样的算法现算，避免写死后下个月就过期。
 *
 * @param offset 0 = 上个月，1 = 上上个月，以此类推
 */
export function monthLabel(offset: number): string {
  const d = new Date()
  d.setDate(1)
  d.setMonth(d.getMonth() - (offset + 1))
  return `${d.getFullYear()}年${String(d.getMonth() + 1).padStart(2, '0')}月`
}

/** 近 3 个月收支 —— 与后端 `accountBalanceQuery()` 的【近3个月应收情况】逐项一致 */
export const CASHFLOW = {
  months: [
    { label: monthLabel(2), income: '15,200.00', expense: '7,890.00', net: '7,310.00' },
    { label: monthLabel(1), income: '15,000.00', expense: '9,230.00', net: '5,770.00' },
    { label: monthLabel(0), income: '15,000.00', expense: '8,560.00', net: '6,440.00' },
  ],
  /** 后端返回的合计口径 */
  totalIncome: '45,200.00',
  totalExpense: '25,680.00',
  totalNet: '19,520.00',
  avgIncome: '15,066.67',
  avgExpense: '8,560.00',
  savingRate: '43.2%',
}
