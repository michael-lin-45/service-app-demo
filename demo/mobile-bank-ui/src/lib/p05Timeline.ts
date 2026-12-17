/**
 * P05 UI 层采集组件：只记录客户端到达与渲染，不用 gateway 写出时间反推。
 *
 * 约定：
 * - sse_received_at 只在解析到真实 SSE 事件后写入；received=false 不写时间。
 * - rendered_at 只在 DOM 节点存在且**拿到绘制证据**（rAF 双回调）后写入；
 *   页面不可见（document.hidden）期间不计 rendered，定时器回调不算绘制。
 * - 到达与渲染分开记；不得把到达直接写成“已完成”。
 * - 完成文案与根终态不一致时单列 uiTextConflict，不混入终态冲突。
 * - 服务端未签发 turnId 时，本地消息 ID 只作 `locatorId` 页面定位，
 *   `turnBinding='locator'`；不得把本地 ID 冒充可信 turn。
 */

export interface P05TimelineIdentity {
  /** 服务端下发的 session；未回传时用本次请求的 sessionId（真实值，不是占位）。 */
  sessionId: string
  /** 服务端签发的轮次；缺失表示只有页面定位，不是可信 turn。 */
  turnId?: string
  /** 服务端签发的准入请求号；缺失即缺失，不补空串。 */
  requestId?: string
  /** 服务端下发的 trace；未采样或未下发时不存在，不补占位。 */
  traceId?: string
  /** 由真实重试方下发；本地没有重试循环时不存在。 */
  attemptId?: string
  /** 仅用于页面定位的本地消息 ID（缺 turnId 时使用），不得当 turn。 */
  locatorId?: string
}

export type P05UiLayer = 'ui_arrival' | 'ui_render'
export type P05TurnBinding = 'server' | 'locator'
export type P05UnrenderedReason = 'page_hidden' | 'no_dom_node' | 'no_paint_evidence'

export interface P05UiRecord extends P05TimelineIdentity {
  layer: P05UiLayer
  /** server = 服务端签发 turn；locator = 仅本地消息定位，评测时 turn 绑定缺失 */
  turnBinding: P05TurnBinding
  received?: boolean
  rendered?: boolean
  sse_received_at?: number
  rendered_at?: number
  monotonicMs: number
  text?: string
  uiTextConflict?: boolean
  /** 是否拿到真实绘制证据（rAF 双回调）；false 不得计 rendered */
  paintEvidence?: boolean
  /** rendered=false 的具体原因 */
  unrenderedReason?: P05UnrenderedReason
  /** 本事件身份与本请求首事件身份不一致；不得被首身份洗回 */
  identityConflict?: boolean
  /** 与首事件不一致的键（固定 snake_case 键名，供求值器点名） */
  conflictKeys?: string[]
  /** 服务端下发的事件序号，用于逐事件定位 */
  eventSeq?: number
  /** 服务端下发的 trace 采样标志；未下发时不存在，不补 false 占位 */
  traceSampled?: boolean
}

/** 身份比对固定键：UI 记录用 camelCase 字段，冲突码用服务端 snake_case 键名。 */
const IDENTITY_FIELDS: Array<{ key: string; field: keyof P05TimelineIdentity }> = [
  { key: 'session_id', field: 'sessionId' },
  { key: 'turn_id', field: 'turnId' },
  { key: 'request_id', field: 'requestId' },
  { key: 'trace_id', field: 'traceId' },
  { key: 'attempt_id', field: 'attemptId' },
]

/**
 * 冲突只比对会话/轮次/请求/trace。
 * attempt_id 是归属不是身份：真实 fallback 会让 attempt 变化，标成身份冲突会把正常重试误杀。
 */
const CONFLICT_FIELDS = IDENTITY_FIELDS.filter((item) => item.key !== 'attempt_id')

/** 身份签名：每个事件各自算一份，用于按 attempt 分别归属，不合并到首事件。 */
export function p05IdentitySignature(identity: P05TimelineIdentity): string {
  return [
    identity.sessionId,
    identity.turnId ?? '',
    identity.requestId ?? '',
    identity.traceId ?? '',
    identity.attemptId ?? '',
  ].join('\u0001')
}

/**
 * 首事件身份与后续事件身份的冲突键：两边都有值且不同才算冲突。
 * 首事件缺的键由后续事件补齐不算冲突（缺键不等于被改写）。
 */
export function p05IdentityConflictKeys(
  first: P05TimelineIdentity,
  next: P05TimelineIdentity,
): string[] {
  const keys: string[] = []
  for (const { key, field } of CONFLICT_FIELDS) {
    const before = first[field]
    const after = next[field]
    if (before !== undefined && after !== undefined && before !== after) keys.push(key)
  }
  return keys
}

export interface P05IdentityTrack {
  /** 本事件自己的身份（逐事件），不是首事件身份的副本 */
  identity: P05TimelineIdentity
  signature: string
  conflict: boolean
  conflictKeys: string[]
}

export interface P05IdentityTracker {
  observe: (locatorId: string, identity: P05TimelineIdentity) => P05IdentityTrack
  first: (locatorId: string) => P05TimelineIdentity | undefined
}

/**
 * 一次请求的身份基线：逐键固化某个父键**首次获得的有效值**，后续事件一律用自己的身份记录。
 * 首事件缺的键由后续事件补齐时冻结该键（不算冲突）；已冻结的键再被改成别的值才是冲突，
 * 所以「首事件缺键 → 第二条补齐 → 第三条改写」不会被前两条的缺键快照放过。
 */
export function createP05IdentityTracker(): P05IdentityTracker {
  const baselines = new Map<string, P05TimelineIdentity>()
  return {
    observe(locatorId, identity) {
      const baseline = baselines.get(locatorId)
      if (!baseline) {
        baselines.set(locatorId, identity)
        return { identity, signature: p05IdentitySignature(identity), conflict: false, conflictKeys: [] }
      }
      const conflictKeys = p05IdentityConflictKeys(baseline, identity)
      const merged: P05TimelineIdentity = { ...baseline }
      for (const { field } of CONFLICT_FIELDS) {
        if (merged[field] === undefined && identity[field] !== undefined) merged[field] = identity[field]
      }
      if (merged.attemptId === undefined && identity.attemptId !== undefined) merged.attemptId = identity.attemptId
      baselines.set(locatorId, merged)
      return {
        identity,
        signature: p05IdentitySignature(identity),
        conflict: conflictKeys.length > 0,
        conflictKeys,
      }
    },
    first(locatorId) {
      return baselines.get(locatorId)
    },
  }
}

interface RecorderOptions {
  clock?: () => number
  monotonic?: () => number
  /** 绘制门：回调参数是“是否拿到绘制证据”，不是“定时器是否到点”。 */
  scheduleAfterPaint?: (callback: (painted: boolean) => void) => void
  domNodePresent?: (identity: P05TimelineIdentity) => boolean
  sink?: (records: P05UiRecord[]) => void
}

const COMPLETION_WORDS = ['已完成', '完成', '成功', 'success', 'completed']

export function isCompletionText(text: string | undefined): boolean {
  if (!text) return false
  return COMPLETION_WORDS.some((word) => text.includes(word))
}

export function turnBindingOf(identity: P05TimelineIdentity): P05TurnBinding {
  return identity.turnId ? 'server' : 'locator'
}

/**
 * DOM 身份属性的唯一生成点：`data-turn-id` 只放服务端签发的 turn；
 * 本地消息 id 只能进 `data-message-id`（页面定位），不能冒充 turn。
 */
export function p05DomAttributes(input: {
  messageId?: string
  serverTurnId?: string
  requestId?: string
  traceId?: string
  attemptId?: string
}): Record<string, string> {
  const attributes: Record<string, string> = {}
  if (input.messageId) attributes['data-message-id'] = input.messageId
  if (input.serverTurnId) attributes['data-turn-id'] = input.serverTurnId
  if (input.requestId) attributes['data-request-id'] = input.requestId
  if (input.traceId) attributes['data-trace-id'] = input.traceId
  if (input.attemptId) attributes['data-attempt-id'] = input.attemptId
  return attributes
}

/**
 * 默认绘制门：两帧都必须发生在同一段前台可见期内。
 * 切到后台时立即结算，避免挂起的帧在切回后被记作原终态的绘制证据。
 */
function defaultAfterPaint(callback: (painted: boolean) => void): void {
  const page = typeof document === 'undefined' ? undefined : document
  if (page?.hidden || typeof requestAnimationFrame !== 'function') {
    callback(false)
    return
  }
  let frame: number
  let settled = false
  const finish = (painted: boolean) => {
    if (settled) return
    settled = true
    page?.removeEventListener('visibilitychange', onVisibilityChange)
    callback(painted)
  }
  const onVisibilityChange = () => {
    if (!page?.hidden) return
    if (typeof cancelAnimationFrame === 'function') cancelAnimationFrame(frame)
    finish(false)
  }
  page?.addEventListener('visibilitychange', onVisibilityChange)
  frame = requestAnimationFrame(() => {
    if (page?.hidden) {
      finish(false)
      return
    }
    frame = requestAnimationFrame(() => finish(!page?.hidden))
  })
}

function defaultDomNodePresent(identity: P05TimelineIdentity): boolean {
  if (typeof document === 'undefined') return false
  if (identity.turnId) {
    return Boolean(document.querySelector(`[data-turn-id="${identity.turnId}"]`))
  }
  if (identity.locatorId) {
    return Boolean(document.querySelector(`[data-message-id="${identity.locatorId}"]`))
  }
  return false
}

export interface P05RecordFlags {
  /** 本事件身份与首事件不一致；保留冲突，不洗回成成功 */
  identityConflict?: boolean
  conflictKeys?: string[]
  eventSeq?: number
  /** 服务端下发的 trace 采样标志；只透传真实布尔，缺值不补 */
  traceSampled?: boolean
}

function applyRecordFlags(record: P05UiRecord, flags: P05RecordFlags): void {
  if (flags.identityConflict) record.identityConflict = true
  if (flags.conflictKeys && flags.conflictKeys.length > 0) record.conflictKeys = [...flags.conflictKeys]
  if (flags.eventSeq !== undefined) record.eventSeq = flags.eventSeq
  if (typeof flags.traceSampled === 'boolean') record.traceSampled = flags.traceSampled
}

export interface P05TimelineRecorder {
  arrival: (identity: P05TimelineIdentity, options?: { received?: boolean } & P05RecordFlags) => void
  render: (
    identity: P05TimelineIdentity,
    text: string,
    options?: { rootSuccess?: boolean } & P05RecordFlags,
  ) => void
  snapshot: () => P05UiRecord[]
}

export function createP05TimelineRecorder(options: RecorderOptions = {}): P05TimelineRecorder {
  const clock = options.clock || (() => Date.now())
  const monotonic = options.monotonic || (() => performance.now())
  const scheduleAfterPaint = options.scheduleAfterPaint || defaultAfterPaint
  const domNodePresent = options.domNodePresent || defaultDomNodePresent
  const sink = options.sink || (() => undefined)
  const records: P05UiRecord[] = []

  const push = (record: P05UiRecord) => {
    records.push(record)
    sink([...records])
  }

  return {
    arrival(identity, arrivalOptions = {}) {
      const received = arrivalOptions.received !== false
      const record: P05UiRecord = {
        ...identity,
        layer: 'ui_arrival',
        turnBinding: turnBindingOf(identity),
        received,
        monotonicMs: monotonic(),
      }
      if (received) record.sse_received_at = clock()
      applyRecordFlags(record, arrivalOptions)
      push(record)
    },
    render(identity, text, renderOptions = {}) {
      scheduleAfterPaint((painted) => {
        const present = painted && domNodePresent(identity)
        const record: P05UiRecord = {
          ...identity,
          layer: 'ui_render',
          turnBinding: turnBindingOf(identity),
          rendered: present,
          paintEvidence: painted,
          monotonicMs: monotonic(),
          text,
        }
        if (present) {
          record.rendered_at = clock()
        } else {
          record.unrenderedReason = painted ? 'no_dom_node' : 'no_paint_evidence'
        }
        if (!renderOptions.rootSuccess && isCompletionText(text)) {
          record.uiTextConflict = true
        }
        applyRecordFlags(record, renderOptions)
        push(record)
      })
    },
    snapshot() {
      return [...records]
    },
  }
}

/** 一次请求的身份桥：recorder 与 tracker 共用，到达/渲染按身份签名分别去重。 */
export interface P05BindBridge {
  recorder: P05TimelineRecorder
  tracker: P05IdentityTracker
  arrivals: Set<string>
  renders: Set<string>
  /** 该消息最后一个 event_seq：去重前先核序号，重复/倒序要留原始记录。 */
  lastSeq: Map<string, number>
}

/** SSE 事件里参与身份绑定的字段；未下发的键保持缺失，不补空串。 */
export interface P05BindEvent {
  type: string
  session_id?: string
  turn_id?: string
  request_id?: string
  trace_id?: string
  attempt_id?: string
  event_seq?: number
  trace_sampled?: boolean
  content?: string
}

export interface P05BindOutcome {
  identity: P05TimelineIdentity
  conflict: boolean
  conflictKeys: string[]
  signature: string
  /** 本条事件即本消息首事件：只有此时才把服务端身份挂到消息上。 */
  first: boolean
}

const TERMINAL_EVENT_TYPES = new Set(['COMPLETE', 'INTERRUPTED', 'DISAMBIGUATION', 'ERROR'])

/**
 * P05 唯一接线入口：SSE 事件 → 逐事件身份 → 到达/渲染记录。
 *
 * - 每个事件用自己的身份，首事件只作比对基线，不覆盖后续事件；
 * - 异身份终态保留冲突标记（identityConflict + conflictKeys），不静默记成一次成功；
 * - 真实 fallback 的 attempt 变化按各自签名分别归属，每个 attempt 各自一条。
 */
export function bindP05Event(
  bridge: P05BindBridge,
  event: P05BindEvent,
  sessionId: string,
  aiMsgId: string,
): P05BindOutcome {
  const identity: P05TimelineIdentity = {
    sessionId: event.session_id ?? sessionId,
    ...(event.turn_id ? { turnId: event.turn_id } : {}),
    ...(event.request_id ? { requestId: event.request_id } : {}),
    ...(event.trace_id ? { traceId: event.trace_id } : {}),
    ...(event.attempt_id ? { attemptId: event.attempt_id } : {}),
    locatorId: aiMsgId,
  }
  const track = bridge.tracker.observe(aiMsgId, identity)
  const flags: P05RecordFlags = {
    identityConflict: track.conflict,
    conflictKeys: track.conflictKeys,
    eventSeq: event.event_seq,
    // 只透传服务端下发的布尔；缺值保持缺失，不补 false 占位。
    ...(typeof event.trace_sampled === 'boolean' ? { traceSampled: event.trace_sampled } : {}),
  }
  const first = bridge.tracker.first(aiMsgId) === identity

  // event_seq 在去重之前核验：重复/倒序事件强行留痕，不能被 arrivals/renders 集合吞掉。
  let seqIssue = false
  if (typeof event.event_seq === 'number') {
    const previous = bridge.lastSeq.get(aiMsgId)
    if (previous !== undefined && event.event_seq <= previous) seqIssue = true
    bridge.lastSeq.set(aiMsgId, event.event_seq)
  }

  // 每个身份签名各自记一次到达：fallback 换 attempt 时后到的那条不被吞。
  if (seqIssue || !bridge.arrivals.has(track.signature)) {
    bridge.arrivals.add(track.signature)
    bridge.recorder.arrival(identity, flags)
  }

  // 终态按自己的身份签名记录；异身份终态保留冲突，不洗回首身份的成功渲染。
  if (TERMINAL_EVENT_TYPES.has(event.type)
    && (seqIssue || !bridge.renders.has(track.signature))) {
    bridge.renders.add(track.signature)
    bridge.recorder.render(identity, event.content ?? '', {
      rootSuccess: event.type === 'COMPLETE' && !track.conflict,
      ...flags,
    })
  }

  return {
    identity,
    conflict: track.conflict,
    conflictKeys: track.conflictKeys,
    signature: track.signature,
    first,
  }
}
