import type { CardFlowContext } from '../types/chat'
import { newBusinessFlowId } from './cardTracking'
import type { TurnOutcome } from './track'

export interface BuyClickInput {
  currentlyOpen: boolean
  tracking?: { sessionId: string; turnId: string; searchId: string }
  cardId: string
  exposureId: string
  existingFlowId?: string
}

export interface BuyClickResult {
  opens: boolean
  shouldTrackStarted: boolean
  flow?: CardFlowContext
}

/** Opening the amount picker is the BUS-012 denominator. Collapsing it is not. */
export function beginBuyFlowOnClick(input: BuyClickInput): BuyClickResult {
  const opens = !input.currentlyOpen
  if (!opens) {
    return {
      opens: false,
      shouldTrackStarted: false,
      flow: input.existingFlowId && input.tracking
        ? {
            turnId: input.tracking.turnId,
            searchId: input.tracking.searchId,
            cardId: input.cardId,
            exposureId: input.exposureId,
            flowId: input.existingFlowId,
            businessType: 'WEALTH_PURCHASE',
          }
        : undefined,
    }
  }
  if (!input.tracking) {
    return { opens: true, shouldTrackStarted: false }
  }
  if (input.existingFlowId) {
    return {
      opens: true,
      shouldTrackStarted: false,
      flow: {
        turnId: input.tracking.turnId,
        searchId: input.tracking.searchId,
        cardId: input.cardId,
        exposureId: input.exposureId,
        flowId: input.existingFlowId,
        businessType: 'WEALTH_PURCHASE',
      },
    }
  }
  return {
    opens: true,
    shouldTrackStarted: true,
    flow: {
      turnId: input.tracking.turnId,
      searchId: input.tracking.searchId,
      cardId: input.cardId,
      exposureId: input.exposureId,
      flowId: newBusinessFlowId(),
      businessType: 'WEALTH_PURCHASE',
    },
  }
}

type TerminalEvent = {
  type?: string
  outcome?: string
  /** gateway 对未通过校验的值下发 `null`（字段存在但为空），因此这里必须显式接受 null。 */
  businessResultCode?: string | null
}

/**
 * 发起/成交事件归属的轮次：**推荐轮**（产品卡曝光的那一轮），而不是用户回复"确认"的那一轮。
 *
 * 平台的产品购买漏斗以 `(sessionId, turnId)` 识别一次推荐，并把「点击购买 / 购买成功」回挂到
 * 已曝光的推荐轮上；若成交事件带上确认轮的 turnId，就会被当成没有前置曝光的孤儿事件而丢弃，
 * 漏斗恒为「曝光 N → 购买成功 0」。
 */
export function flowTurnId(flow: Pick<CardFlowContext, 'turnId'> | null | undefined, terminalTurnId: string): string {
  return flow?.turnId || terminalTurnId
}

export function failedBeforeBusinessStart(event: TerminalEvent | null | undefined): boolean {
  if (!event) return true
  if (event.type === 'INTERRUPTED' || event.type === 'DISAMBIGUATION') return false
  const outcome = event.outcome
    ?? (event.type === 'ERROR' ? 'error' : event.type === 'COMPLETE' ? 'completed' : 'cancelled')
  return event.type === 'ERROR' || outcome === 'error' || outcome === 'fallback' || outcome === 'cancelled'
}

export function turnOutcomeForTerminal(event: TerminalEvent | null | undefined): TurnOutcome {
  if (!event) return 'cancelled'
  if (event.outcome) return event.outcome as TurnOutcome
  if (event.type === 'ERROR') return 'error'
  if (event.type === 'COMPLETE' || event.type === 'INTERRUPTED' || event.type === 'DISAMBIGUATION') {
    return 'completed'
  }
  return 'cancelled'
}
