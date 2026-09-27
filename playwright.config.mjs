import { defineConfig } from '@playwright/test';

// 仓库唯一 Playwright 配置。从仓库根运行，避免与 observability/frontend 的
// @playwright/test 双副本冲突。产物进 gitignore 的 tmp/test。
export default defineConfig({
  testDir: './test/observability',
  testMatch: /e2e-.*\.spec\.mjs$/,
  globalSetup: process.env.OBS_E2E_PREBOOTSTRAP_ADMIN === 'true'
    ? './test/observability/auth.global-setup.mjs'
    : undefined,
  timeout: 60000,
  // The suite exercises one shared Demo backend (including the persisted
  // AI-insights switch) and one Vite dev server.  Parallel workers can mutate
  // that runtime state while another test is asserting it and can inflate the
  // first-paint budget through CPU contention.  Keep the default run
  // deterministic; an operator can still opt into parallel stress explicitly
  // with `--workers` when that is the test objective.
  workers: 1,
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
