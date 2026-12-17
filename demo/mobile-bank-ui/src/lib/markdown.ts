import { marked } from 'marked'
import DOMPurify from 'dompurify'

// 配置 marked
marked.setOptions({
  gfm: true,
  breaks: true,
  // 不需要懒同步渲染
  async: false,
})

/**
 * 渲染 Markdown -> 安全 HTML
 * - 输入：Markdown 字符串
 * - 输出：可用于 dangerouslySetInnerHTML 的 HTML 字符串
 */
export function renderMarkdown(md: string): string {
  if (!md) return ''
  // AI 金融解读里的 `~` 主要是收益区间或自然语言符号，不是删除语义。
  // marked 的 GFM 解析会把成对单波浪号（甚至跨越一段文本的波浪号）转成 <del>，
  // 于是模型偶尔输出的范围写法会在手机端显示成删除线。先转义波浪号，保留原文外观。
  const markdownForDisplay = md.replace(/~/g, '\\~')
  // 1. 解析
  const rawHtml = marked.parse(markdownForDisplay, { async: false }) as string
  // 2. 防 XSS
  return DOMPurify.sanitize(rawHtml, {
    ALLOWED_TAGS: [
      'h1', 'h2', 'h3', 'h4', 'h5', 'h6',
      'p', 'br', 'hr', 'blockquote',
      'ul', 'ol', 'li',
      'strong', 'em', 'del', 'code', 'pre',
      'a', 'img',
      'table', 'thead', 'tbody', 'tr', 'th', 'td',
      'span', 'div',
    ],
    ALLOWED_ATTR: ['href', 'title', 'alt', 'src', 'class'],
  })
}

/**
 * 把 Markdown 转成纯文本（用于复制 / 调试）
 */
export function markdownToText(md: string): string {
  if (!md) return ''
  return md
    // 去掉表格分隔行 | --- |
    .replace(/^\|?[\s\-:|]+\|?\s*$/gm, '')
    // 去掉 # 号
    .replace(/^#{1,6}\s+/gm, '')
    // 去掉加粗/斜体标记
    .replace(/[*_]{1,3}([^*_]+)[*_]{1,3}/g, '$1')
    // 表格里的 | 转成 \t
    .replace(/^\|/gm, '')
    .replace(/\|$/gm, '')
    .replace(/\|/g, '\t')
    // 去掉列表符号
    .replace(/^[\s]*[-*+]\s+/gm, '')
    .replace(/^[\s]*\d+\.\s+/gm, '')
    // 多余空行
    .replace(/\n{3,}/g, '\n\n')
    .trim()
}
