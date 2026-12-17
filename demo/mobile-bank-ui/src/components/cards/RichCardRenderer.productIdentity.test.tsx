import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import type { CardSendHandler, RichCard } from '../../types/chat'
import { callBankChat } from '../../lib/api'
import { postBoundInteraction } from '../../lib/boundInteraction'
import { RichCardRenderer } from './RichCardRenderer'

const captured = vi.hoisted(() => ({ send: undefined as CardSendHandler | undefined }))
vi.mock('./ProductCardList', () => ({ ProductCardList: (props: { onSend?: CardSendHandler }) => {
  captured.send = props.onSend
  return null
} }))
vi.mock('../../lib/boundInteraction', () => ({ postBoundInteraction: vi.fn() }))
vi.mock('../../lib/track', () => ({ getOrCreateUserId: () => 'fixture-sku-user' }))

const card: RichCard = { kind: 'products', interaction: 'fixture-bound-card',
  products: [{ name: '稳利宝稳健版', code: 'WLB-WJ' }] }

describe('bound product card identity reaches the chat request', () => {
  let body: Record<string, unknown>
  beforeEach(() => {
    vi.clearAllMocks()
    captured.send = undefined
    vi.stubGlobal('fetch', vi.fn((_url: unknown, init: RequestInit) => {
      body = JSON.parse(String(init.body))
      return Promise.resolve(new Response('data: [DONE]\n\n', { status: 200 }))
    }))
  })
  afterEach(() => vi.unstubAllGlobals())

  async function sendThroughCard(text: string, code?: string, codes?: string[]) {
    let pending: Promise<void> | undefined
    const onSend: CardSendHandler = (message, flow, productCode, productCodes) => {
      pending = callBankChat(message, 'fixture-sku-session', {
        onEvent: vi.fn(), onDone: vi.fn(), onError: (error) => { throw error },
      }, undefined, 'fixture-sku-turn', { locale: 'zh-CN', code: productCode ?? flow?.productCode, productCodes })
    }
    renderToStaticMarkup(<RichCardRenderer cards={[card]} onSend={onSend} />)
    expect(captured.send).toBeTypeOf('function')
    captured.send!(text, undefined, code, codes)
    await pending
  }

  it('keeps the clicked single product code through the bound wrapper and actual serializer', async () => {
    await sendThroughCard('解读一下稳利宝稳健版', 'WLB-WJ')
    expect(body.code).toBe('WLB-WJ')
    expect(body.message).toBe('解读一下稳利宝稳健版')
    expect(body).not.toHaveProperty('productCodes')
    expect(postBoundInteraction).toHaveBeenCalledTimes(1)
    expect(postBoundInteraction).toHaveBeenCalledWith(card.interaction, 'clicked')
  })

  it('keeps comparison codes in their original order without inventing a single code', async () => {
    await sendThroughCard('对比这两款', undefined, ['WLB-WJ', 'HTF-WJ'])
    expect(body.productCodes).toEqual(['WLB-WJ', 'HTF-WJ'])
    expect(body).not.toHaveProperty('code')
    expect(postBoundInteraction).toHaveBeenCalledTimes(1)
    expect(postBoundInteraction).toHaveBeenCalledWith(card.interaction, 'clicked')
  })

  it('preserves existing text and flow arguments by identity', () => {
    const onSend = vi.fn()
    const flow = { searchId: 's', cardId: 'c', exposureId: 'e', flowId: 'f', businessType: 'WEALTH_PURCHASE' as const }
    renderToStaticMarkup(<RichCardRenderer cards={[card]} onSend={onSend} />)
    captured.send!('原购买消息', flow)
    expect(onSend.mock.calls[0][0]).toBe('原购买消息')
    expect(onSend.mock.calls[0][1]).toBe(flow)
    expect(postBoundInteraction).toHaveBeenCalledTimes(1)
    expect(postBoundInteraction).toHaveBeenCalledWith(card.interaction, 'clicked')
  })
})
