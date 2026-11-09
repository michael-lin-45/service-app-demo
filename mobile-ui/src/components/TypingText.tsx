import { useEffect, useState } from 'react'
import { useTyping } from '../hooks/useTyping'
import { renderMarkdown } from '../lib/markdown'

interface TypingTextProps {
  /** 完整文本（可能是 Markdown） */
  text: string
  /** 是否还在打字中 */
  isStreaming: boolean
  /** 流式时纯文本显示；流结束切换到完整 Markdown 渲染 */
  speed?: number
  onSkip?: () => void
}

/**
 * 流式文本显示：
 *  - 流式阶段：纯文本（保留换行）+ 打字机光标
 *  - 流结束：完整 Markdown 渲染（带淡入）
 */
export function TypingText({ text, isStreaming, speed, onSkip }: TypingTextProps) {
  const { displayed, isTyping, skip } = useTyping(text, speed)
  const [showMarkdown, setShowMarkdown] = useState(false)
  const [fadeIn, setFadeIn] = useState(false)

  // 流结束 → 切换到 Markdown 渲染
  useEffect(() => {
    if (!isStreaming && text) {
      // 给一个 tick 缓冲再切换
      const t1 = setTimeout(() => setShowMarkdown(true), 150)
      const t2 = setTimeout(() => setFadeIn(true), 160)
      return () => {
        clearTimeout(t1)
        clearTimeout(t2)
      }
    } else {
      setShowMarkdown(false)
      setFadeIn(false)
    }
  }, [isStreaming, text])

  const handleClick = () => {
    if (isTyping) {
      skip()
      onSkip?.()
    }
  }

  // 流式阶段：纯文本
  if (!showMarkdown) {
    return (
      <div
        onClick={handleClick}
        className={`whitespace-pre-wrap break-words text-lg leading-relaxed ${
          isTyping ? 'cursor-pointer typing-caret' : ''
        }`}
      >
        {displayed || (isStreaming ? '' : text)}
      </div>
    )
  }

  // 流结束：完整 Markdown
  return (
    <div
      className={`md-content transition-opacity duration-300 ${
        fadeIn ? 'opacity-100' : 'opacity-0'
      }`}
      dangerouslySetInnerHTML={{ __html: renderMarkdown(text) }}
    />
  )
}
