import { createServer, type RequestListener } from 'node:http'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  BOUND_INTERACTION_ENDPOINT,
  postBoundInteraction,
  resetBoundInteractionForTest,
} from './boundInteraction'

const TOKEN = 'OBS_INTERACTION_BINDING_V1.eyJzY2hlbWEiOiIxIn0.signature'

function captureFetch(impl?: () => Promise<unknown>) {
  const calls: Array<{ url: string; init: RequestInit }> = []
  const fetchMock = vi.fn((url: string, init: RequestInit) => {
    calls.push({ url: String(url), init })
    return impl ? impl() : Promise.resolve({ ok: true })
  })
  vi.stubGlobal('fetch', fetchMock)
  return { calls, fetchMock }
}

async function loopback(handler: RequestListener) {
  const server = createServer(handler)
  await new Promise<void>((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', resolve)
  })
  const address = server.address()
  if (!address || typeof address === 'string') throw new Error('missing private listener')
  return {
    base: `http://127.0.0.1:${address.port}`,
    close: () => new Promise<void>((resolve, reject) => {
      server.close((error) => error ? reject(error) : resolve())
    }),
  }
}

describe('bound card interaction reporting', () => {
  beforeEach(() => {
    resetBoundInteractionForTest()
    vi.unstubAllGlobals()
  })

  it('posts only {binding, action} to the bound endpoint, never to the anonymous funnel', async () => {
    const { calls } = captureFetch()
    postBoundInteraction(TOKEN, 'shown')
    expect(calls).toHaveLength(1)
    expect(calls[0].url).toBe(BOUND_INTERACTION_ENDPOINT)
    expect(calls[0].url).not.toContain('public/business-events')
    expect(JSON.parse(String(calls[0].init.body))).toEqual({ binding: TOKEN, action: 'shown' })
    expect(calls[0].init.method).toBe('POST')
  })

  it('keeps the binding at the configured endpoint when it responds with a 307', async () => {
    let ownerCalls = 0
    let redirectCalls = 0
    const target = await loopback((request, response) => {
      redirectCalls++
      request.resume()
      response.writeHead(204).end()
    })
    try {
      const owner = await loopback((request, response) => {
        ownerCalls++
        request.resume()
        response.writeHead(307, { Location: `${target.base}/unexpected` }).end()
      })
      try {
        const realFetch = globalThis.fetch
        let request: Promise<Response> | undefined
        vi.stubGlobal('fetch', (_url: string, init: RequestInit) => {
          request = realFetch(`${owner.base}/bound-business-events`, init)
          return request
        })
        postBoundInteraction(TOKEN, 'shown')
        expect(request).toBeDefined()
        await request?.catch(() => undefined)
        expect(ownerCalls).toBe(1)
        expect(redirectCalls).toBe(0)
      } finally {
        await owner.close()
      }
    } finally {
      await target.close()
    }
  })

  it('sends at most once per binding and action', () => {
    const { calls } = captureFetch()
    postBoundInteraction(TOKEN, 'shown')
    postBoundInteraction(TOKEN, 'shown')
    postBoundInteraction(TOKEN, 'clicked')
    expect(calls).toHaveLength(2)
  })

  it('does nothing without a binding, so an unbound card never pollutes the funnel', () => {
    const { calls } = captureFetch()
    postBoundInteraction(undefined, 'shown')
    postBoundInteraction(null, 'clicked')
    postBoundInteraction('', 'shown')
    postBoundInteraction('not-a-binding', 'shown')
    expect(calls).toHaveLength(0)
  })

  it('never throws and allows a later retry when the transport fails', async () => {
    const { calls, fetchMock } = captureFetch(() => Promise.reject(new Error('offline')))
    expect(() => postBoundInteraction(TOKEN, 'clicked')).not.toThrow()
    await Promise.resolve()
    await Promise.resolve()
    postBoundInteraction(TOKEN, 'clicked')
    expect(calls.length).toBe(2)
    expect(fetchMock).toHaveBeenCalledTimes(2)
  })

  it('releases the dedup key after a 500 or 503 so the same action can be sent again', async () => {
    for (const status of [500, 503]) {
      resetBoundInteractionForTest()
      const { calls } = captureFetch(() => Promise.resolve({ ok: false, status }))
      postBoundInteraction(TOKEN, 'shown')
      await Promise.resolve()
      await Promise.resolve()
      postBoundInteraction(TOKEN, 'shown')
      expect(calls).toHaveLength(2)
    }
  })

  it('does not replay a payload the platform already rejected', async () => {
    const { calls } = captureFetch(() => Promise.resolve({ ok: false, status: 401 }))
    postBoundInteraction(TOKEN, 'shown')
    await Promise.resolve()
    await Promise.resolve()
    postBoundInteraction(TOKEN, 'shown')
    expect(calls).toHaveLength(1)
  })

  it('keeps ui alive even when fetch itself throws synchronously', () => {
    vi.stubGlobal('fetch', () => {
      throw new Error('no transport')
    })
    expect(() => postBoundInteraction(TOKEN, 'shown')).not.toThrow()
  })
})
