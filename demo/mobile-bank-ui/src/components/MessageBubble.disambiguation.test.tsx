import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { describe, expect, it, vi } from 'vitest'
import { MessageBubble } from './MessageBubble'
import type { ChatMessage, RichCard } from '../types/chat'

// SSR has no browser DOM. This suite tests card routing, not Markdown/XSS;
// the real browser leg uses the unmodified sanitizer and renderer.
vi.mock('../lib/markdown', () => ({ renderMarkdown: (value: string) => value, markdownToText: (value: string) => value }))

const serverCard: RichCard = { kind: 'option', source: 'server', title: 'SERVER-CANDIDATE-CARD',
  options: [
    { index: 1, label: 'Debit source label', value: 'a2a:debit-agent:replace_debit_card' },
    { index: 2, label: 'Credit source label', value: 'a2a:credit-agent:replace_credit_card' },
  ] }
const message: ChatMessage = { id: 'candidate-turn', role: 'ai', status: 'awaiting_user',
  content: '', ts: 1, type: 'DISAMBIGUATION', question: '请确认业务类别', cards: [serverCard] }
const render = (patch: Partial<ChatMessage> = {}) => renderToStaticMarkup(createElement(MessageBubble,
  { message: { ...message, ...patch }, sessionId: 'same-session', onAnswer: () => undefined }))

describe('source-owned question cards', () => {
  it('renders server options even when no prose preceded the question', () => {
    const html = render()
    expect(html).toContain('SERVER-CANDIDATE-CARD')
    expect(html).toContain('Debit source label')
    expect(html).toContain('Credit source label')
    expect(html.match(/SERVER-CANDIDATE-CARD/g)).toHaveLength(1)
  })
  it('does not duplicate the source card when prose was streamed before interrupt', () => {
    const html = render({ content: '先为您核实业务类别' })
    expect(html.match(/SERVER-CANDIDATE-CARD/g)).toHaveLength(1)
    expect(html).toContain('先为您核实业务类别')
    expect(html).not.toContain('直接在下方输入框回复即可')
  })
  it('uses source candidate ids for the legacy no-card fallback', () => {
    const html = render({ cards: undefined, options: ['actual-debit-id', 'actual-credit-id'] })
    expect(html).toContain('actual-debit-id')
    expect(html).toContain('actual-credit-id')
  })
  it('keeps open questions and manual input guidance when no candidates or cards exist', () => {
    const html = render({ cards: undefined, options: undefined, question: '请补充具体问题内容' })
    expect(html).toContain('请补充具体问题内容')
    expect(html).toContain('直接在下方输入框回复即可')
    expect(html).not.toContain('SERVER-CANDIDATE-CARD')
  })
  it('retains additional question instructions not absorbed by a source card', () => {
    const html = render({ question: '请选择业务，然后补充原卡尾号' })
    expect(html).toContain('请选择业务，然后补充原卡尾号')
    expect(html).toContain('SERVER-CANDIDATE-CARD')
  })
  it('does not repeat multiline source candidate labels while retaining an independent instruction', () => {
    const debit = '[Agent]\ndebit-agent\n\n[Agent scope]\n办理借记卡换卡\n\n[Skill]\nReplace debit card'
    const credit = '[Agent]\ncredit-agent\n\n[Agent scope]\n办理信用卡换卡\n\n[Skill]\nReplace credit card'
    const card: RichCard = { ...serverCard, options: [
      { index: 1, label: debit, value: 'original-debit' },
      { index: 2, label: credit, value: 'original-credit' },
    ] }
    const html = render({ cards: [card], question: `请选择要办理的业务：\n1. ${debit}\n2. ${credit}\n请携带原卡及证件。` })
    expect(html.match(/Replace debit card/g)).toHaveLength(1)
    expect(html.match(/Replace credit card/g)).toHaveLength(1)
    expect(html).toContain('请携带原卡及证件。')
  })
  it('never deletes a short option label from an independent instruction', () => {
    const card: RichCard = { ...serverCard, options: [
      { index: 1, label: '借记卡', value: 'debit' }, { index: 2, label: '信用卡', value: 'credit' },
    ] }
    const html = render({ cards: [card], question: '请选择类别：\n1. 借记卡\n2. 信用卡\n仅信用卡需本人办理。' })
    expect(html).toContain('仅信用卡需本人办理。')
  })
})
