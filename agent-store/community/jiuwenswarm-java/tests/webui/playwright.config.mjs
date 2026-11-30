import { defineConfig } from '@playwright/test';
export default defineConfig({
  testMatch: '*.spec.mjs', timeout: 90_000, workers: 1,
  use: { baseURL: process.env.WEBUI_TEST_URL ?? 'http://127.0.0.1:5274',
    actionTimeout: 15000,
    screenshot: 'on', trace: 'retain-on-failure', viewport: { width: 1440, height: 1000 } },
  reporter: [['list'], ['html', {open:'never'}]],
});
