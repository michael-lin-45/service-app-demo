import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { describe, expect, it } from 'vitest'
import { AccountView } from './AccountView'
import { setActiveLocale } from '../lib/locale'
import type { AccountDirectorySnapshot } from '../data/accounts'
import { ACCOUNT_LIST_FIXTURE } from '../test/fixtures/accountList'

function render(directory: AccountDirectorySnapshot): string {
  return renderToStaticMarkup(createElement(AccountView, {
    onQuickSend: () => undefined,
    directory,
  }))
}

describe('账户页金额可用性（不把「未接入」包装成零）', () => {
  it('localizes missing holdings and keeps the bank’s available balance in English', () => {
    setActiveLocale('en-US')
    try {
      const html = render({ status: 'ready', data: ACCOUNT_LIST_FIXTURE })
      expect(html).toContain('Default debit card available balance')
      expect(html).toContain('85,300.50')
      expect(html).toContain('285,300.50')
      expect(html).toContain('Holdings, frozen balances, and total assets are unavailable')
      expect(html).not.toContain('328,650.00')
    } finally {
      setActiveLocale('zh-CN')
    }
  })
  it('接口不可用时显示裸「未接入」，不套 ¥ / 元', () => {
    const html = render({ status: 'unavailable', reason: '账户数据源暂不可用（HTTP 503）' })

    expect(html).toContain('未接入')
    expect(html).not.toContain('¥')
    expect(html).not.toContain('未接入元')
    expect(html).not.toContain('¥未接入')
    expect(html).toContain('账户数据源暂不可用')
  })

  it('有数据时金额与货币单位照常显示，合计取后端值', () => {
    const html = render({ status: 'ready', data: ACCOUNT_LIST_FIXTURE })

    expect(html).toContain('¥')
    expect(html).toContain('85,300.50')
    expect(html).toContain('285,300.50')
    expect(html).toContain('共 2 个有效账户')
    expect(html).not.toContain('纳入 2 个')
  })

  it('后端返回空列表时合计用响应里的 0.00，不写死静态文案', () => {
    const html = render({
      status: 'ready',
      data: {
        ...ACCOUNT_LIST_FIXTURE,
        accounts: [],
        summary: { accountCount: 0, availableTotal: '0.00', computedBy: 'backend' },
      },
    })

    expect(html).toContain('未接入')
    expect(html).toContain('合计 0.00')
    expect(html).not.toContain('¥')
  })
})
