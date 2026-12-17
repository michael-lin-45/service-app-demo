import { useEffect, useRef, useState } from 'react'
import { TYPING_SPEED_MS } from '../config'

/**
 * 打字机 hook
 *  - 监听 fullText 变化，按 TYPING_SPEED_MS 速度逐字显示
 *  - skip() 一次性补完
 *  - reset() 重置
 *
 * 优化：当 fullText 变化时，新字符会"接着"显示（不会从头开始）
 */
export function useTyping(fullText: string, speed = TYPING_SPEED_MS) {
  const [displayed, setDisplayed] = useState('')
  const queueRef = useRef<string[]>([]) // 待输出字符队列
  const timerRef = useRef<number | null>(null)
  const targetLengthRef = useRef(0)
  const speedRef = useRef(speed)
  speedRef.current = speed

  // fullText 变化时，把新增字符加入队列
  useEffect(() => {
    const target = fullText
    const current = queueRef.current.join('') + displayed
    if (target.length > current.length) {
      const newChars = target.slice(current.length).split('')
      queueRef.current.push(...newChars)
      targetLengthRef.current = target.length
      if (timerRef.current == null) {
        startTyping()
      }
    } else if (target.length < current.length) {
      // 外部把内容改短了（如 reset）
      setDisplayed(target)
      queueRef.current = []
      targetLengthRef.current = target.length
    }
  }, [fullText])

  const startTyping = () => {
    timerRef.current = window.setInterval(() => {
      if (queueRef.current.length === 0) {
        if (timerRef.current != null) {
          clearInterval(timerRef.current)
          timerRef.current = null
        }
        return
      }
      const next = queueRef.current.shift()!
      setDisplayed((d) => d + next)
    }, speedRef.current)
  }

  const skip = () => {
    if (timerRef.current != null) {
      clearInterval(timerRef.current)
      timerRef.current = null
    }
    if (queueRef.current.length > 0) {
      setDisplayed((d) => d + queueRef.current.join(''))
      queueRef.current = []
    }
  }

  const reset = (text = '') => {
    if (timerRef.current != null) {
      clearInterval(timerRef.current)
      timerRef.current = null
    }
    queueRef.current = []
    setDisplayed(text)
    targetLengthRef.current = text.length
  }

  // 组件卸载时清理
  useEffect(() => {
    return () => {
      if (timerRef.current != null) {
        clearInterval(timerRef.current)
        // ★ 关键：必须置 null，否则 React 18 StrictMode 下
        //   mount → cleanup → mount 第二次 mount 时
        //   effect 看到 timerRef.current != null（指向已 cleared 的 id），
        //   不会再 startTyping，打字机永远不工作
        timerRef.current = null
      }
    }
  }, [])

  const isTyping = queueRef.current.length > 0 || (displayed.length < targetLengthRef.current)

  return { displayed, isTyping, skip, reset }
}
