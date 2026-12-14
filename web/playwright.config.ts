import { defineConfig } from '@playwright/test';

// These tests import reports and write decisions. The disposable runner supplies the target.
const baseURL = process.env.BASE_URL;
if (process.env.RECON_E2E !== '1' || !baseURL || !/^http:\/\/127\.0\.0\.1:\d+$/.test(baseURL)) {
  throw new Error('Run node simulation/run.mjs --e2e from the project root.');
}

export default defineConfig({
  testDir: './e2e',
  workers: 1,
  retries: 0,
  timeout: 45_000,
  reporter: 'list',
  use: {
    baseURL,
    // The local login form and session cookies must stay out of test artifacts.
    trace: 'off',
    video: 'off',
    screenshot: 'off',
  },
});
