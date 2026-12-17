import { afterEach, expect, test } from 'vitest'
import { setActiveLocale } from './locale'
import { buildQuestionCards, splitContentAndCards } from './richParse'
import { renderTemplate } from './formInput'

afterEach(() => setActiveLocale('zh-CN'))

test('English transfer amount and presets use the actual CNY transaction currency', () => {
  setActiveLocale('en-US')
  const form = buildQuestionCards('How much would you like to transfer?').find(c => c.kind === 'form')
  expect(form?.kind).toBe('form')
  if (form?.kind !== 'form') throw new Error('Missing real transfer amount form')
  const amount = form.formFields?.find(f => f.key === 'amount')
  expect(amount?.unit).toBe('CNY')
  expect(amount?.quickOptions?.map(o => o.label)).toEqual(['CNY 500', 'CNY 1,000', 'CNY 5,000', 'CNY 10,000'])
  expect(renderTemplate(form.submitTemplate!, { amount: '500', purpose: 'rent' })).toBe('Transfer CNY 500, note: rent')
})

test('Chinese transfer amount keeps the original labels and numeric values', () => {
  const form = buildQuestionCards('请问您要转多少金额？').find(c => c.kind === 'form')
  if (form?.kind !== 'form') throw new Error('Missing real Chinese transfer form')
  expect(form.formFields?.find(f => f.key === 'amount')?.unit).toBe('元')
  expect(form.formFields?.find(f => f.key === 'amount')?.quickOptions?.[0]).toEqual({ label: '¥500', value: '500' })
})

test('A known code associates visual metadata even when only the display name changes', () => {
  setActiveLocale('en-US')
  // Counterfactual display name; code is the authoritative known identity.
  const result = splitContentAndCards('- Renamed Cash Product: Code 001051, Annualized Return 3.0%, Low risk, Flexible subscription and redemption')
  const card = result.cards.find(c => c.kind === 'products')
  if (card?.kind !== 'products') throw new Error('Missing product card')
  expect(card.products?.[0]).toMatchObject({ name: 'Renamed Cash Product', code: '001051', type: '基金', yieldText: '3.0%' })
  expect(card.products?.[0].tags).toContain('货币市场工具')
})

test('English backend purchase confirmation sends exactly one CNY currency prefix', () => {
  setActiveLocale('en-US')
  const cards = buildQuestionCards('Please confirm this purchase:\nFund: China Cash Money Market Fund\nAmount: CNY 10000.00\nDebit account: Wealth account ****5678')
  const option = cards.flatMap(c => c.kind === 'spec' ? c.actions ?? [] : []).find(o => o.send?.startsWith('Buy '))
  expect(option?.send).toBe('Buy China Cash Money Market Fund for CNY 10000, debit account ending 5678')
})

test('English demo transfer confirmation offers explicit confirm and cancel actions', () => {
  setActiveLocale('en-US')
  const [card] = buildQuestionCards(
    'Please confirm this demo transfer:\\nRecipient: Tom\\nTransfer amount: CNY 1.00\\nReply Confirm or Cancel.',
  )

  expect(card.kind).toBe('spec')
  expect(card.title).toBe('Confirm demo transfer')
  expect(card.fields).toEqual([
    { label: 'Recipient', value: 'Tom' },
    { label: 'Transfer amount', value: 'CNY 1.00' },
  ])
  expect(card.actions).toEqual([
    { label: 'Confirm transfer', send: 'Confirm', style: 'primary' },
    { label: 'Cancel transfer', send: 'Cancel', style: 'secondary' },
  ])
})

test('Chinese transfer confirmation omits demo wording and offers explicit confirm and cancel actions', () => {
  const [card] = buildQuestionCards(
    '请确认本次转账：\\n收款人：Tom\\n转账金额：1.00元\\n回复确认或取消。',
  )

  expect(card.kind).toBe('spec')
  expect(card.title).toBe('确认转账')
  expect(card.subtitle).toBe('请核对收款人和转账金额，再确认或取消此笔转账。')
  expect(card.fields).toEqual([
    { label: '收款人', value: 'Tom' },
    { label: '转账金额', value: '1.00元' },
  ])
  expect(card.actions).toEqual([
    { label: '确认转账', send: '确认', style: 'primary' },
    { label: '取消转账', send: '取消', style: 'secondary' },
  ])
})

test('English transfer confirmation omits demo wording and offers explicit confirm and cancel actions', () => {
  setActiveLocale('en-US')
  const [card] = buildQuestionCards(
    'Please confirm this transfer:\\nRecipient: Tom\\nTransfer amount: CNY 1.00\\nReply Confirm or Cancel.',
  )

  expect(card.kind).toBe('spec')
  expect(card.title).toBe('Confirm transfer')
  expect(card.subtitle).toBe('Review the recipient and amount, then confirm or cancel this transfer.')
  expect(card.fields).toEqual([
    { label: 'Recipient', value: 'Tom' },
    { label: 'Transfer amount', value: 'CNY 1.00' },
  ])
  expect(card.actions).toEqual([
    { label: 'Confirm transfer', send: 'Confirm', style: 'primary' },
    { label: 'Cancel transfer', send: 'Cancel', style: 'secondary' },
  ])
})

test('Chinese demo transfer confirmation offers explicit confirm and cancel actions', () => {
  const [card] = buildQuestionCards(
    '请确认本次模拟转账：\\n收款人：Tom\\n转账金额：1.00元\\n回复确认或取消。',
  )

  expect(card.kind).toBe('spec')
  expect(card.title).toBe('确认模拟转账')
  expect(card.fields).toEqual([
    { label: '收款人', value: 'Tom' },
    { label: '转账金额', value: '1.00元' },
  ])
  expect(card.actions).toEqual([
    { label: '确认转账', send: '确认', style: 'primary' },
    { label: '取消转账', send: '取消', style: 'secondary' },
  ])
})
