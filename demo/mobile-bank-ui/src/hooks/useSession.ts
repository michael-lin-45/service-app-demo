import { useCallback, useEffect, useState } from 'react'
import { storage } from '../lib/storage'
import { STORAGE_KEYS } from '../config'

/** 每次进入 / 刷新页面生成新的会话 ID，避免一直复用 100888。 */
export function generateSessionId(): string {
  const rand =
    typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
      ? crypto.randomUUID().replace(/-/g, '').slice(0, 12)
      : Math.random().toString(36).slice(2, 10) + Date.now().toString(36).slice(-4)
  return `s${rand}`
}

export function useSession() {
  const [sessionId, setSessionIdState] = useState<string>(() => generateSessionId())

  useEffect(() => {
    storage.set(STORAGE_KEYS.SESSION_ID, sessionId)
  }, [sessionId])

  const setSessionId = useCallback((id: string) => {
    setSessionIdState(id.trim() || generateSessionId())
  }, [])

  const resetSession = useCallback(() => {
    setSessionIdState(generateSessionId())
  }, [])

  return { sessionId, setSessionId, resetSession }
}
