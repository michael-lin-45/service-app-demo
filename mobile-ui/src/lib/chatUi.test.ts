import { describe, expect, it } from 'vitest'
import { pendingQuestion } from './chatUi'
import type { ChatMessage } from '../types/chat'

let seq = 0
const msg = (over: Partial<ChatMessage>): ChatMessage => ({
  id: `m${++seq}`,
  role: 'ai',
  content: '',
  status: 'complete',
  ts: 0,
  ...over,
})

describe('pendingQuestion：当前是否正等着用户回答追问', () => {
  it('最后一条就是追问 → 命中', () => {
    const messages = [
      msg({ role: 'user', content: '我要买基金' }),
      msg({ role: 'ai', status: 'awaiting_user', question: '请问您要购买哪只基金？' }),
    ]
    expect(pendingQuestion(messages)?.question).toBe('请问您要购买哪只基金？')
  })

  it('历史里有追问、最后一条已是普通回答 → 不算等待（回归：提示词曾因此永久消失）', () => {
    // `answerQuestion` 有意不把 status 改回 complete，好让追问卡留在历史里。
    // 早先用 `messages.find(...)` 查**任意一条** → 这里会被误判成「仍在等待」，
    // 于是输入框上方的快捷提示词从第一次追问之后再也不出现。
    const messages = [
      msg({ role: 'user', content: '我要买基金' }),
      msg({ role: 'ai', status: 'awaiting_user', question: '请问您要购买哪只基金？' }),
      msg({ role: 'user', content: '华夏现金宝货币基金' }),
      msg({ role: 'ai', content: '已为您完成申购。', status: 'complete' }),
    ]
    expect(pendingQuestion(messages)).toBeUndefined()
  })

  it('用户刚答完、助手还没回（最后一条是用户消息）→ 不算等待', () => {
    const messages = [
      msg({ role: 'ai', status: 'awaiting_user', question: '请问您要购买多少金额？' }),
      msg({ role: 'user', content: '10000元' }),
    ]
    expect(pendingQuestion(messages)).toBeUndefined()
  })

  it('最后一条是流式中的回答 → 不算等待', () => {
    const messages = [
      msg({ role: 'ai', status: 'awaiting_user', question: '选哪个？' }),
      msg({ role: 'user', content: '第一个' }),
      msg({ role: 'ai', content: '正在处理', status: 'streaming' }),
    ]
    expect(pendingQuestion(messages)).toBeUndefined()
  })

  it('空对话 → 不算等待', () => {
    expect(pendingQuestion([])).toBeUndefined()
  })

  it('只有用户消息 → 不算等待', () => {
    expect(pendingQuestion([msg({ role: 'user', content: '你好' })])).toBeUndefined()
  })
})
