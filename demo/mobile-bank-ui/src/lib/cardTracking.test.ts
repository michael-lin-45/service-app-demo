import { describe, expect, it } from 'vitest'

import { buildCardTrackingIds, newBusinessFlowId } from './cardTracking'

describe('result-card tracking identity', () => {
  it('is stable for one search result and distinct across cards', () => {
    const first = buildCardTrackingIds('search-1', '理财A', '000001', 0)
    const repeated = buildCardTrackingIds('search-1', '理财A', '000001', 0)
    const second = buildCardTrackingIds('search-1', '理财B', '000002', 1)

    expect(repeated).toEqual(first)
    expect(second.cardId).not.toBe(first.cardId)
    expect(first.cardId).toMatch(/^card-[a-z0-9]+$/)
    expect(first.exposureId).toMatch(/^exp-[a-z0-9]+$/)
  })

  it('creates a fresh flow id for each business-flow launch', () => {
    expect(newBusinessFlowId()).not.toBe(newBusinessFlowId())
  })
})
