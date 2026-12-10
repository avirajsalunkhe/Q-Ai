import {
  ContractValidator,
  isTerminal,
  type CrawlRequest,
  type CrawlResult,
} from "@qai/contracts";
import type { BackendClient } from "@qai/worker-runtime";
import { AiError } from "../gateway/errors.js";
import { systemClock, type Clock } from "../gateway/resilience.js";
import { sha256, canonicalJson } from "../gateway/schema.js";

export const CRAWL_JOB_TYPE = "exploration.crawl";

export interface CrawlDeps {
  backend: BackendClient;
  projectId: string;
  parentJobId: string;
  correlationId: string;
  signal: AbortSignal;
  clock?: Clock;
  pollMs?: number;
  /** Extra time allowed for the crawl job to be picked up by an automation worker. */
  queueWaitMs?: number;
}

const validator = new ContractValidator();

/**
 * Runs the read-only crawler (automation engine) as a child job and waits for its validated result. The child
 * job's idempotency key is derived from the parent job and the request, so a restarted orchestrator re-attaches to
 * the same crawl instead of starting another. Cancelling the parent cancels the child.
 */
export async function runCrawl(
  deps: CrawlDeps,
  request: CrawlRequest,
): Promise<CrawlResult> {
  const clock = deps.clock ?? systemClock;
  const body = validator.assert<CrawlRequest>(
    "crawl.schema.json",
    request,
    "CrawlRequest",
  );
  const key = `crawl:${deps.parentJobId}:${sha256(canonicalJson(body)).slice(0, 32)}`;
  const child = await deps.backend.submit(
    {
      projectId: deps.projectId,
      type: CRAWL_JOB_TYPE,
      queue: "automation",
      payload: { ...body },
      maxAttempts: 2,
      idempotencyKey: key,
    },
    deps.correlationId,
    key,
  );
  const deadline =
    clock.now() + body.maxRunSeconds * 1000 + (deps.queueWaitMs ?? 120_000);
  const pollMs = deps.pollMs ?? 2_000;
  try {
    for (;;) {
      const job = await deps.backend.getJob(child.id, deps.correlationId);
      if (isTerminal(job.state)) {
        if (job.state !== "SUCCEEDED" && job.state !== "PARTIALLY_SUCCEEDED")
          throw new AiError(
            "BACKEND_ERROR",
            `crawl ended ${job.state.toLowerCase()}`,
          );
        const checked = validator.validate<CrawlResult>(
          "crawl.schema.json",
          job.result,
          "CrawlResult",
        );
        if (!checked.ok)
          throw new AiError(
            "BACKEND_ERROR",
            "crawl result did not match its contract",
          );
        return checked.value;
      }
      if (clock.now() > deadline)
        throw new AiError("TIMEOUT", "crawl did not finish in time");
      await clock.sleep(pollMs, deps.signal);
    }
  } catch (err) {
    if (
      deps.signal.aborted ||
      (err instanceof AiError && err.code === "TIMEOUT")
    ) {
      await deps.backend.cancelJob(child.id, deps.correlationId);
    }
    throw err;
  }
}

/** Provider-compatible input schema of the crawl tool offered to the Discovery agent. */
export const CRAWL_TOOL_SCHEMA = {
  type: "object",
  additionalProperties: false,
  required: ["url", "reason"],
  properties: {
    url: {
      type: "string",
      description:
        "Absolute URL on the same origin as the requested application.",
    },
    reason: {
      type: "string",
      description: "Why this area is needed for the map.",
    },
  },
} as const;
