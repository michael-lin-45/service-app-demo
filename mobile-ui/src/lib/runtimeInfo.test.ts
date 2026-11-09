import { afterEach, describe, expect, it, vi } from 'vitest'
import * as api from './api'

afterEach(() => vi.unstubAllGlobals())

describe('deployment identity metadata (FE-04)', () => {
  it('reads only the backend metadata and does not send a chosen system', async () => {
    const request = vi.fn().mockResolvedValue(new Response(
      JSON.stringify({ system_key: 'mobile-bank-jiuwen-java' }),
      { headers: { 'Content-Type': 'application/json' } },
    ))
    vi.stubGlobal('fetch', request)
    const controller = new AbortController()
    expect(await api.fetchRuntimeSystemKey(controller.signal)).toBe('mobile-bank-jiuwen-java')
    expect(request).toHaveBeenCalledWith('/api/bank/runtime-info', {
      signal: controller.signal, cache: 'no-store', headers: { Accept: 'application/json' },
    })
  })

  it.each([null, '', 'UNKNOWN', 'unknown', '../other', 'system with spaces', 'x'.repeat(129), 12])(
    'does not turn invalid metadata %s into a confirmed identity', async (system_key) => {
      vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(JSON.stringify({ system_key }))))
      expect(await api.fetchRuntimeSystemKey()).toBeNull()
    },
  )

  it('keeps the old backend usable when the metadata endpoint is absent', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response('', { status: 404 })))
    expect(await api.fetchRuntimeSystemKey()).toBeNull()
  })

  it('reports unconfirmed identity on malformed JSON or failed network', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response('<html>not metadata</html>')))
    expect(await api.fetchRuntimeSystemKey()).toBeNull()
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('offline')))
    expect(await api.fetchRuntimeSystemKey()).toBeNull()
  })
})
