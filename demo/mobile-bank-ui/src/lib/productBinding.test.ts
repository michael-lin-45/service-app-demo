import { beforeEach, describe, expect, it, vi } from 'vitest'
import { resetProductBindingsForTest, trackBoundProduct } from './track'

describe('product bound observations', () => {
  beforeEach(() => { resetProductBindingsForTest(); vi.unstubAllGlobals() })
  it('orders a fast click after the successful real exposure and deduplicates', async () => {
    let finish!: (value: { ok: boolean }) => void
    const fetchMock = vi.fn().mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
      .mockResolvedValue({ ok: true })
    vi.stubGlobal('fetch', fetchMock)
    const token = 'OBS_INTERACTION_BINDING_V2.fixture'
    trackBoundProduct(token, 'shown'); trackBoundProduct(token, 'shown')
    trackBoundProduct(token, 'clicked'); trackBoundProduct(token, 'clicked')
    expect(fetchMock).toHaveBeenCalledTimes(1)
    finish({ ok: true }); await vi.waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(2))
    expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toEqual({ binding: token, action: 'clicked' })
  })
  it('never fabricates exposure or sends a click after a failed exposure', async () => {
    const fetchMock = vi.fn().mockResolvedValue({ ok: false }); vi.stubGlobal('fetch', fetchMock)
    const token = 'OBS_INTERACTION_BINDING_V2.fixture'
    trackBoundProduct(token, 'clicked'); expect(fetchMock).not.toHaveBeenCalled()
    trackBoundProduct(token, 'shown'); trackBoundProduct(token, 'clicked')
    await Promise.resolve(); await Promise.resolve()
    expect(fetchMock).toHaveBeenCalledTimes(1)
    trackBoundProduct('OBS_INTERACTION_BINDING_V1.fixture', 'shown')
    expect(fetchMock).toHaveBeenCalledTimes(1)
  })
})
