import { existsSync } from "node:fs";
import { createServer, type Server } from "node:http";
import type { AddressInfo } from "node:net";
import type { CrawlResult, Job, WorkerEvent } from "@qai/contracts";
import {
  BackendClient,
  createLogger,
  type JobContext,
} from "@qai/worker-runtime";
import { chromium } from "playwright";
import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { crawlHandler } from "../src/crawl.js";

// Real Chromium against a local site. Skipped (not faked) when the browser binary is not installed.
const browserInstalled = existsSync(chromium.executablePath());

const writes: string[] = [];
const pages: Record<string, string> = {
  "/": `<title>Home</title><h1>Welcome</h1>
    <a href="/login">Login</a> <a href="/about?ref=x">About</a> <a href="https://blocked.example.test/">Out</a>
    <script>fetch('/api/items?page=1'); fetch('/api/items', { method: 'POST', body: '{}' });</script>`,
  "/login": `<title>Login</title><h2>Sign in</h2>
    <form method="post" action="/session"><input name="email" type="email" required value="prefilled@x.test">
    <input name="password" type="password"><input type="hidden" name="csrf" value="tok"><button>Sign in</button></form>
    <a href="/deep">Deep</a>`,
  "/about": `<title>About</title><h1>About us</h1>`,
  "/deep": `<title>Deep</title><h1>Too deep</h1>`,
};

let server: Server;
let base = "";

beforeAll(async () => {
  server = createServer((req, res) => {
    if (req.method !== "GET" && req.method !== "HEAD")
      writes.push(`${req.method} ${req.url}`);
    const path = (req.url ?? "/").split("?")[0] ?? "/";
    if (path.startsWith("/api/")) {
      res.writeHead(200, { "content-type": "application/json" }).end("[]");
      return;
    }
    const html = pages[path];
    res
      .writeHead(html ? 200 : 404, { "content-type": "text/html" })
      .end(html ?? "not found");
  });
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", () => r()));
  base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
});

afterAll(() => new Promise<void>((r) => server.close(() => r())));

/** Network policy stand-in: allows only the local test origin (the backend's real policy has its own ITs). */
class PolicyBackend extends BackendClient {
  checks: string[] = [];
  constructor(private readonly allowedOrigin: () => string) {
    super({
      baseUrl: "http://backend.invalid",
      internalToken: "unused",
      timeoutMs: 1000,
    });
  }
  override async checkUrl(
    _projectId: string,
    url: string,
  ): Promise<{ allowed: boolean; reason?: string }> {
    this.checks.push(new URL(url).origin);
    return new URL(url).origin === this.allowedOrigin()
      ? { allowed: true }
      : { allowed: false, reason: "not allowlisted" };
  }
}

function ctx(
  payload: Record<string, unknown>,
  backend: BackendClient,
  events: WorkerEvent[],
): JobContext {
  const job: Job = {
    id: "01936b1e-7a3c-7cc2-9b1e-0123456789ab",
    type: "exploration.crawl",
    queue: "automation",
    state: "RUNNING",
    priority: 5,
    attempt: 1,
    maxAttempts: 2,
    correlationId: "corr-12345678",
    payload,
    projectId: "01936b1e-7a3c-7cc2-9b1e-00000000000a",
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
    signal: new AbortController().signal,
    logger: createLogger("test", "silent"),
    reportProgress: () => undefined,
    emitEvent: async (e) => void events.push(e),
  };
}

describe.skipIf(!browserInstalled)("crawlHandler (real Chromium)", () => {
  it("maps same-origin pages read-only within the depth limit and never leaks values", async () => {
    const events: WorkerEvent[] = [];
    const backend = new PolicyBackend(() => base);
    const res = await crawlHandler(
      ctx(
        { url: `${base}/`, maxPages: 10, maxDepth: 1, maxRunSeconds: 60 },
        backend,
        events,
      ),
    );
    const result = res.result as unknown as CrawlResult;

    const urls = result.pages.map((p) => new URL(p.url).pathname).sort();
    expect(urls).toEqual(["/", "/about", "/login"]);
    const login = result.pages.find((p) => p.url.endsWith("/login"));
    expect(login?.forms[0]?.fields).toEqual([
      { name: "email", type: "email", required: true },
      { name: "password", type: "password", required: false },
    ]);
    expect(login?.buttons).toContain("Sign in");
    expect(JSON.stringify(result)).not.toContain("prefilled@x.test");
    expect(JSON.stringify(result)).not.toContain("page=1");

    expect(writes).toEqual([]);
    expect(result.blocked.some((b) => b.reason.includes("POST"))).toBe(true);
    expect(result.endpoints).toContainEqual(
      expect.objectContaining({
        method: "GET",
        url: `${base}/api/items`,
        status: 200,
      }),
    );
    expect(
      result.pages.some((p) => p.url.includes("blocked.example.test")),
    ).toBe(false);
    expect(
      events.filter((e) => e.eventType === "exploration.page_visited"),
    ).toHaveLength(3);
  }, 90_000);

  it("refuses a start URL the network policy blocks", async () => {
    const backend = new PolicyBackend(() => "https://other.example.test");
    await expect(
      crawlHandler(
        ctx(
          { url: `${base}/`, maxPages: 5, maxDepth: 1, maxRunSeconds: 30 },
          backend,
          [],
        ),
      ),
    ).rejects.toMatchObject({ code: "URL_NOT_ALLOWED" });
  });

  it("stops at the page limit and reports truncation", async () => {
    const backend = new PolicyBackend(() => base);
    const res = await crawlHandler(
      ctx(
        { url: `${base}/`, maxPages: 1, maxDepth: 3, maxRunSeconds: 60 },
        backend,
        [],
      ),
    );
    const result = res.result as unknown as CrawlResult;
    expect(result.pages).toHaveLength(1);
    expect(result.stats.truncated).toBe(true);
  }, 60_000);
});
