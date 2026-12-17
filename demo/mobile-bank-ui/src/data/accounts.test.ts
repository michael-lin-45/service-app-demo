import { describe, expect, it } from 'vitest'
import { accountScopeHint, formatMoney, NOT_CONNECTED, type AccountListContract } from './accounts'
import { ACCOUNT_LIST_FIXTURE } from '../test/fixtures/accountList'

describe('账户合计口径文案（v1 accountCount 不等于合计纳入数）', () => {
  const mixed: AccountListContract = {
    ...ACCOUNT_LIST_FIXTURE,
    accounts: [
      ...ACCOUNT_LIST_FIXTURE.accounts,
      {
        ...ACCOUNT_LIST_FIXTURE.accounts[0],
        accountId: 'ACC_SHEN_03',
        currency: 'USD',
        availableBalance: '999.99',
        isDefault: false,
      },
    ],
    summary: { ...ACCOUNT_LIST_FIXTURE.summary, accountCount: 3 },
  }

  it('混币种时写「共 N 个有效账户」，不写「纳入 N 个」', () => {
    const hint = accountScopeHint(mixed)
    expect(hint).toContain('共 3 个有效账户')
    expect(hint).not.toContain('纳入')
    expect(hint).toContain('合计仅统计本币 CNY 账户')
    expect(hint).toContain('后端计算')
  })

  it('单币种时也保留两个范围的区分', () => {
    const hint = accountScopeHint(ACCOUNT_LIST_FIXTURE)
    expect(hint).toContain('共 2 个有效账户')
    expect(hint).toContain('本币 CNY')
    expect(hint).not.toContain('纳入')
  })

  it('API 夹具的超长精确字符串不被 Number() 破坏', () => {
    expect(formatMoney('9007199254740993.125')).toBe('9,007,199,254,740,993.12')
    expect(formatMoney(undefined)).toBe(NOT_CONNECTED)
  })
})
