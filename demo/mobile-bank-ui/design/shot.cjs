const { chromium } = require('playwright')

;(async () => {
  const browser = await chromium.launch()
  const page = await browser.newPage({
    viewport: { width: 1340, height: 960 },
    deviceScaleFactor: 2,
  })
  await page.goto('file:///D:/GitHub/mobile-ai-bank-ui/design/style-preview.html')
  await page.waitForTimeout(700)
  await page.screenshot({
    path: 'D:/GitHub/mobile-ai-bank-ui/design/style-preview.png',
    fullPage: true,
  })
  await browser.close()
  console.log('OK')
})().catch((e) => {
  console.error('FAIL', e)
  process.exit(1)
})
