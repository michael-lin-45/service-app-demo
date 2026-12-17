/** Mobile-bank event SDK. Delivery is idempotent and isolated from product actions. */

import { API_BASE } from '../config'
import type { TabKey } from '../types/chat'

const OBS_BASE: string = import.meta.env.VITE_OBS_BASE || '/obs-api'

/**
 * 浏览器埋点改走**所属银行后端的 BFF 代理**（WP-1）。
 *
 * 平台匿名入口 `/api/v1/public/business-events` 已加固为 202 隔离，继续直连就是断流；
 * 而直连被放开就等于把受治理库暴露成无鉴权直写。BFF 会校验会话/用户后强制覆写
 * systemKey 与 producer，再走机机受信任通道入库。
 *
 * 两栈的前端都用同一路径：Spring AI（默认 8080）与 Jiuwen（18090）各自实现 `/api/bank/track`。
 */
const TRACK_PATH: string = import.meta.env.VITE_TRACK_PATH || '/api/bank/track'
const ENDPOINT = TRACK_PATH

// V2 observations are ordered per binding: a fast click cannot race its exposure.
// No exposure is synthesized for a click, and telemetry never delays the business UI.
const boundShown = new Map<string, Promise<boolean>>()
const boundClicked = new Set<string>()
export function resetProductBindingsForTest(): void {
  boundShown.clear()
  boundClicked.clear()
}
export function trackBoundProduct(binding: string | undefined, action: 'shown' | 'clicked'): void {
  if (!binding?.startsWith('OBS_INTERACTION_BINDING_V2.')) return
  const send = async (kind: 'shown' | 'clicked'): Promise<boolean> => {
    try {
      const response = await fetch(`${OBS_BASE}/api/v1/ingest/bound-business-events`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ binding, action: kind }), keepalive: true, redirect: 'error',
      })
      return response.ok
    } catch { return false }
  }
  if (action === 'shown') {
    if (!boundShown.has(binding)) boundShown.set(binding, send('shown'))
    return
  }
  const shown = boundShown.get(binding)
  if (!shown || boundClicked.has(binding)) return
  boundClicked.add(binding)
  void shown.then(ok => ok ? send('clicked') : false)
}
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

let currentPageVisit: { sessionId?: string; admitted: Promise<boolean> } | undefined

/** Route page telemetry through the same bank backend that serves the current demo. */
export function trackPageView(page: string, sessionId?: string): Promise<boolean> {
  const admitted = submitPageView(page, sessionId)
  currentPageVisit = { sessionId, admitted }
  return admitted
}

async function submitPageView(page: string, sessionId?: string): Promise<boolean> {
  // 与服务端页面枚举保持同一白名单：home / account / wealth / transfer / chat。
  // 走 BFF 后「访问被记两次」的旧补丁（后端硬编码 page=chat）已移除，PV 只有这一条来源。
  const delivered = await trackEvent('mbank_page_view', { page, sessionId })
  if (!delivered) {
    // 只有 4xx/5xx 才算失败；既有调用方依赖这个布尔值判断是否需要重试。
    return false
  }
  return true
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

/**
 * Direct user question submission (USG-003).
 *
 * 服务端权威事件：由对话引擎在受理时自己持 INGEST_TOKEN 推送（BFF 会 403 拒收浏览器上报）。
 * 浏览器侧不再发送，函数保留给调用方以免破坏 API。
 */
export function trackQuestionSubmit(_sessionId: string, _turnId: string, _searchId?: string): void {
  // no-op by design; see BFF policy (server-authority events).
}

/** Legacy business tab/card click. It is intentionally not BUS-007. */
export function trackClick(cardType: string, sessionId?: string): void {
  post('mbank_card_click', { cardType, sessionId })
}

/**
 * Client-confirmed answer rendering fact used by QLT-021/022/023.
 *
 * 同样属于服务端权威事件：后端在回答呈现时推送（answer_presented 支撑 QLT-021/022/023）。
 * 浏览器直发会被 BFF 403 拒收 —— 那正是防伪账本的一部分。
 */
export function trackAnswerPresented(
  _sessionId: string,
  _turnId: string,
  _intent?: string,
  _answerStatus: 'COMPLETED' | 'ERROR' = 'COMPLETED',
): void {
  // no-op by design; the dialog engine owns this fact.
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

export interface SuggestionSelection {
  suggestionId: string
  exposureId: string
}

export function newSuggestionExposureId(): string {
  return newId('suggestion')
}

export async function submitSessionInterruption(sessionId: string): Promise<void> {
  const endpoint = API_BASE.replace(/\/chat(?:\?.*)?$/, '/session-interruptions')
  if (endpoint === API_BASE) return
  const request = {
    method: 'POST', keepalive: true, headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ sessionId, userId: getUserId() }),
  }
  // The first stop can arrive while the accepted question is being recorded.
  for (const delay of [0, 250, 750, 1500]) {
    if (delay) await new Promise(resolve => setTimeout(resolve, delay))
    try {
      const response = await fetch(endpoint, request)
      if (response.ok || response.status < 500) return
    } catch {
      // Retry the same session. The bank deduplicates the observation.
    }
  }
}

export async function submitSuggestionImpression(sessionId: string, selection: SuggestionSelection): Promise<boolean> {
  const endpoint = API_BASE.replace(/\/chat(?:\?.*)?$/, '/suggestion-impressions')
  if (endpoint === API_BASE) return false
  // A child can render before the page effect sends the visit.
  await Promise.resolve()
  const visit = currentPageVisit
  if (visit?.sessionId !== sessionId || !(await visit.admitted)) return false
  try {
    const response = await fetch(endpoint, {
      method: 'POST', keepalive: true,
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ ...selection, sessionId, userId: getUserId() }),
    })
    return response.status === 204
  } catch {
    return false
  }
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

/**
 * Terminal turn outcome fact. The producer **must** be the trusted chat boundary.
 *
 * 浏览器侧不再上报：轮次终态是服务端权威账本（终态一次性闭合推送），BFF 会 403 拒收。
 * 让浏览器补报就等于允许它自己声明"这轮成功了"。
 */
export function trackTurnOutcome(
  _sessionId: string,
  _turnId: string,
  _result: TurnOutcome,
  _intent?: string,
  _outcomeReason?: string,
): void {
  // no-op by design; settled-turn push owns this fact.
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
export function trackBoundClientTiming(binding: string, durationMs: number): void {
  void fetch(`${OBS_BASE}/api/v1/ingest/client-timing`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ binding, durationMs: Math.max(0, Math.round(durationMs)), result: 'completed' }),
    credentials: 'omit',
    redirect: 'error',
    keepalive: true,
  }).catch(() => {})
}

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
      if (response.status === 200 && envelope?.code === 0) return true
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
