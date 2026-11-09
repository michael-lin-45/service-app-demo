import { afterEach, describe, expect, it } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { MessageBubble } from './MessageBubble'
import { ChatView } from './ChatView'
import { RichCardRenderer } from './cards/RichCardRenderer'
import { QuestionCard } from './QuestionCard'
import { setActiveLocale } from '../lib/locale'
import { localizeWealthQuestionCards } from '../lib/questionPresentation'
import { buildQuestionCards } from '../lib/richParse'
import { PRODUCT_ACTIONS } from '../data/productMeta'
import type { RichCard } from '../types/chat'

afterEach(() => setActiveLocale('zh-CN'))
const cards: RichCard[] = [{ kind: 'products', source: 'parsed',
  title: '为您找到 1 款产品', subtitle: '点击「买入」直接下单，点卡片可让 AI 解读',
  products: [{ name: 'Steady Gain Balanced', code: 'WLB-WJ', riskLabel: 'Medium-low risk', yieldText: '3.5%', term: 'Flexible subscription' }] }]

describe('wealth recommendation visible chrome', () => {
  it('renders generated headings and buy controls in English without changing product data', () => {
    setActiveLocale('en-US')
    const before = JSON.stringify(cards)
    const html = renderToStaticMarkup(<RichCardRenderer cards={cards} />)
    expect(html).toContain('1 product found')
    expect(html).toContain('Select Buy to choose an amount; select a product for an AI explanation.')
    expect(html).toContain('Buy')
    expect(html).not.toMatch(/[\u3400-\u9fff]/)
    expect(html).toContain('WLB-WJ')
    expect(html).toContain('3.5')
    expect(JSON.stringify(cards)).toBe(before)
  })
  it('preserves Chinese chrome and custom server titles', () => {
    expect(renderToStaticMarkup(<RichCardRenderer cards={cards} />)).toContain('为您找到 1 款产品')
    setActiveLocale('en-US')
    const custom = [{ ...cards[0], source: 'server' as const, title: '客户自定义标题', subtitle: '原始说明' }]
    const html = renderToStaticMarkup(<RichCardRenderer cards={custom} />)
    expect(html).toContain('客户自定义标题')
    expect(html).toContain('原始说明')
  })
  it('translates pending, toolbar and send controls while keeping historical prose', () => {
    setActiveLocale('en-US')
    const pending = renderToStaticMarkup(<MessageBubble sessionId="locale-wealth" message={{ id: 'p', ts: 0, role: 'ai', status: 'pending', content: '' }} />)
    expect(pending).toContain('Thinking…')
    expect(pending).not.toContain('智能体正在思考')
    const html = renderToStaticMarkup(<ChatView messages={[{ id: 'a', ts: 0, role: 'ai', status: 'complete', content: '历史回答保留原文', intent: 'WEALTH_RECOMMEND' }]}
      sessionId="locale-wealth" isStreaming={false} onSend={() => {}} onAnswer={() => {}} onAbort={() => {}} onFlag={() => {}} onFeedback={() => {}} />)
    for (const label of ['Copy', 'Like', 'Dislike', 'Flag', 'Send', 'Wealth recommendation', '历史回答保留原文']) expect(html).toContain(label)
    for (const label of ['复制', '点赞', '点踩', '标记', '发送', '理财推荐']) expect(html).not.toContain(label)
  })
  it('renders controlled wealth and product questions in English', () => {
    setActiveLocale('en-US')
    for (const [question, labels] of [
      ['请问您的投资期限大概是多久？(短期/中期/长期)', ['What is your investment horizon?', 'Short term', 'Medium term', 'Long term', '3 options']],
      ['请问您的风险偏好是什么？(激进/稳健/保守)', ['What is your risk preference?', 'Aggressive', 'Balanced', 'Conservative']],
      ['请问您要解读哪个理财产品？(如:稳利宝、汇添富等)', ['Which wealth product would you like me to explain?', 'Examples; you can also enter another product name', 'Steady Gain', 'China Universal']],
      ['Which wealth product would you like me to explain? (e.g. Steady Gain / China Universal)', ['Which wealth product would you like me to explain?', 'Steady Gain', 'China Universal']],
    ] as const) {
      const html = renderToStaticMarkup(<QuestionCard question={question} onAnswer={() => {}} />)
      for (const label of labels) expect(html).toContain(label)
      expect(html).not.toMatch(/[\u3400-\u9fff]/)
    }
  })
  it('preserves canonical option values, unknown questions and original cards', () => {
    const question = '请问您的风险偏好是什么？(激进/稳健/保守)'
    const original = buildQuestionCards(question)
    const before = JSON.stringify(original)
    const projected = localizeWealthQuestionCards(original, question, 'en-US')
    expect(projected[0].options?.map(option => option.value)).toEqual(['激进', '稳健', '保守'])
    expect(projected[0].options?.map(option => option.label)).toEqual(['Aggressive', 'Balanced', 'Conservative'])
    expect(JSON.stringify(original)).toBe(before)
    expect(localizeWealthQuestionCards(original, question, 'zh-CN')).toBe(original)
    expect(localizeWealthQuestionCards(original, '客户自定义追问', 'en-US')).toBe(original)
    const productQuestion = '请问您要解读哪个理财产品？(如:稳利宝、汇添富等)'
    const products = localizeWealthQuestionCards(buildQuestionCards(productQuestion), productQuestion, 'en-US')
    expect(products[0].options?.map(option => option.value)).toEqual(['稳利宝', '汇添富'])
  })
  it('keeps native English skill questions fully English and returns canonical enum values', () => {
    setActiveLocale('en-US')
    for (const [question, values] of [
      ['What is your risk preference? (Aggressive/Balanced/Conservative)', ['激进', '稳健', '保守']],
      ['What is your investment horizon? (Short-term/Medium-term/Long-term)', ['短期', '中期', '长期']],
    ] as const) {
      const original = buildQuestionCards(question)
      const before = JSON.stringify(original)
      const projected = localizeWealthQuestionCards(original, question, 'en-US')
      expect(projected[0].options?.map(option => option.value)).toEqual(values)
      expect(JSON.stringify(original)).toBe(before)
      const html = renderToStaticMarkup(<QuestionCard question={question} onAnswer={() => {}} />)
      expect(html).not.toMatch(/[\u3400-\u9fff]/)
    }
  })
  it('generates an English explanation request without translating the product identity', () => {
    setActiveLocale('en-US')
    expect(PRODUCT_ACTIONS.interpret('Cash A ETF')).toBe('Explain Cash A ETF.')
    expect(PRODUCT_ACTIONS.interpret('活钱 A ETF')).toBe('Explain 活钱 A ETF.')
    setActiveLocale('zh-CN')
    expect(PRODUCT_ACTIONS.interpret('活钱 A ETF')).toBe('解读一下活钱 A ETF')
  })
})
