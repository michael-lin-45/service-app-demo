import { describe, expect, it, vi, afterEach } from 'vitest'
import { fetchAccountList, findAccountByLast4, setAccountDirectory } from './accountsApi'
import { formatMoney, NOT_CONNECTED } from '../data/accounts'
import { ACCOUNT_LIST_FIXTURE } from '../test/fixtures/accountList'

afterEach(() => {
  vi.restoreAllMocks()
})

function jsonResponse(status: number, body: unknown) {
  return { ok: status >= 200 && status < 300, status, json: async () => body }
}

describe('账户列表取数（account-list/v1）', () => {
  it('两栈共用唯一规范路径 /api/bank/accounts，不从聊天端点推导', async () => {
    const fetchMock = vi.fn().mockResolvedValue(jsonResponse(200, ACCOUNT_LIST_FIXTURE))
    vi.stubGlobal('fetch', fetchMock)

    await fetchAccountList()

    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(fetchMock.mock.calls[0][0]).toBe('/api/bank/accounts')
  })

  it('成功响应标记 source=backend，合计直接用后端 summary.availableTotal', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(jsonResponse(200, ACCOUNT_LIST_FIXTURE)))
    const outcome = await fetchAccountList()

    expect(outcome.status).toBe('ready')
    if (outcome.status !== 'ready') return
    expect(outcome.data.source).toBe('backend')
    expect(outcome.data.summary.availableTotal).toBe('285300.50')
    expect(outcome.data.summary.computedBy).toBe('backend')
    expect(outcome.data.accounts).toHaveLength(2)
  })

  it('200 空列表 + 0.00 也是合法状态（确无账户）', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(
        jsonResponse(200, {
          ...ACCOUNT_LIST_FIXTURE,
          accounts: [],
          summary: { accountCount: 0, availableTotal: '0.00', computedBy: 'backend' },
        }),
      ),
    )
    const outcome = await fetchAccountList()

    expect(outcome.status).toBe('ready')
    if (outcome.status !== 'ready') return
    expect(outcome.data.accounts).toEqual([])
    expect(formatMoney(outcome.data.summary.availableTotal)).toBe('0.00')
  })

  it('503 ACCOUNT_SOURCE_UNAVAILABLE → 明确不可用原因，不回退金额', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(jsonResponse(503, { code: 'ACCOUNT_SOURCE_UNAVAILABLE' })),
    )
    const outcome = await fetchAccountList()

    expect(outcome.status).toBe('unavailable')
    if (outcome.status !== 'unavailable') return
    expect(outcome.reason).toContain('ACCOUNT_SOURCE_UNAVAILABLE')
  })

  it('真实 v1 错误体 error.code 也能解析出业务码（不是只报 HTTP 状态）', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(jsonResponse(503, {
        contractVersion: 'account-list/v1',
        customerId: '沈砚',
        error: { code: 'ACCOUNT_SOURCE_UNAVAILABLE', message: '账户数据源不可达' },
      })),
    )
    const outcome = await fetchAccountList()

    expect(outcome.status).toBe('unavailable')
    if (outcome.status !== 'unavailable') return
    expect(outcome.reason).toContain('ACCOUNT_SOURCE_UNAVAILABLE')
  })

  it('400 身份缺失 → 不可用原因含身份缺失', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(jsonResponse(400, { code: 'BAD_REQUEST' })))
    const outcome = await fetchAccountList()

    expect(outcome.status).toBe('unavailable')
    if (outcome.status !== 'unavailable') return
    expect(outcome.reason).toContain('身份缺失')
  })

  it('网络异常/超时 → 不可用，不返回任何本地金额', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('offline')))
    const outcome = await fetchAccountList()

    expect(outcome.status).toBe('unavailable')
    if (outcome.status !== 'unavailable') return
    expect(outcome.reason).toContain('网络异常或超时')
  })

  it('契约不符 → 不可用', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(jsonResponse(200, { contractVersion: 'v0', accounts: [] })),
    )
    const outcome = await fetchAccountList()

    expect(outcome.status).toBe('unavailable')
  })

  it('金额按 decimal string 格式化，不经过 Number() 丢精度', () => {
    expect(formatMoney('85300.50')).toBe('85,300.50')
    expect(formatMoney('85300.5')).toBe('85,300.50')
    expect(formatMoney('85300')).toBe('85,300.00')
    expect(formatMoney('12345678901234567890.12')).toBe('12,345,678,901,234,567,890.12')
    expect(formatMoney(undefined)).toBe(NOT_CONNECTED)
    expect(formatMoney('not-a-number')).toBe(NOT_CONNECTED)
  })

  it('账户目录按 last4 命中（Tab 与对话选项卡共用同一份数据）', () => {
    setAccountDirectory(ACCOUNT_LIST_FIXTURE.accounts)
    expect(findAccountByLast4('1234')?.accountId).toBe('ACC_SHEN_01')
    expect(findAccountByLast4('5678')?.accountId).toBe('ACC_SHEN_02')
  })
})
