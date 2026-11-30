import { defineConfig, devices } from "@playwright/test";

/**
 * Playwright config for Hub Worker Skills Admin e2e tests.
 *
 * Conventions:
 * - workers: 1 (serial) — all tests share DB state
 * - webServer auto-starts Vite unless PW_NO_SERVER=1 (Vite already running)
 * - Backend Hub on :22000 must be running (global-setup enforces)
 * - Screenshots captured per test into tests/e2e/screenshots/
 *
 * Tier filtering (see tests/e2e/helpers/tiers.ts):
 * - Default:                 fast e2e only (excludes @slow @e2e-tier)
 * - RUN_SLOW=1:              fast + @slow
 * - RUN_E2E_TIER=1:          fast + @e2e-tier
 * - RUN_SLOW=1 RUN_E2E_TIER=1: all tiers
 *
 * Tags are applied via tagSlow() / tagE2E() helpers that suffix the test
 * title; grep uses negative lookahead to exclude by default.
 */

// Tier env vars — read once at config load.
const slowOn = process.env.RUN_SLOW === "1";
const e2eTierOn = process.env.RUN_E2E_TIER === "1";

// Build grep regex.
//   Default (no env): negative lookahead excludes any title containing
//     @slow or @e2e-tier → only fast specs run.
//   Either env set: undefined → run everything (opt-in includes the
//     tagged tier; CI cost controlled by workflow_dispatch tier).
let grep: RegExp | undefined;
if (!slowOn && !e2eTierOn) {
  // Case-insensitive: matches "@slow", "@SLOW", etc.
  grep = /^(?!.*(?:@slow|@e2e-tier))/i;
}

export default defineConfig({
  testDir: "./tests/e2e",
  testMatch: "*.spec.ts",

  // Tier filter (see comment block above for the env-var matrix).
  grep,

  // Serial — all tests share the same DB and tab state
  workers: 1,
  fullyParallel: false,

  // Fail fast on first error in serial mode (helps debugging)
  retries: 0,

  // Reporter
  reporter: [["list"], ["html", { open: "never" }]],

  // Per-test artifacts
  use: {
    baseURL: "http://localhost:5173",
    viewport: { width: 1280, height: 900 },
    screenshot: "only-on-failure",
    trace: "retain-on-failure",
    video: "retain-on-failing",
    actionTimeout: 10_000,
    navigationTimeout: 15_000,
  },

  // Single Chromium project
  projects: [
    {
      name: "chromium",
      use: { ...devices["Desktop Chrome"], channel: "chromium" },
    },
  ],

  // Auto-start Vite dev server (skip with PW_NO_SERVER=1)
  ...(process.env.PW_NO_SERVER === "1"
    ? {}
    : {
        webServer: {
          command: "cd frontend && bun run dev",
          url: "http://localhost:5173",
          reuseExistingServer: true,
          timeout: 60_000,
          stdout: "pipe",
          stderr: "pipe",
        },
      }),

  globalSetup: "./tests/e2e/global-setup.ts",
  globalTeardown: "./tests/e2e/global-teardown.ts",
});
