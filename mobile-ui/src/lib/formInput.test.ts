import { describe, expect, it } from 'vitest'
import { renderTemplate, sanitizeAmount } from './formInput'

describe('renderTemplate：把表单输入拼成「要发给后端的一句话」', () => {
  const TPL = '转账{amount}元[，备注：{purpose}]'

  it('备注为空时可选段整段消失（不留一个悬空的冒号）', () => {
    expect(renderTemplate(TPL, { amount: '500', purpose: '' })).toBe('转账500元')
  })

  it('填了备注就带上', () => {
    expect(renderTemplate(TPL, { amount: '3200', purpose: '房租' })).toBe('转账3200元，备注：房租')
  })

  it('只有空白字符也算空', () => {
    expect(renderTemplate(TPL, { amount: '500', purpose: '   ' })).toBe('转账500元')
  })

  it('没有可选段的模板照常工作', () => {
    expect(renderTemplate('转账{amount}元', { amount: '88' })).toBe('转账88元')
  })

  it('输入值首尾空格被去掉', () => {
    expect(renderTemplate(TPL, { amount: ' 500 ', purpose: ' 房租 ' })).toBe(
      '转账500元，备注：房租',
    )
  })

  it('可选段含多个占位时，任意一个为空就整段丢弃', () => {
    expect(
      renderTemplate('转账{amount}元[（{bank}-{purpose}）]', {
        amount: '1',
        bank: '工行',
        purpose: '',
      }),
    ).toBe('转账1元')
  })

  it('方括号段内没有占位时按原样保留（不误伤纯文案）', () => {
    expect(renderTemplate('转账{amount}元[实时到账]', { amount: '1' })).toBe(
      '转账1元[实时到账]',
    )
  })
})

describe('sanitizeAmount：金额输入框的字符过滤', () => {
  it('去掉非数字、非小数点字符', () => {
    expect(sanitizeAmount('abc12元')).toBe('12')
  })

  it('只保留一个小数点', () => {
    expect(sanitizeAmount('1.2.3')).toBe('1.23')
  })

  it('小数最多两位（到分为止）', () => {
    expect(sanitizeAmount('1000.567')).toBe('1000.56')
  })

  it('整数原样通过', () => {
    expect(sanitizeAmount('5000')).toBe('5000')
  })

  it('允许以小数点结尾（用户正在输入的中间态）', () => {
    expect(sanitizeAmount('12.')).toBe('12.')
  })

  it('空串不炸', () => {
    expect(sanitizeAmount('')).toBe('')
  })
})
