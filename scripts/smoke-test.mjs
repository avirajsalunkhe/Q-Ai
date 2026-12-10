#!/usr/bin/env node
// End-to-end smoke test against a RUNNING stack (scripts/start.ps1 or start.sh). No mocks:
//   health + readiness, public system API, SSE heartbeat, internal-API auth, worker registry,
//   job round-trips through Redis Streams to both workers (incl. a real headless Chromium check),
//   idempotent submission, cancellation of a running job, contract validation of every job response,
//   and export of the OpenAPI documents to docs/openapi/.
// Usage: node --env-file=.env scripts/smoke-test.mjs   (QAI_BACKEND_URL defaults to http://localhost:8080)
import { mkdir, writeFile } from "node:fs/promises";
import { randomUUID } from "node:crypto";
import { ContractValidator, HEADERS } from "@qai/contracts";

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
      r.json?.contractVersion === "v1",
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
console.log(
  `\n${results.length - failed.length}/${results.length} smoke checks passed`,
);
process.exit(failed.length === 0 ? 0 : 1);
