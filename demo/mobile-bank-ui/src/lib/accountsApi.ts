import { ACCOUNTS_PATH } from '../config'
import type { AccountDto, AccountListContract } from '../data/accounts'

/**
 * 账户列表接口 —— 与 Spring 侧已落地的契约 account-list/v1 对接。
 *
 * 端点：`GET /api/bank/accounts`（`config.ts` 的 `ACCOUNTS_PATH`）。
 * **两栈共用这一条规范路径**，不从聊天端点推导：jiuwen 栈聊天端点是
 * `/api/jiuwen/workflow-bank/chat`，但两栈后端都服务 `/api/bank/accounts`，
 * 引擎差异只体现在代理目标上，UI 代码不分叉。
 * 响应：`AccountListContract`（见 `data/accounts.ts`）。
 *
 * 失败语义（后端约定）：
 * - 503 `ACCOUNT_SOURCE_UNAVAILABLE`：数据源不可达
 * - 400：身份缺失
 * - 200 + 空数组 + `"0.00"`：确无账户
 *
 * 任何失败都返回明确的不可用原因，**不回退任何静态金额、不使用本地 mock 冒充取数**。
 */

export type AccountFetchOutcome =
  | { status: 'ready'; data: AccountListContract }
  | { status: 'unavailable'; reason: string }

function isAccountListContract(value: unknown): value is AccountListContract {
  if (!value || typeof value !== 'object') return false
  const v = value as Partial<AccountListContract>
  return (
    v.contractVersion === 'account-list/v1' &&
    Array.isArray(v.accounts) &&
    typeof v.customerId === 'string' &&
    typeof v.currency === 'string' &&
    !!v.summary &&
    typeof v.summary.availableTotal === 'string' &&
    typeof v.summary.accountCount === 'number'
  )
}

/** 读取后端错误体里的 `code`（如 ACCOUNT_SOURCE_UNAVAILABLE） */
async function readErrorCode(response: Response): Promise<string | undefined> {
  try {
    const body: unknown = await response.json()
    if (body && typeof body === 'object') {
      // 真实 account-list/v1 错误体是 { contractVersion, customerId, error: { code, message } }；
      // 同时兼容顶层 { code } 的旧桩，避免把 503 只报成 HTTP 状态码而漏掉业务码。
      const direct = (body as { code?: unknown }).code
      if (typeof direct === 'string') return direct
      const nested = (body as { error?: unknown }).error
      if (nested && typeof nested === 'object') {
        const code = (nested as { code?: unknown }).code
        if (typeof code === 'string') return code
      }
    }
  } catch {
    // 错误体不是 JSON 时忽略，仅按 HTTP 状态给出原因
  }
  return undefined
}

function describeFailure(httpStatus: number, code?: string): string {
  if (code === 'ACCOUNT_SOURCE_UNAVAILABLE') {
    return '账户数据源暂不可用（ACCOUNT_SOURCE_UNAVAILABLE）'
  }
  if (httpStatus === 503) return '账户数据源暂不可用（HTTP 503）'
  if (httpStatus === 400) return '账户身份缺失（HTTP 400）'
  return `账户接口异常（HTTP ${httpStatus}）`
}

/** 取账户列表；失败时返回不可用原因，页面显示「未接入」且不展示任何静态金额 */
export async function fetchAccountList(signal?: AbortSignal): Promise<AccountFetchOutcome> {
  try {
    const response = await fetch(ACCOUNTS_PATH, {
      signal,
      cache: 'no-store',
      headers: { Accept: 'application/json' },
    })
    if (!response.ok) {
      return {
        status: 'unavailable',
        reason: describeFailure(response.status, await readErrorCode(response)),
      }
    }
    const payload: unknown = await response.json()
    if (!isAccountListContract(payload)) {
      return { status: 'unavailable', reason: '账户接口契约不符（account-list/v1）' }
    }
    return { status: 'ready', data: { ...payload, source: 'backend' } }
  } catch (error) {
    if (error instanceof DOMException && error.name === 'AbortError') {
      return { status: 'unavailable', reason: '账户接口请求已取消' }
    }
    return { status: 'unavailable', reason: '账户接口请求失败（网络异常或超时）' }
  }
}

/**
 * 最近一次成功取到的账户目录。
 *
 * Tab 页与对话里的「请选择扣款账户」选项卡共用这一份数据：
 * 对话文本仍以后端原文为准，前端只用它补余额/默认标记等展示信息。
 */
let directory: AccountDto[] = []

export function setAccountDirectory(accounts: AccountDto[]): void {
  directory = accounts
}

export function findAccountByLast4(last4: string): AccountDto | undefined {
  return directory.find((a) => a.last4 === last4)
}

export function getAccountDirectory(): AccountDto[] {
  return directory
}
