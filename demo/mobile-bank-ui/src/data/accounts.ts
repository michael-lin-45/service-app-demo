/**
 * 账户数据契约（account-list/v1）与展示常量。
 *
 * **权威来源**：后端只读 SQLite `scripts/wealth/db/customer_risk.db` 的
 * `customer_account` 表。前端**不保存任何账户金额，也不自行求和** ——
 * 账户列表与「可用余额合计」一律由后端返回：列表是该客户全部 ACTIVE 账户，
 * 合计只累加响应币种的账户，两个范围不能混写成同一个「纳入 N 个账户」。
 *
 * **接口契约**：`GET /api/bank/accounts`（account-list/v1，Spring 侧已落地并实测）。
 * 前端一律走真实接口；接口失败时页面显示明确的不可用原因，
 * 不回落到任何本地演示金额，也不使用 mock 冒充端到端取数。
 */

/** 未接入占位：无真值来源的字段一律显示此文案，不用 0 / — 伪装成零 */
export const NOT_CONNECTED = '未接入'

/** 后端返回的单个账户（金额为十进制字符串，避免前端浮点误差） */
export interface AccountDto {
  accountId: string
  /** 账户类型：DEBIT_CARD / WEALTH_ACCOUNT / SAVINGS_PASSBOOK … */
  type: string
  /** 后端 `account_label` 原文，如 `尾号****1234 储蓄卡` */
  label: string
  last4: string
  currency: string
  /** 该账户可用余额（十进制字符串，如 `"85300.50"`） */
  availableBalance: string
  isDefault: boolean
}

/** 后端计算的概览合计（前端不得自行求和） */
export interface AccountSummaryContract {
  /** 账户列表长度（该客户全部 ACTIVE 账户）；不等于合计纳入的账户数 */
  accountCount: number
  /** 可用余额合计（十进制字符串） */
  availableTotal: string
  /** 计算方：必须由后端计算 */
  computedBy: 'backend'
}

/** `GET /api/bank/accounts` 响应契约 */
export interface AccountListContract {
  contractVersion: 'account-list/v1'
  /** 取数来源：真实后端接口 */
  source: 'backend'
  customerId: string
  /** 列表口径：当前客户下全部 ACTIVE 账户（合计另按响应币种过滤） */
  scope: 'ALL_ACTIVE_ACCOUNTS'
  currency: string
  asOf: string
  accounts: AccountDto[]
  summary: AccountSummaryContract
  /** 后端明确尚无数据源的字段（holdings / frozenAmount / totalAssets …）；前端一律显示「未接入」 */
  unsupported: string[]
}

/**
 * 金额展示格式化：纯字符串处理（整数分组 + 补齐两位小数），
 * 不经过 `Number()`，避免大额/长小数丢精度；非法输入显示「未接入」。
 */
export function formatMoney(value: string | null | undefined): string {
  if (!value) return NOT_CONNECTED
  const raw = String(value).replace(/,/g, '').trim()
  if (!/^[+-]?\d+(\.\d+)?$/.test(raw)) return NOT_CONNECTED
  const negative = raw.startsWith('-')
  const unsigned = raw.replace(/^[+-]/, '')
  const [intPart, fracPart = ''] = unsigned.split('.')
  const frac = (fracPart + '00').slice(0, 2)
  const grouped = intPart.replace(/\B(?=(\d{3})+(?!\d))/g, ',')
  return `${negative ? '-' : ''}${grouped}.${frac}`
}

/**
 * 合计口径说明：accountCount 是全部 ACTIVE 账户数，availableTotal 只统计响应币种。
 * 混币种时把两个范围分开写，不得写成「纳入 N 个账户」（那会把非本币账户算进合计）。
 */
export function accountScopeHint(contract: AccountListContract): string {
  return `当前客户 ${contract.customerId} · 本币 ${contract.currency} · 共 ${contract.summary.accountCount} 个有效账户`
    + ` · 合计仅统计本币 ${contract.currency} 账户（后端计算）`
}

/** 账户目录的加载状态（供 Tab 页与对话选项卡共用同一份后台数据） */
export type AccountDirectorySnapshot =
  | { status: 'loading' }
  | { status: 'ready'; data: AccountListContract }
  | { status: 'unavailable'; reason: string }
