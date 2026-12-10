import {
  ContractValidator,
  isTerminal,
  type CrawlRequest,
  type CrawlResult,
  type DiscoveryRequest,
  type ExplorationReport,
} from "@qai/contracts";
import type { BackendClient } from "@qai/worker-runtime";
import { AiError } from "../gateway/errors.js";
import { systemClock, type Clock } from "../gateway/resilience.js";
import { sha256, canonicalJson } from "../gateway/schema.js";

export const CRAWL_JOB_TYPE = "exploration.crawl";
export const DISCOVERY_JOB_TYPE = "exploration.discover";
/** A manual sign-in may keep a discovery job waiting this long for an authorized person (backend TTL). */
const MANUAL_SIGN_IN_WAIT_MS = 15 * 60_000;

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
 * Runs the Phase 4 anonymous read-only crawler as a child job (generic orchestration jobs without an environment).
 */
export function runCrawl(
  deps: CrawlDeps,
  request: CrawlRequest,
): Promise<CrawlResult> {
  const body = validator.assert<CrawlRequest>(
    "crawl.schema.json",
    request,
    "CrawlRequest",
  );
  return runChild<CrawlResult>(deps, {
    type: CRAWL_JOB_TYPE,
    keyPrefix: "crawl",
    payload: body,
    schema: "crawl.schema.json",
    def: "CrawlResult",
    runMs: body.maxRunSeconds * 1000,
    label: "crawl",
  });
}

/**
 * Runs application discovery (automation engine, exploration.discover) as a child job: environment-bound, with the
 * environment's sign-in profile, safety policy and knowledge-graph updates. Waits for its validated report.
 */
export function runDiscovery(
  deps: CrawlDeps,
  request: DiscoveryRequest,
): Promise<ExplorationReport> {
  const body = validator.assert<DiscoveryRequest>(
    "discovery.schema.json",
    request,
    "DiscoveryRequest",
  );
  return runChild<ExplorationReport>(deps, {
    type: DISCOVERY_JOB_TYPE,
    keyPrefix: "discover",
    payload: body,
    schema: "discovery.schema.json",
    def: "ExplorationReport",
    runMs:
      body.maxRunSeconds * 1000 +
      (body.authProfileId ? MANUAL_SIGN_IN_WAIT_MS : 0),
    label: "discovery",
  });
}

/**
 * Submits a child job and waits for its validated result. The idempotency key is derived from the parent job and
 * the request, so a restarted orchestrator re-attaches to the same child instead of starting another. Cancelling
 * the parent (or timing out) cancels the child.
 */
async function runChild<T>(
  deps: CrawlDeps,
  spec: {
    type: string;
    keyPrefix: string;
    payload: object;
    schema: string;
    def: string;
    runMs: number;
    label: string;
  },
): Promise<T> {
  const clock = deps.clock ?? systemClock;
  const key = `${spec.keyPrefix}:${deps.parentJobId}:${sha256(canonicalJson(spec.payload)).slice(0, 32)}`;
  const child = await deps.backend.submit(
    {
      projectId: deps.projectId,
      type: spec.type,
      queue: "automation",
      payload: { ...spec.payload },
      maxAttempts: 2,
      idempotencyKey: key,
    },
    deps.correlationId,
    key,
  );
  const deadline = clock.now() + spec.runMs + (deps.queueWaitMs ?? 120_000);
  const pollMs = deps.pollMs ?? 2_000;
  try {
    for (;;) {
      const job = await deps.backend.getJob(child.id, deps.correlationId);
      if (isTerminal(job.state)) {
        if (job.state !== "SUCCEEDED" && job.state !== "PARTIALLY_SUCCEEDED")
          throw new AiError(
            "BACKEND_ERROR",
            `${spec.label} ended ${job.state.toLowerCase()}`,
          );
        const checked = validator.validate<T>(
          spec.schema,
          job.result,
          spec.def,
        );
        if (!checked.ok)
          throw new AiError(
            "BACKEND_ERROR",
            `${spec.label} result did not match its contract`,
          );
        return checked.value;
      }
      if (clock.now() > deadline)
        throw new AiError("TIMEOUT", `${spec.label} did not finish in time`);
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
