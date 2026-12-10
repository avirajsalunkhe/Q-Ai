import { createHash, randomBytes, randomUUID } from "node:crypto";
import { existsSync } from "node:fs";
import http from "node:http";
import type { AddressInfo } from "node:net";
import os from "node:os";
import {
  ContractValidator,
  type ExecutionContext,
  type ExecutionInventoryReport,
  type ExecutionShardFinish,
  type ExecutionTestReport,
  type Job,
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
import { dockerReady } from "../src/execution/executor.js";
import { executionReportHandler } from "../src/execution/report.js";
import { executionRunHandler } from "../src/execution/run.js";
import { frameworkFiles } from "../src/scripts/templates.js";

// Real test execution: generated-style specs run in real browsers against the controlled sample app. The backend is
// a contract-validating stand-in (the real endpoints are covered by backend ExecutionIT and scripts/smoke-test.mjs).
// Engines without an installed browser, a machine without a private IPv4 (the egress policy never allows loopback)
// and a machine without Docker skip the affected tests instead of faking them.
const installed = {
  CHROMIUM: existsSync(chromium.executablePath()),
  FIREFOX: existsSync(firefox.executablePath()),
  WEBKIT: existsSync(webkit.executablePath()),
};
const IMAGE =
  process.env["QAI_EXECUTION_DOCKER_IMAGE"] ??
  "mcr.microsoft.com/playwright:v1.65.2-noble";
const dockerProblem = await dockerReady(IMAGE);
const privateIp = Object.values(os.networkInterfaces())
  .flat()
  .find(
    (a) =>
      a &&
      a.family === "IPv4" &&
      !a.internal &&
      /^(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)/.test(a.address),
  )?.address;
const validator = new ContractValidator();
const SCHEMA = "execution.schema.json";
const PROJECT = randomUUID();
const CASES = {
  pass: randomUUID(),
  fail: randomUUID(),
  flaky: randomUUID(),
  egress: randomUUID(),
  api: randomUUID(),
};

const users = {
  admin: {
    password: randomBytes(12).toString("base64url"),
    role: "admin" as const,
  },
};
let app: DemoApp;
let other: http.Server;
let otherUrl = "";
let pool: BrowserPool;

function spec(): string {
  return `import { test, expect, authState } from "../fixtures/index";

test.describe("dashboard · functionality", () => {
  test.describe("as admin", () => {
    test.use({ storageState: authState("admin") });

    test("TC-1 Dashboard renders", { tag: ["@TC-1"], annotation: [{ type: "testCaseId", description: "${CASES.pass}" }] }, async ({ page }) => {
      await page.goto("/");
      await expect(page.getByRole("heading", { level: 1 })).toHaveText("Dashboard");
    });

    test("TC-2 Dashboard shows a wrong title", { tag: ["@TC-2"], annotation: [{ type: "testCaseId", description: "${CASES.fail}" }] }, async ({ page }) => {
      await page.goto("/");
      await expect(page.getByRole("heading", { level: 1 })).toHaveText("Not the dashboard", { timeout: 1000 });
    });

    test("TC-3 Passes on retry", { tag: ["@TC-3"], annotation: [{ type: "testCaseId", description: "${CASES.flaky}" }] }, async ({ page }, info) => {
      await page.goto("/inventory");
      expect(info.retry).toBe(1);
    });

    test("TC-4 Other origins are blocked", { tag: ["@TC-4"], annotation: [{ type: "testCaseId", description: "${CASES.egress}" }] }, async ({ page }) => {
      const res = await page.goto("${otherUrl}");
      expect(res?.status()).toBe(403);
      await expect(page.locator("body")).toContainText("Blocked by the Q-AI egress policy");
    });

    test("TC-5 API answers through the egress proxy", { tag: ["@TC-5"], annotation: [{ type: "testCaseId", description: "${CASES.api}" }] }, async ({ request }) => {
      const ok = await request.get("/inventory");
      expect(ok.status()).toBe(200);
      const blocked = await request.get("${otherUrl}");
      expect(blocked.status()).toBe(403);
    });
  });
});
`;
}

function slowSpec(n: number): string {
  return `import { test } from "@playwright/test";
test("slow ${n}", async ({ page }) => { await page.setContent("<p>${n}</p>"); await page.waitForTimeout(2500); });
`;
}

function files(
  extra: Record<string, string>,
): { path: string; sha256: string; content: string }[] {
  const all = [
    ...frameworkFiles({ locators: false, api: false, visual: false }).map(
      (f) => ({ path: f.path, content: f.content }),
    ),
    ...Object.entries(extra).map(([path, content]) => ({ path, content })),
  ];
  return all.map((f) => ({
    ...f,
    sha256: createHash("sha256").update(f.content, "utf8").digest("hex"),
  }));
}

/** Stand-in for the backend's internal execution endpoints: validates every body against the contracts. */
class ExecutionBackend extends BackendClient {
  inventory?: ExecutionInventoryReport;
  readonly results: ExecutionTestReport[] = [];
  readonly artifacts: {
    kind: string;
    name: string;
    size: number;
    testKey?: string;
  }[] = [];
  readonly blobs = new Map<string, Buffer>();
  readonly reportFiles: { kind: string; name: string }[] = [];
  finished?: ExecutionShardFinish;
  report?: { ok: boolean; error?: string };
  readonly events: WorkerEvent[] = [];
  private readonly credentialId = randomUUID();

  constructor(
    private readonly ctx: ExecutionContext,
    private readonly repo: { path: string; sha256: string; content: string }[],
  ) {
    super({
      baseUrl: "http://backend.invalid",
      internalToken: "unused",
      timeoutMs: 1000,
    });
    for (const r of ctx.roles)
      if (r.authProfile)
        (r.authProfile as { credentialId?: string }).credentialId =
          this.credentialId;
  }

  override async checkUrl(
    _p: string,
    url: string,
  ): Promise<{ allowed: boolean; reason?: string }> {
    return new URL(url).origin === app.url
      ? { allowed: true }
      : { allowed: false, reason: "not allowlisted" };
  }

  override async emitEvents(
    _j: string,
    _w: string,
    events: WorkerEvent[],
  ): Promise<boolean> {
    this.events.push(...events);
    return true;
  }

  override async workerRequest(
    method: "GET" | "POST" | "PUT",
    path: string,
    _w: string,
    _c: string,
    body?: unknown,
  ): Promise<{ status: number; body: unknown }> {
    if (path.endsWith("/reveal"))
      return {
        status: 200,
        body: {
          credentialId: this.credentialId,
          secretVersion: 1,
          kind: "USERNAME_PASSWORD",
          username: "admin",
          secret: users.admin.password,
        },
      };
    const tail = path.replace(/^\/internal\/v1\/executions\/jobs\/[^/]+/, "");
    if (method === "GET" && tail === "/context")
      return {
        status: 200,
        body: validator.assert(SCHEMA, this.ctx, "ExecutionContext"),
      };
    if (method === "GET" && tail === "/snapshot")
      return {
        status: 200,
        body: validator.assert(
          SCHEMA,
          { publicationNumber: 1, files: this.repo },
          "ExecutionSnapshot",
        ),
      };
    if (tail === "/heartbeat") return { status: 200, body: { accepted: 1 } };
    if (tail === "/inventory") {
      this.inventory = validator.assert(SCHEMA, body, "InventoryReport");
      return { status: 200, body: { accepted: this.inventory.tests.length } };
    }
    if (tail === "/results") {
      const batch = validator.assert<{ tests: ExecutionTestReport[] }>(
        SCHEMA,
        body,
        "ResultBatch",
      );
      this.results.push(...batch.tests);
      return { status: 200, body: { accepted: batch.tests.length } };
    }
    if (tail === "/finish") {
      this.finished = validator.assert(SCHEMA, body, "ShardFinish");
      return { status: 200, body: { accepted: 1 } };
    }
    if (method === "GET" && tail === "/report-context") {
      const blobs = [...this.blobs.keys()].map((id) => ({
        id,
        kind: "BLOB",
        name: `blobs/${id}.zip`,
        contentType: "application/zip",
        sizeBytes: this.blobs.get(id)!.length,
        sha256: createHash("sha256").update(this.blobs.get(id)!).digest("hex"),
        createdAt: new Date().toISOString(),
      }));
      return {
        status: 200,
        body: validator.assert(
          SCHEMA,
          { runId: this.ctx.runId, blobs },
          "ReportContext",
        ),
      };
    }
    if (tail === "/report-finish") {
      this.report = body as { ok: boolean; error?: string };
      return { status: 200, body: { accepted: 1 } };
    }
    throw new Error(`unexpected ${method} ${path}`);
  }

  override async workerRaw(
    method: "GET" | "POST",
    path: string,
    _w: string,
    _c: string,
    body?: { bytes: Uint8Array; contentType: string },
  ): Promise<{ status: number; bytes: Buffer }> {
    const url = new URL(path, "http://x");
    const id = randomUUID();
    if (method === "GET")
      return {
        status: 200,
        bytes: this.blobs.get(url.pathname.split("/").pop()!)!,
      };
    const kind = url.searchParams.get("kind")!;
    const name = url.searchParams.get("name")!;
    const bytes = Buffer.from(body!.bytes);
    expect(name).toMatch(
      /^[A-Za-z0-9_][A-Za-z0-9._@+-]{0,120}(\/[A-Za-z0-9_][A-Za-z0-9._@+-]{0,120}){0,7}$/,
    );
    if (kind === "BLOB") this.blobs.set(id, bytes);
    else if (kind.startsWith("REPORT_")) this.reportFiles.push({ kind, name });
    else
      this.artifacts.push({
        kind,
        name,
        size: bytes.length,
        ...(url.searchParams.get("testKey")
          ? { testKey: url.searchParams.get("testKey")! }
          : {}),
      });
    const receipt = {
      id,
      sizeBytes: bytes.length,
      sha256: createHash("sha256").update(bytes).digest("hex"),
    };
    return {
      status: 201,
      bytes: Buffer.from(
        JSON.stringify(validator.assert(SCHEMA, receipt, "ArtifactReceipt")),
      ),
    };
  }
}

function context(over: Partial<ExecutionContext>): ExecutionContext {
  return {
    runId: randomUUID(),
    shard: 0,
    shards: 1,
    attempt: 1,
    publicationNumber: 1,
    environment: { name: "QA", kind: "QA", baseUrl: app.url },
    origins: [app.url],
    files: ["ui/dashboard.spec.ts"],
    grep: [],
    serialGrep: [],
    targets: [
      { project: "chromium-desktop", engine: "CHROMIUM", device: "DESKTOP" },
    ],
    config: {
      workers: 2,
      retries: 1,
      testTimeoutMs: 20_000,
      screenshots: "ON_FAILURE",
      video: "OFF",
      trace: "ON_FAILURE",
      headless: true,
    },
    isolation: "PROCESS",
    roles: [
      {
        role: "admin",
        caseIds: Object.values(CASES),
        authProfile: {
          id: randomUUID(),
          name: "QA admin",
          kind: "USERNAME_PASSWORD",
          appRole: "admin",
          loginUrl: `${app.url}/login`,
          requiresInteraction: false,
          settings: {},
        },
      },
    ],
    durations: {},
    deadline: new Date(Date.now() + 15 * 60_000).toISOString(),
    ...over,
  };
}

function jobContext(
  type: string,
  backend: BackendClient,
  signal = new AbortController().signal,
): JobContext {
  const job: Job = {
    id: randomUUID(),
    type,
    queue: "automation",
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
    correlationId: job.correlationId,
    workerId: "worker-test",
    backend,
    signal,
    logger: createLogger("test", "silent"),
    reportProgress: () => undefined,
    emitEvent: async () => undefined,
  };
}

const outcome = (b: ExecutionBackend, project: string, title: string) =>
  b.results.find(
    (r) => r.test.project === project && r.test.title.endsWith(title),
  );

beforeAll(async () => {
  if (!privateIp) return;
  app = await startDemoApp({ host: privateIp, users });
  other = http.createServer((_q, s) => s.end("other origin"));
  await new Promise<void>((r) => other.listen(0, privateIp, () => r()));
  otherUrl = `http://${privateIp}:${(other.address() as AddressInfo).port}/`;
  pool = new BrowserPool({
    maxContexts: 4,
    allowHeaded: false,
    idleCloseMs: 60_000,
    navigationTimeoutMs: 15_000,
    actionTimeoutMs: 5_000,
  });
});

afterAll(async () => {
  await pool?.closeAll();
  await app?.close();
  await new Promise((r) => (other ? other.close(r) : r(undefined)));
});

const engines = (["CHROMIUM", "FIREFOX", "WEBKIT"] as const).filter(
  (e) => installed[e],
);

describe.skipIf(!privateIp || engines.length === 0)(
  "execution in local process isolation",
  () => {
    let backend: ExecutionBackend;

    it("runs generated specs on every installed engine and device, keeping retries apart from final outcomes", async () => {
      const targets = [
        ...engines.map((e) => ({
          project: `${e.toLowerCase()}-desktop`,
          engine: e,
          device: "DESKTOP" as const,
        })),
        ...(installed.CHROMIUM
          ? [
              {
                project: "chromium-mobile",
                engine: "CHROMIUM" as const,
                device: "MOBILE" as const,
              },
            ]
          : []),
        ...(installed.WEBKIT
          ? [
              {
                project: "webkit-tablet",
                engine: "WEBKIT" as const,
                device: "TABLET" as const,
              },
            ]
          : []),
      ];
      backend = new ExecutionBackend(
        context({ targets }),
        files({ "ui/dashboard.spec.ts": spec() }),
      );
      await executionRunHandler({ pool })(jobContext("execution.run", backend));

      expect(backend.finished?.status).toBe("COMPLETED");
      expect(backend.inventory?.tests).toHaveLength(5 * targets.length);
      for (const b of backend.inventory!.browsers)
        expect(b.available, `${b.project}: ${b.reason ?? ""}`).toBe(true);
      expect(
        backend.inventory!.browsers.find((b) => b.engine === "CHROMIUM")
          ?.version,
      ).toMatch(/^\d+\./);
      for (const t of targets) {
        expect(
          outcome(backend, t.project, "TC-1 Dashboard renders")?.outcome,
        ).toBe("PASSED");
        const failed = outcome(
          backend,
          t.project,
          "TC-2 Dashboard shows a wrong title",
        )!;
        expect(failed.outcome).toBe("FAILED");
        expect(failed.attempts.map((a) => a.status)).toEqual([
          "FAILED",
          "FAILED",
        ]);
        expect(failed.attempts[0]!.error?.message).toContain(
          "Not the dashboard",
        );
        expect(failed.attempts[0]!.error?.message).not.toMatch(
          /\u001b|qai-executions/,
        );
        const flaky = outcome(backend, t.project, "TC-3 Passes on retry")!;
        expect(flaky.outcome).toBe("FLAKY");
        expect(flaky.attempts.map((a) => a.status)).toEqual([
          "FAILED",
          "PASSED",
        ]);
        expect(
          outcome(backend, t.project, "TC-4 Other origins are blocked")
            ?.outcome,
        ).toBe("PASSED");
        expect(
          outcome(backend, t.project, "TC-5 API answers through the egress proxy")
            ?.outcome,
        ).toBe("PASSED");
      }
      expect(backend.results.every((r) => r.test.caseId)).toBe(true);
      // Failure artifacts (screenshot + trace) per failed attempt, linked to the test.
      const failedKey = outcome(
        backend,
        targets[0]!.project,
        "TC-2 Dashboard shows a wrong title",
      )!.test.testKey;
      const kinds = backend.artifacts
        .filter((a) => a.testKey === failedKey)
        .map((a) => a.kind);
      expect(kinds).toContain("SCREENSHOT");
      expect(kinds).toContain("TRACE");
      expect(backend.blobs.size).toBeGreaterThan(0);
      const types = new Set(backend.events.map((e) => e.eventType));
      for (const t of [
        "execution.shard_started",
        "execution.browser_ready",
        "execution.role_ready",
        "execution.inventory",
        "execution.test_started",
        "execution.step",
        "execution.test_retry",
        "execution.test_finished",
        "execution.egress_blocked",
        "execution.shard_finished",
      ])
        expect(types, t).toContain(t);
      expect(JSON.stringify(backend.events)).not.toContain(
        users.admin.password,
      );
      // The sample app saw only the tests' reads (sign-in excepted); nothing else reached any other origin.
      expect(
        app.stats.mutationLog.filter(
          (m) => !m.includes("/login") && !m.includes("/api/activity"),
        ),
      ).toEqual([]);
    }, 600_000);

    it("merges the shards' blob reports into HTML, JSON and JUnit", async () => {
      await executionReportHandler()(jobContext("execution.report", backend));
      expect(backend.report).toEqual({ ok: true });
      const kinds = new Set(backend.reportFiles.map((f) => f.kind));
      expect(kinds).toEqual(
        new Set(["REPORT_HTML", "REPORT_JSON", "REPORT_JUNIT"]),
      );
      expect(backend.reportFiles.map((f) => f.name)).toContain("index.html");
    }, 300_000);

    it("splits the work across shards without overlap and filters by case tag", async () => {
      const targets = [
        {
          project: "chromium-desktop",
          engine: "CHROMIUM" as const,
          device: "DESKTOP" as const,
        },
      ];
      const repo = files({
        "ui/dashboard.spec.ts": spec(),
        "ui/slow-a.spec.ts": slowSpec(1),
        "ui/slow-b.spec.ts": slowSpec(2),
      });
      const runId = randomUUID();
      const shards = await Promise.all(
        [0, 1].map(async (shard) => {
          const b = new ExecutionBackend(
            context({
              runId,
              shard,
              shards: 2,
              targets,
              files: [
                "ui/dashboard.spec.ts",
                "ui/slow-a.spec.ts",
                "ui/slow-b.spec.ts",
              ],
              excludeGrep: ["@TC-2"],
              config: { workers: 1, retries: 0, testTimeoutMs: 20_000 },
            }),
            repo,
          );
          await executionRunHandler({ pool })(jobContext("execution.run", b));
          return b;
        }),
      );
      const keys = shards.flatMap((b) =>
        b.inventory!.tests.map((t) => t.testKey),
      );
      expect(new Set(keys).size).toBe(keys.length);
      expect(keys).toHaveLength(6); // 5 dashboard tests - blocked TC-2 + 2 slow tests
      expect(shards.every((b) => b.inventory!.tests.length > 0)).toBe(true);
      // The blocked case is reported (once, by shard 0) as not run, never executed.
      expect(shards[0]!.inventory!.notRun.map((n) => n.reason)).toEqual([
        expect.stringContaining("blocked"),
      ]);
      expect(shards[1]!.inventory!.notRun).toEqual([]);
    }, 600_000);

    it("cancels gracefully: no new waves start, running tests get the grace period, the rest are not run", async () => {
      const slow: Record<string, string> = {};
      for (let i = 0; i < 6; i++) slow[`ui/slow-${i}.spec.ts`] = slowSpec(i);
      const b = new ExecutionBackend(
        context({
          files: Object.keys(slow),
          roles: [],
          config: { workers: 1, retries: 0, testTimeoutMs: 20_000 },
        }),
        files(slow),
      );
      const ctl = new AbortController();
      const watch = setInterval(() => {
        if (b.events.some((e) => e.eventType === "execution.test_started")) {
          clearInterval(watch);
          ctl.abort("cancel");
        }
      }, 100);
      await executionRunHandler({ pool, cancelGraceMs: 60_000 })(
        jobContext("execution.run", b, ctl.signal),
      );
      clearInterval(watch);
      expect(b.finished?.status).toBe("CANCELLED");
      const outcomes = b.results.map((r) => r.outcome);
      expect(outcomes).toHaveLength(6);
      // The first wave (3 files with one worker) completes within the grace period; the next wave never starts.
      expect(outcomes.filter((o) => o === "PASSED")).toHaveLength(3);
      expect(outcomes.filter((o) => o === "NOT_RUN")).toHaveLength(3);
      expect(b.events.map((e) => e.eventType)).toContain(
        "execution.cancelling",
      );
    }, 300_000);
  },
);

describe.skipIf(!privateIp || !!dockerProblem)(
  "execution in container isolation",
  () => {
    it("runs the same specs non-root in a read-only container whose only way out is the egress proxy", async () => {
      const targets = [
        {
          project: "chromium-desktop",
          engine: "CHROMIUM" as const,
          device: "DESKTOP" as const,
        },
        {
          project: "firefox-desktop",
          engine: "FIREFOX" as const,
          device: "DESKTOP" as const,
        },
        {
          project: "webkit-mobile",
          engine: "WEBKIT" as const,
          device: "MOBILE" as const,
        },
        {
          project: "chrome-desktop",
          engine: "CHROME" as const,
          device: "DESKTOP" as const,
        },
      ];
      const b = new ExecutionBackend(
        context({
          targets,
          isolation: "CONTAINER",
          container: { cpus: 2, memoryMb: 3072 },
        }),
        files({ "ui/dashboard.spec.ts": spec() }),
      );
      await executionRunHandler({ pool, image: IMAGE })(
        jobContext("execution.run", b),
      );
      expect(b.finished?.status).toBe("COMPLETED");
      for (const p of [
        "chromium-desktop",
        "firefox-desktop",
        "webkit-mobile",
      ]) {
        expect(
          b.inventory!.browsers.find((x) => x.project === p)?.available,
          p,
        ).toBe(true);
        expect(outcome(b, p, "TC-1 Dashboard renders")?.outcome, p).toBe(
          "PASSED",
        );
        expect(
          outcome(b, p, "TC-2 Dashboard shows a wrong title")?.outcome,
        ).toBe("FAILED");
        expect(outcome(b, p, "TC-3 Passes on retry")?.outcome).toBe("FLAKY");
        expect(
          outcome(b, p, "TC-4 Other origins are blocked")?.outcome,
          p,
        ).toBe("PASSED");
        expect(
          outcome(b, p, "TC-5 API answers through the egress proxy")?.outcome,
          p,
        ).toBe("PASSED");
      }
      // Branded Chrome is not in the image: reported unavailable and its tests not run, never substituted.
      expect(
        b.inventory!.browsers.find((x) => x.project === "chrome-desktop")
          ?.available,
      ).toBe(false);
      expect(
        b.inventory!.notRun.filter((n) => n.test.project === "chrome-desktop"),
      ).toHaveLength(5);
      expect(b.artifacts.some((a) => a.kind === "SCREENSHOT")).toBe(true);
    }, 900_000);
  },
);
