import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { describe, expect, it } from 'vitest'
import { StatusBar } from './StatusBar'

describe('read-only business system badge (FE-04)', () => {
  it('shows deployment identity outside the session-switch button', () => {
    const html = renderToStaticMarkup(createElement(StatusBar, {
      sessionId: 'session-1', onSessionClick: () => undefined,
      systemKey: 'mobile-bank-jiuwen-java',
    }))
    expect(html).toContain('mobile-bank-jiuwen-java')
    expect(html).toContain('aria-label="业务系统归属"')
    expect(html).toContain('aria-haspopup="menu"')
    expect(html).toContain('data-testid="runtime-system-badge"')
    expect(html).not.toContain('<select')
    expect(html.match(/<button\b[^>]*>[\s\S]*?<\/button>/g)?.join(''))
      .not.toContain('mobile-bank-jiuwen-java')
  })

  it('shows an explicit unconfirmed state without assuming a default system', () => {
    const html = renderToStaticMarkup(createElement(StatusBar, {
      sessionId: 'session-2', onSessionClick: () => undefined, systemKey: null,
    }))
    expect(html).toContain('归属未确认')
    expect(html).not.toContain('mobile-bank-jiuwen-java')
  })
})
