/** Mobile-bank event SDK. Delivery is idempotent and isolated from product actions. */

const OBS_BASE: string = import.meta.env.VITE_OBS_BASE || '/obs-api'
const ENDPOINT = `${OBS_BASE}/api/v1/public/business-events`
const HEARTBEAT_INTERVAL_MS = 30_000
const HEARTBEAT_FOLLOWUP_MAX = 9
const MAX_ATTEMPTS = 2
const FEEDBACK_RETRY_DELAYS_MS = [150, 450] as const
const APP_VERSION = '0.1.0'
/** 匿名用户 ID 前缀池，每次刷新页面随机取一个，形如 user_042 / micael_817。 */
const USER_ID_PREFIXES = ['user', 'micael', 'michael'] as const

export type ClientTurnResult = 'completed' | 'error' | 'cancelled'
export type TurnOutcome = ClientTurnResult | 'fallback' | 'chitchat'
export type BusinessResult = 'SUCCESS' | 'ACCEPTED'
export type CardActionType = 'open' | 'primary_action' | 'secondary_action'

export interface TrackFields {
  eventId?: string
  sessionId?: string
  traceId?: string
  userId?: string
  agent?: string
  cardType?: string
  source?: string
  channel?: string
  page?: string
  durationMs?: number
  result?: TurnOutcome | BusinessResult
  appVersion?: string
  endpoint?: string
  turnId?: string
  answerId?: string
  intent?: string
  answerStatus?: string
  presentationVersion?: number
  suggestionId?: string
  exposureId?: string
  searchId?: string
  cardId?: string
  flowId?: string
  businessType?: string
  actionType?: CardActionType
  outcomeReason?: string
  position?: number
  ts?: string
}

export interface TrackDiagnostics {
  attempted: number
  delivered: number
  failed: number
  retries: number
  lastStatus: 'idle' | 'sending' | 'delivered' | 'failed'
  lastFailureAt: string | null
}

const diagnostics: TrackDiagnostics = {
  attempted: 0,
  delivered: 0,
  failed: 0,
  retries: 0,
  lastStatus: 'idle',
  lastFailureAt: null,
}

function newId(prefix: string): string {
  const uuid = globalThis.crypto?.randomUUID?.()
  return uuid ? `${prefix}-${uuid}` : `${prefix}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`
}

let pageUserId: string | null = null

function getUserId(): string {
  // 每次页面加载生成一次，页面内保持一致，刷新后重新随机。
  if (!pageUserId) {
    const prefix = USER_ID_PREFIXES[Math.floor(Math.random() * USER_ID_PREFIXES.length)]
    const num = String(1 + Math.floor(Math.random() * 999)).padStart(3, '0')
    pageUserId = `${prefix}_${num}`
  }
  return pageUserId
}

export function getOrCreateUserId(): string {
  return getUserId()
}

function exposeDiagnostics(): void {
  if (typeof window !== 'undefined') {
    ;(window as typeof window & { __mbankTrackDiagnostics?: TrackDiagnostics })
      .__mbankTrackDiagnostics = getTrackDiagnostics()
  }
}

/** Awaitable primitive used by tests; UI wrappers remain fire-and-forget. */
export async function trackEvent(eventType: string, fields: TrackFields = {}): Promise<boolean> {
  const body = {
    eventId: fields.eventId || newId('evt'),
    sessionId: fields.sessionId || null,
    traceId: fields.traceId || null,
    userId: fields.userId || getUserId(),
    agent: fields.agent || 'bankAssistant',
    eventType,
    cardType: fields.cardType || null,
    source: fields.source || 'mbank-ui',
    channel: fields.channel || 'app',
    page: fields.page || null,
    durationMs: fields.durationMs ?? null,
    result: fields.result || null,
    appVersion: fields.appVersion || APP_VERSION,
    endpoint: fields.endpoint || null,
    turnId: fields.turnId || null,
    answerId: fields.answerId || null,
    intent: fields.intent || null,
    answerStatus: fields.answerStatus || null,
    presentationVersion: fields.presentationVersion ?? null,
    suggestionId: fields.suggestionId || null,
    exposureId: fields.exposureId || null,
    searchId: fields.searchId || null,
    cardId: fields.cardId || null,
    flowId: fields.flowId || null,
    businessType: fields.businessType || null,
    actionType: fields.actionType || null,
    outcomeReason: fields.outcomeReason || null,
    position: fields.position ?? null,
    ts: fields.ts || new Date().toISOString(),
  }

  diagnostics.attempted += 1
  diagnostics.lastStatus = 'sending'
  exposeDiagnostics()

  for (let attempt = 0; attempt < MAX_ATTEMPTS; attempt += 1) {
    try {
      const response = await fetch(ENDPOINT, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
        keepalive: true,
      })
      if (!response.ok) throw new Error('event delivery rejected')
      const envelope = await response.json().catch(() => null) as { code?: number } | null
      if (envelope?.code != null && envelope.code !== 0) throw new Error('event delivery rejected')

      diagnostics.delivered += 1
      diagnostics.lastStatus = 'delivered'
      exposeDiagnostics()
      return true
    } catch {
      if (attempt + 1 < MAX_ATTEMPTS) {
        diagnostics.retries += 1
        exposeDiagnostics()
        continue
      }
    }
  }

  diagnostics.failed += 1
  diagnostics.lastStatus = 'failed'
  diagnostics.lastFailureAt = new Date().toISOString()
  exposeDiagnostics()
  console.warn('[track] delivery failed')
  return false
}

function post(eventType: string, fields: TrackFields = {}): void {
  void trackEvent(eventType, fields)
}

export function getTrackDiagnostics(): TrackDiagnostics {
  return { ...diagnostics }
}

export function resetTrackDiagnosticsForTest(): void {
  diagnostics.attempted = 0
  diagnostics.delivered = 0
  diagnostics.failed = 0
  diagnostics.retries = 0
  diagnostics.lastStatus = 'idle'
  diagnostics.lastFailureAt = null
  exposeDiagnostics()
}

/** Page/tab PV. */
export function trackPageView(page: string, sessionId?: string): void {
  post('mbank_page_view', { page, sessionId })
}

/** Session-start event; distinct-user/session metrics are materialized downstream. */
export function trackSessionStart(sessionId: string): void {
  post('mbank_session_start', { sessionId })
}

/** Session completed at least one successful client turn. */
export function trackSessionComplete(sessionId: string): void {
  post('mbank_session_complete', { sessionId })
}

/** One observed online heartbeat. */
export function trackOnlineHeartbeat(sessionId: string): void {
  post('mbank_online_heartbeat', { sessionId })
}

/** Direct user question submission (USG-003). No prompt text is collected. */
export function trackQuestionSubmit(sessionId: string, turnId: string, searchId?: string): void {
  post('mbank_question_submit', { sessionId, turnId, searchId })
}

/** Legacy business tab/card click. It is intentionally not BUS-007. */
export function trackClick(cardType: string, sessionId?: string): void {
  post('mbank_card_click', { cardType, sessionId })
}

/** Client-confirmed answer rendering fact used by QLT-021/022/023. */
export function trackAnswerPresented(
  sessionId: string,
  turnId: string,
  intent?: string,
  answerStatus: 'COMPLETED' | 'ERROR' = 'COMPLETED',
): void {
  post('mbank_answer_presented', {
    sessionId,
    turnId,
    answerId: turnId,
    intent,
    answerStatus,
    presentationVersion: 1,
    page: 'chat',
    source: 'mbank-ui',
  })
}

/** One visible suggestion prompt exposure, keyed by exposureId for attribution. */
export function trackSuggestionImpression(
  sessionId: string,
  page: string,
  suggestionId: string,
  exposureId: string,
  position?: number,
): void {
  post('mbank_suggestion_impression', {
    sessionId,
    page,
    suggestionId,
    exposureId,
    position,
  })
}

/** One user click on a suggestion prompt. Repeated clicks remain separate events. */
export function trackSuggestionClick(
  sessionId: string,
  page: string,
  suggestionId: string,
  exposureId?: string,
  position?: number,
): void {
  post('mbank_suggestion_click', {
    sessionId,
    page,
    suggestionId,
    exposureId,
    position,
  })
}

/** Terminal turn outcome fact. The producer should be the trusted chat boundary. */
export function trackTurnOutcome(
  sessionId: string,
  turnId: string,
  result: TurnOutcome,
  intent?: string,
  outcomeReason?: string,
): void {
  post('mbank_turn_outcome', {
    sessionId,
    turnId,
    result,
    intent,
    outcomeReason,
    source: 'chat-terminal',
  })
}

export function trackResultCardImpression(
  sessionId: string,
  turnId: string,
  searchId: string,
  cardId: string,
  exposureId: string,
  cardType: string,
  position?: number,
): void {
  post('mbank_result_card_impression', {
    sessionId, turnId, searchId, cardId, exposureId, cardType, position, page: 'chat',
  })
}

export function trackResultCardClick(
  sessionId: string,
  turnId: string,
  searchId: string,
  cardId: string,
  exposureId: string,
  cardType: string,
  actionType: CardActionType,
): void {
  post('mbank_result_card_click', {
    sessionId, turnId, searchId, cardId, exposureId, cardType, actionType, page: 'chat',
  })
}

export function trackBusinessFlowStarted(
  sessionId: string,
  turnId: string,
  searchId: string,
  cardId: string,
  flowId: string,
  businessType: string,
): void {
  post('mbank_business_flow_started', {
    sessionId, turnId, searchId, cardId, flowId, businessType, source: 'result-card',
  })
}

export function trackBusinessFlowCompleted(
  sessionId: string,
  turnId: string,
  searchId: string,
  cardId: string,
  flowId: string,
  businessType: string,
  result: BusinessResult,
): void {
  post('mbank_business_flow_completed', {
    sessionId, turnId, searchId, cardId, flowId, businessType, result, source: 'result-card',
  })
}

/** Client E2E terminal timing (RUN-001); no prompt or response content is sent. */
export function trackClientTiming(
  sessionId: string,
  durationMs: number,
  result: ClientTurnResult,
): void {
  post('mbank_turn_client_timing', {
    sessionId,
    durationMs: Math.max(0, Math.round(durationMs)),
    result,
    endpoint: '/api/bank/chat',
  })
  if (result === 'completed') {
    trackSessionComplete(sessionId)
  }
}

export async function submitSatisfaction(
  sessionId: string,
  rating: 'satisfied' | 'neutral' | 'unsatisfied',
  reason?: string,
  messageId?: string,
): Promise<boolean> {
  // The browser SDK is answer-level feedback. Session Replay's session-level
  // CSAT remains in the authenticated observability UI and is not a public
  // fallback. Refuse a missing answer identity rather than downgrading.
  if (!messageId?.trim()) return false
  const body = JSON.stringify({
    sessionId,
    rating,
    reason,
    ...(messageId ? { messageId } : {}),
  })
  for (let attempt = 0; attempt <= FEEDBACK_RETRY_DELAYS_MS.length; attempt += 1) {
    try {
      const response = await fetch(`${OBS_BASE}/api/v1/public/answer-feedback`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
        body,
      })
      const envelope = await response.json().catch(() => null) as { code?: number } | null
      if (response.ok && (envelope?.code == null || envelope.code === 0)) return true
      const projectionPending = response.status === 404 || envelope?.code === 404
      if (!projectionPending) return false
    } catch {
      // A short retry also covers the preceding answer-presented request still
      // occupying the browser connection during an immediate user click.
    }
    if (attempt < FEEDBACK_RETRY_DELAYS_MS.length) {
      await new Promise(resolve => globalThis.setTimeout(resolve, FEEDBACK_RETRY_DELAYS_MS[attempt]))
    }
  }
  return false
}

/**
 * Schedules bounded follow-up heartbeats. The caller owns the initial event so
 * React StrictMode can restart this timer without double-counting it.
 */
export function startHeartbeat(sessionId: string): () => void {
  let sent = 0
  const timer = window.setInterval(() => {
    if (sent >= HEARTBEAT_FOLLOWUP_MAX) {
      window.clearInterval(timer)
      return
    }
    trackOnlineHeartbeat(sessionId)
    sent += 1
  }, HEARTBEAT_INTERVAL_MS)
  return () => window.clearInterval(timer)
}
