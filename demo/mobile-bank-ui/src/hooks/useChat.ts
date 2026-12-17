import { useCallback, useEffect, useRef, useState } from 'react'
import { callBankChat, type ChatRequestExtras } from '../lib/api'
import { getActiveLocale } from '../lib/locale'
import { messages } from '../locales'
import { storage } from '../lib/storage'
import { STORAGE_KEYS } from '../config'
import type { BankEvent, CardFlowContext, ChatMessage, DebugTurn, StreamType, TabKey } from '../types/chat'
import { startClientTurnTiming, type ClientTurnTiming } from '../lib/clientTurnTiming'
import { applyMessageFeedback } from '../lib/feedback'
import {
  trackAnswerPresented,
  trackBusinessFlowCompleted,
  trackBusinessFlowStarted,
  trackQuestionSubmit,
  trackTurnOutcome,
  submitSatisfaction,
  type ClientTurnResult,
} from '../lib/track'
import { failedBeforeBusinessStart, flowTurnId, turnOutcomeForTerminal } from '../lib/businessFlowTracking'
import {
  bindP05Event,
  createP05IdentityTracker,
  createP05TimelineRecorder,
  type P05BindBridge,
  type P05TimelineIdentity,
  type P05UiRecord,
} from '../lib/p05Timeline'

const devLog = (...args: unknown[]) => {
  if (import.meta.env.DEV) console.log(...args)
}

function phrase(key: 'chat.waiting' | 'chat.interrupted' | 'chat.noResponse' | 'chat.failed' | 'chat.requestFailed' | 'chat.questionMissing'): string {
  const locale = getActiveLocale()
  return messages[locale][key] ?? messages['zh-CN'][key]
}

const WAITING = new Set(['等待中...', 'Waiting…'])
function genId(prefix: string): string {
  return `${prefix}-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`
}

/**
 * P05 UI 身份桥：一次请求一条比对基线，后续事件逐条核身份。
 * 身份只取服务端在 SSE 上下发的键；turn 缺失就落 locator 绑定，
 * request / trace / attempt 缺失就保持缺失，不补空串或默认值。
 */
interface P05UiBridge extends P05BindBridge {}

/**
 * 快照直接落 `window.__P05_UI_TIMELINE__`，字段名不再二次转换：
 * 求值器侧统一由 `ui_snapshot_to_events()` 转成证据事件。
 */
function createP05UiBridge(): P05UiBridge {
  const sink = (records: P05UiRecord[]) => {
    if (typeof window === 'undefined') return
    ;(window as unknown as { __P05_UI_TIMELINE__?: P05UiRecord[] }).__P05_UI_TIMELINE__ = records
  }
  return {
    recorder: createP05TimelineRecorder({ sink }),
    tracker: createP05IdentityTracker(),
    arrivals: new Set(),
    renders: new Set(),
    lastSeq: new Map(),
  }
}

/** 把服务端身份挂到消息对象上：`data-turn-id` 只接受服务端签发的 turn。 */
function p05MessagePatch(identity: P05TimelineIdentity): Partial<ChatMessage> {
  const patch: Partial<ChatMessage> = {}
  if (identity.turnId) patch.serverTurnId = identity.turnId
  if (identity.requestId) patch.requestId = identity.requestId
  if (identity.traceId) patch.traceId = identity.traceId
  if (identity.attemptId) patch.attemptId = identity.attemptId
  return patch
}

/** 创建占位气泡（等待智能体响应） */
function makePlaceholder(): ChatMessage {
  return {
    id: genId('a'),
    role: 'ai',
    content: phrase('chat.waiting'),
    status: 'pending',
    ts: Date.now(),
  }
}

/**
 * 聊天核心 hook
 *  - 维护消息列表
 *  - 维护调试轮次列表
 *  - 调用 SSE
 *  - 处理多 COMPLETE / 占位气泡 / INTERRUPTED
 */
export function useChat() {
  const [messages, setMessages] = useState<ChatMessage[]>([])
  const [turns, setTurns] = useState<DebugTurn[]>([])
  const [activeTab, setActiveTab] = useState<TabKey>('chat')
  const [isStreaming, setIsStreaming] = useState(false)
  const [pendingQuestion, setPendingQuestion] = useState<{ messageId: string; question: string; options?: string[] } | null>(null)

  const abortRef = useRef<AbortController | null>(null)
  /** 当前正在累积的 AI 消息 id（占位或正在 streaming） */
  const currentAiMsgIdRef = useRef<string | null>(null)
  /** 当前正在累积的调试轮次 id */
  const currentTurnIdRef = useRef<string | null>(null)
  /** 客户端 E2E 计时：从 fetch 前到首个终态 UI paint，且每轮只结束一次 */
  const clientTimingRef = useRef<ClientTurnTiming | null>(null)
  const lastEventTypeRef = useRef<string | null>(null)
  const lastEventRef = useRef<BankEvent | null>(null)
  const messageTurnIdsRef = useRef<Map<string, string>>(new Map())
  /** P05 UI 采集：首次 SSE 事件才建立身份，终态事件才尝试记渲染 */
  const p05Ref = useRef<P05UiBridge | null>(null)
  const terminalFactsSentRef = useRef<Set<string>>(new Set())
  const pendingFlowRef = useRef<CardFlowContext | null>(null)
  const activeFlowRef = useRef<CardFlowContext | null>(null)
  const startedFlowIdsRef = useRef<Set<string>>(new Set())
  const completedFlowIdsRef = useRef<Set<string>>(new Set())

  const finishClientTurn = useCallback((result: ClientTurnResult, userStopped?: boolean) => {
    const timing = clientTimingRef.current
    clientTimingRef.current = null
    timing?.finish(result, userStopped)
  }, [])

  // 从 localStorage 恢复调试日志
  useEffect(() => {
    const saved = storage.get<DebugTurn[]>(STORAGE_KEYS.DEBUG_LOGS, [])
    if (saved.length > 0) setTurns(saved)
  }, [])

  // 调试日志持久化（限制最大 200 条）
  useEffect(() => {
    if (turns.length > 0) {
      storage.set(STORAGE_KEYS.DEBUG_LOGS, turns.slice(-200))
    }
  }, [turns])

  // 调试：暴露 state 到 window，DevTools 里直接看
  useEffect(() => {
    if (!import.meta.env.DEV) return
    ;(window as any).__debug = {
      messages,
      turns,
      currentAiMsgId: currentAiMsgIdRef.current,
      currentTurnId: currentTurnIdRef.current,
      isStreaming,
    }
  }, [messages, turns, isStreaming])

  /** 重置状态 */
  const reset = useCallback(() => {
    abortRef.current?.abort()
    abortRef.current = null
    setMessages([])
    setTurns([])
    setIsStreaming(false)
    setPendingQuestion(null)
    currentAiMsgIdRef.current = null
    currentTurnIdRef.current = null
    lastEventRef.current = null
    messageTurnIdsRef.current.clear()
    terminalFactsSentRef.current.clear()
    pendingFlowRef.current = null
    activeFlowRef.current = null
    startedFlowIdsRef.current.clear()
    completedFlowIdsRef.current.clear()
    storage.remove(STORAGE_KEYS.DEBUG_LOGS)
    finishClientTurn('cancelled')
  }, [finishClientTurn])

  const submitFeedback = useCallback(async (
    sessionId: string,
    messageId: string,
    rating: 'up' | 'down',
  ) => {
    if (!messageId) return
    const answerId = messageTurnIdsRef.current.get(messageId) ?? messageId
    const ok = await submitSatisfaction(
      sessionId,
      rating === 'up' ? 'satisfied' : 'unsatisfied',
      rating === 'up' ? '用户点赞' : '用户点踩',
      answerId,
    )
    if (!ok) return
    setMessages(prev => applyMessageFeedback(prev, messageId, rating))
  }, [])

  const recordTerminalFacts = useCallback((
    sessionId: string,
    turnId: string,
    event: BankEvent | null,
  ) => {
    if (terminalFactsSentRef.current.has(turnId)) return
    const outcome = turnOutcomeForTerminal(event)
    terminalFactsSentRef.current.add(turnId)
    if (event?.type === 'COMPLETE') {
      trackAnswerPresented(sessionId, turnId, event.intent)
    }
    trackTurnOutcome(sessionId, turnId, outcome, event?.intent, event?.outcomeReason)

    const failedBeforeStart = failedBeforeBusinessStart(event)
    const flow = activeFlowRef.current ?? pendingFlowRef.current
    if (pendingFlowRef.current && !failedBeforeStart) {
      const pending = pendingFlowRef.current
      if (!startedFlowIdsRef.current.has(pending.flowId)) {
        startedFlowIdsRef.current.add(pending.flowId)
        trackBusinessFlowStarted(
          sessionId,
          flowTurnId(pending, turnId),
          pending.searchId,
          pending.cardId,
          pending.flowId,
          pending.businessType,
        )
      }
      activeFlowRef.current = pending
      pendingFlowRef.current = null
    } else if (pendingFlowRef.current && failedBeforeStart) {
      pendingFlowRef.current = null
    }

    if (flow && (event?.businessResultCode === 'SUCCESS' || event?.businessResultCode === 'ACCEPTED')) {
      if (!startedFlowIdsRef.current.has(flow.flowId)) {
        startedFlowIdsRef.current.add(flow.flowId)
        trackBusinessFlowStarted(sessionId, flowTurnId(flow, turnId), flow.searchId, flow.cardId, flow.flowId, flow.businessType)
      }
      if (!completedFlowIdsRef.current.has(flow.flowId)) {
        completedFlowIdsRef.current.add(flow.flowId)
        trackBusinessFlowCompleted(
          sessionId,
          flowTurnId(flow, turnId),
          flow.searchId,
          flow.cardId,
          flow.flowId,
          event.businessType ?? flow.businessType,
          event.businessResultCode,
        )
      }
      activeFlowRef.current = null
      pendingFlowRef.current = null
    }
  }, [])

  /** 标记调试轮次为 ⚠️ */
  const flagTurn = useCallback((turnId: string) => {
    setTurns(prev => prev.map(t => (t.id === turnId ? { ...t, flagged: !t.flagged } : t)))
  }, [])

  /** 标记消息为 ⚠️ */
  const flagMessage = useCallback((messageId: string) => {
    setMessages(prev => prev.map(m => (m.id === messageId ? { ...m, flagged: !m.flagged } : m)))
  }, [])

  /**
   * P05 接线：首个事件记到达并绑定身份，终态事件记一次渲染尝试。
   *
   * - `aiMsgId` 是本次请求的本地定位 id，一个请求只建一条身份。
   * - `turnId` 只认服务端下发的 `turn_id`；没有就只留 `locatorId`，
   *   由 recorder 判 `turnBinding='locator'`。
   * - 渲染记录由 recorder 在「节点存在 + 完成一帧绘制」后才落 `rendered_at`，
   *   页面不可见期间不写。
   */
  const p05Bind = useCallback((event: BankEvent, sessionId: string, aiMsgId: string) => {
    const bridge = p05Ref.current ?? (p05Ref.current = createP05UiBridge())

    // 接线本体在 `bindP05Event`（逐事件身份 + 冲突保留 + 按 attempt 归属）。
    const outcome = bindP05Event(bridge, event, sessionId, aiMsgId)

    // 后补身份也要写进 DOM：后续事件补齐 turn/request/trace/attempt 时合并到消息上；
    // 只有结构身份冲突（异会话/轮次/请求/trace）时不得改写已绑定身份。
    const patch = outcome.conflict ? {} : p05MessagePatch(outcome.identity)
    if (Object.keys(patch).length > 0) {
      setMessages(prev => prev.map(m => (m.id === aiMsgId ? { ...m, ...patch } : m)))
    }
  }, [])

  /** 发送消息 */
  const sendMessage = useCallback(
    async (text: string, sessionId: string, flow?: CardFlowContext, productCode?: string, productCodes?: string[],
      suggestion?: ChatRequestExtras['suggestion']) => {
      if (!text.trim() || isStreaming) return

      // 1. 推一条 user 消息
      const userMsg: ChatMessage = {
        id: genId('u'),
        role: 'user',
        content: text.trim(),
        status: 'complete',
        ts: Date.now(),
      }

      // 2. 准备一个占位气泡（"等待中..."）
      const aiMsgId = genId('a')
      currentAiMsgIdRef.current = aiMsgId

      // 3. 准备调试轮次
      const turnId = genId('t')
      currentTurnIdRef.current = turnId
      if (flow) {
        pendingFlowRef.current = flow
        startedFlowIdsRef.current.add(flow.flowId)
        if (!activeFlowRef.current) activeFlowRef.current = flow
      }
      trackQuestionSubmit(sessionId, turnId, flow?.searchId ?? turnId)
      messageTurnIdsRef.current.set(aiMsgId, turnId)
      lastEventRef.current = null

      // ★ 关键：占位必须用 aiMsgId，不能 makePlaceholder() 重新生成 id
      // 否则 ref.current 和 messages 里的 id 对不上，第 1 个 COMPLETE 找不到目标气泡
      devLog(`[sendMessage] aiMsgId=${aiMsgId.slice(-6)} turnId=${turnId.slice(-6)}`)
      setMessages(prev => [...prev, userMsg, makePlaceholderWithId(aiMsgId, turnId)])
      setTurns(prev => [
        ...prev,
        {
          id: turnId,
          userMessage: text.trim(),
          events: [],
          finalContent: '',
          intent: '',
          startTime: Date.now(),
          status: 'streaming',
        },
      ])

      setIsStreaming(true)
      setActiveTab('chat')

      // 4. 准备 abort
      abortRef.current = new AbortController()

      // 5. 调用 SSE。计时必须紧邻 fetch 入口，不能复用服务端耗时。
      const clientTiming = startClientTurnTiming(sessionId)
      clientTimingRef.current = clientTiming
      await callBankChat(
        text.trim(),
        sessionId,
        {
          onClientTimingBinding: clientTiming.acceptBinding,
          onOpen: () => {
            // 连接建立
          },
          onEvent: (event: BankEvent) => {
            lastEventTypeRef.current = event.type
            lastEventRef.current = event
            const currentId = currentAiMsgIdRef.current ?? aiMsgId
            p05Bind(event, sessionId, aiMsgId)
            handleEvent(event, currentId, turnId)
            if (event.type === 'ERROR') finishClientTurn('error')
          },
          onDone: () => {
            const currentId = currentAiMsgIdRef.current ?? aiMsgId
            handleDone(currentId, turnId)
            recordTerminalFacts(sessionId, turnId, lastEventRef.current)
            const last = lastEventTypeRef.current
            if (last === 'ERROR') finishClientTurn('error')
            else if (last === 'COMPLETE' || last === 'INTERRUPTED' || last === 'DISAMBIGUATION') finishClientTurn('completed')
            else finishClientTurn('cancelled')
          },
          onError: (err) => {
            const currentId = currentAiMsgIdRef.current ?? aiMsgId
            handleError(err, currentId, turnId)
            finishClientTurn('error')
          },
        },
        abortRef.current.signal,
        turnId,
        { locale: getActiveLocale(), code: productCode ?? flow?.productCode, productCodes, suggestion },
      )
    },
    [finishClientTurn, isStreaming, p05Bind, recordTerminalFacts],
  )

  /** 处理单个 SSE 事件 */
  const handleEvent = useCallback(
    (event: BankEvent, aiMsgId: string, turnId: string) => {
      const ts = Date.now()
      // 调试日志
      devLog(
        `[handleEvent] type=${event.type} intent=${event.intent ?? ''} aiMsgId=${aiMsgId.slice(-6)} turnId=${turnId.slice(-6)} contentChars=${event.content?.length ?? 0}`,
      )

      // ★ COMPLETE：新占位符 ID 在 setState 外部生成一次，避免 React StrictMode 下 updater 重复调用导致多次 genId
      let completeNewPlaceholderId: string | null = null
      if (event.type === 'COMPLETE') {
        completeNewPlaceholderId = genId('a')
        currentAiMsgIdRef.current = completeNewPlaceholderId
        messageTurnIdsRef.current.set(completeNewPlaceholderId, turnId)
      }

      // 1. 调试侧边栏：累积事件 + 累积 finalContent（多个 COMPLETE 拼接）
      setTurns(prev => {
        const found = prev.find(t => t.id === turnId)
        devLog(
          `[handleEvent] setTurns prev=${prev.length}条 找到turn=${!!found} found.events=${found?.events.length ?? 'N/A'}`,
        )
        return prev.map(t => {
          if (t.id !== turnId) return t
          const thinkPrefix = event.type === 'THINK' && event.content ? `[THINK] ${event.content}` : ''
          const next: DebugTurn = {
            ...t,
            events: [...t.events, { ts, event, isDone: false }],
            finalContent: t.finalContent + thinkPrefix + (event.type !== 'THINK' ? (event.content ?? '') : ''),
            intent: event.intent || t.intent,
          }
          // 状态判断
          if (event.type === 'COMPLETE') {
            if (t.status === 'awaiting_user') {
              next.status = 'complete'
              next.endTime = ts
            } else {
              next.status = 'streaming'
            }
          } else if (event.type === 'INTERRUPTED' || event.type === 'DISAMBIGUATION') {
            next.status = 'awaiting_user'
            next.endTime = ts
          } else if (event.type === 'ERROR') {
            next.status = 'error'
            next.endTime = ts
          } else if (event.type === 'CHUNK') {
            next.status = 'streaming'
          } else if (event.type === 'THINK') {
            next.status = 'streaming'
          }
          return next
        })
      })

      // 2. 消息气泡：处理占位切换
      setMessages(prev => {
        const currentMsg = prev.find(m => m.id === aiMsgId)
        const isPlaceholder = !currentMsg || currentMsg.status === 'pending'
        devLog(
          `[handleEvent] setMessages prev=${prev.length}条 aiMsgId=${aiMsgId.slice(-6)} 找到当前=${!!currentMsg} isPlaceholder=${isPlaceholder}`,
        )

        // === CHUNK：替换占位 或 累积 ===
        if (event.type === 'CHUNK') {
          // 协议扩展：后端若随增量直接下发结构化卡片，原样带上（缺省时前端自行解析）
          const cardsPatch = event.cards?.length ? { cards: event.cards } : {}
          if (isPlaceholder) {
            return prev.map(m =>
              m.id === aiMsgId
                ? {
                    ...m,
                    content: event.content ?? '',
                    status: 'streaming' as const,
                    intent: event.intent,
                    type: 'CHUNK' as StreamType,
                    ...cardsPatch,
                  }
                : m,
            )
          } else {
            return prev.map(m =>
              m.id === aiMsgId
                ? {
                    ...m,
                    content: m.content + (event.content ?? ''),
                    intent: event.intent ?? m.intent,
                    type: 'CHUNK' as StreamType,
                    ...cardsPatch,
                  }
                : m,
            )
          }
        }

        // === THINK：大模型思考过程 → 累积到 thinking 字段（不影响 content）===
        if (event.type === 'THINK') {
          const terminal = !!(event as any).terminal
          // terminal=true：思考结束，标记消息为 complete。
          // 不再提前创建新占位 —— 和 CHUNK 一样，等 COMPLETE 或下一个有内容的
          // CHUNK 到来时再自然切换，避免空 COMPLETE 落在新占位上产生 "(空响应)"。
          devLog(`[handleEvent] THINK terminal=${terminal} aiMsgId=${aiMsgId.slice(-6)}`)

          return prev.map(m =>
            m.id === aiMsgId
              ? {
                  ...m,
                  thinking: isPlaceholder ? (event.content ?? '') : (m.thinking ?? '') + (event.content ?? ''),
                  thinkingComplete: terminal || m.thinkingComplete,
                  content: isPlaceholder ? '' : m.content,
                  status: 'streaming' as const,
                  intent: event.intent ?? m.intent,
                  type: 'THINK' as StreamType,
                }
              : m,
          )
        }

        // === COMPLETE：完成当前气泡 + 永远创建新占位（等待下一段）===
        if (event.type === 'COMPLETE') {
          // 使用外层预生成的 ID，确保 StrictMode 重复调用时 ID 一致
          const pid = completeNewPlaceholderId!
          devLog(`[handleEvent]   → 新占位 ${pid.slice(-6)}`)
          return [
            ...prev.map(m =>
              m.id === aiMsgId
            ? {
                ...m,
                status: 'complete' as const,
                content: isPlaceholder
                  ? (event.content ?? phrase('chat.noResponse'))
                  : (event.content ?? m.content),
                intent: event.intent ?? m.intent,
                type: 'COMPLETE' as StreamType,
                // 消息完成时，若存在思考内容，一并折叠思考区
                thinkingComplete: m.thinking ? true : m.thinkingComplete,
                // 协议扩展：终结事件里若直接带了卡片，覆盖此前累积的
                ...(event.cards?.length ? { cards: event.cards } : {}),
              }
            : m,
        ),
        makePlaceholderWithId(pid, turnId),
          ]
        }

        // === INTERRUPTED / DISAMBIGUATION：等待用户回答 ===
        if (event.type === 'INTERRUPTED' || event.type === 'DISAMBIGUATION') {
          /**
           * 转入追问态时要清掉占位文案。
           *
           * `handleDone` 只兜底 `pending` / `streaming` 两种状态，`awaiting_user`
           * 不在其中 —— 这里不清，「等待中...」就会原样留在气泡里，和下方的
           * 追问卡片并排渲染，看起来像这一轮还没答完。
           *
           * 追问的问题由 `QuestionCard` 承载；但如果这一轮**先流了正文**
           * （status 已是 streaming → isPlaceholder 为 false），正文必须保留。
           */
          const carried = isPlaceholder ? '' : (currentMsg?.content ?? '')
          if (!event.question) {
            return prev.map(m =>
              m.id === aiMsgId
                ? {
                    ...m,
                    status: 'error' as const,
                    content: carried || phrase('chat.questionMissing'),
                    intent: event.intent ?? m.intent,
                    type: event.type as StreamType,
                    thinkingComplete: true,
                  }
                : m,
            )
          }
          return prev.map(m =>
            m.id === aiMsgId
              ? {
                  ...m,
                  status: 'awaiting_user' as const,
                  question: event.question,
                  options: event.candidateIntents,
                  intent: event.intent ?? m.intent,
                  type: event.type as StreamType,
                  content: carried,
                  // 协议扩展：追问若带结构化选项，交给卡片渲染层直接用
                  ...(event.cards?.length ? { cards: event.cards } : {}),
                }
              : m,
          )
        }

        // === ERROR：显示后端安全错误文案并终结当前气泡 ===
        if (event.type === 'ERROR') {
          return prev.map(m =>
            m.id === aiMsgId
              ? {
                  ...m,
                  status: 'error' as const,
                  content: event.errorMessage || phrase('chat.requestFailed'),
                  intent: event.intent ?? m.intent,
                  thinkingComplete: true,
                  type: 'ERROR' as StreamType,
                }
              : m,
          )
        }

        return prev
      })

      if ((event.type === 'INTERRUPTED' || event.type === 'DISAMBIGUATION') && event.question) {
        setPendingQuestion({
          messageId: aiMsgId,
          question: event.question,
          options: event.candidateIntents,
        })
      }
    },
    [],
  )

  /** 处理流结束（DONE 标记） */
  const handleDone = useCallback((aiMsgId: string, turnId: string) => {
    devLog(`[handleDone] aiMsgId=${aiMsgId.slice(-6)} turnId=${turnId.slice(-6)}`)
    setMessages(prev => {
      const idx = prev.findIndex(m => m.id === aiMsgId)
      devLog(`[handleDone] setMessages prev=${prev.length}条 idx=${idx}`)
      if (idx === -1) {
        devLog(`[handleDone]   找不到 aiMsgId，不删任何东西`)
        return prev
      }

      const current = prev[idx]
      const prevMsg = idx > 0 ? prev[idx - 1] : null
      const isUselessPlaceholder =
        current.status === 'pending' &&
        prevMsg?.role === 'ai' &&
        prevMsg.status === 'complete'

      // 这也覆盖 THINK terminal 后留下空占位的场景：思考消息是 complete 状态，
      // 若后续没有任何 CHUNK/COMPLETE，则末尾的 pending 占位应直接删除，
      // 避免出现一个空空气泡跟在折叠的思考卡片后面。

      devLog(
        `[handleDone]   current.status=${current.status} prevMsg.type=${prevMsg?.type} prevMsg.status=${prevMsg?.status} isUselessPlaceholder=${isUselessPlaceholder}`,
      )

      if (isUselessPlaceholder) {
        devLog(`[handleDone]   → 删占位`)
        return prev.filter((_, i) => i !== idx)
      }

      // 把 pending/streaming 的占位或末条消息补标记为 complete
      // streaming 场景：最后一个 CHUNK 之后没有 COMPLETE 就直接 DONE 了
      devLog(`[handleDone]   → 标记为 complete (status=${current.status})`)
      return prev.map(m => {
        if (m.id === aiMsgId && (m.status === 'pending' || m.status === 'streaming')) {
          return {
            ...m,
            status: 'complete',
            content: WAITING.has(m.content) ? phrase('chat.noResponse') : m.content,
            // 流结束时有思考内容，也视为思考完成并折叠
            thinkingComplete: m.thinking ? true : m.thinkingComplete,
          }
        }
        return m
      })
    })
    setTurns(prev =>
      prev.map(t => {
        if (t.id !== turnId) return t
        // 只在还没结束的情况下标记 endTime
        if (t.endTime == null) {
          return { ...t, endTime: Date.now(), status: t.status === 'streaming' ? 'complete' : t.status }
        }
        return t
      }),
    )
    setIsStreaming(false)
    // INTERRUPTED / DISAMBIGUATION 必须跨 [DONE] 保留，直到用户回答或重置。
    currentAiMsgIdRef.current = null
    currentTurnIdRef.current = null
  }, [])

  /** 处理错误 */
  const handleError = useCallback((err: Error, aiMsgId: string, turnId: string) => {
    setMessages(prev =>
      prev.map(m => {
        if (m.id !== aiMsgId) return m
        if (m.status === 'pending') {
          return { ...m, status: 'error', content: phrase('chat.failed') }
        }
        return { ...m, status: 'error', content: m.content + '\n\n' + phrase('chat.failed') }
      }),
    )
    setTurns(prev => prev.map(t => (t.id === turnId ? { ...t, status: 'error', endTime: Date.now() } : t)))
    setIsStreaming(false)
    setPendingQuestion(null)
    currentAiMsgIdRef.current = null
    currentTurnIdRef.current = null
  }, [])

  /** 中断当前请求 */
  const abort = useCallback(() => {
    abortRef.current?.abort()
    abortRef.current = null
    setIsStreaming(false)
    // 把当前 AI 消息标记为中断
    setMessages(prev =>
      prev.map(m =>
        m.status === 'streaming' || m.status === 'pending'
          ? { ...m, status: 'error', content: WAITING.has(m.content) ? phrase('chat.interrupted') : m.content + '\n\n' + phrase('chat.interrupted') }
          : m,
      ),
    )
    const turnId = currentTurnIdRef.current
    setTurns(prev => prev.map(t => (t.id === turnId ? { ...t, status: 'interrupted', endTime: Date.now() } : t)))
    currentAiMsgIdRef.current = null
    currentTurnIdRef.current = null
    finishClientTurn('cancelled', true)
  }, [finishClientTurn])

  /** 回答 INTERRUPTED 的问题（点击选项 / 发送文本） */
  const answerQuestion = useCallback(
    (answer: string, sessionId: string, display?: string) => {
      if (pendingQuestion) {
        /**
         * 只记下「选了什么」，**不动 status**。
         *
         * 追问卡的渲染条件是 `status === 'awaiting_user' && question`，
         * 早期实现这里把 status 改成 'complete'，于是答完的一瞬间卡片整张消失，
         * 历史里只剩一句「已完成」——用户回看时既看不到当时问的是什么，
         * 也看不到自己选了什么。现在卡片留在原地，由 `answered` 驱动高亮与禁用。
         */
        setMessages(prev =>
          prev.map(m =>
            m.id === pendingQuestion.messageId
              ? { ...m, answered: answer, thinkingComplete: true }
              : m,
          ),
        )
        setPendingQuestion(null)
      }
      // 重新开启新流（不通过 sendMessage 的 isStreaming 检查，因为这里需要强制开始）
      sendMessageInternal(answer, sessionId, display)
    },
    [pendingQuestion],
  )

  /**
   * 内部 sendMessage：不被 isStreaming 阻塞
   * 用于 answerQuestion 后的强制发送（INTERRUPTED 状态不算 isStreaming）
   */
  const sendMessageInternal = useCallback(
    async (text: string, sessionId: string, display?: string) => {
      if (!text.trim()) return

      // 如果还在 streaming，先 abort
      if (isStreaming) {
        abortRef.current?.abort()
        finishClientTurn('cancelled')
      }
      const shown = (display && display.trim()) || text.trim()
      const userMsg: ChatMessage = {
        id: genId('u'),
        role: 'user',
        content: shown,
        status: 'complete',
        ts: Date.now(),
      }
      const aiMsgId = genId('a')
      currentAiMsgIdRef.current = aiMsgId
      const turnId = genId('t')
      currentTurnIdRef.current = turnId
      if (activeFlowRef.current && !pendingFlowRef.current) {
        pendingFlowRef.current = activeFlowRef.current
      }
      trackQuestionSubmit(sessionId, turnId, pendingFlowRef.current?.searchId ?? activeFlowRef.current?.searchId ?? turnId)
      messageTurnIdsRef.current.set(aiMsgId, turnId)
      lastEventRef.current = null

      // ★ 关键：占位必须用 aiMsgId，不能 makePlaceholder() 重新生成 id
      devLog(`[sendMessageInternal] aiMsgId=${aiMsgId.slice(-6)} turnId=${turnId.slice(-6)}`)
      setMessages(prev => [...prev, userMsg, makePlaceholderWithId(aiMsgId, turnId)])
      setTurns(prev => [
        ...prev,
        {
          id: turnId,
          userMessage: text.trim(),
          events: [],
          finalContent: '',
          intent: '',
          startTime: Date.now(),
          status: 'streaming',
        },
      ])
      setIsStreaming(true)
      setActiveTab('chat')

      abortRef.current = new AbortController()

      const clientTiming = startClientTurnTiming(sessionId)
      clientTimingRef.current = clientTiming
      await callBankChat(
        text.trim(),
        sessionId,
        {
          onClientTimingBinding: clientTiming.acceptBinding,
          onEvent: (event) => {
            lastEventTypeRef.current = event.type
            lastEventRef.current = event
            const currentId = currentAiMsgIdRef.current ?? aiMsgId
            p05Bind(event, sessionId, aiMsgId)
            handleEvent(event, currentId, turnId)
            if (event.type === 'ERROR') finishClientTurn('error')
          },
          onDone: () => {
            const currentId = currentAiMsgIdRef.current ?? aiMsgId
            handleDone(currentId, turnId)
            recordTerminalFacts(sessionId, turnId, lastEventRef.current)
            const last = lastEventTypeRef.current
            if (last === 'ERROR') finishClientTurn('error')
            else if (last === 'COMPLETE' || last === 'INTERRUPTED' || last === 'DISAMBIGUATION') finishClientTurn('completed')
            else finishClientTurn('cancelled')
          },
          onError: (err) => {
            const currentId = currentAiMsgIdRef.current ?? aiMsgId
            handleError(err, currentId, turnId)
            finishClientTurn('error')
          },
        },
        abortRef.current.signal,
        turnId,
        { locale: getActiveLocale() },
      )
    },
    [isStreaming, handleEvent, handleDone, handleError, finishClientTurn, p05Bind, recordTerminalFacts],
  )

  return {
    messages,
    turns,
    activeTab,
    setActiveTab,
    isStreaming,
    pendingQuestion,
    sendMessage,
    answerQuestion,
    abort,
    reset,
    flagTurn,
    flagMessage,
    submitFeedback,
  }
}

/** 用指定 id 创建占位气泡 */
function makePlaceholderWithId(id: string, turnId?: string): ChatMessage {
  return {
    id,
    turnId,
    role: 'ai',
    content: phrase('chat.waiting'),
    status: 'pending',
    ts: Date.now(),
  }
}

export type UseChatReturn = ReturnType<typeof useChat>
