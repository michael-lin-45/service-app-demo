import { describe, expect, it, vi } from 'vitest'

// DOMPurify needs a browser window; this unit test keeps the real marked parser
// and bypasses only the sanitization boundary that is not available in node.
vi.mock('dompurify', () => ({
  default: {
    sanitize: (html: string) => html,
  },
}))

import { renderMarkdown } from './markdown'

describe('AI 解读 Markdown 展示', () => {
  it('产品数值中的波浪号和误用删除线标记不应渲染成删除线', () => {
    const html = renderMarkdown('历史年化收益区间为3.8%~5.8%，投资期限~36个月~，起购金额1000元。')

    expect(html).not.toContain('<del>')
    expect(html).toContain('3.8%~5.8%')
    expect(html).toContain('投资期限~36个月~')
  })
})
