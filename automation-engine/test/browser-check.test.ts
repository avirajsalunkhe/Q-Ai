import { existsSync } from "node:fs";
import { chromium } from "playwright";
import { describe, expect, it } from "vitest";
import type { Job } from "@qai/contracts";
import { BackendClient, createLogger } from "@qai/worker-runtime";
import { browserCheckHandler } from "../src/browser-check.js";

// Runs against a real Chromium. Skipped (not faked) when the browser binary is not installed.
const browserInstalled = existsSync(chromium.executablePath());

const job: Job = {
  id: "01936b1e-7a3c-7cc2-9b1e-0123456789ab",
  type: "automation.browser-check",
  queue: "automation",
  state: "RUNNING",
  priority: 5,
  attempt: 1,
  maxAttempts: 3,
  correlationId: "corr-12345678",
  payload: {},
  cancelRequested: false,
  pauseRequested: false,
  createdAt: "2026-12-10T10:00:00Z",
  updatedAt: "2026-12-10T10:00:00Z",
};

describe.skipIf(!browserInstalled)(
  "browserCheckHandler (real Chromium)",
  () => {
    it("renders a local page in headless Chromium", async () => {
      const r = await browserCheckHandler({
        job,
        correlationId: job.correlationId,
        workerId: "worker-test",
        backend: new BackendClient({ baseUrl: "http://backend.invalid", internalToken: "unused", timeoutMs: 1000 }),
        signal: new AbortController().signal,
        logger: createLogger("test", "silent"),
        reportProgress: () => undefined,
        emitEvent: async () => undefined,
      });
      expect(r.result).toMatchObject({
        browser: "chromium",
        title: "q-ai-browser-check",
        heading: "ok",
      });
    }, 60_000);
  },
);
