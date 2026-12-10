import { describe, expect, it } from "vitest";
import type { Job, WorkerEvent } from "@qai/contracts";
import {
  createLogger,
  systemEchoHandler,
  BackendClient,
  PermanentJobError,
  type JobContext,
} from "../src/index.js";


function ctx(
  payload: Record<string, unknown>,
  signal = new AbortController().signal,
  extra: { projectId?: string; events?: WorkerEvent[] } = {},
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
    ...(extra.projectId ? { projectId: extra.projectId } : {}),
    cancelRequested: false,
    pauseRequested: false,
    createdAt: "2026-12-10T10:00:00Z",
    updatedAt: "2026-12-10T10:00:00Z",
  };
  return {
    job,
    signal,
    correlationId: job.correlationId,
    workerId: "worker-test",
    backend: new BackendClient({
      baseUrl: "http://backend.invalid",
      internalToken: "unused",
      timeoutMs: 1000,
    }),
    logger: createLogger("test", "silent"),
    reportProgress: () => undefined,
    emitEvent: async (e) => {
      extra.events?.push(e);
    },
  };
}

describe("systemEchoHandler", () => {
  it("reports start and finish events for project jobs only", async () => {
    const events: WorkerEvent[] = [];
    await systemEchoHandler("ai-engine")(
      ctx({}, undefined, {
        projectId: "01936b1e-7a3c-7cc2-9b1e-0123456789ac",
        events,
      }),
    );
    expect(events.map((e) => e.progressPercent)).toEqual([0, 100]);
    expect(events[0]).toMatchObject({ stage: "SYSTEM", severity: "INFO" });

    const none: WorkerEvent[] = [];
    await systemEchoHandler("ai-engine")(ctx({}, undefined, { events: none }));
    expect(none).toEqual([]);
  });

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
