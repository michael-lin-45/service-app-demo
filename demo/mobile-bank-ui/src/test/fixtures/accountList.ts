import type { AccountListContract } from '../../data/accounts'

/**
 * 测试专用账户列表夹具（模拟后端 `GET /api/bank/accounts` 响应）。
 * 仅被测试引用，不在应用运行路径中使用；数值取自 DB `customer_account` 种子。
 */
export const ACCOUNT_LIST_FIXTURE: AccountListContract = {
  contractVersion: 'account-list/v1',
  source: 'backend',
  customerId: 'SHEN_YAN',
  scope: 'ALL_ACTIVE_ACCOUNTS',
  currency: 'CNY',
  asOf: '2026-11-08T00:00:00+08:00',
  accounts: [
    {
      accountId: 'ACC_SHEN_01',
      type: 'DEBIT_CARD',
      label: '尾号****1234 储蓄卡',
      last4: '1234',
      currency: 'CNY',
      availableBalance: '85300.50',
      isDefault: true,
    },
    {
      accountId: 'ACC_SHEN_02',
      type: 'WEALTH_ACCOUNT',
      label: '尾号****5678 理财户',
      last4: '5678',
      currency: 'CNY',
      availableBalance: '200000.00',
      isDefault: false,
    },
  ],
  summary: { accountCount: 2, availableTotal: '285300.50', computedBy: 'backend' },
  unsupported: ['totalAssets', 'frozenAmount', 'holdings'],
}
