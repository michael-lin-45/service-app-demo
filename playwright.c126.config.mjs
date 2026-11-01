import { defineConfig } from '@playwright/test';

export default defineConfig({
  testDir: 'test/observability/ai-insight-closure',
  testMatch: ['c126-*.spec.mjs', 'h127-*.spec.mjs'],
  timeout: 60000,
  use: {
    baseURL: 'http://127.0.0.1:18765',
    headless: true,
  },
  reporter: 'line',
});
