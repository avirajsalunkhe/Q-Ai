import type { Job, WorkerEvent } from "@qai/contracts";
import {
  BackendClient,
  createLogger,
  type JobContext,
} from "@qai/worker-runtime";
import { describe, expect, it } from "vitest";
import { AGENTS } from "../src/agents/definitions.js";
import { ProviderRegistry } from "../src/gateway/gateway.js";
import type { ProviderAdapter, ProviderRequest } from "../src/gateway/types.js";
import { allowedAgents } from "../src/orchestrator/planner.js";
import {
  CHUNK,
  acceptedBodies,
  promptCase,
  scriptAuthorHandler,
} from "../src/scripts/handler.js";
import { FakeClock, ScriptedAdapter, answer, provider } from "./helpers.js";

const PROJECT = "01936b1e-7a3c-7cc2-9b1e-00000000000a";
const JOB = "01936b1e-7a3c-7cc2-9b1e-00000000000b";
const RUN = "01936b1e-7a3c-7cc2-9b1e-00000000000c";
const caseId = (i: number) =>
  `01936b1e-7a3c-7cc2-9b1e-${String(i).padStart(12, "0")}`;

function authorCase(i: number, diagnostics?: unknown[]) {
  return {
    case: {
      id: caseId(i),
      key: `TC-${i}`,
      title: `Case ${i}`,
      category: "FUNCTIONAL",
      directory: "inventory",
      steps: [{ action: "Open the inventory" }],
      expectedResults: [{ text: "The list is shown", basis: "OBSERVED" }],
      evidence: { pages: [], elements: [], endpoints: [] },
      internalNote: "not for the model",
    },
    ...(diagnostics ? { diagnostics } : {}),
  };
}

class FakeBackend extends BackendClient {
  providers: unknown[] = [];
  posted: Array<{
    bodies: Array<{ caseId: string; body: string }>;
    ai: string;
  }> = [];
  tasks = new Map<string, Record<string, unknown>>();

  constructor(private readonly cases: unknown[]) {
    super({
      baseUrl: "http://backend.invalid",
      internalToken: "unused",
      timeoutMs: 1000,
    });
  }

  override async workerRequest(
    method: "GET" | "POST" | "PUT",
    path: string,
    _workerId: string,
    _corr: string,
    body?: unknown,
  ): Promise<{ status: number; body: unknown }> {
    const scripts = `/internal/v1/scripts/jobs/${JOB}`;
    if (path === `${scripts}/author-context`)
      return {
        status: 200,
        body: { runId: RUN, attempt: 1, cases: this.cases },
      };
    if (path === `${scripts}/bodies`) {
      this.posted.push(body as FakeBackend["posted"][number]);
      return { status: 200, body: { runId: RUN, state: "BUILDING" } };
    }
    const rel = path.replace(`/internal/v1/ai/jobs/${JOB}`, "");
    if (path.startsWith("/internal/v1/credentials/"))
      return { status: 200, body: { secret: "sk-test-scripts-0000000000" } }; // secret-scan:allow
    if (rel === "/config")
      return {
        status: 200,
        body: {
          projectId: PROJECT,
          jobId: JOB,
          providers: this.providers,
          fallbackEnabled: false,
          maxParallelAgents: 2,
          agentOverrides: {},
        },
      };
    if (rel.startsWith("/reuse") || rel.startsWith("/cache/"))
      return { status: 404, body: undefined };
    if (rel === "/budget/reserve")
      return { status: 200, body: { id: "res-1" } };
    if (/^\/budget\/[^/]+\/(settle|release)$/.test(rel))
      return { status: 200, body: { costMicros: 5 } };
    const task = /^\/tasks\/([^/]+)$/.exec(rel);
    if (task && method === "PUT") {
      this.tasks.set(
        decodeURIComponent(task[1]!),
        body as Record<string, unknown>,
      );
      return { status: 204, body: undefined };
    }
    if (/^\/tasks\/[^/]+\/attempts$/.test(rel))
      return { status: 200, body: { attemptId: "att-1" } };
    if (/^\/attempts\/[^/]+\/finish$/.test(rel))
      return { status: 204, body: undefined };
    throw new Error(`unexpected call ${method} ${path}`);
  }
}

function jobContext(backend: FakeBackend, events: WorkerEvent[]): JobContext {
  const job: Job = {
    id: JOB,
    type: "script.author",
    queue: "ai",
    state: "RUNNING",
    priority: 5,
    attempt: 1,
    maxAttempts: 2,
    correlationId: "corr-12345678",
    payload: {},
    projectId: PROJECT,
    cancelRequested: false,
    pauseRequested: false,
    createdAt: "2026-12-11T10:00:00Z",
    updatedAt: "2026-12-11T10:00:00Z",
  };
  return {
    job,
    signal: new AbortController().signal,
    correlationId: job.correlationId,
    workerId: "worker-test",
    backend,
    logger: createLogger("test", "silent"),
    reportProgress: () => undefined,
    emitEvent: async (e) => void events.push(e),
  };
}

function handler(prompts: string[] = []) {
  return scriptAuthorHandler({
    registry: new ProviderRegistry(new FakeClock()),
    clock: new FakeClock(),
    adapterFactory: (adapter): ProviderAdapter =>
      new ScriptedAdapter(adapter, [], async (req: ProviderRequest) => {
        prompts.push(
          req.messages
            .map((m) =>
              typeof m.content === "string"
                ? m.content
                : JSON.stringify(m.content),
            )
            .join("\n"),
        );
        const ids = [
          ...JSON.stringify(req.messages).matchAll(
            /"id\\?":\\?"([0-9a-f-]{36})\\?"/g,
          ),
        ].map((m) => m[1]!);
        return answer({
          bodies: [...new Set(ids)].map((id) => ({
            caseId: id,
            body: "await page.goto('/inventory');\nawait expect(page).toHaveURL(/inventory/);",
          })),
          gaps: [],
        });
      }),
  });
}

describe("script-authoring agent", () => {
  it("is a dedicated agent: never planned by orchestration jobs", () => {
    expect(AGENTS["script-authoring"].output).toBe("ScriptBodiesOutput");
    const allowed = allowedAgents({
      kind: "generic",
      categories: [],
    } as unknown as Parameters<typeof allowedAgents>[0]);
    expect(allowed.has("script-authoring")).toBe(false);
  });

  it("sends only the case fields the model needs, with the previous diagnostics", () => {
    const p = promptCase(
      authorCase(1, [{ check: "typescript", message: "x" }]),
    );
    expect(p).not.toHaveProperty("internalNote");
    expect(p).not.toHaveProperty("directory");
    expect(p["previousAttemptDiagnostics"]).toHaveLength(1);
  });

  it("accepts bodies only for asked cases, once each, within bounds", () => {
    const asked = new Set([caseId(1)]);
    const out = acceptedBodies(
      {
        bodies: [
          { caseId: caseId(1), body: "a" },
          { caseId: caseId(1), body: "b" },
          { caseId: caseId(2), body: "c" },
          { caseId: "not-a-uuid", body: "d" },
          { caseId: caseId(1).toUpperCase(), body: "e" },
          { caseId: caseId(1), body: "x".repeat(20_001) },
        ],
      },
      asked,
    );
    expect(out).toEqual([{ caseId: caseId(1), body: "a" }]);
  });

  it("posts no bodies with NO_PROVIDER when no AI provider is usable", async () => {
    const backend = new FakeBackend([authorCase(1)]);
    const events: WorkerEvent[] = [];
    const res = await handler()(jobContext(backend, events));
    expect(res.outcome).toBe("PARTIALLY_SUCCEEDED");
    expect(backend.posted).toEqual([{ bodies: [], ai: "NO_PROVIDER" }]);
    expect(
      events.some(
        (e) =>
          e.eventType === "script.authoring_skipped" &&
          e.stage === "SCRIPT_GENERATION",
      ),
    ).toBe(true);
  });

  it("authors in bounded chunks and posts the bodies once", async () => {
    const n = CHUNK + 3;
    const backend = new FakeBackend(
      Array.from({ length: n }, (_, i) => authorCase(i + 1)),
    );
    backend.providers = [provider("alpha")];
    const prompts: string[] = [];
    const res = await handler(prompts)(jobContext(backend, []));
    expect(res.outcome).toBe("SUCCEEDED");
    expect(prompts).toHaveLength(2);
    expect(backend.posted).toHaveLength(1);
    expect(backend.posted[0]!.ai).toBe("USED");
    expect(backend.posted[0]!.bodies).toHaveLength(n);
    expect([...backend.tasks.keys()].sort()).toEqual([
      "script-authoring.b0",
      "script-authoring.b1",
    ]);
    expect(prompts.join("\n")).not.toContain("not for the model");
  });
});
