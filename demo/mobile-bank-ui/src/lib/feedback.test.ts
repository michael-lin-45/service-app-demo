import { describe, expect, it } from 'vitest'

import { applyMessageFeedback } from './feedback'
import type { ChatMessage } from '../types/chat'

function msg(partial: Partial<ChatMessage> & Pick<ChatMessage, 'id' | 'role' | 'status'>): ChatMessage {
  return {
    content: '',
    ts: 1,
    ...partial,
  }
}

describe('applyMessageFeedback', () => {
  it('marks only the targeted complete AI message', () => {
    const first = msg({ id: 'ai-1', role: 'ai', status: 'complete', content: 'one' })
    const second = msg({ id: 'ai-2', role: 'ai', status: 'complete', content: 'two' })
    const user = msg({ id: 'u-1', role: 'user', status: 'complete', content: 'hi' })

    const next = applyMessageFeedback([user, first, second], 'ai-2', 'up')

    expect(next.find((m) => m.id === 'ai-1')?.feedback).toBeUndefined()
    expect(next.find((m) => m.id === 'ai-2')?.feedback).toBe('up')
    expect(next.find((m) => m.id === 'u-1')?.feedback).toBeUndefined()
  })

  it('does not paint every complete AI bubble when messageId is missing', () => {
    const first = msg({ id: 'ai-1', role: 'ai', status: 'complete' })
    const second = msg({ id: 'ai-2', role: 'ai', status: 'complete' })

    const next = applyMessageFeedback([first, second], '', 'down')

    expect(next[0].feedback).toBeUndefined()
    expect(next[1].feedback).toBeUndefined()
  })
})
