import { defineConfig } from '@playwright/test'

// Runs against a real server with a real database; see the CI workflow.
export default defineConfig({
  testDir: 'e2e',
  timeout: 120_000,
  expect: { timeout: 10_000 },
  use: {
    baseURL: process.env.BASE_URL ?? 'http://localhost:8080',
    viewport: { width: 1360, height: 860 },
    screenshot: 'only-on-failure',
  },
})
