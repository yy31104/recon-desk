import { defineConfig } from '@playwright/test';

export default defineConfig({
  testDir: './e2e',
  workers: 1,
  retries: 0,
  timeout: 45_000,
  reporter: 'list',
  use: {
    baseURL: process.env.BASE_URL ?? 'http://127.0.0.1:18080',
    // The local login form and session cookies must stay out of test artifacts.
    trace: 'off',
    video: 'off',
    screenshot: 'off',
  },
});
