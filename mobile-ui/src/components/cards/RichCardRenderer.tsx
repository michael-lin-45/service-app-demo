import { useEffect } from 'react'
import { useI18n } from '../../lib/i18n'
import type { CardSendHandler, RichCard } from '../../types/chat'
import { postBoundInteraction } from '../../lib/boundInteraction'
import { ProductCardList } from './ProductCardList'
import { OptionPickerCard } from './OptionPickerCard'
import { InputFormCard } from './InputFormCard'
import { AccountSummaryCard } from './AccountSummaryCard'
import { CompareCard, SpecCard } from './SpecCard'

export { CardShell, CardHead, RiskBadge, Chip, MetricStrip, FieldRow, CardFootnote, PrimaryButton, GhostButton, BrandButton } from './CardShell'
export { ProductCardList } from './ProductCardList'
export { OptionPickerCard } from './OptionPickerCard'
export { InputFormCard } from './InputFormCard'
export { AccountSummaryCard } from './AccountSummaryCard'
export { SpecCard, CompareCard } from './SpecCard'

interface RichCardRendererProps {
  cards: RichCard[]
  /** 发送新消息（购买、对比、解读等主动作） */
  onSend?: CardSendHandler
  /** 回答追问（选项卡） */
  onAnswer?: (text: string, label?: string) => void
  /** 已选中的选项原文 —— 用于回看历史时高亮用户当初选了什么 */
  selected?: string
  disabled?: boolean
  tracking?: { sessionId: string; turnId: string; searchId: string }
}

/**
 * 卡片分发器 —— 把 `RichCard[]` 渲染成对应的卡片组件。
 *
 * 顺序即视觉优先级：账户概览（结论）→ 产品列表（可选品）→ 选项（待用户决策）→ 规格（细节）。
 */
export function RichCardRenderer({ cards, onSend, onAnswer, selected, disabled, tracking }: RichCardRendererProps) {
  const { locale, t } = useI18n()
  /**
   * 展示即上报 `shown`：只对**带后端绑定**的卡发，没有绑定的卡照常渲染但不上报。
   * 依赖 `cards` 整体，避免逐卡调用 hook；去重由 `postBoundInteraction` 负责。
   */
  useEffect(() => {
    for (const card of cards) postBoundInteraction(card.interaction, 'shown')
  }, [cards])

  if (!cards.length) return null

  /** 点击该卡上的任何动作前先记 `clicked`；上报失败不影响后续发送。 */
  const boundSend = (card: RichCard): CardSendHandler => (text, flow) => {
    postBoundInteraction(card.interaction, 'clicked')
    onSend?.(text, flow)
  }
  const boundAnswer = (card: RichCard) => (text: string, label?: string) => {
    postBoundInteraction(card.interaction, 'clicked')
    if (onAnswer) onAnswer(text, label)
    else onSend?.(text)
  }

  const ordered = [
    ...cards.filter((c) => c.kind === 'account'),
    ...cards.filter((c) => c.kind === 'products'),
    ...cards.filter((c) => c.kind === 'option'),
    ...cards.filter((c) => c.kind === 'form'),
    ...cards.filter(
      (c) =>
        c.kind !== 'account' &&
        c.kind !== 'products' &&
        c.kind !== 'option' &&
        c.kind !== 'form',
    ),
  ]

  return (
    <div className="flex flex-col gap-2.5 w-full">
      {ordered.map((card, i) => {
        const key = `${card.kind}-${i}-${card.title ?? ''}`
        switch (card.kind) {
          case 'products':
            return (
              <ProductCardList
                key={key}
                products={card.products ?? []}
                title={locale === 'en-US' && card.source === 'parsed' && /^为您找到 \d+ 款产品$/.test(card.title ?? '')
                  ? t(card.products?.length === 1 ? 'card.productSingle' : 'card.productCount', { count: card.products?.length ?? 0 }) : card.title}
                subtitle={locale === 'en-US' && card.source === 'parsed' && card.subtitle === '点击「买入」直接下单，点卡片可让 AI 解读' ? t('card.productHint') : card.subtitle}
                footnote={card.footnote}
                actions={card.actions?.map((a) => ({ label: card.source === 'parsed' && a.label === '对比这几款' ? t('card.compare') : a.label, send: a.send, productCodes: a.productCodes }))}
                onSend={boundSend(card)}
                tracking={tracking}
                disabled={disabled}
              />
            )

          case 'option':
            return (
              <OptionPickerCard
                key={key}
                title={card.title}
                subtitle={card.subtitle}
                options={card.options ?? []}
                customInput={card.customInput}
                footnote={card.footnote}
                onAnswer={boundAnswer(card)}
                selected={selected}
                disabled={disabled}
              />
            )

          case 'account':
            return (
              <AccountSummaryCard
                key={key}
                title={card.title}
                account={card.account ?? {}}
                actions={card.actions?.map((a) => ({ label: a.label, send: a.send }))}
                onSend={boundSend(card)}
                disabled={disabled}
              />
            )

          case 'compare':
            return <CompareCard key={key} card={card} />

          case 'form':
            return (
              <InputFormCard
                key={key}
                title={card.title}
                subtitle={card.subtitle}
                fields={card.formFields ?? []}
                submitTemplate={card.submitTemplate ?? ''}
                submitLabel={card.submitLabel}
                footnote={card.footnote}
                // 提交的是「按模板拼好的那句话」，语义上等同回答追问
                onSubmit={boundAnswer(card)}
                disabled={disabled}
              />
            )

          case 'spec':
            // 规格卡现在可能带动作：确认卡的「确认无误，提交」走追问回答通道
            // （QuestionCard 只传 onAnswer），回执卡等则走 onSend，两者语义等价。
            return (
              <SpecCard
                key={key}
                card={card}
                onSend={boundAnswer(card)}
                disabled={disabled}
              />
            )

          default:
            return null
        }
      })}
    </div>
  )
}
