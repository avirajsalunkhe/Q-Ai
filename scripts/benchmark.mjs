// Measures API latency of a running Q-AI backend: sequential requests per endpoint (p50/p95/p99/max) and one
// concurrent burst (throughput). Nothing is simulated: every number comes from real HTTP round trips to
// QAI_BACKEND_URL, and failed or rate-limited (429) responses are counted, never dropped.
//
// Usage: node --env-file=.env scripts/benchmark.mjs [--requests 40] [--concurrency 8] [--out results.json]
// The default budget (about 290 requests) stays under the default API rate limit of 300 requests per minute
// (QAI_RATE_LIMIT_PER_MINUTE); raise --requests only against a backend configured with a higher limit.
import { writeFileSync } from "node:fs";
import os from "node:os";

const BASE = (process.env.QAI_BACKEND_URL ?? "http://localhost:8080").replace(
  /\/+$/,
  "",
);
const EMAIL = process.env.QAI_BOOTSTRAP_ADMIN_EMAIL;
const PASSWORD = process.env.QAI_BOOTSTRAP_ADMIN_PASSWORD;
if (!EMAIL || !PASSWORD) {
  console.error(
    "QAI_BOOTSTRAP_ADMIN_EMAIL / _PASSWORD are not set (run with: node --env-file=.env scripts/benchmark.mjs)",
  );
  process.exit(2);
}

function arg(name, fallback) {
  const i = process.argv.indexOf(`--${name}`);
  return i > 0 && process.argv[i + 1] ? process.argv[i + 1] : fallback;
}
const REQUESTS = Math.max(5, Number(arg("requests", "40")));
const CONCURRENCY = Math.max(1, Number(arg("concurrency", "8")));
const OUT = arg("out", null);

async function call(path, token, init = {}) {
  const started = performance.now();
  const response = await fetch(BASE + path, {
    ...init,
    headers: {
      "Content-Type": "application/json",
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...init.headers,
    },
  });
  await response.arrayBuffer();
  return { status: response.status, ms: performance.now() - started };
}

function stats(samples) {
  const ok = samples
    .filter((s) => s.status >= 200 && s.status < 300)
    .map((s) => s.ms)
    .sort((a, b) => a - b);
  const rank = (p) =>
    ok.length === 0
      ? null
      : ok[
          Math.min(
            ok.length - 1,
            Math.max(0, Math.ceil((p / 100) * ok.length) - 1),
          )
        ];
  const round = (v) => (v === null ? null : Math.round(v * 10) / 10);
  return {
    requests: samples.length,
    ok: ok.length,
    rateLimited: samples.filter((s) => s.status === 429).length,
    errors: samples.filter(
      (s) => s.status !== 429 && (s.status < 200 || s.status >= 300),
    ).length,
    p50: round(rank(50)),
    p95: round(rank(95)),
    p99: round(rank(99)),
    max: round(ok.length ? ok[ok.length - 1] : null),
  };
}

const login = await fetch(BASE + "/api/v1/auth/login", {
  method: "POST",
  headers: { "Content-Type": "application/json" },
  body: JSON.stringify({ email: EMAIL, password: PASSWORD }),
});
if (login.status !== 200) {
  console.error(`Login failed: HTTP ${login.status}`);
  process.exit(1);
}
const token = (await login.json()).accessToken;
const projects = await (
  await fetch(BASE + "/api/v1/projects?size=1", {
    headers: { Authorization: `Bearer ${token}` },
  })
).json();
const projectId = projects.items?.[0]?.id;
if (!projectId) {
  console.error(
    "No project found; create one (or run scripts/smoke-test.mjs) first.",
  );
  process.exit(1);
}

const endpoints = [
  ["health (no auth)", "/actuator/health", null],
  [
    "dashboard overview",
    `/api/v1/dashboard/overview?projectId=${projectId}&days=7`,
    token,
  ],
  [
    "analytics trends",
    `/api/v1/projects/${projectId}/analytics/trends?days=30`,
    token,
  ],
  [
    "analytics insights",
    `/api/v1/projects/${projectId}/analytics/insights?days=30`,
    token,
  ],
  [
    "event history (100)",
    `/api/v1/projects/${projectId}/events?limit=100`,
    token,
  ],
  [
    "notification inbox",
    `/api/v1/projects/${projectId}/notifications/inbox`,
    token,
  ],
];

const results = [];
for (const [name, path, auth] of endpoints) {
  await call(path, auth); // warm-up, not counted
  const samples = [];
  for (let i = 0; i < REQUESTS; i++) samples.push(await call(path, auth));
  results.push({
    name,
    path: path.replace(projectId, "{projectId}"),
    mode: "sequential",
    ...stats(samples),
  });
}

// Concurrent burst against the heaviest read model.
const burstPath = `/api/v1/projects/${projectId}/analytics/insights?days=30`;
const burst = [];
const burstStarted = performance.now();
await Promise.all(
  Array.from({ length: CONCURRENCY }, async () => {
    for (let i = 0; i < 5; i++) burst.push(await call(burstPath, token));
  }),
);
const burstSeconds = (performance.now() - burstStarted) / 1000;
results.push({
  name: `analytics insights x${CONCURRENCY} concurrent`,
  path: burstPath.replace(projectId, "{projectId}"),
  mode: "concurrent",
  throughputPerSecond: Math.round((burst.length / burstSeconds) * 10) / 10,
  ...stats(burst),
});

const report = {
  measuredAt: new Date().toISOString(),
  backend: BASE,
  requestsPerEndpoint: REQUESTS,
  concurrency: CONCURRENCY,
  machine: {
    platform: `${os.platform()} ${os.release()}`,
    cpus: os.cpus().length,
    cpuModel: os.cpus()[0]?.model,
    memoryGb: Math.round(os.totalmem() / 2 ** 30),
    node: process.version,
  },
  results,
};
console.log(
  "| Endpoint | Mode | Requests | OK | 429 | Errors | p50 ms | p95 ms | p99 ms | max ms |",
);
console.log("|---|---|---|---|---|---|---|---|---|---|");
for (const r of results)
  console.log(
    `| ${r.name} | ${r.mode}${r.throughputPerSecond ? ` (${r.throughputPerSecond}/s)` : ""} | ${r.requests} | ${r.ok} | ${r.rateLimited} | ${r.errors} | ${r.p50} | ${r.p95} | ${r.p99} | ${r.max} |`,
  );
if (OUT) writeFileSync(OUT, JSON.stringify(report, null, 2));
const failed = results.some((r) => r.errors > 0);
process.exit(failed ? 1 : 0);
