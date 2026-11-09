import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

import {
  getTrackDiagnostics,
  resetTrackDiagnosticsForTest,
  startHeartbeat,
  trackClientTiming,
  trackEvent,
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

  it('emits answer presentation with the same turn id used by chat', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({ code: 0 }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    }))
    vi.stubGlobal('fetch', fetchMock)

    trackAnswerPresented('session-1', 'turn-1', 'CHAT')
    await vi.waitFor(() => expect(fetchMock).toHaveBeenCalledOnce())
    expect(JSON.parse(fetchMock.mock.calls[0][1].body as string)).toMatchObject({
      eventType: 'mbank_answer_presented',
      sessionId: 'session-1',
      turnId: 'turn-1',
      answerId: 'turn-1',
      answerStatus: 'COMPLETED',
    })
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

  it('reports a server-owned terminal turn outcome', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({ code: 0 }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    }))
    vi.stubGlobal('fetch', fetchMock)

    trackTurnOutcome('session-1', 'turn-1', 'fallback', 'CHAT', 'DEPENDENCY_UNAVAILABLE')
    await vi.waitFor(() => expect(fetchMock).toHaveBeenCalledOnce())
    expect(JSON.parse(fetchMock.mock.calls[0][1].body as string)).toMatchObject({
      eventType: 'mbank_turn_outcome',
      turnId: 'turn-1',
      result: 'fallback',
      outcomeReason: 'DEPENDENCY_UNAVAILABLE',
    })
  })

  it('keeps a question and its result-card funnel attributable end to end', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({ code: 0 }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    }))
    vi.stubGlobal('fetch', fetchMock)

    trackQuestionSubmit('session-1', 'turn-1', 'search-1')
    trackResultCardImpression('session-1', 'turn-1', 'search-1', 'card-1', 'exp-1', 'WEALTH_PRODUCT', 0)
    trackResultCardClick('session-1', 'turn-1', 'search-1', 'card-1', 'exp-1', 'WEALTH_PRODUCT', 'primary_action')
    trackBusinessFlowStarted('session-1', 'turn-2', 'search-1', 'card-1', 'flow-1', 'WEALTH_PURCHASE')
    trackBusinessFlowCompleted('session-1', 'turn-4', 'search-1', 'card-1', 'flow-1', 'WEALTH_PURCHASE', 'ACCEPTED')

    await vi.waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(5))
    const events = fetchMock.mock.calls.map(call => JSON.parse(call[1].body as string))
    expect(events).toEqual([
      expect.objectContaining({ eventType: 'mbank_question_submit', turnId: 'turn-1', searchId: 'search-1' }),
      expect.objectContaining({ eventType: 'mbank_result_card_impression', cardId: 'card-1', exposureId: 'exp-1', position: 0 }),
      expect.objectContaining({ eventType: 'mbank_result_card_click', cardId: 'card-1', exposureId: 'exp-1', actionType: 'primary_action' }),
      expect.objectContaining({ eventType: 'mbank_business_flow_started', flowId: 'flow-1', businessType: 'WEALTH_PURCHASE' }),
      expect.objectContaining({ eventType: 'mbank_business_flow_completed', flowId: 'flow-1', result: 'ACCEPTED' }),
    ])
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
})
