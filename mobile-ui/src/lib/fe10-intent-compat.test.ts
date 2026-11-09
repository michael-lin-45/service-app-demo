import { describe, expect, it } from 'vitest'
import { getIntentMeta } from './intent'

describe('FE-10 intent labels preserve both known dictionary names and upstream raw intent ids', () => {
  it('maps all eleven declared dictionary ids without silently falling into chat', () => {
    const cases = [
      ['WEALTH_INTERPRET', '理财解读'], ['WEALTH_RECOMMEND', '理财推荐'], ['WEALTH_INQUIRY', '理财咨询'],
      ['TRANSFER', '转账'], ['TRANSFER_CONFIRM', '转账确认'], ['ACCOUNT_INQUIRY', '账户查询'],
      ['BALANCE_INQUIRY', '余额查询'], ['RISK_ASSESS', '风险评估'], ['RISK_WARNING', '风险提示'],
      ['CHITCHAT', '闲聊'], ['GREETING', '问候'],
    ]
    expect(cases).toHaveLength(11)
    for (const [id, label] of cases) expect(getIntentMeta(id).label).toBe(label)
  })

  it('preserves actual Spring and Jiuwen intent ids that are outside the display dictionary', () => {
    for (const id of ['BILL_QUERY', 'BILL_ACCOUNT_QUERY', 'ask_user', 'a2a:debit-agent:replace_debit_card',
      'a2a:credit-agent:replace_credit_card']) {
      expect(getIntentMeta(id).label).toBe(id)
      expect(getIntentMeta(id).label).not.toBe('闲聊')
    }
    expect(getIntentMeta().label).toBe('未识别')
  })
})
