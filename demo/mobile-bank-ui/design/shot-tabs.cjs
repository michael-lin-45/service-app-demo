/**
 * STYLE B 验收截图
 *
 * 跑法（playwright 借自 demo 仓库的 node_modules）：
 *   NODE_PATH='D:\GitHub\mobile-ai-bank-demo\node_modules' node design/shot-tabs.cjs
 *
 * 产出：design/shots/*.png（每张都裁到手机外壳的 390×844 边界）
 */
const fs = require('fs')
const path = require('path')
const { chromium } = require('playwright')

const BASE = process.env.PREVIEW_URL || 'http://localhost:5173'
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

/** 点底部 Tab（TabBar 里的按钮文案） */
async function switchTab(page, label) {
  await page.getByRole('button', { name: label, exact: true }).click()
  await wait(650)
}

/** 发一条消息并等回答流结束（发送按钮重新出现 = 不再 streaming） */
async function ask(page, text, timeoutMs = 90000) {
  await page.locator('textarea').first().fill(text)
  await page.locator('textarea').first().press('Enter')
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    await wait(700)
    const streaming = await page.getByRole('button', { name: '停止' }).count()
    if (streaming === 0) {
      await wait(900) // 等卡片入场动画收敛
      return true
    }
  }
  console.warn('  ! 等待回答超时:', text)
  return false
}

;(async () => {
  fs.mkdirSync(OUT, { recursive: true })
  const browser = await chromium.launch()
  const page = await browser.newPage({
    viewport: { width: 1500, height: 1000 },
    deviceScaleFactor: 2,
  })

  page.on('console', (m) => {
    if (m.type() === 'error') console.log('  [browser error]', m.text().slice(0, 200))
  })

  console.log('→ 打开', BASE)
  // 不能用 networkidle：埋点心跳会周期性发请求，空闲事件永远不会到来
  await page.goto(BASE, { waitUntil: 'domcontentloaded' })
  await page.locator('textarea').first().waitFor({ state: 'visible', timeout: 30000 })
  await wait(1200)

  // 收起调试侧边栏，截图只留手机
  const hide = page.getByRole('button', { name: '隐藏调试' })
  if (await hide.count()) {
    await hide.click()
    await wait(500)
  }

  console.log('→ Tab 静态页')
  await shot(page, '1-chat-empty')
  await switchTab(page, '转账')
  await shot(page, '2-transfer')
  await switchTab(page, '理财')
  await shot(page, '3-wealth')
  await switchTab(page, '账户')
  await shot(page, '4-account')

  console.log('→ 卡片流（真实后端）')
  await switchTab(page, '对话')
  await ask(page, '看看有什么理财产品')
  await shot(page, '5-products')
  await ask(page, '我要转账')
  await shot(page, '6-transfer-options')
  await ask(page, '查一下我的账户余额')
  await shot(page, '7-account-summary')

  await browser.close()
  console.log('完成 →', OUT)
})().catch((e) => {
  console.error(e)
  process.exit(1)
})
