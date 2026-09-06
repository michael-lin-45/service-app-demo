import { defineConfig } from '@playwright/test';

// Root config avoids dual @playwright/test (repo root vs observability/frontend).
export default defineConfig({
  testDir: './test/observability',
  testMatch: /e2e-(v3-remediation|observability|trace-detail-tvd|trace-scenario-path)\.spec\.mjs/,
  timeout: 60000,
  use: {
    baseURL: process.env.OBS_UI_BASE_URL || 'http://127.0.0.1:8765',
    headless: true,
    screenshot: 'on',
  },
  outputDir: './tmp/test/v3-0906/playwright',
  projects: [
    { name: 'chromium', use: { browserName: 'chromium' } },
  ],
});
