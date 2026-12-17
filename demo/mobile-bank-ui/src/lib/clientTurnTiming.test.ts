import { describe, expect, it, vi } from 'vitest'

import { startClientTurnTiming } from './clientTurnTiming'

describe('client turn timing', () => {
  it('reports the accepted turn binding once after terminal rendering', () => {
    const clock = vi.fn().mockReturnValueOnce(100).mockReturnValueOnce(270).mockReturnValueOnce(305)
    const scheduled: Array<() => void> = []
    const boundSink = vi.fn()
    const timing = startClientTurnTiming('session-1', {
      clock,
      scheduleAfterPaint: callback => scheduled.push(callback),
      sink: vi.fn(),
      boundSink,
    })

    timing.acceptBinding('OBS_CLIENT_TIMING_V1.test-first')
    timing.finish('completed')
    timing.acceptBinding('OBS_CLIENT_TIMING_V1.test-second')
    timing.finish('completed')
    expect(boundSink).not.toHaveBeenCalled()

    scheduled[0]()

    expect(boundSink).toHaveBeenCalledOnce()
    expect(boundSink).toHaveBeenCalledWith('OBS_CLIENT_TIMING_V1.test-first', 205)
  })

  it('records the first terminal result once after the render scheduler', () => {
    const readings = [100, 275]
    const clock = vi.fn(() => readings.shift() ?? 275)
    const scheduled: Array<() => void> = []
    const sink = vi.fn()
    const timing = startClientTurnTiming('session-1', {
      clock,
      scheduleAfterPaint: callback => scheduled.push(callback),
      sink,
    })

    timing.finish('completed')
    timing.finish('error')
    expect(sink).not.toHaveBeenCalled()

    scheduled[0]()

    expect(sink).toHaveBeenCalledOnce()
    expect(sink).toHaveBeenCalledWith('session-1', 175, 'completed')
  })

  it('anchors duration at the terminal event instead of scheduler completion', () => {
    const readings = [100, 275, 10_000]
    const clock = vi.fn(() => readings.shift() ?? 10_000)
    const scheduled: Array<() => void> = []
    const sink = vi.fn()
    vi.stubGlobal('document', { hidden: true })
    const timing = startClientTurnTiming('session-2', {
      clock,
      scheduleAfterPaint: callback => {
        // Simulate a scheduler that advances the wall clock before the paint callback runs.
        clock()
        scheduled.push(callback)
      },
      sink,
    })

    timing.finish('completed')
    scheduled[0]()

    expect(sink).toHaveBeenCalledWith('session-2', 175, 'completed')
    vi.unstubAllGlobals()
  })
})
