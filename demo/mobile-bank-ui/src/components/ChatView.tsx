import { useEffect, useRef, useState } from 'react'
import type { CardSendHandler, ChatMessage } from '../types/chat'
import { MessageBubble } from './MessageBubble'
import { newSuggestionExposureId, submitSuggestionImpression, trackSuggestionClick,
  trackSuggestionImpression, type SuggestionSelection } from '../lib/track'
import { pendingQuestion } from '../lib/chatUi'
import { useI18n } from '../lib/i18n'

interface ChatViewProps {
  messages: ChatMessage[]
  sessionId: string
  isStreaming: boolean
  onSend: CardSendHandler
  onSuggestion?: (text: string, selection?: SuggestionSelection) => void
  onAnswer: (text: string, label?: string) => void
  onAbort: () => void
  onFlag: (id: string) => void
  onFeedback?: (messageId: string, rating: 'up' | 'down') => void
  /** 回到首页：清空当前会话（由 App 同时换一个新 sessionId） */
  onHome?: () => void
}

function quickPrompts(locale: string, t: (key: 'chat.suggest.balance' | 'chat.suggest.transfer' | 'chat.suggest.products' | 'chat.suggest.fundDetails') => string) {
  const fundDetails = t('chat.suggest.fundDetails')
  return [
    { label: t('chat.suggest.balance'), send: locale === 'en-US' ? "What's my balance?" : '查一下我的账户余额' },
    { label: t('chat.suggest.transfer'), send: locale === 'en-US' ? 'I want to transfer money' : '我想转账' },
    { label: t('chat.suggest.products'), send: locale === 'en-US' ? "I'd like to explore wealth products." : '看看有什么理财产品' },
    { label: fundDetails, send: fundDetails },
  ]
}

export function ChatView({
  messages,
  sessionId,
  isStreaming,
  onSend,
  onSuggestion = (text) => onSend(text),
  onAnswer,
  onAbort,
  onFlag,
  onFeedback,
  onHome,
}: ChatViewProps) {
  const { locale, t } = useI18n()
  const [input, setInput] = useState('')
  const prompts = quickPrompts(locale, t)
  const scrollRef = useRef<HTMLDivElement>(null)
  const [userScrolled, setUserScrolled] = useState(false)

  // 自动滚到底部
  useEffect(() => {
    if (!userScrolled && scrollRef.current) {
      scrollRef.current.scrollTop = scrollRef.current.scrollHeight
    }
  }, [messages, userScrolled])

  const handleScroll = () => {
    if (!scrollRef.current) return
    const { scrollTop, scrollHeight, clientHeight } = scrollRef.current
    const atBottom = scrollHeight - scrollTop - clientHeight < 30
    setUserScrolled(!atBottom)
  }

  const handleSend = () => {
    if (!input.trim() || isStreaming) return
    onSend(input)
    setInput('')
    setUserScrolled(false)
  }

  const handleKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault()
      handleSend()
    }
  }

  // 是否「正等着用户回答追问」—— 见 pendingQuestion：只看最后一条。
  // 曾经写成 `messages.find(...)`，那会让快捷提示词在首次追问之后永久消失。
  const awaitingMessage = pendingQuestion(messages)

  return (
    <div className="flex-1 flex flex-col overflow-hidden">
      {/* ---------- 品牌头图 ---------- */}
      <ChatHeader messages={messages} isStreaming={isStreaming} onHome={onHome} />

      {/* ---------- 消息流 ---------- */}
      {/*
        内容面板做成「浮在渐变头图上的圆角纸」，因此背景色放在滚动容器上、
        外层只负责定位（回到最新按钮需要相对它定位，不能用 fixed —— 手机
        外壳在页面里并不居中，fixed 会跑到视口中央去）。
      */}
      <div className="relative flex-1 overflow-hidden">
        <div
          ref={scrollRef}
          onScroll={handleScroll}
          className="h-full overflow-y-auto harmony-scroll bg-canvas rounded-t-[22px] px-3 py-3.5"
        >
          {messages.length === 0 ? (
            <EmptyState sessionId={sessionId} onPick={onSuggestion} />
          ) : (
            messages.map((m, i) => (
              <MessageBubble
                key={m.id}
                message={m}
                sessionId={sessionId}
                onAnswer={onAnswer}
                onSend={onSend}
                onFlag={onFlag}
                onFeedback={onFeedback}
                isLast={i === messages.length - 1}
              />
            ))
          )}
        </div>

        {messages.length > 0 && userScrolled && (
          <button
            onClick={() => {
              setUserScrolled(false)
              if (scrollRef.current) scrollRef.current.scrollTop = scrollRef.current.scrollHeight
            }}
            className="absolute left-1/2 -translate-x-1/2 bottom-3 px-3.5 py-1.5 grad-brand text-white text-[15px] font-semibold rounded-pill shadow-brand transition-transform active:scale-95 z-20"
          >
            {t('chat.latest')}
          </button>
        )}
      </div>

      {/* ---------- 输入区 ---------- */}
      <div className="bg-surface border-t border-hair px-3 pt-2.5 pb-3">
        {/* 快捷提示词 */}
        {messages.length > 0 && !isStreaming && !awaitingMessage && (
          <div className="flex gap-1.5 mb-2 overflow-x-auto harmony-scroll pb-1">
            {prompts.map((p, index) => (
              <SuggestionPrompt
                key={p.send}
                sessionId={sessionId}
                viewKey="post-answer"
                suggestion={p.label}
                position={index}
                onPick={(selection) => onSuggestion(p.send, selection)}
                className="flex-shrink-0 px-2.5 py-1.5 text-[14.5px] font-medium text-brand-dark bg-brand-tint hover:bg-brand hover:text-white rounded-pill transition-colors"
              />
            ))}
          </div>
        )}

        <div className="flex items-end gap-2">
          <div className="flex-1 relative">
            <textarea
              value={input}
              onChange={(e) => setInput(e.target.value)}
              onKeyDown={handleKeyDown}
              placeholder={awaitingMessage ? t('chat.placeholder.card') : t('chat.placeholder')}
              disabled={isStreaming}
              rows={1}
              className="w-full px-3.5 py-2.5 bg-canvas rounded-pill text-[16.5px] text-ink placeholder:text-ink-4 outline-none focus:ring-2 focus:ring-brand/25 resize-none max-h-24 harmony-scroll disabled:opacity-50"
              style={{ minHeight: 40 }}
            />
          </div>
          {isStreaming ? (
            <button
              onClick={onAbort}
              className="px-4 py-2.5 text-[16.5px] text-white bg-coral rounded-pill font-semibold flex-shrink-0 transition-transform active:scale-95"
            >
              {t('chat.stop')}
            </button>
          ) : (
            <button
              onClick={handleSend}
              disabled={!input.trim()}
              className="px-4 py-2.5 text-[16.5px] text-white grad-brand rounded-pill font-semibold flex-shrink-0 shadow-brand transition-transform active:scale-95 disabled:opacity-35 disabled:shadow-none"
            >
              {t('chat.send')}
            </button>
          )}
        </div>
      </div>
    </div>
  )
}

// ============================================================
// 品牌头图：当前意图 + 会话状态
// ============================================================

function ChatHeader({
  messages,
  isStreaming,
  onHome,
}: {
  messages: ChatMessage[]
  isStreaming: boolean
  onHome?: () => void
}) {
  const { t } = useI18n()
  // 已经在欢迎首页（一条消息都没有）时，「回到首页」没有意义 —— 不显示按钮
  const canGoHome = Boolean(onHome) && messages.length > 0

  return (
    // 背景透明：渐变来自 App 顶层的品牌背板，这里只负责排版（见 App.tsx 注释）
    <div className="relative flex-shrink-0 px-4 pt-2 pb-4">
      <div className="relative flex items-center gap-2.5">
        {canGoHome && (
          <button
            type="button"
            onClick={onHome}
            aria-label={t('chat.home')}
            title={t('chat.home.confirmHint')}
            className="w-8 h-8 rounded-[11px] bg-white/20 hover:bg-white/35 flex items-center justify-center flex-shrink-0 transition-colors active:scale-95"
          >
            <svg className="w-4 h-4 text-white" viewBox="0 0 20 20" fill="none">
              <path
                d="M12 5l-5 5 5 5"
                stroke="currentColor"
                strokeWidth="2"
                strokeLinecap="round"
                strokeLinejoin="round"
              />
            </svg>
          </button>
        )}
        <div className="w-8 h-8 rounded-[11px] bg-white/20 flex items-center justify-center flex-shrink-0">
          <span className="text-[19px]">🤖</span>
        </div>
        {/*
          中间列**故意不加 min-w-0**：副标题一旦 nowrap，它的 min-content 就是「在线 · 可随时提问」
          的整行宽度（≈110px），这正是我们想要的下限。加了 min-w-0 会把下限清零，
          于是 flex-1（basis=0）会把全部收缩量吞到自己身上、文字被压折行 ——
          2026-09-11 字号 +4px 后就是这样坏掉的（当时右侧还有个 flex-shrink-0 的意图标签一点不让）。
        */}
        <div className="flex-1">
          <div className="text-[18.5px] font-bold text-white leading-tight tracking-tight">
            {t('chat.empty.title')}
          </div>
          {/* nowrap：这是条固定状态文案，任何情况下都不该折行 */}
          <div className="text-[14px] text-white/75 mt-0.5 flex items-center gap-1.5 whitespace-nowrap">
            <span
              className={`w-1.5 h-1.5 rounded-full ${
                isStreaming ? 'bg-warm-light animate-pulse' : 'bg-mint-light'
              }`}
            />
            {isStreaming ? t('chat.busy') : t('chat.ready')}
          </div>
        </div>
        {/*
          这里原先还挂了个意图标签（WEALTH_FILTER 那类）。2026-09-11 删除：
          ① 它是纯重复信息 —— 每条 AI 气泡里已经有 IntentTag，且气泡宽度充足、意图名完整显示；
          ② 它长度不可控（最长 ACTIVITY_RECOMMEND 要 158px，而这里只剩 ~114px 预算），
             留着就必须截断「WEALTH_FILT…」，反而把最常见的意图名砍掉。
          别再加回来，除非同时想清楚顶栏宽度怎么分。
        */}
      </div>
    </div>
  )
}

// ============================================================
// 空态
// ============================================================

function EmptyState({ sessionId, onPick }: { sessionId: string; onPick: (text: string, selection?: SuggestionSelection) => void }) {
  const { locale, t } = useI18n()
  const prompts = quickPrompts(locale, t)
  return (
    <div className="flex flex-col items-center justify-center h-full text-center px-5 pb-16 -mt-6">
      <div className="w-[72px] h-[72px] rounded-[24px] grad-brand flex items-center justify-center mb-4 shadow-brand">
        <span className="text-[34px]">🤖</span>
      </div>
      <div className="text-[19px] font-bold text-ink mb-1 tracking-tight">{t('chat.empty.title')}</div>
      <div className="text-[15px] text-ink-3 mb-6 leading-relaxed">
        {t('chat.empty.body')}
        <br />
        {t('chat.empty.hint')}
      </div>
      <div className="grid grid-cols-2 gap-2 w-full max-w-[290px]">
        {prompts.map((p, index) => (
          <SuggestionPrompt
            key={p.send}
            sessionId={sessionId}
            viewKey="home"
            suggestion={p.label}
            position={index}
            onPick={(selection) => onPick(p.send, selection)}
            className="card-enter px-3 py-3.5 text-[15.5px] font-medium text-ink bg-surface border border-hair rounded-[14px] shadow-card hover:border-brand hover:text-brand hover:shadow-card-hover transition-all active:scale-[0.97]"
          />
        ))}
      </div>
    </div>
  )
}

// ============================================================
// 建议词（带曝光/点击埋点）
// ============================================================

interface SuggestionPromptProps {
  sessionId: string
  viewKey: 'home' | 'post-answer'
  suggestion: string
  position: number
  onPick: (selection?: SuggestionSelection) => void
  className: string
}

function SuggestionPrompt({
  sessionId,
  viewKey,
  suggestion,
  position,
  onPick,
  className,
}: SuggestionPromptProps) {
  const buttonRef = useRef<HTMLButtonElement>(null)
  const impression = useRef<Promise<boolean> | null>(null)
  // Keep labels out of the event key and scope the exposure to a session.
  // The same prompt may be rendered in many sessions; a global key would
  // collapse those real impressions in the aggregate denominator.
  const suggestionId = `prompt-${viewKey}-${position}`
  const [exposureId] = useState(newSuggestionExposureId)

  useEffect(() => {
    const node = buttonRef.current
    if (!node) return

    let sent = false
    const emit = () => {
      if (sent) return
      sent = true
      trackSuggestionImpression(sessionId, viewKey, suggestionId, exposureId, position)
      impression.current = submitSuggestionImpression(sessionId, { suggestionId, exposureId })
    }

    if (typeof IntersectionObserver === 'undefined') {
      trackSuggestionImpression(sessionId, viewKey, suggestionId, exposureId, position)
      return
    }
    const observer = new IntersectionObserver(
      (entries) => {
        if (entries.some((entry) => entry.isIntersecting && entry.intersectionRatio >= 0.5)) emit()
      },
      { threshold: [0.5] },
    )
    observer.observe(node)
    return () => observer.disconnect()
  }, [sessionId, suggestionId, exposureId, position])

  return (
    <button
      ref={buttonRef}
      onClick={async () => {
        trackSuggestionClick(sessionId, viewKey, suggestionId, exposureId, position)
        const delivered = await Promise.race([impression.current ?? Promise.resolve(false),
          new Promise<boolean>((resolve) => window.setTimeout(() => resolve(false), 450))])
        onPick(delivered ? { suggestionId, exposureId } : undefined)
      }}
      className={className}
      style={{ animationDelay: `${position * 55}ms` }}
    >
      {suggestion}
    </button>
  )
}
