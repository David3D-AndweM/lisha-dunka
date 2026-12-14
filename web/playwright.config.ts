import { defineConfig, devices } from "@playwright/test";
import { MOCK_ORIGIN, webServerEnv } from "./e2e/web-env.mjs";


// CI uses Playwright's pinned Chromium. Locally, PW_CHANNEL=chrome runs the installed Google Chrome instead
// (an officially supported channel), useful where downloading the bundled browser isn't practical.
const channel = process.env.PW_CHANNEL;

/**
 * End-to-end tests run the production build against a mock API/OIDC/CDN that mirrors docs/api/openapi.json.
 * The territory header is injected the way the trusted edge would inject it.
 */
export default defineConfig({
  testDir: "e2e",
  fullyParallel: false,
  forbidOnly: Boolean(process.env.CI),
  retries: 0,
  reporter: [["list"]],
  use: {
    baseURL: "http://localhost:3000",
    trace: "retain-on-failure",
  },
  // Linux CI has no committed baselines yet (font rasterisation is per platform); see README "Browser, visual and performance checks".
  ignoreSnapshots: Boolean(process.env.CI),
  projects: [
    { name: "visual", testMatch: /visual\.spec\.ts$/, use: { ...devices["Desktop Chrome"], ...(channel ? { channel } : {}) } },
    { name: "chromium-light", testIgnore: /visual\.spec\.ts$/, use: { ...devices["Desktop Chrome"], colorScheme: "light", ...(channel ? { channel } : {}) } },
    { name: "chromium-dark-mobile", testIgnore: /visual\.spec\.ts$/, use: { ...devices["Pixel 7"], colorScheme: "dark", ...(channel ? { channel } : {}) } },
    // Cross-browser minimum (Chrome, Firefox, Safari engine), varying theme and form factor across projects.
    { name: "firefox-dark", testIgnore: /visual\.spec\.ts$/, use: { ...devices["Desktop Firefox"], colorScheme: "dark" } },
    { name: "webkit-light-mobile", testIgnore: /visual\.spec\.ts$/, use: { ...devices["iPhone 14"], colorScheme: "light" } },
  ],
  webServer: [
    { command: "node e2e/mock-api.mjs", url: `${MOCK_ORIGIN}/realms/test/.well-known/openid-configuration`, reuseExistingServer: !process.env.CI },
    {
      command: "npm run build && npm run start",
      url: "http://localhost:3000",
      timeout: 300_000,
      reuseExistingServer: !process.env.CI,
      env: webServerEnv,
    },
  ],
});
