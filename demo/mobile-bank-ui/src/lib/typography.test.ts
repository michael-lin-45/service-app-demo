import fs from 'node:fs'
import path from 'node:path'
import { describe, expect, it } from 'vitest'

/**
 * 手机 UI 的字号下限守卫。
 *
 * 背景：主人要求「UI 里的文字……至少 10 号字体大小」，最终口径落实为
 * **整体 +4px、最小 13px**（10 号 = 10pt ≈ 13.3px）。这套数值是靠一次性脚本
 * `tmp/bump-fonts.cjs` 批量刷出来的，很容易在后续手写新组件时被打回 9.5px，
 * 所以在这里钉一条自动化断言。
 *
 * 例外（不参与校验）：
 *   - `DebugPanel.tsx` —— 右上角调试面板，420px 宽且不随手机缩放，主人明确「只改手机里的 UI」
 *   - `App.tsx`        —— 其中仅有文字是「调试控制台 / 隐藏调试」悬浮按钮，同样在手机外
 *   - `index.css` 的 `.debug-md` —— 调试面板的 markdown 样式
 *   - 测试文件自身（可能为了断言而引用这些字面量）
 *
 * 外壳缩放的影响：手机内容会被 `transform: scale()` 等比缩放，1440×900 下约 1.066、
 * 1366×768 下约 0.91。所以 13px 的设计值在最典型的笔记本上实际显示约 11.8px —— 这也是
 * 为什么只把下限设成 10px 不够用的原因。
 */

const ROOT = process.cwd()
const SRC = path.join(ROOT, 'src')
const MIN_PX = 13

/** 手机外壳之外的调试界面，不受本约束 */
const EXCLUDED_FILES = new Set(['DebugPanel.tsx', 'App.tsx'])

function walk(dir: string, out: string[] = []): string[] {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name)
    if (entry.isDirectory()) walk(full, out)
    else if (/\.(tsx|ts)$/.test(entry.name)) out.push(full)
  }
  return out
}

/** 手机 UI 的源文件：排除调试界面与测试文件自身 */
function mobileSources(): string[] {
  return walk(SRC).filter((f) => {
    const base = path.basename(f)
    if (EXCLUDED_FILES.has(base)) return false
    if (/\.test\.tsx?$/.test(base)) return false
    return true
  })
}

const rel = (f: string) => path.relative(ROOT, f).replace(/\\/g, '/')

describe('手机 UI 字号下限', () => {
  it(`所有 text-[Npx] 都不低于 ${MIN_PX}px（调试界面除外）`, () => {
    const offenders: string[] = []

    for (const file of mobileSources()) {
      const text = fs.readFileSync(file, 'utf8')
      for (const m of text.matchAll(/text-\[([0-9]+(?:\.[0-9]+)?)px\]/g)) {
        if (parseFloat(m[1]) < MIN_PX) offenders.push(`${rel(file)} → text-[${m[1]}px]`)
      }
    }

    expect(offenders, `发现低于 ${MIN_PX}px 的字号：\n${offenders.join('\n')}`).toEqual([])
  })

  it(`index.css 里手机侧的 font-size 不低于 ${MIN_PX}px（.debug-md 除外）`, () => {
    const css = fs.readFileSync(path.join(SRC, 'index.css'), 'utf8')
    const offenders: string[] = []

    for (const block of css.split('}')) {
      const selector = block.split('{')[0]?.trim() ?? ''
      if (!selector || selector.startsWith('@') || selector.startsWith('/*')) continue
      if (selector.includes('debug-md')) continue
      for (const m of block.matchAll(/font-size:\s*([0-9]+(?:\.[0-9]+)?)px/g)) {
        if (parseFloat(m[1]) < MIN_PX) offenders.push(`${selector} → font-size: ${m[1]}px`)
      }
    }

    expect(offenders, `发现低于 ${MIN_PX}px 的 font-size：\n${offenders.join('\n')}`).toEqual([])
  })

  it('手机 UI 里不再使用偏小的语义字号类（text-xs=12px / text-sm=14px）', () => {
    const offenders: string[] = []

    for (const file of mobileSources()) {
      const text = fs.readFileSync(file, 'utf8')
      for (const cls of ['text-xs', 'text-sm']) {
        if (new RegExp(`(?<![\\w-])${cls}(?![\\w-])`).test(text)) {
          offenders.push(`${rel(file)} → ${cls}`)
        }
      }
    }

    expect(offenders, `应改用 text-base / text-lg：\n${offenders.join('\n')}`).toEqual([])
  })
})
