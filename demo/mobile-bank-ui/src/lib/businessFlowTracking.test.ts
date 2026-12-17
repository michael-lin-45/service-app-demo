import { describe, expect, it } from 'vitest'

import {
  beginBuyFlowOnClick,
  failedBeforeBusinessStart,
  flowTurnId,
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
    expect(open.flow?.turnId).toBe('t1')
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

  it('attributes start and completion to the recommendation turn, not the confirming turn', () => {
    // 产品卡在 t-recommend 轮曝光；用户在后续 t-confirm 轮回复"确认"才成交。
    const flow = beginBuyFlowOnClick({
      currentlyOpen: false,
      tracking: { sessionId: 's1', turnId: 't-recommend', searchId: 'search-1' },
      cardId: 'card-1',
      exposureId: 'exp-1',
    }).flow

    expect(flowTurnId(flow, 't-confirm')).toBe('t-recommend')
    // 历史上没有记录推荐轮的 flow 对象：退回终态轮，至少不凭空丢弃事件。
    expect(flowTurnId({}, 't-confirm')).toBe('t-confirm')
    expect(flowTurnId(undefined, 't-confirm')).toBe('t-confirm')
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
