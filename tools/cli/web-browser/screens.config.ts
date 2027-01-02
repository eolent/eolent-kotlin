import { defineConfig } from "@playwright/test";

// The browser check of generated screens (tools/cli/check-generated-screens.sh). One worker, no retries: the tests build on each other's records.
export default defineConfig({
  testDir: "screens",
  workers: 1,
  retries: 0,
  timeout: 60_000,
  reporter: [["list"]],
  use: { baseURL: process.env.WEB_URL, locale: "en-GB", trace: "retain-on-failure", screenshot: "only-on-failure" },
  outputDir: process.env.PLAYWRIGHT_OUTPUT ?? "test-results",
});
