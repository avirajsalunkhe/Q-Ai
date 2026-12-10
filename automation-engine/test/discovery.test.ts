import { createHash, randomBytes, randomUUID } from "node:crypto";
import { existsSync } from "node:fs";
import {
  ContractValidator,
  type DiscoveryContext,
  type ExplorationReport,
  type Job,
  type PageObservation,
  type WorkerEvent,
} from "@qai/contracts";
import {
  BackendClient,
  createLogger,
  type JobContext,
} from "@qai/worker-runtime";
import { chromium, firefox, webkit } from "playwright";
import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { startDemoApp, type DemoApp } from "../../samples/demo-app/server.mjs";
import { BrowserPool } from "../src/browser/pool.js";
import { discoveryHandler } from "../src/discovery/explorer.js";

// Real browsers against the controlled sample app (samples/demo-app). Each engine's tests are skipped — not faked —
// when its browser binary is not installed. The backend is a contract-validating stand-in; the real endpoints have
// their own integration tests (backend DiscoveryIT) and the full stack runs in scripts/smoke-test.mjs.
const installed = {
  CHROMIUM: existsSync(chromium.executablePath()),
  FIREFOX: existsSync(firefox.executablePath()),
  WEBKIT: existsSync(webkit.executablePath()),
};
const validator = new ContractValidator();
const SCHEMA = "discovery.schema.json";

const secret = (): string => randomBytes(12).toString("base64url");
const users = {
  admin: { password: secret(), role: "admin" as const },
  viewer: { password: secret(), role: "viewer" as const },
  guarded: {
    password: secret(),
    role: "admin" as const,
    otp: String(100000 + (randomBytes(3).readUIntBE(0, 3) % 900000)),
  },
};

let app: DemoApp;
let pool: BrowserPool;

beforeAll(async () => {
  app = await startDemoApp({ users });
  pool = new BrowserPool({
    maxContexts: 4,
    allowHeaded: false,
    idleCloseMs: 60_000,
    navigationTimeoutMs: 15_000,
    actionTimeoutMs: 3_000,
  });
});

afterAll(async () => {
  await pool.closeAll();
  await app.close();
});

interface Profile {
  kind:
    | "USERNAME_PASSWORD"
    | "STORAGE_STATE"
    | "MANUAL_BROWSER"
    | "COOKIE_SESSION"
    | "TOKEN";
  name: string;
  appRole?: string;
  credential?: { kind: string; username?: string; secret: string };
}

/** Stand-in for the backend's internal discovery endpoints: validates every body against the contracts. */
class DiscoveryBackend extends BackendClient {
  readonly pages: PageObservation[] = [];
  readonly evidence: Array<{ kind: string; content: Buffer }> = [];
  readonly reveals: string[] = [];
  completed?: Record<string, unknown>;
  private readonly credentialId = randomUUID();
  private readonly modules = new Map<string, string>();

  constructor(private readonly profile?: Profile) {
    super({
      baseUrl: "http://backend.invalid",
      internalToken: "unused",
      timeoutMs: 1000,
    });
  }

  override async checkUrl(
    _p: string,
    url: string,
  ): Promise<{ allowed: boolean; reason?: string }> {
    return new URL(url).origin === app.url
      ? { allowed: true }
      : { allowed: false, reason: "not allowlisted" };
  }

  override async workerRequest(
    method: "GET" | "POST" | "PUT",
    path: string,
    _w: string,
    _c: string,
    body?: unknown,
  ): Promise<{ status: number; body: unknown }> {
    if (path.endsWith("/reveal")) {
      this.reveals.push(path);
      return {
        status: 200,
        body: {
          credentialId: this.credentialId,
          secretVersion: 1,
          ...this.profile!.credential,
        },
      };
    }
    const tail = path.replace(/^\/internal\/v1\/discovery\/jobs\/[^/]+/, "");
    if (method === "GET" && tail === "/context") {
      const ctx: DiscoveryContext = {
        explorationId: randomUUID(),
        projectId: PROJECT,
        environment: {
          id: randomUUID(),
          name: "QA",
          kind: "QA",
          baseUrl: app.url,
        },
        mutationAllowed: false,
        denyPatterns: ["/reports/settings"],
      };
      if (this.profile) {
        ctx.authProfile = {
          id: randomUUID(),
          name: this.profile.name,
          kind: this.profile.kind,
          appRole: this.profile.appRole ?? null,
          loginUrl: `${app.url}/login`,
          requiresInteraction: this.profile.kind === "MANUAL_BROWSER",
          settings: {},
          ...(this.profile.credential
            ? { credentialId: this.credentialId }
            : {}),
        };
      }
      return {
        status: 200,
        body: validator.assert(SCHEMA, ctx, "DiscoveryContext"),
      };
    }
    if (tail === "/evidence") {
      const up = body as {
        kind: string;
        contentBase64: string;
        sha256: string;
      };
      validator.assert(SCHEMA, up, "EvidenceUpload");
      const content = Buffer.from(up.contentBase64, "base64");
      expect(createHash("sha256").update(content).digest("hex")).toBe(
        up.sha256,
      );
      this.evidence.push({ kind: up.kind, content });
      return {
        status: 200,
        body: {
          evidenceId: randomUUID(),
          sha256: up.sha256,
          deduplicated: false,
        },
      };
    }
    if (tail === "/pages") {
      const batch = validator.assert<{ pages: PageObservation[] }>(
        SCHEMA,
        body,
        "PageBatch",
      );
      this.pages.push(...batch.pages);
      const resolved = batch.pages.map((p) => {
        const trail = p.breadcrumbs
          .filter((b) => b.label !== "Home")
          .map((b) => b.label);
        const path = trail.length ? trail : p.navPath.map((n) => n.label);
        const modulePath =
          path.length && p.access === "VISIBLE" ? path.join(" > ") : null;
        let moduleId: string | null = null;
        let created = 0;
        if (modulePath) {
          moduleId = this.modules.get(modulePath) ?? null;
          if (!moduleId) {
            moduleId = randomUUID();
            this.modules.set(modulePath, moduleId);
            created = 1;
          }
        }
        return {
          key: p.key,
          pageId: randomUUID(),
          moduleId,
          modulePath,
          moduleName: path[path.length - 1] ?? null,
          pageCreated: true,
          modulesCreated: created,
          modulesMoved: 0,
        };
      });
      return {
        status: 200,
        body: validator.assert(SCHEMA, { pages: resolved }, "ResolvedPages"),
      };
    }
    if (tail === "/complete") {
      this.completed = (body as { stats: Record<string, unknown> }).stats;
      return { status: 204, body: undefined };
    }
    throw new Error(`unexpected ${method} ${path}`);
  }
}

const PROJECT = "01936b1e-7a3c-7cc2-9b1e-00000000000a";

function jobCtx(
  payload: Record<string, unknown>,
  backend: BackendClient,
  events: WorkerEvent[],
  signal = new AbortController().signal,
): JobContext {
  const job: Job = {
    id: randomUUID(),
    type: "exploration.discover",
    queue: "automation",
    state: "RUNNING",
    priority: 5,
    attempt: 1,
    maxAttempts: 1,
    correlationId: "corr-12345678",
    payload,
    projectId: PROJECT,
    cancelRequested: false,
    pauseRequested: false,
    createdAt: "2026-12-10T10:00:00Z",
    updatedAt: "2026-12-10T10:00:00Z",
  };
  return {
    job,
    correlationId: job.correlationId,
    workerId: "worker-test",
    backend,
    signal,
    logger: createLogger("test", "silent"),
    reportProgress: () => undefined,
    emitEvent: async (e) => void events.push(e),
  };
}

const admin: Profile = {
  kind: "USERNAME_PASSWORD",
  name: "QA admin",
  appRole: "admin",
  credential: {
    kind: "USERNAME_PASSWORD",
    username: "admin",
    secret: users.admin.password,
  },
};
const viewer: Profile = {
  kind: "USERNAME_PASSWORD",
  name: "QA viewer",
  appRole: "viewer",
  credential: {
    kind: "USERNAME_PASSWORD",
    username: "viewer",
    secret: users.viewer.password,
  },
};

function request(extra: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    environmentId: randomUUID(),
    url: `${app.url}/`,
    maxPages: 25,
    maxDepth: 3,
    maxRunSeconds: 120,
    concurrency: 2,
    captureScreenshots: true,
    ...extra,
  };
}

async function discover(
  profile: Profile | undefined,
  payload: Record<string, unknown>,
  events: WorkerEvent[] = [],
  signal?: AbortSignal,
) {
  const backend = new DiscoveryBackend(profile);
  const res = await discoveryHandler({ pool })(
    jobCtx(payload, backend, events, signal),
  );
  return {
    report: res.result as unknown as ExplorationReport,
    outcome: res.outcome,
    backend,
    events,
  };
}

const paths = (r: ExplorationReport): string[] =>
  r.pages.map((p) => new URL(p.url).pathname).sort();

describe.skipIf(!installed.CHROMIUM)(
  "discovery on Chromium (sample app)",
  () => {
    let admin1: Awaited<ReturnType<typeof discover>>;

    beforeAll(async () => {
      const before = app.stats.mutations;
      admin1 = await discover(admin, request({ moduleName: "Inventory" }));
      expect(app.stats.mutations - before).toBe(0);
    }, 180_000);

    it("signs in, maps nested modules from navigation and breadcrumbs, one page per route", () => {
      const { report } = admin1;
      expect(report.auth.status).toBe("SIGNED_IN");
      expect(report.mode).toBe("READ_ONLY");
      const visited = paths(report);
      for (const p of [
        "/",
        "/inventory",
        "/inventory/products",
        "/inventory/warehouses",
        "/reports",
        "/admin",
        "/admin/users",
        "/admin/settings",
      ]) {
        expect(visited).toContain(p);
      }
      // Five product links, one detail page: the route template /inventory/products/{id} is visited once.
      expect(
        visited.filter((p) => /^\/inventory\/products\/\d+$/.test(p)),
      ).toHaveLength(1);
      expect(new Set(visited).size).toBe(visited.length);
      const modulePaths = report.modules.map((m) => m.path);
      expect(modulePaths).toEqual(
        expect.arrayContaining([
          "Inventory > Products",
          "Inventory > Warehouses",
          "Administration > Users",
          "Administration > Settings",
        ]),
      );
      expect(new Set(modulePaths).size).toBe(modulePaths.length);
      expect(report.requestedModule?.name).toBe("Inventory");
      expect(report.coverage.status).not.toBe("NONE");
      expect(report.coverage.statement).toContain("not complete");
    });

    it("never follows or clicks state-changing actions and blocks writes", () => {
      const { report } = admin1;
      expect(app.stats.mutationLog).toEqual([]);
      const blocked = report.blockedActions
        .map((b) => `${b.kind} ${b.target} (${b.reason})`)
        .join("\n");
      expect(blocked).toMatch(/NAVIGATION Sign out/);
      expect(blocked).toMatch(/NAVIGATION Reset demo data/);
      expect(blocked).toMatch(/CLICK Delete/);
      expect(blocked).toMatch(/CLICK Approve/);
      expect(blocked).toMatch(/CLICK Disable all users/);
      expect(blocked).toMatch(/FORM_SUBMIT Save settings/);
      expect(blocked).toMatch(/DOWNLOAD Download CSV/);
      expect(blocked).toMatch(/not clicked: unlabelled control/);
      expect(paths(report)).not.toContain("/reports/settings"); // environment deny pattern
      expect(report.stats.revealClicks).toBeGreaterThan(0);
    });

    it("records components, validation attributes and API shapes without values", () => {
      const { report, backend } = admin1;
      const products = backend.pages.find(
        (p) => new URL(p.url).pathname === "/inventory/products",
      );
      expect(products).toBeDefined();
      const sku = products!.elements.find(
        (e) => e.kind === "INPUT" && e.attributes?.["name"] === "sku",
      );
      expect(sku?.attributes).toMatchObject({
        required: true,
        pattern: "[A-Z]{3}-\\d{4}",
        inDialog: true,
      });
      expect(products!.elements.some((e) => e.kind === "TABLE")).toBe(true);
      expect(products!.elements.some((e) => e.kind === "PAGINATION")).toBe(
        true,
      );
      expect(products!.elements.some((e) => e.kind === "FILTER")).toBe(true);
      expect(products!.elements.some((e) => e.safety === "REVEAL")).toBe(true);
      const detail = backend.pages.find((p) =>
        /^\/inventory\/products\/\d+$/.test(new URL(p.url).pathname),
      );
      expect(
        detail!.elements.filter((e) => e.kind === "TAB").length,
      ).toBeGreaterThanOrEqual(2);
      expect(detail!.elements.some((e) => e.revealedBy)).toBe(true);
      const api = report.apis.find(
        (a) => a.method === "GET" && a.route === "/api/products",
      );
      expect(api?.statuses).toContain(200);
      const call = products!.apiCalls.find((c) =>
        c.url.endsWith("/api/products"),
      );
      expect(call?.responseShape).toMatchObject({
        page: "number",
        total: "number",
        items: [{ name: "string" }],
      });
      expect(report.apis.some((a) => a.method === "POST" && a.blocked)).toBe(
        true,
      );
      const all = JSON.stringify([report, backend.pages]);
      expect(all).not.toContain("acme.example");
      expect(all).not.toContain(users.admin.password);
    });

    it("captures redacted, hash-verified evidence", () => {
      const { report, backend } = admin1;
      const kinds = new Set(backend.evidence.map((e) => e.kind));
      for (const k of [
        "SCREENSHOT",
        "DOM_SNAPSHOT",
        "ACCESSIBILITY_TREE",
        "NETWORK_LOG",
      ])
        expect(kinds).toContain(k);
      const png = backend.evidence.find(
        (e) => e.kind === "SCREENSHOT",
      )!.content;
      expect(png.subarray(1, 4).toString("ascii")).toBe("PNG");
      const text = backend.evidence
        .filter((e) => e.kind !== "SCREENSHOT")
        .map((e) => e.content.toString("utf8"))
        .join("\n");
      expect(text).not.toMatch(/[\w.]+@acme\.example/);
      expect(text).not.toContain("555-0199");
      expect(text).not.toMatch(/content="/); // the CSRF meta tag keeps its name, never its value
      expect(report.stats.evidence).toBe(backend.evidence.length);
      expect(report.pages.every((p) => p.evidenceIds.length > 0)).toBe(true);
      expect(backend.completed?.["pagesVisited"]).toBe(
        report.stats.pagesVisited,
      );
    });

    it("runs roles in isolated contexts: the viewer sees no administration and gets access denied", async () => {
      const [v, denied] = await Promise.all([
        discover(viewer, request({ maxPages: 10 })),
        discover(
          viewer,
          request({ url: `${app.url}/admin/users`, maxPages: 1 }),
        ),
      ]);
      expect(paths(v.report).some((p) => p.startsWith("/admin"))).toBe(false);
      expect(denied.report.pages[0]?.access).toBe("DENIED");
      expect(denied.report.coverage.status).toBe("NONE");
      expect(pool.openBrowsers).toBe(1); // one shared Chromium process, separate contexts
      expect(pool.inUse).toBe(0);
    }, 180_000);

    it("stops at MFA instead of bypassing it", async () => {
      const events: WorkerEvent[] = [];
      const guarded: Profile = {
        kind: "USERNAME_PASSWORD",
        name: "MFA user",
        credential: {
          kind: "USERNAME_PASSWORD",
          username: "guarded",
          secret: users.guarded.password,
        },
      };
      await expect(discover(guarded, request(), events)).rejects.toMatchObject({
        code: "AUTH_MFA_REQUIRED",
      });
      expect(events.map((e) => e.eventType)).toContain(
        "auth.challenge_detected",
      );
      expect(pool.inUse).toBe(0);
    }, 60_000);

    it("reuses a valid stored session and rejects an expired one", async () => {
      const state = await capturedState();
      const ok = await discover(
        {
          kind: "STORAGE_STATE",
          name: "stored",
          credential: { kind: "STORAGE_STATE", secret: state },
        },
        request({ maxPages: 2 }),
      );
      expect(ok.report.auth.status).toBe("SESSION_VALID");
      const stale = JSON.stringify({
        cookies: [
          {
            name: "demo_sid",
            value: "0".repeat(32),
            domain: "127.0.0.1",
            path: "/",
            expires: -1,
            httpOnly: true,
            secure: false,
            sameSite: "Lax",
          },
        ],
        origins: [],
      });
      await expect(
        discover(
          {
            kind: "STORAGE_STATE",
            name: "stale",
            credential: { kind: "STORAGE_STATE", secret: stale },
          },
          request({ maxPages: 2 }),
        ),
      ).rejects.toMatchObject({ code: "AUTH_SESSION_EXPIRED" });
    }, 120_000);

    it("refuses a manual sign-in on a worker that cannot show a browser", async () => {
      await expect(
        discover({ kind: "MANUAL_BROWSER", name: "manual" }, request()),
      ).rejects.toMatchObject({ code: "MANUAL_SIGN_IN_UNAVAILABLE" });
    });

    it("cancels promptly and releases the browser context", async () => {
      const mutationsBefore = app.stats.mutations;
      const controller = new AbortController();
      const events: WorkerEvent[] = [];
      const started = Date.now();
      const run = discover(
        admin,
        request({ maxPages: 50 }),
        events,
        controller.signal,
      );
      const timer = setInterval(() => {
        if (events.some((e) => e.eventType === "exploration.page_discovered"))
          controller.abort("cancel");
      }, 50);
      await expect(run).rejects.toMatchObject({ code: "CANCELLED" });
      clearInterval(timer);
      expect(Date.now() - started).toBeLessThan(60_000);
      expect(pool.inUse).toBe(0);
      expect(app.stats.mutations - mutationsBefore).toBe(0);
    }, 90_000);

    it("emulates mobile devices and runs anonymously against a public start page", async () => {
      const { report } = await discover(
        undefined,
        request({ url: `${app.url}/login`, device: "MOBILE", maxPages: 2 }),
      );
      expect(report.device).toBe("MOBILE");
      expect(report.auth.status).toBe("ANONYMOUS");
      expect(report.pages[0]?.access).toBe("VISIBLE");
    }, 60_000);
  },
);

describe.each(["FIREFOX", "WEBKIT"] as const)("discovery on %s", (engine) => {
  it.skipIf(!installed[engine])(
    "signs in and maps pages headless without writes",
    async () => {
      const before = app.stats.mutations;
      const { report } = await discover(
        admin,
        request({ browser: engine, maxPages: 4, maxDepth: 1, concurrency: 1 }),
      );
      expect(report.browser).toBe(engine);
      expect(report.auth.status).toBe("SIGNED_IN");
      expect(report.stats.pagesVisited).toBeGreaterThanOrEqual(3);
      expect(app.stats.mutations - before).toBe(0);
    },
    120_000,
  );
});

async function capturedState(): Promise<string> {
  const browser = await chromium.launch();
  try {
    const context = await browser.newContext();
    // Test helper sign-in: only the login POST may write (the dashboard's tracker must not count as a mutation).
    await context.route("**/*", (r) =>
      r.request().method() === "GET" || new URL(r.request().url()).pathname === "/login" ? r.continue() : r.abort(),
    );
    const page = await context.newPage();
    await page.goto(`${app.url}/login`);
    await page.fill("#username", "admin");
    await page.fill("#password", users.admin.password);
    await Promise.all([
      page.waitForURL(`${app.url}/`),
      page.click("#login-submit"),
    ]);
    return JSON.stringify(await context.storageState());
  } finally {
    await browser.close();
  }
}

