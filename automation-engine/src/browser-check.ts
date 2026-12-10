import { chromium } from "playwright";
import {
  PermanentJobError,
  RetryableJobError,
  type JobHandler,
} from "@qai/worker-runtime";

const PAGE =
  '<!doctype html><html><head><title>q-ai-browser-check</title></head><body><h1 id="ok">ok</h1></body></html>';

/**
 * automation.browser-check: launches headless Chromium, renders a local page and reads it back.
 * Proves the automation worker can drive a real browser. Never navigates to external URLs.
 */
export const browserCheckHandler: JobHandler = async ({ signal, logger }) => {
  let browser;
  try {
    browser = await chromium.launch({ headless: true });
  } catch (err) {
    const message = String(err);
    if (message.includes("Executable doesn't exist")) {
      throw new PermanentJobError(
        "BROWSER_UNAVAILABLE",
        "Chromium is not installed (run: npm run browsers:install -w @qai/automation-engine)",
      );
    }
    throw new RetryableJobError("BROWSER_LAUNCH_FAILED", message);
  }
  const onAbort = (): void => void browser.close();
  signal.addEventListener("abort", onAbort, { once: true });
  try {
    const page = await browser.newPage();
    await page.setContent(PAGE);
    const title = await page.title();
    const heading = await page.locator("#ok").textContent();
    logger.info({ title }, "browser check rendered page");
    return {
      result: {
        browser: "chromium",
        browserVersion: browser.version(),
        title,
        heading,
      },
    };
  } finally {
    signal.removeEventListener("abort", onAbort);
    await browser.close().catch(() => undefined);
  }
};
