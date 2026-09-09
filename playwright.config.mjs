import { defineConfig } from '@playwright/test';

// 仓库唯一 Playwright 配置。从仓库根运行，避免与 observability/frontend 的
// @playwright/test 双副本冲突。产物进 gitignore 的 tmp/test。
export default defineConfig({
  testDir: './test/observability',
  testMatch: /e2e-.*\.spec\.mjs$/,
  timeout: 60000,
  use: {
    baseURL: process.env.OBS_UI_BASE_URL || 'http://127.0.0.1:8765',
    headless: true,
    screenshot: 'on',
  },
  outputDir: './tmp/test/playwright',
  projects: [
    { name: 'chromium', use: { browserName: 'chromium' } },
  ],
});
