import type { ChatMessage } from '../types/chat'

/**
 * 当前是否有「正等着用户回答」的追问。
 *
 * 判据只看**最后一条**消息：追问必须是这一轮刚抛出来的。
 *
 * 为什么不遍历全部消息（这曾是一个真实 bug）：
 * `useChat.answerQuestion` **有意不把** `status` 改回 `complete` —— 追问卡要留在
 * 历史里，继续显示「当时问的是什么、用户选了什么」（见 useChat.ts 里那段注释）。
 * 于是历史中会长期存在 `status === 'awaiting_user'` 的消息。
 *
 * 一旦用 `messages.find(...)` 去查，只要对话中出现过一次追问，它就会永远命中 ——
 * 直接后果是**输入框上方的快捷提示词永久消失**（它的显示条件含 `!awaitingMessage`）。
 *
 * 「卡片留在历史里」与「现在是否在等回答」是两件事，必须分开判断。
 */
export function pendingQuestion(messages: ChatMessage[]): ChatMessage | undefined {
  const last = messages[messages.length - 1]
  if (!last) return undefined
  // 用户刚答完、助手还没回时最后一条是用户消息 —— 那一刻也不算「在等回答」
  return last.role === 'ai' && last.status === 'awaiting_user' ? last : undefined
}
