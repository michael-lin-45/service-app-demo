import { afterEach, describe, expect, it } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { ChatView } from './ChatView'
import { setActiveLocale } from '../lib/locale'

afterEach(() => setActiveLocale('zh-CN'))

describe('chat brand header follows the current language', () => {
  for (const streaming of [false, true]) {
    it(`renders the English brand and ${streaming ? 'busy' : 'online'} status`, () => {
      setActiveLocale('en-US')
      const html = renderToStaticMarkup(<ChatView messages={[]} sessionId="locale-header" isStreaming={streaming}
        onSend={() => {}} onAnswer={() => {}} onAbort={() => {}} onFlag={() => {}} />)
      expect(html).toContain('AI Banking Assistant')
      expect(html).toContain(streaming ? 'Working on it…' : 'Online')
      expect(html).not.toContain('AI 银行助手')
      expect(html).not.toContain('在线 · 可随时提问')
      expect(html).not.toContain('正在为您处理…')
    })
    it(`preserves the Chinese ${streaming ? 'busy' : 'online'} status`, () => {
      setActiveLocale('zh-CN')
      const html = renderToStaticMarkup(<ChatView messages={[]} sessionId="locale-header" isStreaming={streaming}
        onSend={() => {}} onAnswer={() => {}} onAbort={() => {}} onFlag={() => {}} />)
      expect(html).toContain('AI 银行助手')
      expect(html).toContain(streaming ? '正在为您处理…' : '在线 · 可随时提问')
    })
  }
})
