#!/usr/bin/env node
// End-to-end smoke test against a RUNNING stack (scripts/start.ps1 or start.sh). No mocks:
//   health + readiness, public system API, SSE heartbeat, internal-API auth, worker registry,
//   job round-trips through Redis Streams to both workers (incl. a real headless Chromium check),
//   idempotent submission, cancellation of a running job, contract validation of every job response,
//   platform sign-in (login, refresh rotation with CSRF, logout revocation), project/environment/credential
//   contracts, secret masking, SSRF rejection, and export of the OpenAPI documents to docs/openapi/.
//   Sign-in checks need QAI_BOOTSTRAP_ADMIN_EMAIL / QAI_BOOTSTRAP_ADMIN_PASSWORD (from .env).
// Usage: node --env-file=.env scripts/smoke-test.mjs   (QAI_BACKEND_URL defaults to http://localhost:8080)
//   QAI_SMOKE_RESULTS=<file>: also writes the per-check results as JSON (read by scripts/verification/collect.mjs).
//   Missing sign-in credentials fail the run: the checks they cover are never skipped silently.
import { mkdir, writeFile } from "node:fs/promises";
import { randomBytes, randomUUID } from "node:crypto";
import { networkInterfaces } from "node:os";
import { ContractValidator, HEADERS } from "@qai/contracts";
import { startDemoApp } from "../samples/demo-app/server.mjs";

const BASE = (process.env.QAI_BACKEND_URL ?? "http://localhost:8080").replace(
  /\/+$/,
  "",
);
const TOKEN = process.env.QAI_INTERNAL_TOKEN;
if (!TOKEN) {
  console.error(
    "QAI_INTERNAL_TOKEN is not set (run with: node --env-file=.env scripts/smoke-test.mjs)",
  );
  process.exit(2);
}

const validator = new ContractValidator();
const results = [];

async function step(name, fn) {
  const started = Date.now();
  try {
    await fn();
    results.push({ name, ok: true, ms: Date.now() - started });
    console.log(`  ok   ${name} (${Date.now() - started} ms)`);
  } catch (error) {
    results.push({
      name,
      ok: false,
      error: error instanceof Error ? error.message : String(error),
    });
    console.log(
      `  FAIL ${name}: ${error instanceof Error ? error.message : String(error)}`,
    );
  }
}

function assert(condition, message) {
  if (!condition) throw new Error(message);
}

async function http(
  method,
  path,
  { body, internal = false, headers = {} } = {},
) {
  const response = await fetch(BASE + path, {
    method,
    headers: {
      Accept: "application/json",
      ...(body === undefined ? {} : { "Content-Type": "application/json" }),
      ...(internal ? { [HEADERS.internalToken]: TOKEN } : {}),
      [HEADERS.correlationId]: `smoke-${randomUUID()}`,
      ...headers,
    },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(15_000),
  });
  const text = await response.text();
  let json = null;
  if (text) {
    try {
      json = JSON.parse(text);
    } catch {
      json = text;
    }
  }
  return { status: response.status, json, headers: response.headers };
}

function job(json) {
  validator.assert("job.schema.json", json);
  return json;
}

async function submit(body, headers = {}) {
  const r = await http("POST", "/internal/v1/jobs", {
    body,
    internal: true,
    headers,
  });
  assert(
    r.status === 201 || r.status === 200,
    `submit returned HTTP ${r.status}: ${JSON.stringify(r.json)}`,
  );
  return { status: r.status, job: job(r.json) };
}

async function waitForState(jobId, states, timeoutMs = 90_000) {
  const deadline = Date.now() + timeoutMs;
  let last;
  while (Date.now() < deadline) {
    const r = await http("GET", `/internal/v1/jobs/${jobId}`, {
      internal: true,
    });
    assert(r.status === 200, `get job returned HTTP ${r.status}`);
    last = job(r.json);
    if (states.includes(last.state)) return last;
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  throw new Error(
    `job ${jobId} did not reach ${states.join("|")} (last state ${last?.state})`,
  );
}

console.log(`Q-AI smoke test against ${BASE}`);

await step("liveness and readiness are UP", async () => {
  for (const p of ["/actuator/health/liveness", "/actuator/health/readiness"]) {
    const r = await http("GET", p);
    assert(
      r.status === 200 && r.json?.status === "UP",
      `${p}: HTTP ${r.status} ${JSON.stringify(r.json)}`,
    );
  }
});

await step("public system info", async () => {
  const r = await http("GET", "/api/v1/system/info");
  assert(
    r.status === 200 &&
      r.json?.name === "Q-AI" &&
      r.json?.contractVersion === "v1" &&
      r.json?.phase === 10,
    JSON.stringify(r.json),
  );
  assert(
    r.headers.get(HEADERS.correlationId)?.startsWith("smoke-"),
    "correlation id not echoed",
  );
});

await step("SSE stream delivers a heartbeat event", async () => {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 10_000);
  try {
    const response = await fetch(`${BASE}/api/v1/system/stream`, {
      headers: { Accept: "text/event-stream" },
      signal: controller.signal,
    });
    assert(response.status === 200, `HTTP ${response.status}`);
    const reader = response.body.getReader();
    let buffer = "";
    while (!buffer.includes("event:heartbeat")) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += new TextDecoder().decode(value).replace(/event: /g, "event:");
    }
    assert(
      buffer.includes("event:heartbeat"),
      `no heartbeat in: ${buffer.slice(0, 200)}`,
    );
  } finally {
    clearTimeout(timer);
    controller.abort();
  }
});

await step("internal API rejects missing token with an ApiError", async () => {
  const r = await http("GET", `/internal/v1/jobs/${randomUUID()}`);
  assert(r.status === 401, `expected 401, got ${r.status}`);
  validator.assert("api-error.schema.json", r.json);
});

await step("unknown job returns 404 ApiError", async () => {
  const r = await http("GET", `/internal/v1/jobs/${randomUUID()}`, {
    internal: true,
  });
  assert(r.status === 404, `expected 404, got ${r.status}`);
  validator.assert("api-error.schema.json", r.json);
});

await step("invalid submission returns 400 VALIDATION_FAILED", async () => {
  const r = await http("POST", "/internal/v1/jobs", {
    body: { type: "Bad Type!", queue: "ai" },
    internal: true,
  });
  assert(
    r.status === 400 && r.json?.code === "VALIDATION_FAILED",
    `HTTP ${r.status} ${JSON.stringify(r.json)}`,
  );
});

// --- Phase 2: platform authentication, authorization, vault and network policy ---------------------------
const ADMIN_EMAIL = process.env.QAI_BOOTSTRAP_ADMIN_EMAIL;
const ADMIN_PASSWORD = process.env.QAI_BOOTSTRAP_ADMIN_PASSWORD;

function cookieFrom(headers, name) {
  const all = headers.getSetCookie?.() ?? [];
  const match = all.find((c) => c.startsWith(`${name}=`));
  return match ? match.slice(name.length + 1, match.indexOf(";")) : undefined;
}

await step("public API rejects anonymous calls with 401 ApiError", async () => {
  const r = await http("GET", "/api/v1/projects");
  assert(r.status === 401, `expected 401, got ${r.status}`);
  validator.assert("api-error.schema.json", r.json);
});

if (ADMIN_EMAIL && ADMIN_PASSWORD) {
  let access;
  let refreshCookie;
  let csrf;
  const bearer = () => ({ Authorization: `Bearer ${access}` });

  await step(
    "bootstrap admin signs in (auth-token contract, hardened cookies)",
    async () => {
      const r = await http("POST", "/api/v1/auth/login", {
        body: { email: ADMIN_EMAIL, password: ADMIN_PASSWORD },
      });
      assert(
        r.status === 200,
        `login HTTP ${r.status}: ${JSON.stringify(r.json)}`,
      );
      validator.assert("auth-token.schema.json", r.json);
      assert(
        r.json.globalRoles.includes("SUPER_ADMIN"),
        "admin lacks SUPER_ADMIN",
      );
      const raw = (r.headers.getSetCookie?.() ?? []).find((c) =>
        c.startsWith("qai_refresh="),
      );
      assert(
        raw && /HttpOnly/i.test(raw) && /SameSite=Strict/i.test(raw),
        `refresh cookie not hardened: ${raw}`,
      );
      access = r.json.accessToken;
      refreshCookie = cookieFrom(r.headers, "qai_refresh");
      csrf = cookieFrom(r.headers, "qai_csrf");
      const me = await http("GET", "/api/v1/me", { headers: bearer() });
      assert(me.status === 200, `me HTTP ${me.status}`);
      validator.assert("user.schema.json", me.json);
    },
  );

  await step(
    "refresh token rotates (CSRF double-submit enforced)",
    async () => {
      const cookie = `qai_refresh=${refreshCookie}; qai_csrf=${csrf}`;
      const denied = await http("POST", "/api/v1/auth/refresh", {
        headers: { Cookie: cookie },
      });
      assert(
        denied.status === 403 && denied.json?.code === "CSRF_REJECTED",
        `no-CSRF refresh: HTTP ${denied.status}`,
      );
      const r = await http("POST", "/api/v1/auth/refresh", {
        headers: { Cookie: cookie, "X-CSRF-Token": csrf },
      });
      assert(
        r.status === 200,
        `refresh HTTP ${r.status}: ${JSON.stringify(r.json)}`,
      );
      validator.assert("auth-token.schema.json", r.json);
      const rotated = cookieFrom(r.headers, "qai_refresh");
      assert(
        rotated && rotated !== refreshCookie,
        "refresh cookie was not rotated",
      );
      access = r.json.accessToken;
      refreshCookie = rotated;
      csrf = cookieFrom(r.headers, "qai_csrf");
    },
  );

  let projectId;
  await step(
    "project, PROD environment and credential (contracts, masking, policies)",
    async () => {
      const key = `smoke-${randomUUID().slice(0, 8)}`;
      const p = await http("POST", "/api/v1/projects", {
        body: { key, name: `Smoke ${key}` },
        headers: bearer(),
      });
      assert(
        p.status === 201,
        `create project HTTP ${p.status}: ${JSON.stringify(p.json)}`,
      );
      validator.assert("project.schema.json", p.json);
      projectId = p.json.id;

      const env = await http(
        "POST",
        `/api/v1/projects/${projectId}/environments`,
        {
          body: {
            key: "prod",
            name: "Production",
            kind: "PROD",
            baseUrl: "https://93.184.215.14/",
          },
          headers: bearer(),
        },
      );
      assert(
        env.status === 201,
        `create env HTTP ${env.status}: ${JSON.stringify(env.json)}`,
      );
      validator.assert("environment.schema.json", env.json);
      assert(
        env.json.allowMutation === false,
        "PROD environment allows mutation by default",
      );

      const secret = `sk-smoke-${randomUUID()}`;
      const c = await http(
        "POST",
        `/api/v1/projects/${projectId}/credentials`,
        {
          body: { name: "smoke-key", kind: "API_KEY", secret },
          headers: bearer(),
        },
      );
      assert(c.status === 201, `create credential HTTP ${c.status}`);
      validator.assert("credential.schema.json", c.json);
      const list = await http(
        "GET",
        `/api/v1/projects/${projectId}/credentials`,
        { headers: bearer() },
      );
      assert(
        !JSON.stringify([c.json, list.json]).includes(secret),
        "secret value returned by the API",
      );
    },
  );

  await step(
    "SSRF guard rejects cloud metadata and loopback targets",
    async () => {
      for (const baseUrl of [
        "http://169.254.169.254/latest/meta-data/",
        "http://127.0.0.1:8080/",
      ]) {
        const r = await http(
          "POST",
          `/api/v1/projects/${projectId}/environments`,
          {
            body: {
              key: `x${randomUUID().slice(0, 6)}`,
              name: "x",
              kind: "QA",
              baseUrl,
            },
            headers: bearer(),
          },
        );
        assert(
          r.status === 400 && r.json?.code === "URL_REJECTED",
          `${baseUrl}: HTTP ${r.status} ${JSON.stringify(r.json)}`,
        );
      }
    },
  );

  // --- Phase 3: studio request, project event stream (SSE), job controls, dashboard ----------------------
  await step(
    "studio request runs on the AI engine: no approved provider -> orchestrator.no_provider, FAILED, streamed in order",
    async () => {
      const env = await http(
        "POST",
        `/api/v1/projects/${projectId}/environments`,
        {
          body: {
            key: "qa",
            name: "QA",
            kind: "QA",
            baseUrl: "https://93.184.215.14/",
          },
          headers: bearer(),
        },
      );
      assert(env.status === 201, `create QA env HTTP ${env.status}`);
      const key = await http(
        "POST",
        `/api/v1/projects/${projectId}/credentials`,
        {
          body: {
            name: "smoke-ai",
            kind: "API_KEY",
            provider: "smoke-provider",
            secret: `sk-smoke-${randomUUID()}`,
          },
          headers: bearer(),
        },
      );
      assert(key.status === 201, `create provider key HTTP ${key.status}`);

      const request = {
        environmentId: env.json.id,
        url: "https://93.184.215.14/",
        categories: ["SMOKE"],
        explorationDepth: 1,
        provider: "smoke-provider",
        model: "smoke-model",
        maxTokens: 1000,
        browsers: ["CHROMIUM"],
        mode: "READ_ONLY",
      };
      const pre = await http(
        "POST",
        `/api/v1/projects/${projectId}/studio/preflight`,
        { body: request, headers: bearer() },
      );
      assert(pre.status === 200, `preflight HTTP ${pre.status}`);
      validator.assert("studio.schema.json", pre.json, "PreflightResult");
      assert(
        pre.json.ok,
        `preflight blocked: ${JSON.stringify(pre.json.checks)}`,
      );

      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), 20_000);
      try {
        const stream = await fetch(
          `${BASE}/api/v1/projects/${projectId}/events/stream`,
          {
            headers: {
              Accept: "text/event-stream",
              "Last-Event-ID": "0",
              ...bearer(),
            },
            signal: controller.signal,
          },
        );
        assert(stream.status === 200, `stream HTTP ${stream.status}`);
        const reader = stream.body
          .pipeThrough(new TextDecoderStream())
          .getReader();

        const sub = await http(
          "POST",
          `/api/v1/projects/${projectId}/studio/requests`,
          {
            body: request,
            headers: { ...bearer(), "Idempotency-Key": randomUUID() },
          },
        );
        assert(
          sub.status === 201,
          `submit HTTP ${sub.status}: ${JSON.stringify(sub.json)}`,
        );
        validator.assert("studio.schema.json", sub.json, "StudioSubmission");
        const jobId = sub.json.job.job.id;
        assert(
          sub.json.job.job.state === "QUEUED",
          `studio job state ${sub.json.job.job.state}`,
        );

        // The ai-engine leases the job (queue "ai"), finds no enabled + approved provider for the project's key
        // ("smoke-provider" is not in the catalogue) and fails it permanently without calling any provider.
        let buffer = "";
        let last = 0;
        const seen = [];
        while (
          !seen.some(
            (e) =>
              e.jobId === jobId &&
              /-> (FAILED|CANCELLED|SUCCEEDED)\b/.test(e.message),
          )
        ) {
          const { value, done } = await reader.read();
          if (done) break;
          buffer += value;
          let end;
          while ((end = buffer.indexOf("\n\n")) >= 0) {
            const block = buffer.slice(0, end);
            buffer = buffer.slice(end + 2);
            if (!/^event: ?platform-event$/m.test(block)) continue;
            const data = block
              .split("\n")
              .filter((l) => l.startsWith("data:"))
              .map((l) => l.slice(5).trimStart())
              .join("\n");
            const e = validator.assert(
              "platform-event.schema.json",
              JSON.parse(data),
            );
            assert(
              e.sequenceNumber > last,
              `out of order: ${e.sequenceNumber} after ${last}`,
            );
            last = e.sequenceNumber;
            seen.push(e);
          }
        }
        const types = seen
          .filter((e) => e.jobId === jobId)
          .map((e) => e.eventType);
        assert(
          types.includes("studio.request_submitted") &&
            types.includes("orchestrator.no_provider"),
          `missing events for the studio job: ${types.join(", ")}`,
        );
        const job = await http(
          "GET",
          `/api/v1/projects/${projectId}/jobs/${jobId}`,
          { headers: bearer() },
        );
        assert(
          job.status === 200 && job.json.job.state === "FAILED",
          `studio job HTTP ${job.status} ${JSON.stringify(job.json?.job?.state)}`,
        );
        assert(
          !JSON.stringify(seen).includes("sk-smoke-"),
          "secret value leaked into the event stream",
        );
      } finally {
        clearTimeout(timer);
        controller.abort();
      }

      const overview = await http(
        "GET",
        `/api/v1/dashboard/overview?projectId=${projectId}`,
        { headers: bearer() },
      );
      assert(overview.status === 200, `overview HTTP ${overview.status}`);
      validator.assert("dashboard.schema.json", overview.json);
    },
  );

  // --- Phase 5: application discovery against the controlled sample app (samples/demo-app) -------------------
  // Loopback is never reachable through the network policy, so the sample app listens on this machine's private
  // LAN address, which the admin approves for the duration of this step (the approval is removed afterwards).
  const lanAddress = Object.values(networkInterfaces())
    .flat()
    .find(
      (a) =>
        a &&
        a.family === "IPv4" &&
        !a.internal &&
        /^(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)/.test(a.address),
    )?.address;
  if (lanAddress) {
    await step(
      "discovery maps the sample app read-only; generation from its evidence is repeatable without duplicates",
      async () => {
        const password = randomBytes(12).toString("base64url");
        const app = await startDemoApp({
          host: lanAddress,
          users: { qa: { password, role: "admin" } },
        });
        let allowId;
        try {
          const allow = await http("POST", "/api/v1/admin/network-allowlist", {
            body: {
              kind: "CIDR",
              value: `${lanAddress}/32`,
              description: "smoke: Q-AI sample app",
            },
            headers: bearer(),
          });
          assert(
            allow.status === 201 || allow.status === 200,
            `allowlist HTTP ${allow.status}: ${JSON.stringify(allow.json)}`,
          );
          allowId = allow.json.id;
          const env = await http(
            "POST",
            `/api/v1/projects/${projectId}/environments`,
            {
              body: {
                key: "demo",
                name: "Sample app",
                kind: "QA",
                baseUrl: `${app.url}/`,
              },
              headers: bearer(),
            },
          );
          assert(
            env.status === 201,
            `create sample env HTTP ${env.status}: ${JSON.stringify(env.json)}`,
          );
          const cred = await http(
            "POST",
            `/api/v1/projects/${projectId}/credentials`,
            {
              body: {
                name: "sample-qa",
                kind: "USERNAME_PASSWORD",
                username: "qa",
                environmentId: env.json.id,
                secret: password,
              },
              headers: bearer(),
            },
          );
          assert(
            cred.status === 201,
            `create sample credential HTTP ${cred.status}`,
          );
          const profile = await http(
            "POST",
            `/api/v1/projects/${projectId}/auth-profiles`,
            {
              body: {
                environmentId: env.json.id,
                name: "Sample QA admin",
                kind: "USERNAME_PASSWORD",
                appRole: "admin",
                credentialId: cred.json.id,
                loginUrl: `${app.url}/login`,
                requiresInteraction: false,
              },
              headers: bearer(),
            },
          );
          assert(
            profile.status === 201,
            `create auth profile HTTP ${profile.status}: ${JSON.stringify(profile.json)}`,
          );

          const discover = async () => {
            const r = await http(
              "POST",
              `/api/v1/projects/${projectId}/discovery/requests`,
              {
                body: {
                  environmentId: env.json.id,
                  url: `${app.url}/`,
                  authProfileId: profile.json.id,
                  maxPages: 12,
                  maxDepth: 2,
                  maxRunSeconds: 180,
                },
                headers: { ...bearer(), "Idempotency-Key": randomUUID() },
              },
            );
            assert(
              r.status === 201,
              `discovery request HTTP ${r.status}: ${JSON.stringify(r.json)}`,
            );
            const done = await waitForState(
              r.json.job.id,
              [
                "SUCCEEDED",
                "PARTIALLY_SUCCEEDED",
                "FAILED",
                "CANCELLED",
                "DEAD_LETTERED",
              ],
              240_000,
            );
            assert(
              done.state === "SUCCEEDED" ||
                done.state === "PARTIALLY_SUCCEEDED",
              `discovery ended ${done.state}: ${JSON.stringify(done.error ?? {})}`,
            );
            return validator.assert(
              "discovery.schema.json",
              done.result,
              "ExplorationReport",
            );
          };
          const countModules = (nodes) =>
            nodes.reduce((n, m) => n + 1 + countModules(m.children ?? []), 0);
          const tree = async () => {
            const r = await http(
              "GET",
              `/api/v1/projects/${projectId}/modules/tree`,
              { headers: bearer() },
            );
            assert(r.status === 200, `module tree HTTP ${r.status}`);
            return r.json.modules;
          };

          const first = await discover();
          assert(
            first.auth.status === "SIGNED_IN",
            `auth ${first.auth.status}`,
          );
          assert(
            first.stats.pagesVisited >= 5,
            `only ${first.stats.pagesVisited} pages`,
          );
          assert(
            first.modules.some((m) => m.path === "inventory/products"),
            `modules: ${first.modules.map((m) => m.path).join(", ")}`,
          );
          assert(first.stats.evidence > 0, "no evidence stored");
          assert(
            app.stats.mutations === 0,
            `sample app received writes: ${app.stats.mutationLog.join(", ")}`,
          );
          const before = countModules(await tree());
          const second = await discover();
          const after = countModules(await tree());
          assert(
            after === before,
            `re-exploration changed the module count ${before} -> ${after}`,
          );
          assert(second.modules.length > 0, "second run resolved no modules");
          assert(
            app.stats.mutations === 0,
            `sample app received writes: ${app.stats.mutationLog.join(", ")}`,
          );
          assert(
            !JSON.stringify([first, second]).includes(password),
            "password leaked into the report",
          );

          // --- Phase 6: evidence-based test case generation (rules only, so no AI provider is needed) ----------
          const generate = async (useAi = false) => {
            const r = await http(
              "POST",
              `/api/v1/projects/${projectId}/generation/runs`,
              {
                body: {
                  sources: { exploration: true },
                  useAi,
                  maxCases: 200,
                },
                headers: { ...bearer(), "Idempotency-Key": randomUUID() },
              },
            );
            assert(
              r.status === 202,
              `generation request HTTP ${r.status}: ${JSON.stringify(r.json)}`,
            );
            const done = await waitForState(
              r.json.job.id,
              [
                "SUCCEEDED",
                "PARTIALLY_SUCCEEDED",
                "FAILED",
                "CANCELLED",
                "DEAD_LETTERED",
              ],
              180_000,
            );
            assert(
              done.state === "SUCCEEDED",
              `generation ended ${done.state}: ${JSON.stringify(done.error ?? {})}`,
            );
            return done.result.totals;
          };
          const caseTotal = async () => {
            const r = await http(
              "GET",
              `/api/v1/projects/${projectId}/test-cases?size=1`,
              { headers: bearer() },
            );
            assert(r.status === 200, `test case list HTTP ${r.status}`);
            return r.json.total;
          };
          const g1 = await generate();
          assert(
            g1.created > 0,
            `first generation created nothing: ${JSON.stringify(g1)}`,
          );
          const casesAfterFirst = await caseTotal();
          // The rerun asks for AI: this project has no provider, so only the rules may run and the run must say so.
          const g2 = await generate(true);
          assert(
            g2.created === 0 && g2.updated === 0,
            `rerun on unchanged evidence changed cases: ${JSON.stringify(g2)}`,
          );
          assert(
            (await caseTotal()) === casesAfterFirst,
            "rerun on unchanged evidence added test cases",
          );
          const runList = await http(
            "GET",
            `/api/v1/projects/${projectId}/generation/runs?size=2`,
            { headers: bearer() },
          );
          assert(
            runList.status === 200,
            `generation runs HTTP ${runList.status}`,
          );
          for (const run of runList.json.items)
            validator.assert(
              "test-generation.schema.json",
              run,
              "GenerationRun",
            );
          const [latest, earlier] = runList.json.items;
          assert(
            latest.input.useAi === true && latest.ai === "NO_PROVIDER",
            `AI-requested run without a provider reported ai=${latest.ai}`,
          );
          assert(
            earlier.ai === "NOT_REQUESTED",
            `rules-only run reported ai=${earlier.ai}`,
          );

          const exported = await fetch(
            `${BASE}/api/v1/projects/${projectId}/test-cases/export?format=json`,
            {
              headers: bearer(),
              signal: AbortSignal.timeout(15_000),
            },
          );
          assert(exported.status === 200, `export HTTP ${exported.status}`);
          const file = await exported.text();
          assert(!file.includes(password), "password leaked into the export");
          const preview = await fetch(
            `${BASE}/api/v1/projects/${projectId}/test-cases/import?dryRun=true&fileName=cases.json`,
            {
              method: "POST",
              headers: {
                ...bearer(),
                "Content-Type": "application/octet-stream",
                Accept: "application/json",
              },
              body: file,
              signal: AbortSignal.timeout(15_000),
            },
          );
          const plan = await preview.json();
          assert(
            preview.status === 200,
            `import preview HTTP ${preview.status}: ${JSON.stringify(plan)}`,
          );
          assert(
            !plan.applied &&
              (plan.summary.UNCHANGED ?? 0) === casesAfterFirst &&
              !plan.summary.CREATE &&
              !plan.summary.ERROR,
            `re-importing the export is not a no-op: ${JSON.stringify(plan.summary)}`,
          );
          const coverage = await http(
            "GET",
            `/api/v1/projects/${projectId}/coverage`,
            { headers: bearer() },
          );
          assert(
            coverage.status === 200 &&
              coverage.json.discovered.pages.covered > 0,
            `coverage HTTP ${coverage.status}`,
          );
          assert(
            /never/.test(coverage.json.statement),
            "coverage claims completeness",
          );

          // --- Phase 7: Playwright script generation (deterministic rendering, no AI) --------------------------
          const drafts = await http(
            "GET",
            `/api/v1/projects/${projectId}/test-cases?status=DRAFT&size=200`,
            { headers: bearer() },
          );
          assert(drafts.status === 200, `draft list HTTP ${drafts.status}`);
          const validated = await http(
            "POST",
            `/api/v1/projects/${projectId}/test-cases/bulk`,
            {
              body: {
                ids: drafts.json.items.map((c) => c.id),
                action: "SET_STATUS",
                status: "VALIDATED",
                reason: "smoke review",
              },
              headers: bearer(),
            },
          );
          assert(
            validated.status === 200 && validated.json.succeeded > 0,
            `validating cases: HTTP ${validated.status} ${JSON.stringify(validated.json)}`,
          );
          const scripts = async () => {
            const r = await http(
              "POST",
              `/api/v1/projects/${projectId}/script-runs`,
              {
                body: { useAi: false },
                headers: { ...bearer(), "Idempotency-Key": randomUUID() },
              },
            );
            assert(
              r.status === 202,
              `script run HTTP ${r.status}: ${JSON.stringify(r.json)}`,
            );
            const deadline = Date.now() + 240_000;
            for (;;) {
              const run = await http(
                "GET",
                `/api/v1/projects/${projectId}/script-runs/${r.json.id}`,
                { headers: bearer() },
              );
              if (
                [
                  "PUBLISHED",
                  "NO_CHANGES",
                  "REJECTED",
                  "FAILED",
                  "CANCELLED",
                ].includes(run.json.state)
              )
                return run.json;
              assert(
                Date.now() < deadline,
                `script run stuck in ${run.json.state}`,
              );
              await new Promise((done) => setTimeout(done, 1500));
            }
          };
          const s1 = await scripts();
          assert(
            s1.state === "PUBLISHED" && s1.totals.rendered > 0,
            `first script run: ${s1.state} ${JSON.stringify({ totals: s1.totals, checks: s1.checks, error: s1.error })}`,
          );
          assert(
            s1.checks.every((c) => c.status === "PASSED"),
            `validation checks: ${JSON.stringify(s1.checks)}`,
          );
          const repoTree = await http(
            "GET",
            `/api/v1/projects/${projectId}/repository/tree`,
            { headers: bearer() },
          );
          const specs = repoTree.json.files.filter((f) => f.kind === "SPEC");
          assert(
            specs.length > 0 && specs.every((f) => f.caseCount > 0),
            `published specs: ${JSON.stringify(specs.map((f) => f.path))}`,
          );
          const s2 = await scripts();
          assert(
            s2.state === "NO_CHANGES",
            `regenerating unchanged scripts: ${s2.state} ${JSON.stringify(s2.totals)}`,
          );
          // Phase 8: the published scripts run in a real browser against the sample app, through a CI token.
          const ci = await http(
            "POST",
            `/api/v1/projects/${projectId}/ci-tokens`,
            { body: { name: "smoke", expiresInDays: 1 }, headers: bearer() },
          );
          assert(
            ci.status === 201 && /^qci_/.test(ci.json.token),
            `CI token HTTP ${ci.status}`,
          );
          const ciHeaders = { "X-Qai-Ci-Token": ci.json.token };
          const started = await http("POST", "/api/v1/ci/executions", {
            body: {
              environmentId: env.json.id,
              selection: { mode: "PROJECT" },
              config: {
                browsers: [{ engine: "CHROMIUM", device: "DESKTOP" }],
                retries: 1,
              },
            },
            headers: { ...ciHeaders, "Idempotency-Key": randomUUID() },
          });
          assert(
            started.status === 202 && started.json.trigger === "CI",
            `CI execution HTTP ${started.status}: ${JSON.stringify(started.json)}`,
          );
          const runId = started.json.id;
          const execDeadline = Date.now() + 600_000;
          let run;
          for (;;) {
            run = (
              await http("GET", `/api/v1/ci/executions/${runId}`, {
                headers: ciHeaders,
              })
            ).json;
            if (
              [
                "COMPLETED",
                "PARTIALLY_COMPLETED",
                "FAILED",
                "CANCELLED",
              ].includes(run.state) &&
              run.reportState !== "PENDING"
            )
              break;
            assert(
              Date.now() < execDeadline,
              `execution stuck in ${run.state} (report ${run.reportState})`,
            );
            await new Promise((done) => setTimeout(done, 2000));
          }
          // Every executed test passes; tests not run are only the create/update/delete scenarios, which are
          // blocked without an approved environment and data profile (the run is then PARTIALLY_COMPLETED).
          const blockedMutations = (run.blocked ?? []).every((b) =>
            b.includes("create/update/delete"),
          );
          assert(
            run.counts.executed > 0 &&
              run.counts.passed + run.counts.flaky === run.counts.executed &&
              run.counts.executed + run.counts.notRun === run.counts.selected &&
              (run.counts.notRun === 0
                ? run.state === "COMPLETED"
                : run.state === "PARTIALLY_COMPLETED" && blockedMutations),
            `execution: ${run.state} ${JSON.stringify({ counts: run.counts, error: run.error, blocked: run.blocked, browsers: run.browsers })}`,
          );
          assert(
            run.browsers.every((b) => b.available),
            `browsers: ${JSON.stringify(run.browsers)}`,
          );
          assert(
            run.reportState === "READY",
            `merged report: ${run.reportState}`,
          );
          const junit = await http(
            "GET",
            `/api/v1/ci/executions/${runId}/junit.xml`,
            { headers: { ...ciHeaders, Accept: "application/xml" } },
          );
          assert(
            junit.status === 200 &&
              typeof junit.json === "string" &&
              junit.json.includes("<testsuites"),
            `JUnit export HTTP ${junit.status}`,
          );
          // Regression gate (Phase 10): measured on the finished run; tests that did not run fail it unless allowed.
          const gate = await http(
            "GET",
            `/api/v1/ci/executions/${runId}/gate?minPassRate=100&allowNotRun=true`,
            { headers: ciHeaders },
          );
          validator.assert("execution.schema.json", gate.json, "CiGateResult");
          assert(
            gate.json.finished &&
              gate.json.passed &&
              gate.json.passRate === 100,
            `gate: ${JSON.stringify(gate.json)}`,
          );
          const strict = await http(
            "GET",
            `/api/v1/ci/executions/${runId}/gate`,
            { headers: ciHeaders },
          );
          assert(
            strict.json.passed === (run.counts.notRun === 0),
            `strict gate: ${JSON.stringify(strict.json)}`,
          );
          const tests = await http(
            "GET",
            `/api/v1/projects/${projectId}/executions/${runId}/tests`,
            { headers: bearer() },
          );
          assert(
            tests.status === 200 &&
              tests.json.total === run.counts.selected &&
              tests.json.items.every((t) => t.testCaseId),
            `run tests: ${JSON.stringify(tests.json).slice(0, 400)}`,
          );
          await http(
            "DELETE",
            `/api/v1/projects/${projectId}/ci-tokens/${ci.json.view.id}`,
            { headers: bearer() },
          );
        } finally {
          if (allowId)
            await http("DELETE", `/api/v1/admin/network-allowlist/${allowId}`, {
              headers: bearer(),
            });
          await app.close();
        }
      },
    );
  } else {
    // Recorded as a failure, never a silent skip: discovery, generation, scripts and execution were not checked.
    results.push({
      name: "full lifecycle (discovery to execution)",
      ok: false,
      error:
        "no private IPv4 address on this machine (loopback is never allowed by the network policy); not run",
    });
    console.log(
      "  FAIL full lifecycle: no private IPv4 address on this machine (checks not run)",
    );
  }
  await step(
    "archive smoke project, then logout revokes the access token",
    async () => {
      const a = await http("POST", `/api/v1/projects/${projectId}/archive`, {
        headers: bearer(),
      });
      assert(
        a.status === 200 && a.json.status === "ARCHIVED",
        `archive HTTP ${a.status}`,
      );
      const out = await http("POST", "/api/v1/auth/logout", {
        headers: {
          Cookie: `qai_refresh=${refreshCookie}; qai_csrf=${csrf}`,
          "X-CSRF-Token": csrf,
        },
      });
      assert(out.status === 204, `logout HTTP ${out.status}`);
      const me = await http("GET", "/api/v1/me", { headers: bearer() });
      assert(
        me.status === 401,
        `access token still valid after logout: HTTP ${me.status}`,
      );
    },
  );
} else {
  results.push({
    name: "platform sign-in checks",
    ok: false,
    error:
      "QAI_BOOTSTRAP_ADMIN_EMAIL/PASSWORD not set; the sign-in, project and workflow checks did not run",
  });
  console.log(
    "  FAIL platform sign-in checks: QAI_BOOTSTRAP_ADMIN_EMAIL/PASSWORD not set (checks not run)",
  );
}

await step("both workers are registered", async () => {
  const deadline = Date.now() + 30_000;
  let services = [];
  while (Date.now() < deadline) {
    const r = await http("GET", "/internal/v1/workers", { internal: true });
    assert(r.status === 200, `HTTP ${r.status}`);
    services = r.json.map((w) => w.service);
    if (
      services.includes("ai-engine") &&
      services.includes("automation-engine")
    )
      return;
    await new Promise((resolve) => setTimeout(resolve, 1000));
  }
  throw new Error(`registered services: ${services.join(", ") || "none"}`);
});

for (const queue of ["ai", "automation"]) {
  await step(`system.echo round-trip on queue '${queue}'`, async () => {
    const nonce = randomUUID();
    const { job: created } = await submit({
      type: "system.echo",
      queue,
      payload: { nonce },
    });
    assert(created.state === "QUEUED", `new job state ${created.state}`);
    const done = await waitForState(created.id, ["SUCCEEDED", "FAILED"]);
    assert(
      done.state === "SUCCEEDED",
      `final state ${done.state}: ${JSON.stringify(done.error)}`,
    );
    assert(
      done.result?.echo?.nonce === nonce,
      `result does not echo nonce: ${JSON.stringify(done.result)}`,
    );
    assert(done.attempt === 1, `expected 1 attempt, got ${done.attempt}`);
  });
}

await step("automation.browser-check runs real headless Chromium", async () => {
  const { job: created } = await submit({
    type: "automation.browser-check",
    queue: "automation",
  });
  const done = await waitForState(created.id, ["SUCCEEDED", "FAILED"], 120_000);
  assert(
    done.state === "SUCCEEDED",
    `final state ${done.state}: ${JSON.stringify(done.error)}`,
  );
  assert(
    typeof done.result?.browserVersion === "string",
    `no browser version: ${JSON.stringify(done.result)}`,
  );
});

await step("idempotent submission returns the original job", async () => {
  const key = `smoke-${randomUUID()}`;
  const first = await submit(
    { type: "system.echo", queue: "ai", payload: { n: 1 } },
    { [HEADERS.idempotencyKey]: key },
  );
  const second = await submit(
    { type: "system.echo", queue: "ai", payload: { n: 2 } },
    { [HEADERS.idempotencyKey]: key },
  );
  assert(
    first.status === 201 && second.status === 200,
    `statuses ${first.status}/${second.status}`,
  );
  assert(
    first.job.id === second.job.id,
    "idempotency key created a second job",
  );
});

await step("cancelling a running job ends in CANCELLED", async () => {
  const { job: created } = await submit({
    type: "system.echo",
    queue: "automation",
    payload: { delayMs: 30_000 },
  });
  await waitForState(created.id, ["RUNNING"], 30_000);
  const r = await http("POST", `/internal/v1/jobs/${created.id}/cancel`, {
    internal: true,
  });
  assert(r.status === 200, `cancel HTTP ${r.status}`);
  assert(
    ["CANCELLING", "CANCELLED"].includes(job(r.json).state),
    `state after cancel ${r.json.state}`,
  );
  const done = await waitForState(
    created.id,
    ["CANCELLED", "SUCCEEDED", "FAILED"],
    40_000,
  );
  assert(done.state === "CANCELLED", `final state ${done.state}`);
});

await step("OpenAPI documents export (docs/openapi)", async () => {
  await mkdir(new URL("../docs/openapi/", import.meta.url), {
    recursive: true,
  });
  for (const group of ["public", "internal"]) {
    const r = await http("GET", `/v3/api-docs/${group}`);
    assert(
      r.status === 200 && typeof r.json?.openapi === "string",
      `${group}: HTTP ${r.status}`,
    );
    await writeFile(
      new URL(`../docs/openapi/${group}.json`, import.meta.url),
      `${JSON.stringify(r.json, null, 2)}\n`,
    );
  }
});

const failed = results.filter((r) => !r.ok);
if (process.env.QAI_SMOKE_RESULTS) {
  await writeFile(
    process.env.QAI_SMOKE_RESULTS,
    `${JSON.stringify({ backend: BASE, finishedAt: new Date().toISOString(), results }, null, 2)}\n`,
  );
}
console.log(
  `\n${results.length - failed.length}/${results.length} smoke checks passed`,
);
process.exit(failed.length === 0 ? 0 : 1);
