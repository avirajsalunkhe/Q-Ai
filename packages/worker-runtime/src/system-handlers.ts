import { sleep } from "./backoff.js";
import { PermanentJobError } from "./errors.js";
import type { JobHandler } from "./worker.js";

const MAX_ECHO_DELAY_MS = 60_000;

/**
 * system.echo: returns its payload. Optional payload.delayMs (<= 60s) simulates work so that
 * cancellation, pause and lease heartbeats can be exercised end to end.
 */
export const systemEchoHandler =
  (service: string): JobHandler =>
  async ({ job, signal, reportProgress, emitEvent }) => {
    const delay = job.payload["delayMs"];
    if (
      delay !== undefined &&
      (typeof delay !== "number" ||
        !Number.isInteger(delay) ||
        delay < 0 ||
        delay > MAX_ECHO_DELAY_MS)
    ) {
      throw new PermanentJobError(
        "INVALID_PAYLOAD",
        `delayMs must be an integer between 0 and ${MAX_ECHO_DELAY_MS}`,
      );
    }
    // Only project-scoped jobs have a Live Logs stream.
    const projectEvent = job.projectId
      ? (message: string, progressPercent: number) =>
          emitEvent({
            eventType: "system.echo.progress",
            stage: "SYSTEM",
            severity: "INFO",
            message,
            agentId: service,
            progressPercent,
            metadata: { attempt: job.attempt },
          })
      : async () => undefined;
    await projectEvent("Echo job started on " + service, 0);
    if (typeof delay === "number" && delay > 0) {
      reportProgress({ phase: "waiting", delayMs: delay });
      await sleep(delay, signal);
    }
    if (signal.aborted) return { checkpoint: { resumedFrom: "echo" } };
    await projectEvent("Echo job finished on " + service, 100);
    return {
      result: {
        echo: job.payload,
        service,
        attempt: job.attempt,
        handledAt: new Date().toISOString(),
      },
    };
  };
