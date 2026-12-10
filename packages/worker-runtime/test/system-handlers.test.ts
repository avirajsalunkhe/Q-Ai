import { describe, expect, it } from "vitest";
import type { Job } from "@qai/contracts";
import {
  createLogger,
  systemEchoHandler,
  PermanentJobError,
  type JobContext,
} from "../src/index.js";


function ctx(
  payload: Record<string, unknown>,
  signal = new AbortController().signal,
): JobContext {
  const job: Job = {
    id: "01936b1e-7a3c-7cc2-9b1e-0123456789ab",
    type: "system.echo",
    queue: "ai",
    state: "RUNNING",
    priority: 5,
    attempt: 1,
    maxAttempts: 3,
    correlationId: "corr-12345678",
    payload,
    cancelRequested: false,
    pauseRequested: false,
    createdAt: "2026-12-10T10:00:00Z",
    updatedAt: "2026-12-10T10:00:00Z",
  };
  return {
    job,
    signal,
    correlationId: job.correlationId,
    logger: createLogger("test", "silent"),
    reportProgress: () => undefined,
  };
}

describe("systemEchoHandler", () => {
  it("echoes the payload", async () => {
    const r = await systemEchoHandler("ai-engine")(ctx({ hello: "world" }));
    expect(r.result).toMatchObject({
      echo: { hello: "world" },
      service: "ai-engine",
      attempt: 1,
    });
  });

  it("rejects invalid delays permanently", async () => {
    await expect(
      systemEchoHandler("ai-engine")(ctx({ delayMs: -1 })),
    ).rejects.toBeInstanceOf(PermanentJobError);
    await expect(
      systemEchoHandler("ai-engine")(ctx({ delayMs: "soon" })),
    ).rejects.toBeInstanceOf(PermanentJobError);
  });

  it("stops waiting as soon as the job is aborted and returns a checkpoint", async () => {
    const controller = new AbortController();
    controller.abort("pause");
    const r = await systemEchoHandler("ai-engine")(
      ctx({ delayMs: 60_000 }, controller.signal),
    );
    expect(r.checkpoint).toBeDefined();
    expect(r.result).toBeUndefined();
  });
});
