import type { RichCard } from '../types/chat'
import type { AppLocale } from './locale'
import { messages } from '../locales'
import { buildQuestionCards } from './richParse'

// Only these shipped skill templates are owned display copy. Unknown questions stay verbatim.
export function localizeWealthQuestionCards(cards: RichCard[], question: string, locale: AppLocale): RichCard[] {
  if (locale !== 'en-US') return cards
  const normalized = question.trim().replace(/（/g, '(').replace(/）/g, ')')
  const productQuestion = '请问您要解读哪个理财产品？(如:稳利宝、汇添富等)'
  const englishProductQuestion = 'Which wealth product would you like me to explain? (e.g. Steady Gain / China Universal)'
  const riskQuestion = '请问您的风险偏好是什么？(激进/稳健/保守)'
  const horizonQuestion = '请问您的投资期限大概是多久？(短期/中期/长期)'
  const englishRiskQuestion = 'What is your risk preference? (Aggressive/Balanced/Conservative)'
  const englishHorizonQuestion = 'What is your investment horizon? (Short-term/Medium-term/Long-term)'
  const kind = normalized === riskQuestion || normalized === englishRiskQuestion ? 'risk'
    : normalized === horizonQuestion || normalized === englishHorizonQuestion ? 'horizon'
    : normalized === productQuestion || normalized === englishProductQuestion ? 'product' : null
  if (!kind) return cards
  const copy = messages[locale]
  const options: Record<string, string> = kind === 'product'
    ? { 稳利宝: copy['question.productSteady'], 汇添富: copy['question.productUniversal'] }
    : kind === 'risk'
    ? { 激进: copy['question.aggressive'], 稳健: copy['question.balanced'], 保守: copy['question.conservative'] }
    : { 短期: copy['question.short'], 中期: copy['question.medium'], 长期: copy['question.long'] }
  const canonicalQuestion = normalized === englishProductQuestion ? productQuestion
    : normalized === englishRiskQuestion ? riskQuestion
    : normalized === englishHorizonQuestion ? horizonQuestion : null
  const original = canonicalQuestion ? buildQuestionCards(canonicalQuestion) : cards
  return original.map(card => card.source === 'parsed' && card.kind === 'option' ? {
    ...card,
    title: copy[kind === 'product' ? 'question.product' : kind === 'risk' ? 'question.risk' : 'question.horizon'],
    subtitle: copy[kind === 'product' ? 'question.examples' : 'question.continue'],
    absorbsQuestion: true,
    options: card.options?.map(option => ({
      ...option,
      value: option.value ?? option.label,
      label: Object.prototype.hasOwnProperty.call(options, option.label) ? options[option.label] : option.label,
    })),
  } : card)
}
