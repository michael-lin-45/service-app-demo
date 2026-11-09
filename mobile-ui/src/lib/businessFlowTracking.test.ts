import { describe, expect, it } from 'vitest'

import {
  beginBuyFlowOnClick,
  failedBeforeBusinessStart,
  turnOutcomeForTerminal,
} from './businessFlowTracking'

describe('wealth purchase flow tracking', () => {
  it('records started when opening the buy picker and not when collapsing', () => {
    const open = beginBuyFlowOnClick({
      currentlyOpen: false,
      tracking: { sessionId: 's1', turnId: 't1', searchId: 'search-1' },
      cardId: 'card-1',
      exposureId: 'exp-1',
    })
    const collapse = beginBuyFlowOnClick({
      currentlyOpen: true,
      tracking: { sessionId: 's1', turnId: 't1', searchId: 'search-1' },
      cardId: 'card-1',
      exposureId: 'exp-1',
      existingFlowId: open.flow?.flowId,
    })

    expect(open.opens).toBe(true)
    expect(open.shouldTrackStarted).toBe(true)
    expect(open.flow?.businessType).toBe('WEALTH_PURCHASE')
    expect(open.flow?.flowId).toMatch(/^flow-/)
    expect(collapse.opens).toBe(false)
    expect(collapse.shouldTrackStarted).toBe(false)
    expect(collapse.flow?.flowId).toBe(open.flow?.flowId)

    const reopen = beginBuyFlowOnClick({
      currentlyOpen: false,
      tracking: { sessionId: 's1', turnId: 't1', searchId: 'search-1' },
      cardId: 'card-1',
      exposureId: 'exp-1',
      existingFlowId: open.flow?.flowId,
    })
    expect(reopen.opens).toBe(true)
    expect(reopen.shouldTrackStarted).toBe(false)
    expect(reopen.flow?.flowId).toBe(open.flow?.flowId)
  })

  it('keeps the flow across interrupt and does not treat it as cancel', () => {
    expect(failedBeforeBusinessStart({ type: 'INTERRUPTED' })).toBe(false)
    expect(failedBeforeBusinessStart({ type: 'DISAMBIGUATION' })).toBe(false)
    expect(failedBeforeBusinessStart({ type: 'ERROR' })).toBe(true)
    expect(failedBeforeBusinessStart({ type: 'COMPLETE' })).toBe(false)
    expect(turnOutcomeForTerminal({ type: 'INTERRUPTED' })).toBe('completed')
    expect(turnOutcomeForTerminal({ type: 'COMPLETE', businessResultCode: 'ACCEPTED' })).toBe('completed')
  })
})
