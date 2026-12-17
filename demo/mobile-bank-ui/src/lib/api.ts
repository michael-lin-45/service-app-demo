import { API_BASE, DONE_PATTERN } from '../config'
import type { BankEvent } from '../types/chat'
import { getOrCreateUserId, type SuggestionSelection } from './track'

const devLog = (...args: unknown[]) => {
  if (import.meta.env.DEV) console.log(...args)
}

/** Display-only identity from the selected backend, never an authorization input. */
export async function fetchRuntimeSystemKey(signal?: AbortSignal): Promise<string | null> {
  const endpoint = API_BASE.replace(/\/chat(?:\?.*)?$/, '/runtime-info')
  if (endpoint === API_BASE) return null
  try {
    const response = await fetch(endpoint, {
      signal, cache: 'no-store', headers: { Accept: 'application/json' },
    })
    if (!response.ok) return null
    const payload = await response.json()
    const key: unknown = payload?.system_key
    return typeof key === 'string' && key.toUpperCase() !== 'UNKNOWN'
      && /^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$/.test(key) ? key : null
  } catch {
    return null
  }
}

export interface SSECallbacks {
  onEvent: (event: BankEvent) => void
  onClientTimingBinding?: (binding: string) => void
  onDone: () => void
  onError: (err: Error) => void
  onOpen?: () => void
}

/**
 * POST + SSE 调用后端
 * 使用 fetch + ReadableStream 解析 text/event-stream
 *
 * 兼容多种后端格式：
 *  - 标准 SSE: data: {json}\n\n
 *  - 紧凑 SSE: data: {json}\n\n（事件间用空行）
 *  - 后端自定义: {json}\n{json}\n[\n    DONE\n]\n（每行一个事件）
 *  - [DONE] 标记: data: [DONE]\n\n 或 单独一行 [DONE]
 */
export interface ChatRequestExtras {
  locale?: string
  code?: string
  /** 结构化产品身份（最多两款）；后端按代码确定性解析，代码不参与翻译。 */
  productCodes?: string[]
  suggestion?: SuggestionSelection
}

export async function callBankChat(
  message: string,
  sessionId: string,
  callbacks: SSECallbacks,
  signal?: AbortSignal,
  turnId?: string,
  extras?: ChatRequestExtras,
): Promise<void> {
  const url = `${API_BASE}?sessionId=${encodeURIComponent(sessionId)}`
  let terminated = false
  const guardedCallbacks: SSECallbacks = {
    onOpen: () => callbacks.onOpen?.(),
    onEvent: (event) => {
      if (terminated) return
      // Keep the credential out of BankEvent consumers, including replay storage.
      const { client_timing_binding: binding, ...publicEvent } =
        event as BankEvent & { client_timing_binding?: unknown }
      if (publicEvent.type === 'COMPLETE' && typeof binding === 'string') {
        callbacks.onClientTimingBinding?.(binding)
      }
      callbacks.onEvent(publicEvent)
    },
    onDone: () => {
      if (terminated) return
      terminated = true
      callbacks.onDone()
    },
    onError: (error) => {
      if (terminated) return
      terminated = true
      callbacks.onError(error)
    },
  }

  let response: Response
  try {
    response = await fetch(url, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'text/event-stream',
      },
      body: JSON.stringify({
        message,
        userId: getOrCreateUserId(),
        ...(turnId ? { turnId } : {}),
        ...(extras?.locale ? { locale: extras.locale } : {}),
        ...(extras?.code ? { code: extras.code } : {}),
        ...(extras?.productCodes?.length ? { productCodes: extras.productCodes } : {}),
        ...(extras?.suggestion ?? {}),
      }),
      signal,
    })
  } catch (e) {
    guardedCallbacks.onError(e instanceof Error ? e : new Error(String(e)))
    return
  }

  if (!response.ok || !response.body) {
    guardedCallbacks.onError(new Error(`HTTP ${response.status}`))
    return
  }

  guardedCallbacks.onOpen?.()

  const reader = response.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''

  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) break

      buffer += decoder.decode(value, { stream: true })

      // === 解析策略 ===
      // 优先按 \n\n 切（标准 SSE 事件分隔），没空行时按 \n 切（兼容后端自定义格式）
      const useDoubleNewline = buffer.includes('\n\n')
      const separator = useDoubleNewline ? '\n\n' : '\n'
      const events = buffer.split(separator)
      // 保留最后一个可能不完整的行
      const completeEvents = events.slice(0, -1)
      buffer = events[events.length - 1] ?? ''

      for (const rawEvent of completeEvents) {
        if (rawEvent.trim()) {
          parseAndDispatch(rawEvent, guardedCallbacks)
        }
      }
    }

    // 流关闭时，把残留部分也尝试解析
    if (buffer.trim()) {
      parseAndDispatch(buffer, guardedCallbacks)
    }

    // 兜底：后端未显式发送 [DONE] 时，流关闭即视为结束
    guardedCallbacks.onDone()
  } catch (e) {
    if (e instanceof DOMException && e.name === 'AbortError') {
      return
    }
    guardedCallbacks.onError(e instanceof Error ? e : new Error(String(e)))
  }
}

function parseAndDispatch(rawEvent: string, callbacks: SSECallbacks): void {
  // 拆出所有 data: 行
  const lines = rawEvent.split('\n')
  const dataLines: string[] = []
  for (const line of lines) {
    if (line.startsWith('data:')) {
      // SSE 标准 data: 后面紧跟一个空格，再跟内容
      const value = line.startsWith('data: ') ? line.slice(6) : line.slice(5)
      dataLines.push(value)
    } else if (line.trim() && !line.startsWith(':') && !line.startsWith('event:') && !line.startsWith('id:')) {
      // 非 data: 开头的行：兼容后端直接发裸 JSON（没 data: 前缀）
      dataLines.push(line.trim())
    }
  }
  if (dataLines.length === 0) return

  const payload = dataLines.join('').trim()
  if (!payload) return

  // 调试：打印每次解析
  devLog(`[SSE parse] payloadChars=${payload.length}`)

  // 1. 检查是否是 [DONE] 标记
  if (DONE_PATTERN.test(payload) || payload === '[DONE]' || payload === '[\n    DONE\n]') {
    devLog('[SSE] → onDone (DONE marker)')
    callbacks.onDone()
    return
  }

  // 2. 尝试 JSON.parse
  try {
    const event = JSON.parse(payload) as BankEvent
    devLog(`[SSE] → onEvent type=${event.type} intent=${event.intent}`)
    callbacks.onEvent(event)
    return
  } catch {
    // 不是 JSON
  }

  // 3. 实在解析不了，warning 一声但忽略
  console.warn('[SSE] 无法解析的 event，已忽略；payloadChars=', rawEvent.length)
}
