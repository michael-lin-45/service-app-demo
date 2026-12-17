/**
 * 卡片驱动流程验收截图 —— 走完「选基金 → 选金额 → 选扣款账户 → 成交」全链路。
 *
 * 跑法：
 *   NODE_PATH='D:\GitHub\mobile-ai-bank-demo\node_modules' node design/shot-flow.cjs
 */
const fs = require('fs')
const path = require('path')
const { chromium } = require('playwright')

const BASE = process.env.PREVIEW_URL || 'http://127.0.0.1:5175'
const OUT = path.join(__dirname, 'shots')

const wait = (ms) => new Promise((r) => setTimeout(r, ms))

async function phoneBox(page) {
  return page.evaluate(() => {
    // 优先认 data-phone：外壳会被父级按视口等比缩放，rect 不再恒为 390×844
    const el =
      document.querySelector('[data-phone]') ||
      [...document.querySelectorAll('div')].find((d) => {
        const r = d.getBoundingClientRect()
        return Math.round(r.width) === 390 && Math.round(r.height) === 844
      })
    if (!el) return null
    const r = el.getBoundingClientRect()
    return {
      x: Math.round(r.x),
      y: Math.round(r.y),
      width: Math.round(r.width),
      height: Math.round(r.height),
    }
  })
}

async function shot(page, name) {
  const box = await phoneBox(page)
  if (!box) throw new Error('找不到手机外壳（390×844）')
  await page.screenshot({ path: path.join(OUT, `${name}.png`), clip: box })
  console.log('  ✓', `${name}.png`)
}

/** 等回答流结束（「停止」按钮消失即代表不再 streaming） */
async function waitIdle(page, timeoutMs = 120000) {
  const deadline = Date.now() + timeoutMs
  // 先等它真的开始（否则可能在上一条刚结束时误判）
  await wait(800)
  while (Date.now() < deadline) {
    if ((await page.getByRole('button', { name: '停止' }).count()) === 0) {
      await wait(1000) // 卡片入场动画收敛
      return true
    }
    await wait(600)
  }
  console.warn('  ! 等待回答超时')
  return false
}

async function ask(page, text) {
  console.log('  用户 →', text)
  const ta = page.locator('textarea').first()
  await ta.fill(text)
  await ta.press('Enter')
  await waitIdle(page)
}

/** 点卡片上的某个选项 */
async function tap(page, text) {
  console.log('  点选 →', text)
  const target = page.locator('button', { hasText: text }).last()
  await target.click({ timeout: 15000 })
  await waitIdle(page)
}

;(async () => {
  fs.mkdirSync(OUT, { recursive: true })
  const browser = await chromium.launch()
  const page = await browser.newPage({
    viewport: { width: 1500, height: 1000 },
    deviceScaleFactor: 2,
  })

  await page.goto(BASE, { waitUntil: 'domcontentloaded' })
  await page.locator('textarea').first().waitFor({ state: 'visible', timeout: 30000 })
  await wait(1200)

  const hide = page.getByRole('button', { name: '隐藏调试' })
  if (await hide.count()) {
    await hide.click()
    await wait(400)
  }

  console.log('→ 基金购买全链路（卡片驱动，全程不打字只点选）')
  await ask(page, '我要买基金')
  await shot(page, '10-ask-fund-free-text')

  await ask(page, '华夏')
  await shot(page, '11-choose-fund')

  await tap(page, '华夏现金宝货币基金')
  await shot(page, '12-choose-amount')

  await tap(page, '¥10,000')
  await shot(page, '13-choose-debit-account')

  await tap(page, '尾号****5678 理财户')
  await shot(page, '14-purchase-confirm')

  // 确认卡上的一键提交：文本由前端按后端要求的「复述」格式拼好，无需手打。
  // 若这次 LLM 生成的确认文案缺了三要素（前端据此**刻意不给按钮**），
  // 就退回手打复述 —— 让验收脚本对上游漂移保持健壮。
  const confirmBtn = page.locator('button', { hasText: '确认无误，提交' }).last()
  if (await confirmBtn.count()) {
    await tap(page, '确认无误，提交')
  } else {
    console.log('  ! 本次未出现「确认无误，提交」按钮，退回手打复述')
    await ask(page, '华夏现金宝货币基金，购买10000元，扣款账户尾号5678')
  }
  await shot(page, '15-purchase-done')

  console.log('→ 产品推荐卡 & 转账追问卡')
  await ask(page, '看看有什么理财产品')
  await shot(page, '16-product-card')

  await ask(page, '我要转账')
  await shot(page, '17-payee-question')

  await browser.close()
  console.log('完成 →', OUT)
})().catch((e) => {
  console.error(e)
  process.exit(1)
})
