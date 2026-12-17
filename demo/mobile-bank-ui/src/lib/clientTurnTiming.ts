import { submitSessionInterruption, trackBoundClientTiming, trackClientTiming, type ClientTurnResult } from './track'

export interface ClientTurnTiming {
  acceptBinding: (binding: string) => void
  finish: (result: ClientTurnResult, userStopped?: boolean) => void
}

interface TimingOptions {
  clock?: () => number
  scheduleAfterPaint?: (callback: () => void) => void
  sink?: (sessionId: string, durationMs: number, result: ClientTurnResult) => void
  boundSink?: (binding: string, durationMs: number) => void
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
  const boundSink = options.boundSink || trackBoundClientTiming
  const startedAt = clock()
  let finished = false
  let timingBinding: string | undefined

  return {
    acceptBinding(binding) {
      if (!finished && !timingBinding && binding.length <= 2048 && binding.startsWith('OBS_CLIENT_TIMING_V1.')) {
        timingBinding = binding
      }
    },
    finish(result, userStopped) {
      if (finished) return
      finished = true
      if (result === 'cancelled' && userStopped) void submitSessionInterruption(sessionId)
      const binding = timingBinding
      timingBinding = undefined
      const finishedAt = clock()
      scheduleAfterPaint(() => {
        const endAt = typeof document !== 'undefined' && document.hidden
          ? finishedAt
          : clock()
        const duration = Math.max(0, endAt - startedAt)
        if (result === 'completed' && binding) boundSink(binding, duration)
        sink(sessionId, duration, result)
      })
    },
  }
}
