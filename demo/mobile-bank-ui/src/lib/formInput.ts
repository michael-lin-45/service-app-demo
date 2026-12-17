/**
 * 表单卡（form card）的输入处理 —— 两个纯函数，便于单测。
 *
 * 组件只负责「把输入框的值存起来」，所有「怎么过滤、怎么拼成一句话」的判断
 * 都放在这里：`vitest` 跑在 node 环境、没有 jsdom，组件渲染测不了，
 * 逻辑必须留在可测的地方。
 */

/**
 * 金额输入框的字符过滤。
 *
 * 只保留数字与**一个小数点**，小数最多两位（分）。
 * 在 `onChange` 里做，用户根本敲不进非法字符 —— 比提交时才校验报错友好得多。
 *
 * `1000.567` → `1000.56`；`1.2.3` → `1.23`；`abc12元` → `12`
 */
export function sanitizeAmount(raw: string): string {
  const cleaned = raw.replace(/[^\d.]/g, '')
  const [intPart, ...rest] = cleaned.split('.')
  if (!rest.length) return intPart
  return `${intPart}.${rest.join('').slice(0, 2)}`
}

/**
 * 把表单卡的输入渲染成「要发给后端的一句话」。
 *
 * `{key}` 替换成输入值；`[ ... ]` 是**可选段** —— 段内只要有一个占位为空，
 * 整段都会被丢掉。
 *
 * 为什么要可选段：转账备注是选填的。若模板直接写成
 * `转账{amount}元，备注：{purpose}`，用户不填备注就会发出
 * 「转账500元，备注：」—— 一个悬空的冒号，既难看，又可能让后端的参数
 * 提取器把空串当成一个真的用途。
 *
 * 例：`转账{amount}元[，备注：{purpose}]`
 *  - `{amount: '500', purpose: ''}`      → `转账500元`
 *  - `{amount: '500', purpose: '房租'}`  → `转账500元，备注：房租`
 */
export function renderTemplate(
  template: string,
  values: Record<string, string | undefined>,
): string {
  const get = (key: string) => (values[key] ?? '').trim()

  // 先处理可选段：段内所有占位都非空，才把这段留下
  const withOptional = template.replace(/\[([^[\]]*)\]/g, (whole: string, segment: string) => {
    const keys = [...segment.matchAll(/\{(\w+)\}/g)].map((m) => m[1])
    // 段内没有占位 → 它就是个普通方括号文案，连括号一起原样保留
    if (!keys.length) return whole
    // 有占位且都填了 → 去掉方括号，只留内容（括号只是「可选」的标记）
    return keys.every((k) => get(k)) ? segment : ''
  })

  return withOptional.replace(/\{(\w+)\}/g, (_, key: string) => get(key)).trim()
}
