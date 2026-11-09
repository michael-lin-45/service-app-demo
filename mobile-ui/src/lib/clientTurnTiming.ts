import { trackClientTiming, type ClientTurnResult } from './track'

export interface ClientTurnTiming {
  finish: (result: ClientTurnResult) => void
}

interface TimingOptions {
  clock?: () => number
  scheduleAfterPaint?: (callback: () => void) => void
  sink?: (sessionId: string, durationMs: number, result: ClientTurnResult) => void
}

function defaultAfterPaint(callback: () => void): void {
  const run = () => {
    if (typeof document !== 'undefined' && document.hidden) {
      setTimeout(callback, 0)
      return
    }
    callback()
  }
  // requestAnimationFrame is suspended in a background tab. Fall back before
  // registering it so the terminal sample is not delayed until the tab is
  // foregrounded again.
  if (typeof document !== 'undefined' && document.hidden) {
    setTimeout(callback, 0)
    return
  }
  if (typeof requestAnimationFrame === 'function') {
    requestAnimationFrame(() => requestAnimationFrame(run))
    return
  }
  setTimeout(run, 0)
}

/**
 * Starts immediately before fetch and records once after the terminal UI paint.
 * A background tab uses the terminal timestamp as its endpoint because its
 * requestAnimationFrame queue can be suspended; visible tabs still capture
 * the post-paint timestamp.
 */
export function startClientTurnTiming(
  sessionId: string,
  options: TimingOptions = {},
): ClientTurnTiming {
  const clock = options.clock || (() => performance.now())
  const scheduleAfterPaint = options.scheduleAfterPaint || defaultAfterPaint
  const sink = options.sink || trackClientTiming
  const startedAt = clock()
  let finished = false

  return {
    finish(result) {
      if (finished) return
      finished = true
      const finishedAt = clock()
      scheduleAfterPaint(() => {
        const endAt = typeof document !== 'undefined' && document.hidden
          ? finishedAt
          : clock()
        sink(sessionId, Math.max(0, endAt - startedAt), result)
      })
    },
  }
}
