import { defineConfig } from "@playwright/test";

// One worker, no retries: the tests share one tenant and one database, and a retry would hide a flaky sign-in instead of
// showing it. tools/cli/check-web-browser.sh starts the host and the web project's development server and passes
// WEB_URL and DEV_TOKEN.
export default defineConfig({
  testDir: "tests",
  workers: 1,
  retries: 0,
  timeout: 60_000,
  reporter: [["list"]],
  use: { baseURL: process.env.WEB_URL ?? "http://localhost:5173", trace: "retain-on-failure", screenshot: "only-on-failure" },
  outputDir: process.env.PLAYWRIGHT_OUTPUT ?? "test-results",
});
