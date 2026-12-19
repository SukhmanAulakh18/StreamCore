import { defineConfig, devices } from "@playwright/test";

// The gate drives the real stack started by docker compose. Set STREAMCORE_URL to point elsewhere and
// PLAYWRIGHT_CHROMIUM_PATH to use an already-installed Chromium instead of the one `playwright install` fetches.
export default defineConfig({
  testDir: "tests",
  timeout: 8 * 60_000,
  expect: { timeout: 30_000 },
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [["list"], ["html", { open: "never" }]],
  use: {
    baseURL: process.env.STREAMCORE_URL ?? "http://127.0.0.1:8080",
    trace: "off",
    launchOptions: { executablePath: process.env.PLAYWRIGHT_CHROMIUM_PATH || undefined },
  },
  projects: [{ name: "chromium", use: { ...devices["Desktop Chrome"] } }],
});
