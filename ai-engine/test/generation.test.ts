import type { Job, WorkerEvent } from "@qai/contracts";
import {
  BackendClient,
  createLogger,
  type JobContext,
} from "@qai/worker-runtime";
import { describe, expect, it } from "vitest";
import { ProviderRegistry } from "../src/gateway/gateway.js";
import type { ProviderAdapter, ProviderRequest } from "../src/gateway/types.js";
import {
  generationHandler,
  mapAgentOutput,
  selectAgents,
} from "../src/generation/handler.js";
import { evidenceDrafts, selectDrafts } from "../src/generation/rules.js";
import type { Draft, GenerationContext } from "../src/generation/types.js";
import { FakeClock, ScriptedAdapter, answer, provider } from "./helpers.js";

const PROJECT = "01936b1e-7a3c-7cc2-9b1e-00000000000a";
const JOB = "01936b1e-7a3c-7cc2-9b1e-00000000000b";
const MODULE = "01936b1e-7a3c-7cc2-9b1e-0000000000a1";
const PAGE = "01936b1e-7a3c-7cc2-9b1e-0000000000b1";
const ADMIN_PAGE = "01936b1e-7a3c-7cc2-9b1e-0000000000b2";
const FIELD = "01936b1e-7a3c-7cc2-9b1e-0000000000c1";
const TAB = "01936b1e-7a3c-7cc2-9b1e-0000000000c2";
const PANEL = "01936b1e-7a3c-7cc2-9b1e-0000000000c3";
const ENDPOINT = "01936b1e-7a3c-7cc2-9b1e-0000000000d1";
const STORY = "01936b1e-7a3c-7cc2-9b1e-0000000000e1";
const AC = "01936b1e-7a3c-7cc2-9b1e-0000000000e2";
const OP = "01936b1e-7a3c-7cc2-9b1e-0000000000e3";
const RULE = "01936b1e-7a3c-7cc2-9b1e-0000000000e4";

function sampleContext(
  over: Partial<GenerationContext["request"]> = {},
): GenerationContext {
  return {
    jobId: JOB,
    request: { useAi: false, ...over },
    maxCases: 200,
    modules: [{ id: MODULE, name: "Inventory", path: "inventory" }],
    pages: [
      {
        id: PAGE,
        moduleId: MODULE,
        routeKey: "/inventory",
        title: "Inventory",
        headings: ["Products"],
        breadcrumbs: ["Inventory"],
        access: [{ role: "admin", access: "VISIBLE", httpStatus: 200 }],
      },
      {
        id: ADMIN_PAGE,
        moduleId: MODULE,
        routeKey: "/inventory/settings",
        title: "Settings",
        headings: [],
        breadcrumbs: [],
        access: [
          { role: "admin", access: "VISIBLE", httpStatus: 200 },
          { role: "viewer", access: "DENIED", httpStatus: 403 },
          { role: "anonymous", access: "LOGIN_REDIRECT" },
        ],
      },
    ],
    elements: [
      {
        id: FIELD,
        pageId: PAGE,
        kind: "INPUT",
        name: "Search",
        locator: "getByRole('searchbox')",
        attributes: { type: "search", required: true, maxlength: "50" },
      },
      {
        id: TAB,
        pageId: PAGE,
        kind: "TAB",
        name: "Archived",
        locator: "getByRole('tab', { name: 'Archived' })",
      },
      {
        id: PANEL,
        pageId: PAGE,
        kind: "TABLE",
        name: "Archived products",
        locator: "getByRole('table')",
        revealedBy: "getByRole('tab', { name: 'Archived' })",
      },
    ],
    endpoints: [
      {
        id: ENDPOINT,
        method: "GET",
        route: "/api/products",
        statuses: [200, 304],
        contentType: "application/json",
        responseShape: { name: "string", id: "number" },
        blocked: false,
        pageIds: [PAGE],
      },
      {
        id: "01936b1e-7a3c-7cc2-9b1e-0000000000d2",
        method: "POST",
        route: "/api/products",
        statuses: [201],
        blocked: true,
      },
    ],
    requirements: [
      {
        id: STORY,
        key: "REQ-1",
        kind: "USER_STORY",
        title: "As a buyer I want to search",
        status: "APPROVED",
      },
      {
        id: AC,
        key: "REQ-2",
        kind: "ACCEPTANCE_CRITERION",
        parentId: STORY,
        title: "Given products exist",
        body: "Given products exist\nWhen I search by name\nThen matching products are listed",
        status: "APPROVED",
        moduleId: MODULE,
      },
      {
        id: OP,
        key: "REQ-3",
        kind: "API_OPERATION",
        title: "DELETE /api/products/{id}",
        body: "Parameters: id (path, required)\nResponses: 204 Deleted; 404 Not found",
        status: "APPROVED",
      },
      {
        id: RULE,
        key: "REQ-4",
        kind: "BUSINESS_RULE",
        title: "Orders over 500 need approval",
        status: "APPROVED",
      },
    ],
    testCases: [],
    truncated: false,
  };
}

const titles = (d: Draft[]): string[] => d.map((x) => x.content.title);

describe("evidence rules", () => {
  it("are deterministic: the same evidence yields identical drafts", () => {
    const a = evidenceDrafts(sampleContext());
    const b = evidenceDrafts(structuredClone(sampleContext()));
    expect(JSON.stringify(a)).toBe(JSON.stringify(b));
    // Input order does not matter either.
    const shuffled = sampleContext();
    shuffled.pages.reverse();
    shuffled.elements.reverse();
    shuffled.requirements.reverse();
    expect(JSON.stringify(evidenceDrafts(shuffled))).toBe(JSON.stringify(a));
  });

  it("cite evidence and separate observed facts from inferred behaviour", () => {
    const { drafts, gaps } = evidenceDrafts(sampleContext());
    expect(titles(drafts)).toEqual([
      "Inventory page renders its title and headings",
      "Settings page renders its title and headings",
      "Settings requires a session",
      "viewer cannot open Settings",
      "Archived reveals Archived products on Inventory",
      "Search is required on Inventory",
      "Search boundaries on Inventory",
      "GET /api/products responds successfully",
      "REQ-2 Given products exist",
      "DELETE /api/products/{id} responds as documented",
    ]);
    for (const d of drafts)
      expect(d.content.evidenceRefs.length).toBeGreaterThan(0);
    const required = drafts.find((d) =>
      d.content.title.startsWith("Search is required"),
    )!;
    expect(required.content.expectedResults.map((e) => e.basis)).toEqual([
      "OBSERVED",
      "INFERRED",
    ]);
    expect(required.content.environmentRestrictions).toContain(
      "non-production",
    );
    expect(required.content.assumptions.length).toBeGreaterThan(0);
    const denied = drafts.find((d) => d.content.subcategory === "PERMISSION")!;
    expect(denied.content.requiredRole).toBe("viewer");
    expect(denied.content.steps[0]?.expected).toContain("403");
    const ac = drafts.find((d) => d.content.title.startsWith("REQ-2"))!;
    expect(ac.content.preconditions).toEqual(["products exist"]);
    expect(ac.content.expectedResults).toEqual([
      { text: "matching products are listed", basis: "DOCUMENTED" },
    ]);
    expect(ac.content.evidenceRefs).toEqual([{ kind: "REQUIREMENT", id: AC }]);
    const op = drafts.find((d) => d.content.title.startsWith("DELETE"))!;
    expect(op.content.mutationRisk).toBe("DESTRUCTIVE");
    expect(op.content.expectedResults[0]?.text).toContain("204, 404");
    // The blocked POST endpoint is never turned into a case; nothing claims observed behaviour for it.
    expect(titles(drafts).some((t) => t.startsWith("POST"))).toBe(false);
    expect(gaps).toEqual([
      "REQ-4: business rule needs a case designed by an agent or a person (no observable steps)",
    ]);
  });

  it("report a story without acceptance criteria as a gap", () => {
    const ctx = sampleContext();
    ctx.requirements = ctx.requirements.filter((r) => r.kind === "USER_STORY");
    expect(evidenceDrafts(ctx).gaps[0]).toContain(
      "REQ-1: user story without acceptance criteria",
    );
  });

  it("read one-line Given/When/Then criteria without splitting prose", () => {
    const ctx = sampleContext();
    const ac = ctx.requirements.find((r) => r.id === AC)!;
    const forms = [
      "Given a cart with items When I pay and confirm Then the order confirmation page is shown",
      "Given a cart with items, when I pay and confirm, then the order confirmation page is shown",
    ];
    for (const line of forms) {
      ac.title = line;
      ac.body = line;
      const { drafts, gaps } = evidenceDrafts(ctx);
      const d = drafts.find((x) => x.content.intent === "ac REQ-2")!;
      expect(d.content.preconditions).toEqual(["a cart with items"]);
      expect(d.content.steps).toEqual([
        {
          action: "I pay and confirm",
          expected: "the order confirmation page is shown",
          basis: "DOCUMENTED",
        },
      ]);
      expect(gaps.some((g) => g.startsWith("REQ-2"))).toBe(false);
    }
  });

  it("are filtered by category, scenario type and the case limit", () => {
    const ctx = sampleContext();
    const all = evidenceDrafts(ctx).drafts;
    expect(
      selectDrafts(all, { categories: ["SECURITY"] }, 100).map(
        (d) => d.content.subcategory,
      ),
    ).toEqual(["SESSION", "PERMISSION"]);
    expect(
      selectDrafts(all, { scenarioTypes: ["BOUNDARY_VALUE"] }, 100),
    ).toHaveLength(1);
    expect(selectDrafts(all, {}, 3)).toHaveLength(3);
  });
});

describe("design agents", () => {
  it("are selected from the request or from the evidence", () => {
    expect(selectAgents(sampleContext())).toEqual([
      "ui-rendering-design",
      "ui-functionality-design",
      "api-test-design",
      "e2e-workflow-design",
    ]);
    expect(
      selectAgents(sampleContext({ categories: ["SECURITY", "VISUAL"] })),
    ).toEqual(["security-test-design", "visual-regression-design"]);
    expect(
      selectAgents(
        sampleContext({ agents: ["api-test-design", "test-design"] }),
      ),
    ).toEqual(["api-test-design"]);
  });

  it("outputs are mapped without inventing modules or references", () => {
    const drafts = mapAgentOutput(
      "api-test-design",
      {
        drafts: [
          {
            ...DRAFT,
            moduleId: "01936b1e-7a3c-7cc2-9b1e-0000000000ff",
            evidenceRefs: [
              { kind: "API_ENDPOINT", id: ENDPOINT },
              { kind: "PAGE", id: "not-a-uuid" },
            ],
          },
        ],
        gaps: [],
      },
      sampleContext(),
    );
    expect(drafts[0]?.moduleId).toBeUndefined();
    expect(drafts[0]?.content.evidenceRefs).toEqual([
      { kind: "API_ENDPOINT", id: ENDPOINT },
    ]);
    expect(drafts[0]?.content.requiredRole).toBeUndefined();
    expect(drafts[0]?.content.steps[0]).toEqual({
      action: "Send GET /api/products",
    });
    expect(drafts[0]?.agent).toBe("api-test-design");
  });
});

const DRAFT = {
  title: "Products list returns JSON",
  description: "",
  intent: "",
  moduleId: MODULE,
  category: "API",
  subcategory: "POSITIVE",
  priority: "P2",
  severity: "MINOR",
  tags: [],
  preconditions: [],
  testData: [],
  steps: [
    { action: "Send GET /api/products", expected: "", basis: "UNKNOWN" },
    { action: "Read the body", expected: "A JSON list", basis: "OBSERVED" },
  ],
  expectedResults: [{ text: "Status 200", basis: "OBSERVED" }],
  evidenceRefs: [{ kind: "API_ENDPOINT", id: ENDPOINT }],
  requiredRole: "",
  environmentRestrictions: [],
  mutationRisk: "NONE",
  automationFeasibility: "AUTOMATABLE",
  confidence: "HIGH",
  dependencies: [],
  assumptions: [],
};

/** In-memory stand-in for the backend's internal generation and AI endpoints. */
class FakeBackend extends BackendClient {
  batches: Draft[][] = [];
  providers: unknown[] = [];
  configCalls = 0;
  tasks = new Map<string, Record<string, unknown>>();

  constructor(private readonly ctx: GenerationContext) {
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
    if (path === `/internal/v1/generation/jobs/${JOB}/context`)
      return { status: 200, body: this.ctx };
    if (path === `/internal/v1/generation/jobs/${JOB}/drafts`) {
      const drafts = (body as { drafts: Draft[] }).drafts;
      expect(drafts.length).toBeLessThanOrEqual(100);
      this.batches.push(drafts);
      return {
        status: 200,
        body: {
          outcomes: [],
          totals: {
            created: drafts.length,
            updated: 0,
            unchanged: 0,
            duplicate: 0,
            proposed: 0,
            invalid: 0,
          },
        },
      };
    }
    const rel = path.replace(`/internal/v1/ai/jobs/${JOB}`, "");
    if (path.startsWith("/internal/v1/credentials/"))
      return { status: 200, body: { secret: "sk-test-generation-0000000000" } }; // secret-scan:allow
    if (rel === "/config") {
      this.configCalls++;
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
    }
    if (rel.startsWith("/reuse")) return { status: 404, body: undefined };
    if (rel.startsWith("/cache/")) return { status: 404, body: undefined };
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
    type: "generation.test-cases",
    queue: "ai",
    state: "RUNNING",
    priority: 5,
    attempt: 1,
    maxAttempts: 3,
    correlationId: "corr-12345678",
    payload: {},
    projectId: PROJECT,
    cancelRequested: false,
    pauseRequested: false,
    createdAt: "2026-12-10T10:00:00Z",
    updatedAt: "2026-12-10T10:00:00Z",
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

function handler() {
  return generationHandler({
    registry: new ProviderRegistry(new FakeClock()),
    clock: new FakeClock(),
    adapterFactory: (adapter): ProviderAdapter =>
      new ScriptedAdapter(adapter, [], async (req: ProviderRequest) =>
        answer(
          req.outputSchema?.name === "TestCaseDraftsOutput"
            ? { drafts: [DRAFT], gaps: [] }
            : {},
        ),
      ),
  });
}

describe("generation handler", () => {
  it("submits evidence-rule drafts without AI when useAi is false", async () => {
    const backend = new FakeBackend(sampleContext());
    const events: WorkerEvent[] = [];
    const res = await handler()(jobContext(backend, events));
    expect(res.outcome).toBe("SUCCEEDED");
    expect(backend.configCalls).toBe(0);
    expect(
      backend.batches.flat().every((d) => d.agent === "evidence-rules"),
    ).toBe(true);
    expect((res.result as { totals: { created: number } }).totals.created).toBe(
      10,
    );
    expect(events.map((e) => e.eventType)).toEqual([
      "generation.started",
      "generation.rules_finished",
      "generation.finished",
    ]);
  });

  it("splits large runs into batches of at most 100 drafts", async () => {
    const ctx = sampleContext();
    ctx.pages = Array.from({ length: 150 }, (_, i) => ({
      id: `01936b1e-7a3c-7cc2-9b1e-${String(i).padStart(12, "0")}`,
      moduleId: MODULE,
      routeKey: `/p/${String(i).padStart(3, "0")}`,
      title: `Page ${i}`,
      headings: [],
      breadcrumbs: [],
      access: [],
    }));
    ctx.elements = [];
    const backend = new FakeBackend(ctx);
    await handler()(jobContext(backend, []));
    expect(backend.batches.map((b) => b.length)).toEqual([100, 53]);
  });

  it("continues with evidence rules when no AI provider is usable", async () => {
    const backend = new FakeBackend(sampleContext({ useAi: true }));
    const events: WorkerEvent[] = [];
    const res = await handler()(jobContext(backend, events));
    expect(res.outcome).toBe("SUCCEEDED");
    expect((res.result as { ai: string }).ai).toBe("NO_PROVIDER");
    expect(
      events.some(
        (e) => e.eventType === "generation.ai_skipped" && e.severity === "WARN",
      ),
    ).toBe(true);
  });

  it("runs the selected design agents and submits their drafts", async () => {
    const backend = new FakeBackend(
      sampleContext({ useAi: true, agents: ["api-test-design"] }),
    );
    backend.providers = [provider("alpha")];
    const events: WorkerEvent[] = [];
    const res = await handler()(jobContext(backend, events));
    expect(res.outcome).toBe("SUCCEEDED");
    const fromAgent = backend.batches
      .flat()
      .filter((d) => d.agent === "api-test-design");
    expect(fromAgent).toHaveLength(1);
    expect(fromAgent[0]?.moduleId).toBe(MODULE);
    expect(backend.tasks.get("api-test-design")?.["state"]).toBe("SUCCEEDED");
    expect((res.result as { agents: unknown[] }).agents).toEqual([
      { agent: "api-test-design", state: "SUCCEEDED", drafts: 1 },
    ]);
  });
});
