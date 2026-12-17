/**
 * P05 组合测试的采集端（生产入口，不复制接线逻辑）。
 *
 * 用真实入口 `bindP05Event` + `createP05TimelineRecorder` 产出 UI 原生记录（camelCase），
 * 由 Python 端 `ui_snapshot_to_events()` 转换后交给 `evaluate_run()`。
 * Node 环境没有 DOM，故只注入时钟与绘制证据两处缝；身份/去重/序号判定全走生产代码。
 *
 * 用法：vite-node scripts/p05-ui-capture.ts <out.json>
 */

import { writeFileSync } from 'node:fs'
import {
  bindP05Event,
  createP05IdentityTracker,
  createP05TimelineRecorder,
  type P05BindBridge,
  type P05BindEvent,
  type P05UiRecord,
} from '../src/lib/p05Timeline'

interface Harness extends P05BindBridge {
  setClock: (ms: number) => void
  snapshot: () => P05UiRecord[]
}

function harness(): Harness {
  let wall = 0
  let mono = 0
  const recorder = createP05TimelineRecorder({
    clock: () => wall,
    monotonic: () => (mono += 1),
    scheduleAfterPaint: (callback) => callback(true),
    domNodePresent: () => true,
  })
  return {
    recorder,
    tracker: createP05IdentityTracker(),
    arrivals: new Set<string>(),
    renders: new Set<string>(),
    lastSeq: new Map<string, number>(),
    setClock(ms: number) {
      wall = ms
    },
    snapshot() {
      return recorder.snapshot()
    },
  }
}

function sse(type: string, fields: Partial<P05BindEvent> = {}): P05BindEvent {
  return { type, session_id: 's1', ...fields }
}

/** 缺口 3 正控：a1 到达 400；a2 写出 700、到达 800、渲染 900，Root 选 a2。 */
function fallbackAttempt(): Harness {
  const component = harness()
  const shared = { turn_id: 't1', request_id: 'r1', trace_id: 'tr1' }
  component.setClock(400)
  bindP05Event(component, sse('CHUNK', {
    ...shared, attempt_id: 'a1', event_seq: 1, content: '查询中',
  }), 's1', 'm1')
  component.setClock(800)
  bindP05Event(component, sse('CHUNK', {
    ...shared, attempt_id: 'a2', event_seq: 2, content: '重试中',
  }), 's1', 'm1')
  component.setClock(900)
  bindP05Event(component, sse('COMPLETE', {
    ...shared, attempt_id: 'a2', event_seq: 3, content: '余额查询已完成',
  }), 's1', 'm1')
  return component
}

/** 缺口 2 负控：同身份 9→8→2，去重前必须留原始序号异常。 */
function seqRegress(): Harness {
  const component = harness()
  const shared = { turn_id: 't1', request_id: 'r1', trace_id: 'tr1', attempt_id: 'a1' }
  component.setClock(400)
  bindP05Event(component, sse('CHUNK', { ...shared, event_seq: 9, content: '余额' }), 's1', 'm1')
  component.setClock(800)
  bindP05Event(component, sse('CHUNK', { ...shared, event_seq: 8, content: '余额查询' }), 's1', 'm1')
  component.setClock(900)
  bindP05Event(component, sse('COMPLETE', { ...shared, event_seq: 2, content: '余额查询已完成' }), 's1', 'm1')
  return component
}

/** 缺口 1 负控：首事件缺键 → 第二条补齐 → 第三条改写，必须标冲突且不被覆盖。 */
function lateIdentityRewrite(): Harness {
  const component = harness()
  component.setClock(400)
  bindP05Event(component, sse('CHUNK', { event_seq: 1, content: '余额' }), 's1', 'm1')
  component.setClock(500)
  bindP05Event(component, sse('CHUNK', {
    turn_id: 't1', request_id: 'r1', trace_id: 'tr1', attempt_id: 'a1', event_seq: 2, content: '余额查询',
  }), 's1', 'm1')
  component.setClock(600)
  bindP05Event(component, sse('COMPLETE', {
    turn_id: 't2', request_id: 'r2', trace_id: 'tr2', attempt_id: 'a1', event_seq: 3, content: '办理完成',
  }), 's1', 'm1')
  return component
}

/** 缺 attempt：服务端未下发 attempt 时不得默认归属。 */
function missingAttempt(): Harness {
  const component = harness()
  const shared = { turn_id: 't1', request_id: 'r1', trace_id: 'tr1' }
  component.setClock(400)
  bindP05Event(component, sse('CHUNK', { ...shared, event_seq: 1, content: '余额查询' }), 's1', 'm1')
  component.setClock(500)
  bindP05Event(component, sse('COMPLETE', { ...shared, event_seq: 2, content: '余额查询已完成' }), 's1', 'm1')
  return component
}

const scenarios: Record<string, () => Harness> = {
  'fallback-attempt': fallbackAttempt,
  'seq-regress': seqRegress,
  'late-identity-rewrite': lateIdentityRewrite,
  'missing-attempt': missingAttempt,
}

const out = process.argv[2]
if (!out) {
  console.error('usage: vite-node scripts/p05-ui-capture.ts <out.json>')
  process.exit(2)
}

const payload: Record<string, P05UiRecord[]> = {}
for (const [name, build] of Object.entries(scenarios)) {
  payload[name] = build().snapshot()
}
writeFileSync(out, JSON.stringify({ source: 'bindP05Event', scenarios: payload }, null, 2), 'utf-8')
console.log(`p05 capture written: ${out}`)
