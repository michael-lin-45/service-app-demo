import type { ChatMessage } from '../types/chat'

export function applyMessageFeedback(
  messages: ChatMessage[],
  messageId: string,
  rating: 'up' | 'down',
): ChatMessage[] {
  if (!messageId) {
    return messages
  }
  return messages.map((message) => (
    message.id === messageId ? { ...message, feedback: rating } : message
  ))
}
