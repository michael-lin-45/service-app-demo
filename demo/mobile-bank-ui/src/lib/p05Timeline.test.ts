import { describe, expect, it, vi } from 'vitest'
import {
  bindP05Event,
  createP05IdentityTracker,
  createP05TimelineRecorder,
  isCompletionText,
  p05DomAttributes,
  type P05BindEvent,
  type P05TimelineIdentity,
} from './p05Timeline'

const identity: P05TimelineIdentity = {
  sessionId: 's1',
  turnId: 't1',
  requestId: 'r1',
  traceId: 'tr1',
  attemptId: 'a1',
}

function painted(callback: (painted: boolean) => void): void {
  callback(true)
}

function unpainted(callback: (painted: boolean) => void): void {
  callback(false)
}

function recorder(overrides: Parameters<typeof createP05TimelineRecorder>[0] = {}) {
  let now = 1000
  return createP05TimelineRecorder({
    clock: () => (now += 10),
    monotonic: () => (now += 1),
    scheduleAfterPaint: painted,
    domNodePresent: () => true,
    ...overrides,
  })
}

describe('P05 UI 到达与渲染采集', () => {
  it('真实到达才写 sse_received_at，received=false 不伪造时间', () => {
    const component = recorder()
    component.arrival(identity)
    component.arrival({ ...identity, turnId: 't2' }, { received: false })

    const [received, notReceived] = component.snapshot()
    expect(received.sse_received_at).toBeTypeOf('number')
    expect(notReceived.received).toBe(false)
    expect(notReceived.sse_received_at).toBeUndefined()
  })

  it('没有 DOM 节点时不写 rendered_at，只记 rendered=false', () => {
    const component = recorder({ domNodePresent: () => false })
    component.arrival(identity)
    component.render(identity, '余额查询已完成')

    const render = component.snapshot().find((item) => item.layer === 'ui_render')
    expect(render?.rendered).toBe(false)
    expect(render?.rendered_at).toBeUndefined()
    expect(render?.unrenderedReason).toBe('no_dom_node')
  })

  it('页面不可见 / 没有绘制证据时不得计 rendered', () => {
    const component = recorder({ scheduleAfterPaint: unpainted, domNodePresent: () => true })
    component.arrival(identity)
    component.render(identity, '余额查询已完成', { rootSuccess: true })

    const render = component.snapshot().find((item) => item.layer === 'ui_render')
    expect(render?.rendered).toBe(false)
    expect(render?.rendered_at).toBeUndefined()
    expect(render?.paintEvidence).toBe(false)
    expect(render?.unrenderedReason).toBe('no_paint_evidence')
  })

  it('两帧之间切到后台，恢复后不能把原终态补记为绘制成功', () => {
    const page = Object.assign(new EventTarget(), { hidden: false })
    const frames = new Map<number, FrameRequestCallback>()
    let frameId = 0
    vi.stubGlobal('document', page)
    vi.stubGlobal('requestAnimationFrame', (callback: FrameRequestCallback) => {
      frames.set(++frameId, callback)
      return frameId
    })
    vi.stubGlobal('cancelAnimationFrame', (id: number) => frames.delete(id))
    const runFrame = (id: number) => {
      const callback = frames.get(id)
      frames.delete(id)
      callback?.(id)
    }
    try {
      const component = createP05TimelineRecorder({ domNodePresent: () => true })
      component.arrival(identity)
      component.render(identity, '余额查询已完成', { rootSuccess: true })
      runFrame(1)
      page.hidden = true
      page.dispatchEvent(new Event('visibilitychange'))
      const hidden = component.snapshot().slice(1)
      page.hidden = false
      page.dispatchEvent(new Event('visibilitychange'))
      runFrame(2)

      expect(component.snapshot().at(-1)).toMatchObject({ rendered: false, paintEvidence: false })
      expect(hidden).toHaveLength(1)
      expect(hidden[0]).toMatchObject({ rendered: false, paintEvidence: false })
      expect(hidden[0].rendered_at).toBeUndefined()
      expect(component.snapshot().slice(1)).toEqual(hidden)

      component.render({ ...identity, requestId: 'foreground' }, '余额查询已完成', { rootSuccess: true })
      runFrame(3)
      runFrame(4)
      expect(component.snapshot().at(-1)).toMatchObject({ rendered: true, paintEvidence: true })
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('渲染记录不反推到达记录', () => {
    const component = recorder()
    component.render(identity, '余额查询已完成')

    const records = component.snapshot()
    expect(records.some((item) => item.layer === 'ui_arrival')).toBe(false)
    expect(records[0].rendered_at).toBeTypeOf('number')
  })

  it('完成文案与根终态非成功时单列 uiTextConflict', () => {
    const component = recorder()
    component.arrival(identity)
    component.render(identity, '办理已完成', { rootSuccess: false })

    expect(component.snapshot()[1].uiTextConflict).toBe(true)
  })

  it('根终态成功时不产生 uiTextConflict', () => {
    const component = recorder()
    component.arrival(identity)
    component.render(identity, '办理已完成', { rootSuccess: true })

    expect(component.snapshot()[1].uiTextConflict).toBeUndefined()
  })

  it('父请求键原样保留，到达与渲染各自独立', () => {
    const component = recorder()
    component.arrival(identity)
    component.render(identity, '余额查询已完成', { rootSuccess: true })

    const [arrival, render] = component.snapshot()
    for (const record of [arrival, render]) {
      expect(record.sessionId).toBe(identity.sessionId)
      expect(record.turnId).toBe(identity.turnId)
      expect(record.requestId).toBe(identity.requestId)
      expect(record.traceId).toBe(identity.traceId)
      expect(record.attemptId).toBe(identity.attemptId)
      expect(record.turnBinding).toBe('server')
    }
    expect(arrival.layer).toBe('ui_arrival')
    expect(render.layer).toBe('ui_render')
    expect(arrival.sse_received_at).toBeLessThan(render.rendered_at as number)
  })

  it('缺服务端 turnId 时本地消息 ID 只作定位，不冒充可信 turn', () => {
    const locatorOnly: P05TimelineIdentity = {
      sessionId: 's1',
      requestId: 'r1',
      traceId: 'tr1',
      attemptId: 'a1',
      locatorId: 'm-local-1',
    }
    const component = recorder()
    component.arrival(locatorOnly)
    component.render(locatorOnly, '余额查询已完成', { rootSuccess: true })

    const [arrival, render] = component.snapshot()
    for (const record of [arrival, render]) {
      expect(record.turnBinding).toBe('locator')
      expect(record.turnId).toBeUndefined()
      expect(record.locatorId).toBe('m-local-1')
    }
  })

  it('完成文案识别不把普通文案误判为完成', () => {
    expect(isCompletionText('办理已完成')).toBe(true)
    expect(isCompletionText('正在查询')).toBe(false)
    expect(isCompletionText('')).toBe(false)
  })

  it('只有服务端 turn 才写 data-turn-id，本地 id 只落 data-message-id', () => {
    const attrs = p05DomAttributes({
      messageId: 'm-local-1',
      serverTurnId: 'turn-server-1',
      requestId: 'req-1',
      traceId: 'trace-1',
      attemptId: 'attempt-1',
    })

    expect(attrs['data-message-id']).toBe('m-local-1')
    expect(attrs['data-turn-id']).toBe('turn-server-1')
    expect(attrs['data-request-id']).toBe('req-1')
    expect(attrs['data-trace-id']).toBe('trace-1')
    expect(attrs['data-attempt-id']).toBe('attempt-1')
  })

  it('服务端未下发 turn 时不出 data-turn-id，缺的服务端键不补空串', () => {
    const attrs = p05DomAttributes({ messageId: 'm-local-1' })

    expect(attrs['data-message-id']).toBe('m-local-1')
    expect(attrs['data-turn-id']).toBeUndefined()
    expect(attrs['data-request-id']).toBeUndefined()
    expect(attrs['data-trace-id']).toBeUndefined()
    expect(attrs['data-attempt-id']).toBeUndefined()
    expect(Object.keys(attrs)).toEqual(['data-message-id'])
  })
})

describe('P05 逐事件身份核验（不得用首事件身份洗回后续事件）', () => {
  /** 真实接线入口：与 useChat.p05Bind 调用的同一个 bindP05Event。 */
  function bridge() {
    return {
      recorder: recorder(),
      tracker: createP05IdentityTracker(),
      arrivals: new Set<string>(),
      renders: new Set<string>(),
      lastSeq: new Map<string, number>(),
    }
  }

  function sse(type: string, overrides: Partial<P05BindEvent> = {}): P05BindEvent {
    return {
      type,
      session_id: 's1',
      turn_id: 't1',
      request_id: 'r1',
      trace_id: 'tr1',
      attempt_id: 'a1',
      ...overrides,
    }
  }

  function evidence(label: string, payload: unknown) {
    console.log(`[negcontrol] ${label} ${JSON.stringify(payload)}`)
  }

  it('异会话 COMPLETE 不被首事件身份洗回', () => {
    const component = bridge()
    const first = bindP05Event(component, sse('CHUNK', { content: '余额' }), 's1', 'm1')
    const foreign = bindP05Event(
      component,
      sse('COMPLETE', { session_id: 's-other', content: '办理完成', event_seq: 2 }),
      's1',
      'm1',
    )

    const renders = component.recorder.snapshot().filter((item) => item.layer === 'ui_render')
    expect(first.conflict).toBe(false)
    expect(foreign.conflict).toBe(true)
    expect(foreign.conflictKeys).toEqual(['session_id'])
    expect(renders).toHaveLength(1)
    const record = renders[0]
    expect(record.sessionId).toBe('s-other')
    expect(record.identityConflict).toBe(true)
    expect(record.conflictKeys).toEqual(['session_id'])
    // 异身份 COMPLETE 不按 rootSuccess 记：完成文案单列 uiTextConflict，不洗成一次成功渲染
    expect(record.uiTextConflict).toBe(true)
    expect(component.tracker.first('m1')?.sessionId).toBe('s1')
    evidence('A-UI1 异会话 COMPLETE', {
      firstConflict: first.conflict,
      renderSessionId: record.sessionId,
      identityConflict: record.identityConflict,
      conflictKeys: record.conflictKeys,
      uiTextConflict: record.uiTextConflict,
      baselineSession: component.tracker.first('m1')?.sessionId,
    })
  })

  it('异 attempt 终态保留自己的 attempt 归属，不被首 attempt 覆盖也不误标冲突', () => {
    const component = bridge()
    bindP05Event(component, sse('CHUNK', { content: '余额' }), 's1', 'm1')
    const otherAttempt = bindP05Event(
      component,
      sse('COMPLETE', { attempt_id: 'a9', content: '办理完成', event_seq: 2 }),
      's1',
      'm1',
    )

    const arrivals = component.recorder.snapshot().filter((item) => item.layer === 'ui_arrival')
    const renders = component.recorder.snapshot().filter((item) => item.layer === 'ui_render')
    // attempt 是归属不是身份：换 attempt 不标身份冲突，仍逐条记录
    expect(otherAttempt.conflict).toBe(false)
    expect(otherAttempt.conflictKeys).toEqual([])
    expect(renders).toHaveLength(1)
    expect(renders[0].attemptId).toBe('a9')
    expect(renders[0].identityConflict).toBeUndefined()
    expect(arrivals.map((item) => item.attemptId)).toEqual(['a1', 'a9'])
    evidence('A-UI2 异 attempt 终态', {
      conflict: otherAttempt.conflict,
      conflictKeys: otherAttempt.conflictKeys,
      arrivalAttempts: arrivals.map((item) => item.attemptId),
      renderAttempt: renders[0].attemptId,
      baselineAttempt: component.tracker.first('m1')?.attemptId,
    })
  })

  it('真实 fallback 的 attempt 变化分别归属，不被第一 attempt 覆盖', () => {
    const component = bridge()
    const firstAttempt = bindP05Event(component, sse('CHUNK', { content: '余额' }), 's1', 'm1')
    const fallback = bindP05Event(
      component,
      sse('COMPLETE', { attempt_id: 'a2', content: '办理完成', event_seq: 2 }),
      's1',
      'm1',
    )

    const arrivals = component.recorder.snapshot().filter((item) => item.layer === 'ui_arrival')
    const renders = component.recorder.snapshot().filter((item) => item.layer === 'ui_render')
    expect(fallback.conflict).toBe(false)
    expect(fallback.signature).not.toBe(firstAttempt.signature)
    expect(arrivals.map((item) => item.attemptId)).toEqual(['a1', 'a2'])
    expect(renders).toHaveLength(1)
    expect(renders[0].attemptId).toBe('a2')
    // 首事件身份仍是基线，不被后到的 attempt 覆盖
    expect(component.tracker.first('m1')?.attemptId).toBe('a1')
    evidence('A-UI3 attempt 变化', {
      firstAttempt: firstAttempt.identity.attemptId,
      fallbackAttempt: fallback.identity.attemptId,
      signaturesDiffer: fallback.signature !== firstAttempt.signature,
      conflict: fallback.conflict,
      arrivalAttempts: arrivals.map((item) => item.attemptId),
      renderAttempt: renders[0].attemptId,
      baselineAttempt: component.tracker.first('m1')?.attemptId,
    })
  })

  it('后续事件补齐身份键：outcome 带新键且不算冲突（供 useChat 写入 DOM）', () => {
    const component = bridge()
    const head = bindP05Event(component, { type: 'CHUNK', session_id: 's1' }, 's1', 'm1')
    const filled = bindP05Event(
      component,
      { type: 'COMPLETE', session_id: 's1', turn_id: 't1', request_id: 'r1', trace_id: 'tr1',
        attempt_id: 'a1', content: '办理完成' },
      's1',
      'm1',
    )
    expect(head.first).toBe(true)
    expect(filled.first).toBe(false)
    expect(filled.conflict).toBe(false)
    expect(filled.identity.turnId).toBe('t1')
    expect(filled.identity.requestId).toBe('r1')
    expect(filled.identity.traceId).toBe('tr1')
    evidence('A-UI4 后补身份', {
      first: head.first,
      conflict: filled.conflict,
      turnedOn: {
        turnId: filled.identity.turnId,
        requestId: filled.identity.requestId,
        traceId: filled.identity.traceId,
        attemptId: filled.identity.attemptId,
      },
    })
  })

  it('首事件缺键由后续事件补齐不算冲突', () => {
    const tracker = createP05IdentityTracker()
    const { attemptId: _omit, ...withoutAttempt } = identity
    tracker.observe('m1', withoutAttempt)
    const filled = tracker.observe('m1', identity)

    expect(filled.conflict).toBe(false)
    expect(filled.identity.attemptId).toBe('a1')
  })

  it('trace_sampled 有值时透传：true/false 均原样进入到达与渲染记录', () => {
    const component = bridge()
    bindP05Event(component, sse('CHUNK', { trace_sampled: true, content: '余额' }), 's1', 'm1')
    bindP05Event(component, sse('COMPLETE', { trace_sampled: true, content: '办理完成', event_seq: 2 }), 's1', 'm1')
    // false 是有效值，必须与“缺失”区分，不能被真值判断吞掉。
    bindP05Event(component, sse('COMPLETE', { turn_id: 't2', request_id: 'r2', trace_id: 'tr2',
      trace_sampled: false, content: '办理完成', event_seq: 2 }), 's1', 'm2')

    const records = component.recorder.snapshot()
    const first = records.filter((item) => item.locatorId === 'm1')
    const second = records.filter((item) => item.locatorId === 'm2')
    expect(first.map((item) => item.traceSampled)).toEqual([true, true])
    // m2 是独立身份签名，到达与渲染各一条；false 原样保留。
    expect(second.map((item) => item.traceSampled)).toEqual([false, false])
    evidence('A-UI5 trace_sampled 透传', {
      first: first.map((item) => [item.layer, item.traceSampled]),
      second: second.map((item) => [item.layer, item.traceSampled]),
    })
  })

  it('trace_sampled 缺值不补 false：记录里不出现该键（交给求值器记缺）', () => {
    const component = bridge()
    bindP05Event(component, sse('CHUNK', { content: '余额' }), 's1', 'm1')
    bindP05Event(component, sse('COMPLETE', { content: '办理完成', event_seq: 2 }), 's1', 'm1')

    const records = component.recorder.snapshot()
    expect(records).toHaveLength(2)
    expect(records.every((item) => 'traceSampled' in item)).toBe(false)
  })

  it('recorder 原样保留身份冲突标记，不静默记成成功渲染', () => {
    const component = recorder()
    component.arrival(identity, { eventSeq: 1 })
    component.render(
      { ...identity, sessionId: 's-other' },
      '办理完成',
      { rootSuccess: false, identityConflict: true, conflictKeys: ['session_id'], eventSeq: 2 },
    )

    const render = component.snapshot().find((item) => item.layer === 'ui_render')
    expect(render?.identityConflict).toBe(true)
    expect(render?.conflictKeys).toEqual(['session_id'])
    expect(render?.eventSeq).toBe(2)
    expect(render?.sessionId).toBe('s-other')
    expect(render?.rendered).toBe(true)
  })
})
