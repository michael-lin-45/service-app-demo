import { useMemo } from 'react'
import { buildQuestionCards, residualQuestion } from '../lib/richParse'
import { RichCardRenderer } from './cards/RichCardRenderer'
import { useI18n } from '../lib/i18n'
import { localizeWealthQuestionCards } from '../lib/questionPresentation'
import type { RichCard } from '../types/chat'

interface QuestionCardProps {
  question: string
  serverCards?: RichCard[]
  candidateIntents?: string[]
  onAnswer: (answer: string, label?: string) => void
  /** 用户已回答的选项（回传原文）；有值时高亮该项并禁用整卡 */
  selected?: string
  disabled?: boolean
}

/**
 * INTERRUPTED / DISAMBIGUATION 追问卡片。
 *
 * 从「一排文字胶囊」升级为「可点选的卡片」：账户选择带余额与默认标记、
 * 基金选择带代码、金额追问直接给档位。
 *
 * 解析不出任何可选项时（例如「请问您要转给谁？」这类开放问题），
 * 改成一张「AI 追问卡」把问题本身摆出来，并说明在下方输入框回复 ——
 * 绝不假装有选项，也绝不把问题正文丢掉（只留一句「请在下方输入框回复」
 * 用户根本不知道 AI 在问什么）。
 *
 * 注意：这里**不渲染意图标签**。追问本质上是 AI 消息的一部分，意图标签由
 * `MessageBubble` 在气泡头部统一渲染；卡片里再放一个会出现两个一样的标签。
 */
export function QuestionCard({ question, serverCards, candidateIntents, onAnswer, selected, disabled }: QuestionCardProps) {
  const { locale, t } = useI18n()
  const hasServerCards = !!serverCards?.length
  const cards = useMemo(
    () => hasServerCards ? serverCards! : localizeWealthQuestionCards(buildQuestionCards(question, candidateIntents), question, locale),
    [hasServerCards, serverCards, question, candidateIntents, locale],
  )
  const locked = disabled || !!selected

  if (!cards.length) {
    return (
      <div className="w-full bg-surface rounded-card shadow-card px-3.5 py-3 card-enter">
        <div className="flex items-start gap-2.5">
          <div className="w-6 h-6 rounded-full bg-brand-tint flex items-center justify-center flex-shrink-0 mt-px">
            <svg viewBox="0 0 12 12" className="w-3 h-3 text-brand" fill="none">
              <path
                d="M4.2 4.4a1.8 1.8 0 1 1 2.3 1.7c-.4.15-.6.5-.6.9v.3"
                stroke="currentColor"
                strokeWidth="1.4"
                strokeLinecap="round"
              />
              <circle cx="6" cy="9.4" r="0.8" fill="currentColor" />
            </svg>
          </div>
          <div className="flex-1 min-w-0">
            {question && (
              <div className="text-[16.5px] font-semibold text-ink leading-snug">{question}</div>
            )}
            <div className="text-[14px] text-ink-3 mt-1.5 flex items-center gap-1.5">
              <span className="w-1 h-1 rounded-full bg-brand animate-pulse flex-shrink-0" />
              {t('question.reply')}
            </div>
          </div>
        </div>
      </div>
    )
  }

  // 卡片已经承载了「标题 + 全部选项」，问题原文里的编号清单已被卡片取代，
  // 只剩标题的话就没必要再抄一遍（会明显重复）。参见 residualQuestion。
  // 确认卡这类标了 absorbsQuestion 的卡片更进一步：追问里的每一项都已进字段表，
  // 原文一个字都不必再展示。
  // Source labels may span several lines. Remove only the exact source-owned
  // blocks before the legacy numbered-list cleanup; keep independent instructions.
  const questionWithoutOptions = hasServerCards
    ? cards.reduce((text, card) => (card.options ?? []).reduce((rest, option) => {
        const label = option.label.replace(/\r\n/g, '\n').trim()
        if (!label) return rest
        const escaped = label.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
        const block = new RegExp(`(^|\\n)[ \\t]*(?:\\d{1,2}[ \\t]*[.、)）][ \\t]*)?${escaped}[ \\t]*(?=\\n|$)`, 'g')
        return rest.replace(block, '$1')
      }, text), question.replace(/\r\n/g, '\n'))
    : question
  const residual = cards[0]?.absorbsQuestion
    ? ''
    : residualQuestion(questionWithoutOptions, cards[0]?.title)

  return (
    <div className="w-full flex flex-col gap-2">
      {/* 仅当问题里还有卡片承载不了的补充说明时才保留原文 */}
      {residual && (
        <div className="px-0.5">
          <span className="text-[14.5px] text-ink-3 leading-snug line-clamp-2">{residual}</span>
        </div>
      )}
      <RichCardRenderer cards={cards} onAnswer={onAnswer} selected={selected} disabled={locked} />
    </div>
  )
}
