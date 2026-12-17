import { useMemo, useState } from 'react'
import { useI18n } from '../lib/i18n'
import type { CardSendHandler, ChatMessage } from '../types/chat'
import { IntentTag } from './IntentTag'
import { TypingText } from './TypingText'
import { QuestionCard } from './QuestionCard'
import { RichCardRenderer } from './cards/RichCardRenderer'
import { markdownToText, renderMarkdown } from '../lib/markdown'
import { splitContentAndCards } from '../lib/richParse'
import { p05DomAttributes } from '../lib/p05Timeline'
import { LONG_CONTENT_THRESHOLD } from '../config'

interface MessageBubbleProps {
  message: ChatMessage
  sessionId: string
  /** 回答 INTERRUPTED 追问 */
  onAnswer?: (answer: string, label?: string) => void
  /** 卡片上的主动作（买入 / 对比 / 解读）——发一条新的用户消息 */
  onSend?: CardSendHandler
  onFlag?: (id: string) => void
  onFeedback?: (messageId: string, rating: 'up' | 'down') => void
  isLast?: boolean
}

/**
 * 消息气泡（STYLE B）。
 *
 * 两个关键点：
 *  1. **气泡只承载散文**。列表型、键值型、选择型的内容会被 `splitContentAndCards`
 *     摘出来交给卡片渲染，并从正文里删除，避免同一份信息出现两次。
 *  2. **流式期间不解析卡片**。半截文本会解析出半截卡片，视觉上会跳，所以
 *     流式阶段走纯 Markdown，落定后再升级成卡片。
 */
export function MessageBubble({
  message,
  sessionId,
  onAnswer,
  onSend,
  onFlag,
  onFeedback,
  isLast,
}: MessageBubbleProps) {
  const { t } = useI18n()
  const [expanded, setExpanded] = useState(false)
  const [thinkExpanded, setThinkExpanded] = useState(false)
  const [copied, setCopied] = useState(false)

  const isUser = message.role === 'user'
  /** AI 气泡的身份属性：data-turn-id 只放服务端 turn，本地 id 只作 data-message-id 定位。 */
  const domIdentity = isUser
    ? {}
    : p05DomAttributes({
        messageId: message.id,
        serverTurnId: message.serverTurnId,
        requestId: message.requestId,
        traceId: message.traceId,
        attemptId: message.attemptId,
      })
  const isStreaming = message.status === 'streaming'
  const isPending = message.status === 'pending'
  const showQuestion = message.status === 'awaiting_user' && message.question

  /**
   * 思考专属消息（content 为空，只有 thinking）。
   * 提前到这里声明：下面的 `emptyProse` 与常规分支都要用，
   * 如果按原来的位置放在分支之间，`emptyProse` 会踩暂时性死区（TDZ）。
   */
  const isThinkingOnly =
    !isUser && !!message.thinking && (!message.content || message.content.trim() === '')

  // 折叠逻辑：流式阶段不折叠，待返回气泡不折叠
  const shouldCollapse =
    !isStreaming && !isPending && !isUser && message.content.length > LONG_CONTENT_THRESHOLD
  const displayContent =
    shouldCollapse && !expanded
      ? message.content.slice(0, LONG_CONTENT_THRESHOLD) + '\n\n...'
      : message.content

  /**
   * 富卡片解析。
   * 只在「非流式」且「有内容」时解析 —— 流式半截文本会产出会闪烁的半截卡片。
   */
  const { text: proseContent, cards } = useMemo(() => {
    if (isUser || isStreaming || isPending || !message.content) {
      return { text: message.content ?? '', cards: [] }
    }
    return splitContentAndCards(message.content, {
      intent: message.intent,
      serverCards: message.cards,
    })
  }, [isUser, isStreaming, isPending, message.content, message.intent, message.cards])

  const hasCards = cards.length > 0
  const proseForDisplay =
    shouldCollapse && !expanded && proseContent.length > LONG_CONTENT_THRESHOLD
      ? proseContent.slice(0, LONG_CONTENT_THRESHOLD) + '\n\n...'
      : proseContent

  /**
   * 正文被卡片吃干净了 —— 典型是**交易回执**：结论句进了卡片副标题、明细进了
   * 字段表、后续说明进了脚注，`proseContent` 一个字符不剩。
   *
   * 这种情况不能再画那个白底气泡：会留下一个空盒子加一条分隔线，看起来像渲染坏了。
   * 改成透明无内边距，只保留「复制 / 点赞 / 标记」这一行操作栏和下方卡片。
   */
  const emptyProse =
    !isUser && !isPending && !isStreaming && !isThinkingOnly && !proseForDisplay.trim()

  const handleCopy = async () => {
    try {
      const text = isUser
        ? message.content
        : message.content?.trim()
          ? markdownToText(message.content)
          : markdownToText(message.thinking || '')
      await navigator.clipboard.writeText(text)
      setCopied(true)
      setTimeout(() => setCopied(false), 1500)
    } catch {
      // 降级：用户可自行选中文本
    }
  }

  /** 卡片里的主动作会让消息"变形"，先展开全文避免用户看不到上下文 */
  const handleCardSend: CardSendHandler = (text, flow, productCode, productCodes) => {
    onSend?.(text, flow, productCode, productCodes)
  }

  // 空 complete（ORCHESTRATION 等无文本类型）不显示 AI 气泡
  const isEmptyComplete =
    !isUser &&
    message.status === 'complete' &&
    (!message.content || message.content.trim() === '') &&
    !message.thinking &&
    !hasCards
  if (isEmptyComplete) {
    return message.intent ? (
      <div {...domIdentity} className="flex items-center gap-1.5 mb-3 ml-1 animate-fade-in">
        <span className="text-[14px] text-ink-4">{t('chat.completed')}</span>
        <IntentTag intent={message.intent} />
      </div>
    ) : null
  }

  // ============================================================
  // 追问分支：正文 + 思考 + 选项卡
  // ============================================================
  if (showQuestion) {
    const hasAccumulatedContent =
      message.content && message.content !== '等待中...' && message.content.length > 0
    const hasThinking = message.thinking && message.thinking.length > 0

    return (
      <div {...domIdentity} className="flex flex-col items-start mb-3.5 animate-fade-in w-full">
        {message.intent && (
          <div className="mb-1.5 ml-0.5">
            <IntentTag intent={message.intent} />
          </div>
        )}

        {hasThinking && (
          <ThinkingBlock
            thinking={message.thinking!}
            complete={!!message.thinkingComplete}
            expanded={thinkExpanded}
            onToggle={() => setThinkExpanded((v) => !v)}
          />
        )}

        {hasAccumulatedContent && (
          <div className="w-full flex flex-col gap-2.5">
            <div
              className="bg-surface text-ink rounded-[18px] rounded-bl-[6px] px-3.5 py-2.5 shadow-card text-[17.5px] leading-relaxed break-words md-content"
              dangerouslySetInnerHTML={{ __html: renderMarkdown(proseContent) }}
            />
            {hasCards && !message.cards?.length && <RichCardRenderer cards={cards} onSend={handleCardSend} disabled={false} tracking={{ sessionId, turnId: message.turnId ?? message.id, searchId: message.turnId ?? message.id }} />}
          </div>
        )}

        <div className="w-full mt-2">
          {/* 答完不清卡：高亮所选项并禁用，保留「问了什么 / 选了什么」的上下文 */}
          <QuestionCard
            question={message.question!}
            serverCards={message.cards}
            candidateIntents={message.options}
            onAnswer={(value, label) => onAnswer?.(value, label)}
            selected={message.answered}
            disabled={!!message.answered}
          />
        </div>
      </div>
    )
  }

  // ============================================================
  // 常规分支
  // ============================================================
  return (
    <div {...domIdentity} className={`flex flex-col mb-3.5 animate-fade-in ${isUser ? 'items-end' : 'items-start'}`}>
      {/* intent 标签 —— AI 消息才有 */}
      {!isUser && message.intent && (
        <div className="mb-1.5 ml-0.5 flex items-center gap-2">
          <IntentTag intent={message.intent} />
          {message.flagged && (
            <span className="text-[14px] text-coral font-medium">{t('chat.flagStatus')}</span>
          )}
        </div>
      )}

      {/* 富卡片场景：气泡与卡片同宽排布，卡片撑满容器以最大化可读面积 */}
      <div className={isUser ? 'max-w-[84%]' : hasCards ? 'w-full' : 'max-w-[84%]'}>
        {/* ---------- 气泡 ---------- */}
        <div
          className={`relative rounded-[18px] text-[17.5px] ${
            // 正文全被卡片吃掉时不再画气泡底：只留下操作栏，避免出现一个空白盒子
            emptyProse
              ? ''
              : isUser
                ? 'px-3.5 py-2.5 bub-user text-white rounded-br-[6px]'
                : isPending
                  ? 'px-3.5 py-2.5 bg-surface/70 border border-dashed border-brand/40 text-ink-3 rounded-bl-[6px]'
                  : 'px-3.5 py-2.5 bg-surface text-ink rounded-bl-[6px] shadow-card'
          } ${hasCards && !isUser ? 'mb-2.5' : ''}`}
        >
          {isUser ? (
            <div className="whitespace-pre-wrap break-words leading-relaxed">{message.content}</div>
          ) : isPending ? (
            <PendingIndicator />
          ) : (
            <>
              {message.thinking && (
                <ThinkingBlock
                  thinking={message.thinking}
                  complete={!!message.thinkingComplete}
                  expanded={thinkExpanded}
                  onToggle={() => setThinkExpanded((v) => !v)}
                  inline
                />
              )}
              {!isThinkingOnly && (
                <TypingText text={proseForDisplay} isStreaming={isStreaming} />
              )}
            </>
          )}

          {/* 流式指示点 */}
          {isStreaming && !isThinkingOnly && (
            <div className="absolute -bottom-1 -right-1 w-2.5 h-2.5 rounded-full bg-brand animate-pulse-dot" />
          )}

          {/* 操作栏 */}
          {!isUser && !isStreaming && !isPending && (
            <div
              className={`flex items-center gap-2.5 ${
                // 没有气泡底时不再画分隔线，否则会浮一条悬空的横线
                emptyProse ? '' : 'mt-2.5 pt-2 border-t border-hair'
              }`}
            >
              <button
                onClick={handleCopy}
                className="text-[14px] text-ink-3 hover:text-brand transition-colors flex items-center gap-1"
              >
                {copied ? (
                  <>
                    <svg className="w-3 h-3" viewBox="0 0 12 12" fill="none">
                      <path
                        d="M2 6L5 9L10 3"
                        stroke="currentColor"
                        strokeWidth="1.5"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                      />
                    </svg>
                    {t('chat.copied')}
                  </>
                ) : (
                  <>
                    <svg className="w-3 h-3" viewBox="0 0 12 12" fill="none">
                      <rect x="3" y="3" width="7" height="7" rx="1" stroke="currentColor" strokeWidth="1.2" />
                      <path d="M2 8V2h6" stroke="currentColor" strokeWidth="1.2" strokeLinecap="round" />
                    </svg>
                    {t('chat.copy')}
                  </>
                )}
              </button>
              {onFeedback && (
                <>
                  <button
                    onClick={() => onFeedback(message.id, 'up')}
                    className={`text-[14px] transition-colors ${
                      message.feedback === 'up'
                        ? 'text-brand font-semibold'
                        : 'text-ink-3 hover:text-brand'
                    }`}
                  >
                    👍 {message.feedback === 'up' ? t('chat.liked') : t('chat.like')}
                  </button>
                  <button
                    onClick={() => onFeedback(message.id, 'down')}
                    className={`text-[14px] transition-colors ${
                      message.feedback === 'down'
                        ? 'text-coral font-semibold'
                        : 'text-ink-3 hover:text-coral'
                    }`}
                  >
                    👎 {message.feedback === 'down' ? t('chat.disliked') : t('chat.dislike')}
                  </button>
                </>
              )}
              {onFlag && (
                <button
                  onClick={() => onFlag(message.id)}
                  className={`text-[14px] transition-colors ml-auto ${
                    message.flagged ? 'text-coral' : 'text-ink-3 hover:text-coral'
                  }`}
                  title={t('chat.flagHint')}
                >
                  ⚠️ {message.flagged ? t('chat.flagged') : t('chat.flag')}
                </button>
              )}
            </div>
          )}
        </div>

        {/* ---------- 富卡片 ---------- */}
        {hasCards && !isUser && (
          <RichCardRenderer cards={cards} onSend={handleCardSend} tracking={{ sessionId, turnId: message.turnId ?? message.id, searchId: message.turnId ?? message.id }} />
        )}
      </div>

      {/* 折叠 / 展开 */}
      {shouldCollapse && !isThinkingOnly && (
        <button
          onClick={() => setExpanded(!expanded)}
          className="mt-2 ml-0.5 text-[15px] text-brand font-semibold hover:underline"
        >
          {expanded ? t('chat.collapse') : t('chat.expand')}
        </button>
      )}
    </div>
  )
}

// ============================================================
// 思考过程
// ============================================================

function ThinkingBlock({
  thinking,
  complete,
  expanded,
  onToggle,
  inline,
}: {
  thinking: string
  complete: boolean
  expanded: boolean
  onToggle: () => void
  inline?: boolean
}) {
  const { t } = useI18n()
  const body = (
    <>
      <button
        onClick={onToggle}
        className="flex items-center gap-1.5 w-full text-left min-w-0"
      >
        <span className="text-[14px] text-ink-3 font-semibold flex-shrink-0">
          {t('chat.thought')}{expanded ? ' ▾' : ' ▸'}
        </span>
        {!expanded && (
          <span className="text-[14px] text-ink-4 truncate flex-1">
            {thinking.slice(0, 40)}
            {thinking.length > 40 ? '…' : ''}
          </span>
        )}
      </button>
      {expanded && (
        <div className="mt-1.5 text-[15.5px] text-ink-3 leading-relaxed whitespace-pre-wrap">
          {thinking}
        </div>
      )}
    </>
  )

  if (!complete) {
    // 思考进行中：直接展示流式内容
    return (
      <div
        className={`bg-canvas rounded-[14px] px-3 py-2 ${
          inline ? 'mb-2' : 'w-full mb-2.5'
        }`}
      >
        <div className="text-[14px] text-ink-3 mb-1 font-semibold">{t('chat.reasoning')}</div>
        <div className="text-[15.5px] text-ink-3 leading-relaxed whitespace-pre-wrap">
          {thinking}
        </div>
      </div>
    )
  }

  return (
    <div
      className={`bg-canvas rounded-[14px] px-3 py-2 ${inline ? 'mb-2' : 'w-full mb-2.5'}`}
    >
      {body}
    </div>
  )
}

// ============================================================
// 占位气泡
// ============================================================

/** 占位气泡：智能体准备中（点上下浮动 + 文字渐变流动 + 背景扫光） */
function PendingIndicator() {
  const { t } = useI18n()
  return (
    <div className="pending-shimmer relative flex items-center gap-2.5 py-2 px-1 min-w-[170px] rounded-xl overflow-hidden">
      <div className="flex items-end gap-1.5 flex-shrink-0 h-5">
        <span
          className="block w-2 h-2 rounded-full bg-brand animate-bounce-dot"
          style={{ animationDelay: '0ms' }}
        />
        <span
          className="block w-2 h-2 rounded-full bg-violet animate-bounce-dot"
          style={{ animationDelay: '120ms' }}
        />
        <span
          className="block w-2 h-2 rounded-full bg-brand-light animate-bounce-dot"
          style={{ animationDelay: '240ms' }}
        />
      </div>
      <span className="pending-text-flow text-base font-semibold">{t('chat.pending')}</span>
      <span className="flex items-center justify-center gap-0.5 ml-auto flex-shrink-0 w-7 h-5">
        <span
          className="block w-1.5 h-1.5 rounded-full bg-brand/70 animate-wave-dot"
          style={{ animationDelay: '0ms' }}
        />
        <span
          className="block w-1.5 h-1.5 rounded-full bg-violet/70 animate-wave-dot"
          style={{ animationDelay: '150ms' }}
        />
        <span
          className="block w-1.5 h-1.5 rounded-full bg-brand-light/70 animate-wave-dot"
          style={{ animationDelay: '300ms' }}
        />
      </span>
    </div>
  )
}
