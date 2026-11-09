import { describe, expect, it } from 'vitest'
import { enUS, zhCN } from './index'

function tokens(text: string) {
  return (text.match(/\{[^{}]+\}/g) || []).sort().join('|')
}

describe('bank locale resources', () => {
  it('Chinese and English have the same keys and placeholders', () => {
    const zhKeys = Object.keys(zhCN).sort()
    const enKeys = Object.keys(enUS).sort()
    expect(enKeys).toEqual(zhKeys)
    const mismatches = zhKeys.filter((key) => tokens(zhCN[key as keyof typeof zhCN]) !== tokens(enUS[key as keyof typeof enUS]))
    expect(mismatches).toEqual([])
  })
})
