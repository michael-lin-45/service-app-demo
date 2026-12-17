import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

import {
  getTrackDiagnostics,
  resetTrackDiagnosticsForTest,
  startHeartbeat,
  trackClientTiming,
  trackEvent,
  trackPageView,
  trackAnswerPresented,
  trackSuggestionClick,
  trackSuggestionImpression,
  trackTurnOutcome,
  trackQuestionSubmit,
  trackResultCardImpression,
  trackResultCardClick,
  trackBusinessFlowStarted,
  trackBusinessFlowCompleted,
  submitSatisfaction,
} from './track'

describe('mobile business event SDK', () => {
  beforeEach(() => {
    const values = new Map<string, string>()
    vi.stubGlobal('localStorage', {
      getItem: (key: string) => values.get(key) ?? null,
      setItem: (key: string, value: string) => values.set(key, value),
    })
    resetTrackDiagnosticsForTest()
    vi.restoreAllMocks()
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('reuses one event id when a delivery is retried', async () => {
    const fetchMock = vi.fn()
      .mockRejectedValueOnce(new Error('temporary'))
      .mockResolvedValueOnce(new Response(JSON.stringify({ code: 0 }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }))
    vi.stubGlobal('fetch', fetchMock)

    await expect(trackEvent('mbank_page_view', { page: 'chat' })).resolves.toBe(true)

    expect(fetchMock).toHaveBeenCalledTimes(2)
    const first = JSON.parse(fetchMock.mock.calls[0][1].body as string)
    const retry = JSON.parse(fetchMock.mock.calls[1][1].body as string)
    expect(first.eventId).toBeTruthy()
    expect(first.userId).toMatch(/^(\w+)_(\d{3})$/)
    expect(retry.eventId).toBe(first.eventId)
    expect(getTrackDiagnostics()).toMatchObject({
      attempted: 1,
      delivered: 1,
      retries: 1,
      failed: 0,
      lastStatus: 'delivered',
    })
  })

  it('sends page views through the bank BFF proxy with a stable user and one ID per visit', async () => {
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(new Response(null, { status: 503 }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ code: 0 }), {
        status: 200, headers: { 'Content-Type': 'application/json' },
      }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ code: 0 }), {
        status: 200, headers: { 'Content-Type': 'application/json' },
      }))
    vi.stubGlobal('fetch', fetchMock)

    await expect(trackPageView('chat', 'session-1')).resolves.toBe(true)
    await expect(trackPageView('wealth', 'session-1')).resolves.toBe(true)

    const [first, retry, next] = fetchMock.mock.calls.map(([path, request]) => {
      // 匿名平台入口已隔离：浏览器不再直连 /api/v1/public/business-events。
      expect(path).toBe('/api/bank/track')
      return JSON.parse(request.body as string)
    })
    expect(first).toEqual(retry)
    expect(first).toMatchObject({ sessionId: 'session-1', page: 'chat', eventType: 'mbank_page_view' })
    expect(next).toMatchObject({ userId: first.userId, page: 'wealth' })
    expect(next.eventId).not.toBe(first.eventId)
    expect(first).not.toHaveProperty('systemKey')
  })

  it('reports final loss without exposing transport details', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('secret transport detail')))
    const warning = vi.spyOn(console, 'warn').mockImplementation(() => {})

    await expect(trackEvent('mbank_session_start', { sessionId: 'session-1' }))
      .resolves.toBe(false)

    expect(getTrackDiagnostics()).toMatchObject({ failed: 1, lastStatus: 'failed' })
    expect(warning).toHaveBeenCalledWith('[track] delivery failed')
  })

  it('schedules follow-up heartbeats without emitting another initial event', async () => {
    vi.useFakeTimers()
    vi.stubGlobal('window', {
      setInterval: (...args: Parameters<typeof globalThis.setInterval>) => globalThis.setInterval(...args),
      clearInterval: (timer: ReturnType<typeof globalThis.setInterval>) => globalThis.clearInterval(timer),
    })
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({ code: 0 }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    }))
    vi.stubGlobal('fetch', fetchMock)

    const stop = startHeartbeat('session-1')
    expect(fetchMock).not.toHaveBeenCalled()

    await vi.advanceTimersByTimeAsync(30_000)
    expect(fetchMock).toHaveBeenCalledOnce()

    stop()
  })

  it('emits a session-complete event after a successful client turn', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({ code: 0 }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    }))
    vi.stubGlobal('fetch', fetchMock)

    trackClientTiming('session-1', 120, 'completed')
    await vi.waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(2))
    const types = fetchMock.mock.calls.map((call) => JSON.parse(call[1].body as string).eventType)
    expect(types).toEqual(['mbank_turn_client_timing', 'mbank_session_complete'])
  })

  it('leaves answer presentation to the server and never posts it from the browser', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)

    trackAnswerPresented('session-1', 'turn-1', 'CHAT')
    // BFF 会 403 拒收服务端权威事件；浏览器侧因此不发请求，由对话引擎推送。
    await new Promise(resolve => setTimeout(resolve, 20))
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it('keeps suggestion impression and click events attributable to one exposure', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({ code: 0 }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    }))
    vi.stubGlobal('fetch', fetchMock)

    trackSuggestionImpression('session-1', 'chat', 'balance', 'exp-1', 0)
    trackSuggestionClick('session-1', 'chat', 'balance', 'exp-1', 0)
    await vi.waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(2))
    const events = fetchMock.mock.calls.map(call => JSON.parse(call[1].body as string))
    expect(events).toEqual(expect.arrayContaining([
      expect.objectContaining({ eventType: 'mbank_suggestion_impression', exposureId: 'exp-1' }),
      expect.objectContaining({ eventType: 'mbank_suggestion_click', exposureId: 'exp-1' }),
    ]))
  })

  it('leaves the terminal turn outcome to the settled-turn push', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)

    trackTurnOutcome('session-1', 'turn-1', 'fallback', 'CHAT', 'DEPENDENCY_UNAVAILABLE')
    await new Promise(resolve => setTimeout(resolve, 20))
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it('keeps a question and its result-card funnel attributable end to end', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({ code: 0 }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    }))
    vi.stubGlobal('fetch', fetchMock)

    // 提问受理（question_submit）由服务端推送；浏览器只报三类产品卡交互。
    trackQuestionSubmit('session-1', 'turn-1', 'search-1')
    trackResultCardImpression('session-1', 'turn-1', 'search-1', 'card-1', 'exp-1', 'WEALTH_PRODUCT', 0)
    trackResultCardClick('session-1', 'turn-1', 'search-1', 'card-1', 'exp-1', 'WEALTH_PRODUCT', 'primary_action')
    // 发起与成交必须回挂到产品卡曝光的同一推荐轮（turn-1），平台漏斗才不会把它们当成孤儿事件。
    trackBusinessFlowStarted('session-1', 'turn-1', 'search-1', 'card-1', 'flow-1', 'WEALTH_PURCHASE')
    trackBusinessFlowCompleted('session-1', 'turn-1', 'search-1', 'card-1', 'flow-1', 'WEALTH_PURCHASE', 'ACCEPTED')

    await vi.waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(4))
    const events = fetchMock.mock.calls.map(call => JSON.parse(call[1].body as string))
    expect(events).toEqual([
      expect.objectContaining({ eventType: 'mbank_result_card_impression', cardId: 'card-1', exposureId: 'exp-1', position: 0 }),
      expect.objectContaining({ eventType: 'mbank_result_card_click', cardId: 'card-1', exposureId: 'exp-1', actionType: 'primary_action' }),
      expect.objectContaining({ eventType: 'mbank_business_flow_started', flowId: 'flow-1', businessType: 'WEALTH_PURCHASE' }),
      expect.objectContaining({ eventType: 'mbank_business_flow_completed', flowId: 'flow-1', result: 'ACCEPTED' }),
    ])
    expect(events.map(event => event.turnId)).toEqual(['turn-1', 'turn-1', 'turn-1', 'turn-1'])
    expect(events.every(event => event.eventType !== 'mbank_question_submit')).toBe(true)
  })

  it('retries answer feedback while the presentation projection is still arriving', async () => {
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(new Response(JSON.stringify({ code: 404 }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ code: 404 }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ code: 0 }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }))
    vi.stubGlobal('fetch', fetchMock)

    await expect(submitSatisfaction(
      'session-1', 'satisfied', '用户点赞', 'turn-1',
    )).resolves.toBe(true)

    expect(fetchMock).toHaveBeenCalledTimes(3)
  })

  it('posts answer feedback to the exact public endpoint', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({ code: 0 }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    }))
    vi.stubGlobal('fetch', fetchMock)

    await expect(submitSatisfaction(
      'session-1', 'satisfied', '用户点赞', 'answer-1',
    )).resolves.toBe(true)

    expect(fetchMock).toHaveBeenCalledOnce()
    expect(fetchMock.mock.calls[0][0]).toBe('/obs-api/api/v1/public/answer-feedback')
    expect(JSON.parse(fetchMock.mock.calls[0][1].body as string)).toMatchObject({
      sessionId: 'session-1',
      messageId: 'answer-1',
    })
  })

  it('refuses missing answer identity without downgrading to session feedback', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)

    await expect(submitSatisfaction(
      'session-1', 'satisfied', '用户点赞', undefined,
    )).resolves.toBe(false)

    expect(fetchMock).not.toHaveBeenCalled()
  })

  it.each([
    [200, '<html>proxy response</html>'],
    [200, '{}'],
    [202, '{"code":0}'],
  ])('requires a persisted feedback receipt (HTTP %s)', async (status, body) => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(body, { status }))
    vi.stubGlobal('fetch', fetchMock)

    await expect(submitSatisfaction('session-1', 'satisfied', undefined, 'answer-1')).resolves.toBe(false)
    expect(fetchMock).toHaveBeenCalledOnce()
  })
})
