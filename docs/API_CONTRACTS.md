# API contracts

Source of truth: JSON Schema 2020-12 files in `packages/contracts/schemas/v1/` (`$id` prefix
`https://contracts.q-ai.internal/v1/`). TypeScript types are generated from them (`npm run contracts:generate`);
Java records are verified against them by `JavaContractConformanceTest`. OpenAPI documents generated from the
running backend are exported to `docs/openapi/public.json` and `docs/openapi/internal.json`
(live at `/v3/api-docs/{public|internal}` and `/swagger-ui.html` in the `dev` profile).

## Conventions

| Topic | Rule |
|---|---|
| Versioning | URL prefix `/api/v1`, `/internal/v1`; schema folder `v1`. Breaking change → `v2` side by side |
| IDs | UUIDv7, lowercase canonical form |
| Time | ISO-8601 UTC with `Z` (`2026-12-10T10:15:30.123456Z`) |
| Nulls | Absent fields are omitted (never `null`) |
| Correlation | `X-Correlation-Id` accepted (8–128 chars of `[A-Za-z0-9._:-]`) or generated; echoed on every response |
| Idempotency | `Idempotency-Key` header (or `idempotencyKey` body field; both must agree) on job submission |
| Errors | `application/problem+json` body matching `api-error.schema.json` (below) |

### Error body (`api-error.schema.json`)

```json
{ "status": 409, "code": "JOB_NOT_LEASABLE", "message": "…", "path": "/internal/v1/jobs/…/lease",
  "timestamp": "…Z", "correlationId": "…", "fieldErrors": [ { "field": "type", "message": "…" } ] }
```

Codes: VALIDATION_FAILED, MALFORMED_REQUEST, UNAUTHENTICATED, FORBIDDEN, NOT_FOUND, METHOD_NOT_ALLOWED,
UNSUPPORTED_MEDIA_TYPE, CONFLICT, INVALID_STATE_TRANSITION, JOB_NOT_LEASABLE, LEASE_NOT_HELD, PAYLOAD_TOO_LARGE,
STORAGE_PATH_REJECTED, STORAGE_CONFLICT, STORAGE_FAILURE, SERVICE_UNAVAILABLE, INTERNAL_ERROR.

## Public API (`/api/v1`, no authentication in Phase 1, exposes no project data)

| Method | Path | Result |
|---|---|---|
| GET | `/api/v1/system/info` | `{name, version, contractVersion, phase, serverTime}` |
| GET | `/api/v1/system/stream` | SSE, `event: heartbeat` every 15 s |
| GET | `/actuator/health`, `/health/liveness`, `/health/readiness` | Spring Boot health |

## Internal API (`/internal/v1`, header `X-Qai-Internal-Token`, never exposed by nginx)

| Method | Path | Body (schema `$defs` in `worker-protocol.schema.json`) | Result |
|---|---|---|---|
| POST | `/internal/v1/jobs` | `SubmitJobRequest` | 201 `Job` (created) / 200 `Job` (idempotent repeat) |
| GET | `/internal/v1/jobs/{id}` | — | `Job` |
| POST | `/internal/v1/jobs/{id}/lease` | `LeaseRequest` | `Job` (RUNNING) / 409 `JOB_NOT_LEASABLE` |
| POST | `/internal/v1/jobs/{id}/heartbeat` | `HeartbeatRequest` (+ optional `progress`) | `HeartbeatResponse` {state, leaseExpiresAt, cancelRequested, pauseRequested} / 409 `LEASE_NOT_HELD` |
| POST | `/internal/v1/jobs/{id}/complete` | `CompleteRequest` {outcome, result?, checkpoint?, error?} | `Job` |
| POST | `/internal/v1/jobs/{id}/cancel` | — | `Job` (idempotent) |
| POST | `/internal/v1/jobs/{id}/pause` | — | `Job` (idempotent) |
| POST | `/internal/v1/jobs/{id}/resume` | — | `Job` |
| POST | `/internal/v1/workers/heartbeat` | `WorkerHeartbeat` | 204 |
| GET | `/internal/v1/workers` | — | active workers |

`Job` = `job.schema.json`. Outcomes in `CompleteRequest`: SUCCEEDED, PARTIALLY_SUCCEEDED, FAILED (with
`error.retryable`), CANCELLED (only after a cancel request), PAUSED (with checkpoint).

## Domain contracts defined for later phases

`project`, `environment`, `application-module`, `exploration-job`, `agent-task`, `evidence`, `test-case`,
`test-script`, `generation-job`, `execution-run`, `execution-result`, `artifact`, `change-set`,
`audit-event`, `application-event`. They are compiled and validated by the contract tests now so later phases build
on stable shapes.
