# Runtime evidence: container stack (`--profile app`)

Recorded: 2026-12-11 12:50 (IST)
Commit: 2c50fce plus the uncommitted protocol-audit changes
Environment: Docker Desktop (engine 29.9.3), `docker compose --profile app build` then
`docker compose --profile app --profile monitoring up -d --wait`; images built from this working tree.
Requirement: Phase 10 deployment items (images, health checks, volumes, worker health, full lifecycle without
production mocks).

## Build and start

| Step | Result |
|---|---|
| `docker compose --profile app build` (frontend/Nginx, backend, ai-engine, automation-engine) | exit 0 |
| `up -d --wait` | exit 0; every service healthy: backend, ai-engine, automation-engine, frontend, mysql, redis, prometheus, grafana (plus mailpit, s3-dev stand-ins) |
| Nginx (`127.0.0.1:8088`) | `/` → 200; `/api/v1/system/info` → 200 proxied to the backend; `/internal/v1/...` → 404 (hidden from the edge) |
| Prometheus | target `qai-backend backend:8080` **up** (scraped with the metrics token), `prometheus` up |

## Smoke test from the compose network

Command (docs/OPERATIONS.md, "Smoke test against the container stack"):
`docker run --rm --network qai_app -e QAI_BACKEND_URL=http://backend:8080 … node:26-alpine node --preserve-symlinks --env-file=.env scripts/smoke-test.mjs`

20 of 21 checks passed, including: readiness, SSE heartbeat, internal-token rejection, sign-in and refresh rotation,
project/PROD environment/credential with masking, SSRF guard, Studio on the AI engine (no approved provider →
`orchestrator.no_provider`), discovery of the sample app with repeatable generation (60 s), both workers registered,
echo round-trips on queues `ai` and `automation`, real headless Chromium, idempotent submission, cancellation.

The one failure is the OpenAPI export: `public: HTTP 404`. This is by design: the `prod` profile used by the
backend image disables the API documentation endpoints (OPERATIONS.md). It is not a defect.

## Defect found and fixed during this run

`GET /api/v1/system/info` answered `"phase": 5` from a hard-coded literal in `SystemController` (stale since
Phase 5). Corrected to 10 and asserted by the smoke test's "public system info" step.

RESULT: PASS
