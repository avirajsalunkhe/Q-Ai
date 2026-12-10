import type {
  Job,
  JobState,
  SubmitJobRequest,
  WorkerEvent,
} from "@qai/contracts";
import {
  BackendClient,
  BackendError,
  createLogger,
  type JobContext,
} from "@qai/worker-runtime";
import { describe, expect, it } from "vitest";
import { ProviderRegistry } from "../src/gateway/gateway.js";
import type { ProviderAdapter, ProviderRequest } from "../src/gateway/types.js";
import { orchestrationHandler } from "../src/orchestrator/job.js";
import type { PersistedTask } from "../src/runtime.js";
import {
  FakeClock,
  ScriptedAdapter,
  VALID_ANALYSIS,
  answer,
  provider,
  type Step,
} from "./helpers.js";

const PROJECT = "01936b1e-7a3c-7cc2-9b1e-00000000000a";
const JOB = "01936b1e-7a3c-7cc2-9b1e-00000000000b";
const SECRET = "sk-test-0123456789abcdefghijkl"; // secret-scan:allow (fake key used only in this test)

const OUTPUTS: Record<string, unknown> = {
  AnalysisOutput: VALID_ANALYSIS,
  DiscoveryOutput: {
    summary: "app",
    modules: [{ name: "Auth", description: "login", pageUrls: [] }],
    userFlows: [],
  },
  TestDesignOutput: {
    testCases: [
      {
        caseKey: "TC-1",
        title: "Login",
        category: "FUNCTIONAL",
        priority: "HIGH",
        module: "Auth",
        preconditions: [],
        steps: [{ action: "open", expected: "form" }],
        tags: [],
      },
    ],
  },
  ScriptOutput: {
    scripts: [
      {
        caseKey: "TC-1",
        framework: "playwright-ts",
        fileName: "login.spec.ts",
        code: "test()",
      },
    ],
  },
  ValidationOutput: {
    summary: "ok",
    verdicts: [{ caseKey: "TC-1", valid: true, issues: [] }],
  },
};

const CRAWL_RESULT = {
  startUrl: "https://app.example.test/",
  pages: [
    {
      url: "https://app.example.test/",
      title: "Home",
      depth: 0,
      status: 200,
      headings: ["Welcome"],
      linkCount: 1,
      forms: [],
      buttons: ["Sign in"],
    },
  ],
  endpoints: [
    {
      method: "GET",
      url: "https://app.example.test/api/me",
      status: 200,
      resourceType: "fetch",
    },
  ],
  blocked: [],
  stats: {
    pagesVisited: 1,
    requestsBlocked: 0,
    consoleErrors: 0,
    durationMs: 10,
    truncated: false,
  },
};

const DISCOVERY_REPORT = {
  explorationId: "01936b1e-7a3c-7cc2-9b1e-0000000000e1",
  startUrl: "https://app.example.test/",
  browser: "WEBKIT",
  device: "DESKTOP",
  mode: "READ_ONLY",
  coverage: { status: "PARTIAL", statement: "Explored 1 page. Coverage is not complete." },
  auth: { status: "SIGNED_IN", profileName: "QA admin", appRole: "admin" },
  stats: {
    pagesVisited: 1,
    statesVisited: 1,
    elements: 3,
    apiEndpoints: 1,
    evidence: 2,
    actionsBlocked: 2,
    requestsBlocked: 1,
    revealClicks: 0,
    durationMs: 10,
    queueRemaining: 0,
    limitsReached: [],
  },
  pages: [
    {
      pageId: "01936b1e-7a3c-7cc2-9b1e-0000000000e2",
      moduleId: "01936b1e-7a3c-7cc2-9b1e-0000000000e3",
      modulePath: "Inventory > Products",
      url: "https://app.example.test/inventory/products",
      title: "Products",
      depth: 0,
      access: "VISIBLE",
      elementCount: 3,
      components: { tables: 1 },
      evidenceIds: ["01936b1e-7a3c-7cc2-9b1e-0000000000e4"],
    },
  ],
  modules: [{ moduleId: "01936b1e-7a3c-7cc2-9b1e-0000000000e3", name: "Products", path: "Inventory > Products", pages: 1 }],
  apis: [{ method: "GET", route: "/api/products", statuses: [200], blocked: false }],
  relationships: [],
  blockedActions: [{ kind: "CLICK", target: "Delete", reason: "label names a state-changing action" }],
  limitations: ["Read-only."],
  incompleteAreas: [],
};
/** In-memory stand-in for the backend's internal AI endpoints (lease checks are covered by backend ITs). */
class FakeBackend extends BackendClient {
  tasks = new Map<string, PersistedTask & { attempts: number }>();
  reveals = 0;
  reservations = 0;
  settles = 0;
  tokenBudget = Number.MAX_SAFE_INTEGER;
  usedTokens = 0;
  children: Array<{
    body: SubmitJobRequest;
    key?: string;
    state: JobState;
    cancelled: boolean;
  }> = [];
  crawlState: JobState = "SUCCEEDED";
  evidenceCalls = 0;
  cache = new Map<string, unknown>();

  constructor() {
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
    const b = (body ?? {}) as Record<string, unknown>;
    const rel = path.replace(`/internal/v1/ai/jobs/${JOB}`, "");
    if (path.startsWith("/internal/v1/credentials/")) {
      this.reveals++;
      return { status: 200, body: { secret: SECRET } };
    }
    if (rel === "/config")
      return {
        status: 200,
        body: {
          projectId: PROJECT,
          jobId: JOB,
          providers: [provider("alpha")],
          fallbackEnabled: false,
          maxParallelAgents: 4,
          agentOverrides: {},
        },
      };
    if (rel === "/tasks")
      return { status: 200, body: [...this.tasks.values()] };
    if (rel === "/context") return { status: 200, body: {} };
    if (rel === "/evidence") {
      this.evidenceCalls++;
      return { status: 204, body: undefined };
    }
    if (rel.startsWith("/reuse")) return { status: 404, body: undefined };
    if (rel.startsWith("/cache/")) {
      const key = rel.slice(7);
      if (method === "PUT") {
        this.cache.set(key, b);
        return { status: 204, body: undefined };
      }
      const hit = this.cache.get(key) as Record<string, unknown> | undefined;
      return hit
        ? {
            status: 200,
            body: {
              provider: hit["provider"],
              model: hit["model"],
              response: JSON.stringify(hit["response"]),
            },
          }
        : { status: 404, body: undefined };
    }
    if (rel === "/budget/reserve") {
      const need = Number(b["promptTokens"]) + Number(b["maxOutputTokens"]);
      if (this.usedTokens + need > this.tokenBudget)
        throw new BackendError(
          409,
          "AI_BUDGET_EXHAUSTED",
          "AI budget exhausted",
        );
      return { status: 200, body: { id: `res-${++this.reservations}` } };
    }
    if (/^\/budget\/[^/]+\/settle$/.test(rel)) {
      this.settles++;
      this.usedTokens += Number(b["inputTokens"]) + Number(b["outputTokens"]);
      return { status: 200, body: { costMicros: 10 } };
    }
    if (/^\/budget\/[^/]+\/release$/.test(rel))
      return { status: 204, body: undefined };
    const task = /^\/tasks\/([^/]+)$/.exec(rel);
    if (task && method === "PUT") {
      const key = decodeURIComponent(task[1] ?? "");
      const prev = this.tasks.get(key);
      this.tasks.set(key, {
        ...(b as unknown as PersistedTask),
        taskKey: key,
        attempts: prev?.attempts ?? 0,
      });
      return { status: 204, body: undefined };
    }
    const attempt = /^\/tasks\/([^/]+)\/attempts$/.exec(rel);
    if (attempt) {
      const t = this.tasks.get(decodeURIComponent(attempt[1] ?? ""));
      if (t) t.attempts++;
      return { status: 200, body: { attemptId: `att-${Math.random()}` } };
    }
    if (/^\/attempts\/[^/]+\/finish$/.test(rel))
      return { status: 204, body: undefined };
    throw new Error(`unexpected call ${method} ${path}`);
  }

  override async submit(
    body: SubmitJobRequest,
    _corr: string,
    key?: string,
  ): Promise<Job> {
    const existing = this.children.findIndex((c) => c.key === key);
    if (existing < 0)
      this.children.push({ body, key, state: "QUEUED", cancelled: false });
    return this.child(existing < 0 ? this.children.length - 1 : existing);
  }

  override async getJob(id: string): Promise<Job> {
    const i = Number(id.slice(-1));
    const c = this.children[i];
    if (c && !c.cancelled) c.state = this.crawlState;
    return this.child(i);
  }

  override async cancelJob(id: string): Promise<void> {
    const c = this.children[Number(id.slice(-1))];
    if (c) {
      c.cancelled = true;
      c.state = "CANCELLED";
    }
  }

  private child(i: number): Job {
    const c = this.children[i];
    if (!c) throw new Error("no child");
    return {
      id: `01936b1e-7a3c-7cc2-9b1e-00000000010${i}`,
      type: c.body.type,
      queue: c.body.queue,
      state: c.state,
      priority: 5,
      attempt: 1,
      maxAttempts: 2,
      correlationId: "corr-12345678",
      payload: c.body.payload ?? {},
      projectId: PROJECT,
      cancelRequested: c.cancelled,
      pauseRequested: false,
      createdAt: "2026-12-10T10:00:00Z",
      updatedAt: "2026-12-10T10:00:00Z",
      ...(c.state === "SUCCEEDED"
        ? { result: c.body.type === "exploration.discover" ? DISCOVERY_REPORT : CRAWL_RESULT }
        : {}),
    };
  }
}

function context(
  backend: FakeBackend,
  payload: Record<string, unknown>,
  signal: AbortSignal,
  events: WorkerEvent[],
) {
  const job: Job = {
    id: JOB,
    type: "exploration.run",
    queue: "ai",
    state: "RUNNING",
    priority: 5,
    attempt: 1,
    maxAttempts: 3,
    correlationId: "corr-12345678",
    payload,
    projectId: PROJECT,
    cancelRequested: false,
    pauseRequested: false,
    createdAt: "2026-12-10T10:00:00Z",
    updatedAt: "2026-12-10T10:00:00Z",
  };
  const ctx: JobContext = {
    job,
    signal,
    correlationId: job.correlationId,
    workerId: "worker-test",
    backend,
    logger: createLogger("test", "silent"),
    reportProgress: () => undefined,
    emitEvent: async (e) => void events.push(e),
  };
  return ctx;
}

function engine(steps: Step[] = [], created: ScriptedAdapter[] = []) {
  const respond: Step = async (req: ProviderRequest) =>
    answer(OUTPUTS[req.outputSchema?.name ?? ""] ?? {});
  return orchestrationHandler({
    registry: new ProviderRegistry(new FakeClock()),
    clock: new FakeClock(),
    crawlPollMs: 1,
    adapterFactory: (adapter): ProviderAdapter => {
      const a = new ScriptedAdapter(adapter, [...steps], respond);
      created.push(a);
      return a;
    },
  });
}

const PAYLOAD = {
  url: "https://app.example.test/",
  categories: ["API", "SECURITY"],
  explorationDepth: 1,
};

describe("orchestration handler", () => {
  it("crawls, runs the agent pipeline on one shared key and consolidates the result", async () => {
    const backend = new FakeBackend();
    const events: WorkerEvent[] = [];
    const adapters: ScriptedAdapter[] = [];
    const res = await engine(
      [],
      adapters,
    )(context(backend, PAYLOAD, new AbortController().signal, events));

    expect(res.outcome).toBe("SUCCEEDED");
    expect(backend.children[0]?.body).toMatchObject({
      type: "exploration.crawl",
      queue: "automation",
    });
    expect(backend.reveals).toBe(1);
    expect(adapters).toHaveLength(1);
    const states = [...backend.tasks.values()]
      .map((t) => `${t.taskKey}:${t.state}`)
      .sort();
    expect(states).toEqual([
      "api-analysis:SUCCEEDED",
      "discovery:SUCCEEDED",
      "script-generation:SUCCEEDED",
      "security-analysis:SUCCEEDED",
      "test-design:SUCCEEDED",
      "validation:SUCCEEDED",
    ]);
    expect(res.result?.["summary"]).toMatchObject({
      testCases: 1,
      scripts: 1,
      crawledPages: 1,
    });
    const types = events.map((e) => e.eventType);
    expect(types).toContain("orchestrator.plan_created");
    expect(types.filter((t) => t === "agent.task_succeeded")).toHaveLength(6);
    const succeeded = events.find(
      (e) => e.eventType === "agent.task_succeeded",
    );
    expect(succeeded?.metadata).toMatchObject({
      provider: "alpha",
      model: "alpha-balanced",
    });
    expect(JSON.stringify(events)).not.toContain(SECRET);
    expect(JSON.stringify(res)).not.toContain(SECRET);
  });

  it("runs application discovery for Studio explorations with the environment's options", async () => {
    const backend = new FakeBackend();
    const events: WorkerEvent[] = [];
    const env = "01936b1e-7a3c-7cc2-9b1e-0000000000f1";
    const profile = "01936b1e-7a3c-7cc2-9b1e-0000000000f2";
    const res = await engine()(
      context(
        backend,
        { ...PAYLOAD, environmentId: env, authProfileId: profile, browsers: ["WEBKIT", "CHROMIUM"], headless: true, mode: "READ_ONLY", moduleName: "Inventory" },
        new AbortController().signal,
        events,
      ),
    );
    expect(res.outcome).toBe("SUCCEEDED");
    expect(backend.children[0]?.body).toMatchObject({
      type: "exploration.discover",
      queue: "automation",
      payload: { environmentId: env, authProfileId: profile, browser: "WEBKIT", headless: true, mode: "READ_ONLY", moduleName: "Inventory", parentJobId: JOB },
    });
    // Discovery records pages and evidence itself; the orchestrator does not duplicate them.
    expect(backend.evidenceCalls).toBe(0);
    const types = events.map((e) => e.eventType);
    expect(types).toContain("exploration.discovery_finished");
    expect(types).not.toContain("exploration.option_unsupported");
    expect(res.result?.["summary"]).toMatchObject({ crawledPages: 1, endpoints: 1 });
  });
  it("recovers after a restart: finished tasks are not run again", async () => {
    const backend = new FakeBackend();
    await engine()(context(backend, PAYLOAD, new AbortController().signal, []));
    for (const key of ["validation", "script-generation"]) {
      const t = backend.tasks.get(key);
      if (t) backend.tasks.set(key, { ...t, state: "RUNNING", output: null });
    }
    // Without this the unfinished tasks are answered from the response cache (also correct).
    backend.cache.clear();
    const adapters: ScriptedAdapter[] = [];
    const events: WorkerEvent[] = [];
    const res = await engine(
      [],
      adapters,
    )(context(backend, PAYLOAD, new AbortController().signal, events));
    expect(res.outcome).toBe("SUCCEEDED");
    const asked = adapters
      .flatMap((a) => a.requests.map((r) => r.outputSchema?.name))
      .sort();
    expect(asked).toEqual(["ScriptOutput", "ValidationOutput"]);
    expect(backend.children).toHaveLength(1);
    expect(events[0]?.message).toContain("Resuming");
  });

  it("stops sending AI requests once the budget is exhausted", async () => {
    const backend = new FakeBackend();
    backend.tokenBudget = 0;
    const events: WorkerEvent[] = [];
    const adapters: ScriptedAdapter[] = [];
    await expect(
      engine(
        [],
        adapters,
      )(context(backend, PAYLOAD, new AbortController().signal, events)),
    ).rejects.toMatchObject({ code: "AI_BUDGET_EXHAUSTED" });
    expect(adapters.flatMap((a) => a.requests)).toHaveLength(0);
    expect(events.map((e) => e.eventType)).toContain("ai.budget_exhausted");
    expect(
      [...backend.tasks.values()].filter((t) => t.state === "SUCCEEDED"),
    ).toHaveLength(0);
  });

  it("propagates cancellation to the child crawl job", async () => {
    const backend = new FakeBackend();
    backend.crawlState = "RUNNING";
    const controller = new AbortController();
    const events: WorkerEvent[] = [];
    const ctx = context(backend, PAYLOAD, controller.signal, events);
    const realGet = backend.getJob.bind(backend);
    backend.getJob = async (id: string) => {
      controller.abort("cancel");
      return realGet(id);
    };
    await expect(engine()(ctx)).rejects.toBeDefined();
    expect(backend.children[0]?.cancelled).toBe(true);
  });

  it("refuses to run without a usable provider", async () => {
    const backend = new FakeBackend();
    const original = backend.workerRequest.bind(backend);
    backend.workerRequest = async (method, path, w, c, body) =>
      path.endsWith("/config")
        ? {
            status: 200,
            body: {
              projectId: PROJECT,
              jobId: JOB,
              providers: [],
              fallbackEnabled: false,
              maxParallelAgents: 2,
              agentOverrides: {},
            },
          }
        : original(method, path, w, c, body);
    const events: WorkerEvent[] = [];
    await expect(
      engine()(context(backend, PAYLOAD, new AbortController().signal, events)),
    ).rejects.toMatchObject({
      code: "NO_AI_PROVIDER",
    });
    expect(events.map((e) => e.eventType)).toContain(
      "orchestrator.no_provider",
    );
  });
});
