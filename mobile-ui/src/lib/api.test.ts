import { describe, expect, it, vi } from 'vitest'

import { callBankChat } from './api'

function sseResponse(payload: string): Response {
  const encoder = new TextEncoder()
  return new Response(new ReadableStream({
    start(controller) {
      controller.enqueue(encoder.encode(payload))
      controller.close()
    },
  }), {
    status: 200,
    headers: { 'Content-Type': 'text/event-stream' },
  })
}

describe('callBankChat terminal contract', () => {
  it('dispatches DONE exactly once when marker and stream close both occur', async () => {
    const values = new Map<string, string>()
    vi.stubGlobal('localStorage', {
      getItem: (key: string) => values.get(key) ?? null,
      setItem: (key: string, value: string) => { values.set(key, value) },
    })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(sseResponse(
      'data: {"type":"COMPLETE","intent":"CHAT","content":"ok"}\n\n' +
      'data: [DONE]\n\n',
    )))
    const callbacks = {
      onEvent: vi.fn(),
      onDone: vi.fn(),
      onError: vi.fn(),
    }

    await callBankChat('hello', 'session-1', callbacks)

    const sent = JSON.parse((vi.mocked(fetch).mock.calls[0][1] as RequestInit).body as string)
    expect(sent).toMatchObject({ message: 'hello', userId: expect.stringMatching(/^(\w+)_(\d{3})$/) })
    expect(callbacks.onEvent).toHaveBeenCalledTimes(1)
    expect(callbacks.onDone).toHaveBeenCalledTimes(1)
    expect(callbacks.onError).not.toHaveBeenCalled()
  })

  it('does not treat DONE substring inside JSON content as stream end', async () => {
    const values = new Map<string, string>()
    vi.stubGlobal('localStorage', {
      getItem: (key: string) => values.get(key) ?? null,
      setItem: (key: string, value: string) => { values.set(key, value) },
    })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(sseResponse(
      'data: {"type":"CHUNK","intent":"CHAT","content":"TASK DONE for you"}\n\n' +
      'data: [DONE]\n\n',
    )))
    const callbacks = {
      onEvent: vi.fn(),
      onDone: vi.fn(),
      onError: vi.fn(),
    }

    await callBankChat('hello', 'session-2', callbacks)

    expect(callbacks.onEvent).toHaveBeenCalledTimes(1)
    expect(callbacks.onEvent.mock.calls[0][0]).toMatchObject({ content: 'TASK DONE for you' })
    expect(callbacks.onDone).toHaveBeenCalledTimes(1)
  })

  it('sends the client turn id so feedback and presentation share one answer identity', async () => {
    vi.stubGlobal('localStorage', {
      getItem: () => 'ui-user-1',
      setItem: () => undefined,
    })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(sseResponse(
      'data: {"type":"COMPLETE","intent":"CHAT","content":"ok"}\n\n',
    )))

    await callBankChat('hello', 'session-3', {
      onEvent: vi.fn(),
      onDone: vi.fn(),
      onError: vi.fn(),
    }, undefined, 'client-turn-3')

    const sent = JSON.parse((vi.mocked(fetch).mock.calls[0][1] as RequestInit).body as string)
    expect(sent).toMatchObject({ message: 'hello', turnId: 'client-turn-3' })
  })
})
