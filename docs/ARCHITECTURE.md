# Architecture

## Overview

```
 Browser ──► nginx (frontend container) ──► /api, /actuator/health ──► Backend (Spring Boot, modular monolith)
                       ✕ /internal (blocked)                              │  MySQL 8.4  (authoritative state)
                                                                          │  Redis 8.4  (streams: dispatch + events)
                                                                          ▼
                 Redis Streams  qai:jobs:ai / qai:jobs:automation  ◄── outbox relay
                       │                         │
                 ai-engine (Node)          automation-engine (Node + Playwright)
                       └──── internal REST: lease / heartbeat / complete (X-Qai-Internal-Token) ────► Backend
```

* **Backend**: one deployable, 24 feature modules under `com.qai.*`, each owning its tables.
* **Workers**: stateless Node services built on `@qai/worker-runtime`; scale horizontally.
* **Contracts**: JSON Schemas in `packages/contracts/schemas/v1` are the single source of truth for both sides.

### AI orchestration (Phase 4)

```
 Studio / API ─► exploration.run | ai.orchestrate (queue ai) ─► ai-engine Orchestrator
   1. GET config (usable providers, budgets, overrides)          ─┐
   2. exploration.crawl child job (queue automation) ─► crawler   │ all via /internal/v1/ai/jobs/{id}/…
   3. plan: categories → deterministic DAG, or AI plan validated  │ (lease-bound, X-Qai-Worker-Id)
   4. runGraph: bounded parallel agents, validated outputs only   │
      each agent ─► AiGateway ─► reserve budget ─► provider SDK ─► settle usage / cache
   5. tasks + attempts + evidence persisted; consolidated result  ─┘
```

`ai-engine/src`: `gateway/` (types, errors, resilience, schema, provider adapters, gateway), `agents/` (14
definitions, prompts, untrusted-data handling, deterministic preprocessing), `orchestrator/` (dag, planner,
executor, job handler), `tools/crawl.ts`, `runtime.ts` (backend port). Provider limits and circuit breakers are
process-wide (`ProviderRegistry`); budgets, tasks and caches live in MySQL.

### Application discovery (Phase 5)

```
 Explorer form / Studio ─► exploration.discover (queue automation) ─► automation-engine discoveryHandler
   1. GET context (environment, deny patterns, mutation approval, auth profile)      ─┐
   2. sign in: stored session | cookies | token | form | manual (visible browser,     │ /internal/v1/discovery/
      person confirms in the UI, session encrypted into the vault)                   │ jobs/{id}/… and the
   3. BrowserPool: shared engine process, isolated context; guard on every request   │ audited credential
   4. bounded BFS lanes: extract structure, reveal-only clicks, record blocked actions │ reveal (lease-bound)
   5. redacted evidence (PNG, DOM, ARIA, network) ─► POST /evidence (hash-verified)   │
   6. page batches ─► POST /pages ─► KnowledgeGraphService (canonical modules)        │
   7. validated ExplorationReport = job result; POST /complete                       ─┘
```

`automation-engine/src`: `browser/pool.ts` (browser manager), `discovery/` (`explorer.ts` handler, `auth.ts`,
`guard.ts` request policy, `safety.ts` classification, `extract.ts` in-page extraction, `redact.ts`, `routes.ts`,
`client.ts` backend port). The backend `discovery` module owns the knowledge graph; the ai-engine runs discovery as
a child of Studio explorations (`tools/crawl.ts` `runDiscovery`).
### Test execution (Phase 8)

```
 Execution › New run / schedule tick / CI token ─► POST /executions ─► ExecutionSelector resolves the published
   repository (files, @TC-n greps, serial + blocked tests, roles) ─► execution_runs (QUEUED)
   ─► one execution.run job per shard (queue automation, ≤ files)
 automation-engine executionRunHandler (per shard):
   GET /context + /snapshot (hash-checked) ─► workspace (repo ro, qai support files, auth, out, tmp)
   ─► executor: CONTAINER (docker, internal network + proxy sidecar) or PROCESS (Node permission model + proxy)
   ─► roles signed in from auth profiles ─► storage states ─► preflight: launch each browser target
   ─► `playwright test --list` ─► select ─► deterministic LPT split by file ─► POST /inventory
   ─► waves of files (custom reporter: test/step/retry events) ─► serial phase for mutations (shard 0)
   ─► POST /results (final outcome + attempts) + /artifacts (screenshots, videos, traces, blob report) ─► /finish
 backend: shards terminal ─► run COMPLETED / PARTIALLY_COMPLETED / FAILED / CANCELLED, counts, modules' last status,
   READY_FOR_AUTOMATION ─► AUTOMATED ─► execution.report job: merge-reports ─► HTML + JSON + JUnit
 ExecutionMaintenance: reconcile every 10 s (re-queued jobs ─► shard QUEUED; ended jobs without finish ─► shard
   FAILED/CANCELLED; finalize; report job lost ─► FAILED; overdue runs cancelled); artifact retention hourly.
 ScheduleTicker (30 s): due schedules (FOR UPDATE SKIP LOCKED) ─► one run per occurrence (idempotency key).
```

Backend `execution`: `ExecutionService` (start, limits and capacity, cancel, re-run), `ExecutionSelector`,
`ExecutionStore`, `ExecutionRuntimeService` (worker protocol, finalization, recovery, retention),
`ExecutionReadService` (views, summaries, trends, artifacts, report zip), `ExecutionLimitsService`, `CiTokenService`,
`web/*` controllers, `internal/ExecutionMaintenance`; `scheduling.ScheduleService` + `internal/ScheduleTicker`.
automation-engine `src/execution/`: `run.ts` (handler), `plan.ts` (selection, keys, balance, waves, outcomes),
`config.ts` (generated `qai.run.config.ts` wrapping the repository's config), `reporter.ts` (NDJSON live reporter),
`executor.ts` (process / Docker), `proxy.ts` (egress proxy), `workspace.ts`, `client.ts`, `report.ts` (merge job).
Frontend `pages/dashboard/ExecutionPages.tsx`, `SchedulesPage.tsx`, `pages/project/CiTokensTab.tsx`,
`pages/ExecutionLimitsPage.tsx`, `lib/executions.ts`.

### Intelligent maintenance (Phase 9)

```
 exploration completes ─► ChangeDetectionService.snapshot (graph_snapshots)
 MaintenanceSweep (30 s) ─► detect: compare with previous snapshot (same environment + role) ─► change_reports/items
                         ─► process: LOCATOR → locator_repairs (auto-apply HIGH by policy)
                                     REMOVED / PERMISSION / BUSINESS_RULE → change set for review
                                     other script-affecting changes → ScriptRunService.submitSystem(modules)
                         ─► followRepairs: run PUBLISHED → repair PUBLISHED; REJECTED/FAILED → evidence restored
                         ─► TestHealthService.processRuns: flaky history + rules analysis (+ repairs from LOCATOR failures)
                         ─► Git export of new versions (if enabled)
 Reconciliation (6 h, CHECK only; REPAIR on request) ─► quarantine + rebuild from the head publication
```

Change detection lives in `discovery` (it owns the graph); repairs, analysis and flaky management in `maintenance`;
reconciliation and Git export in `testrepository`. Regeneration reuses the Phase 7 pipeline unchanged (deterministic
builder, validation, atomic publication), so maintenance never writes repository files itself.

### Production readiness (Phase 10)

```
 event_log ─► NotificationSweep (10 s) ─► NotificationDispatcher.ingest (per-project cursor, one transaction)
                                         ├─► project_notifications (in-app inbox, per-user read markers)
                                         └─► notification_deliveries (outbox; one per subscribed channel or CI callback)
            NotificationDispatcher.deliver ─► claim (SKIP LOCKED, 2 min lease) ─► network policy ─► signed POST
                                         ─► DELIVERED / RETRYING (backoff) / DEAD (replayable)
 ScheduleTicker (30 s) ─► due rows (SKIP LOCKED) ─► missed? (15 min grace: RUN_ONCE / SKIP)
                       ─► EXECUTION: ExecutionService.start  |  EXPLORATION: DiscoveryService.submitScheduled
 CI ─► POST /ci/executions (+ X-Qai-Callback-Url) ─► GET /gate (CiGate, pure) ─► callback via the same outbox
 InsightsService ─► SQL read models over execution_tests, agent_attempts, ai_usage, jobs, workers (MEASURED/ESTIMATED)
```

The `notifications` module owns the channels, the outbox and the inbox. It reads the event log through
`EventQueryService` system methods and seals secrets with `credentials.SecretSealer`. `execution` depends on it only
to register CI callbacks. Deployment, backups and recovery are described in `OPERATIONS.md`.

### Script generation and repository (Phase 7)

```
 Script repository › Generate ─► POST /script-runs ─► script_runs (QUEUED) ─► script.build (queue automation)
   automation-engine scriptBuildHandler:
     GET /internal/v1/scripts/jobs/{id}/context ─► render (framework + specs + test data, carried bodies)
     ─► validate: paths, secrets, AST policy, imports, env, tsc, ESLint, identity, traceability
        ─► only if clean: sandboxed `playwright test --list` ─► compare listed tests
     ─► attribute errors to cases, exclude, re-render (≤ 4 rounds) ─► POST /result
   backend ScriptRunService decides:
     cases without rendering / rejected, useAi, repairs < 2 ─► script.author (queue ai, script-authoring agent)
        ─► POST /bodies ─► next script.build
     valid ─► PublicationService: PREPARED journal (head lock, base check) ─► staging tree ─► atomic rename
        ─► COMMITTED (versions, case mappings, manifest, head); unresolved cases ─► script_quarantine
     unattributable errors ─► FAILED, nothing published
 Manual edit: PUT /repository/files/{id} ─► VALIDATE run ─► same pipeline ─► EDIT publication or REJECTED
```

Backend: `generation.ScriptRunService` (runs, state machine, context, authoring rounds), `testrepository`
(`PublicationService` atomic publication + recovery, `RepositoryService` / `RepositoryQueryService` reads, rollback,
quarantine, `ScriptPaths` path policy, `internal.PublicationRecovery` scheduled sweep). automation-engine
`src/scripts/`: `paths.ts`, `templates.ts`, `render.ts`, `policy.ts`, `validate.ts`, `build.ts`. ai-engine
`src/scripts/handler.ts` (agent `script-authoring`, excluded from generic planning). Frontend
`pages/dashboard/RepositoryPage.tsx` + `lib/scripts.ts` (tree, highlighter, line diff).

### Test case generation (Phase 6)

```
 Test cases › Generation ─► POST /generation/runs ─► generation.test-cases (queue ai) ─► ai-engine generationHandler
   1. GET /internal/v1/generation/jobs/{id}/context (bounded: modules, pages, elements, endpoints,
      APPROVED requirements, existing cases, policy)
   2. evidence rules (deterministic) ─► POST /drafts in batches ≤ 100
   3. optional design agents (≤ 4 parallel, budgets + reuse via the AI runtime) ─► POST /drafts
   4. backend per draft: normalize + validate ─► DraftEvidence check ─► fingerprint lookup
        same content → UNCHANGED · same scenario → new version (same id) · near-duplicate / policy → PROPOSED
        otherwise → new DRAFT case + links + similarity flags; generation_results row per draft
   5. totals on the job result and in generation_jobs; events in Live Logs
```

Backend `generation` module: `GenerationService` (requests, runs, held drafts, policy), `GenerationRuntimeService`
(lease-bound context + draft evaluation), `DraftEvidence`, `RequirementService` + `RequirementParsers` (text,
CSV, OpenAPI JSON/YAML), `TraceabilityService` (matrix, coverage). `testcases` module: `TestCaseService` (manual
create/edit/status/bulk/versions/evidence), `TestCaseRules` (normalization, validation, fingerprint, similarity),
`TestCaseExchange` (export/import via `common.io` `Csv` / `Xlsx`). ai-engine `src/generation/`: `rules.ts`,
`handler.ts`, `types.ts`; the nine design agents live in `agents/definitions.ts` and are excluded from generic
planning.
## Modules

Each module is a package `com.qai.<module>` with a `package-info.java` stating responsibility, owned tables and
allowed dependencies. Public surface: the module's root package and `api` subpackage. Private: `domain`
(entities, repositories), `internal` (adapters, schedulers), `web` (controllers). `common` is the shared kernel and
is exempt from the private-subpackage rule. Enforced by `backend/src/test/java/com/qai/architecture/ModuleBoundariesTest.java`.

| Layer | Modules | Status (end of Phase 2) |
|---|---|---|
| Kernel | common (incl. `security` Permission/ProjectAccess/CurrentUser, `net` UrlPolicy/Cidr), configuration | implemented |
| Platform | authentication (internal token, Spring Security chains, JWT, sessions, rate limits), events (outbox, domain events), audit, artifacts (storage), orchestration (jobs, workers) | implemented |
| Identity & tenancy | users, authorization (RBAC), projects, environments (+ network policy), credentials (vault, auth profiles) | implemented (Phase 2) |
| AI | ai, agents | boundary + schema |
| QA domain | discovery, testcases, testrepository, generation, execution, reporting, scheduling, maintenance | boundary + schema |
| Cross-cutting | notifications, analytics | boundary + schema |

Dependency direction (simplified): kernel ← platform ← identity/tenancy ← AI ← QA domain. The authoritative table
is `ALLOWED` in `ModuleBoundariesTest`.

## Durable jobs

The `jobs` table is the control plane for every asynchronous unit of work; domain tables
(`exploration_jobs`, `generation_jobs`, `execution_runs`) share the job's primary key and hold domain data only.

**State machine** (`packages/contracts/schemas/v1/job-states.json`, mirrored by `JobState` in Java and
`@qai/contracts` in TS, verified by contract tests on both sides):

```
QUEUED ──lease──► RUNNING ──► SUCCEEDED | PARTIALLY_SUCCEEDED | FAILED
  │  ▲               │  ├─ retryable failure / lease expired ──► QUEUED (next_attempt_at = now + backoff)
  │  │               │  ├─ pause requested ──► PAUSED (checkpoint kept) ──resume──► QUEUED
  │  └── resume ─────┘  └─ cancel requested ──► CANCELLING ──► CANCELLED
  ├──pause──► PAUSED
  └──cancel─► CANCELLED
```

**Guarantees and mechanisms**

| Concern | Mechanism |
|---|---|
| Authoritative state | MySQL row per job, `SELECT … FOR UPDATE` on every transition, `@Version` optimistic check |
| Dispatch | Transactional outbox (`outbox_events`) written in the same transaction as the state change; `OutboxRelay` XADDs to the queue stream (`MAXLEN ~`), at-least-once |
| Duplicate messages | Harmless: a worker must **lease** the job (`POST /internal/v1/jobs/{id}/lease`); only a QUEUED, due job is leasable |
| Idempotent submission | `Idempotency-Key` header or body field; unique index on (project scope, type, key); concurrent duplicates resolved by re-read |
| Ownership | Lease (`lease_owner`, `lease_expires_at`) renewed by heartbeats; only the owner may heartbeat/complete |
| Crash recovery | `JobMaintenance` reaps expired leases (retry or fail), re-dispatches due jobs without a live message (`redispatch-after`), and XAUTOCLAIM in workers reclaims pending stream entries |
| Retry | Bounded `max_attempts`, exponential backoff with equal jitter (`RetryPolicy`), only for `retryable` errors |
| Dead letter | Final failures are `FAILED` with `dead_lettered_at` and a message on `qai:jobs:dead-letter` |
| Cancellation / pause | Cooperative: flags returned in heartbeat responses; workers abort via `AbortSignal` and report `CANCELLED` / `PAUSED` with a checkpoint |
| Concurrency | Per-worker concurrency slots; multi-instance maintenance with `FOR UPDATE SKIP LOCKED` |
| History | `job_attempts` row per lease; `application_events` + `qai:events` stream for every state change; `audit_logs` for control actions |

## Storage

`StorageService` (module `artifacts`) is the only way to touch files. Keys are validated relative paths
(`StorageKey`: no `..`, absolute paths, drive letters, reserved Windows names, hidden segments; ≤ 512 chars,
≤ 16 levels). Layout: `<root>/projects/<projectId>/<area>/<key>` — project isolation by construction. Writes go
to `<root>/.staging`, are fsynced and atomically moved; whole trees are published atomically via
`openStaging(...).publish(...)`. Symlinks inside the tree are rejected. The local backend was the only Phase 1
implementation; the interface is shaped for an S3 implementation (keys, not paths, cross the boundary). Since D77,
`QAI_STORAGE_BACKEND=s3` stores the immutable areas in an S3-compatible bucket and keeps tree publishing local.

## Observability

JSON logs (logstash layout) with `correlationId` in MDC; the `X-Correlation-Id` header is accepted (sanitised)
or generated and echoed, and propagated into jobs, events, outbox rows and audit records. Health:
`/actuator/health/liveness`, `/actuator/health/readiness` (db, redis, storage); outbox backlog is exposed as an
`outbox` health contributor. Workers expose `/health/live` and `/health/ready` and send registry heartbeats.

## Request security (Phase 2)

```
request ─► SecurityFilterChain
            ├─ /internal/**  : InternalApiTokenFilter (X-Qai-Internal-Token), no sessions, no CORS
            └─ /api/**       : CORS ─► BearerTokenAuthenticationFilter (HS256 JWT, Nimbus)
                                       └─ SessionAuthenticationConverter: session active? load global roles
                                ─► ApiRateLimitFilter (Redis, per user+IP) ─► controller
controller ─► service ─► ProjectAccess.require(projectId, permission)   (authorization module)
                           non-member → 404, missing permission → 403, denial audited (REQUIRES_NEW)
```

* The JWT carries identity and session id only; authorization data is read per request, so revocation and role
  changes are immediate. Sessions, refresh tokens and one-time tokens live in MySQL (authoritative); Redis only
  holds rate-limit counters.
* `users` owns accounts and one-time tokens; `authentication` owns sessions/tokens and the filter chains;
  `authorization` owns roles, permissions and memberships and implements `common.security.ProjectAccess`, which
  every other module uses (no module depends on `authorization` internals).
* `environments` owns `NetworkPolicyService` (UrlPolicy + admin allowlist); `credentials` uses it for auth-profile
  URLs and owns the vault (`EnvelopeCipher`, AES-256-GCM, master key from env) and auth profiles. Credential reveal
  checks the job lease through `orchestration`'s public API.
* Events: `UserDeactivated` / `PasswordChanged` (Spring application events) revoke sessions in `authentication`.
* Frontend: `AuthProvider` keeps the access token in memory and silently refreshes via the HttpOnly cookie
  (single-flight, CSRF header); navigation and project tabs are filtered by `/me/permissions` and
  `/projects/{id}/my-permissions`; the server enforces everything again.

See `SECURITY_MODEL.md` for the full model.

## Real-time

`GET /api/v1/system/stream` (public SSE) emits `heartbeat` events.

Project events (Phase 3):

```
JobService / StudioService / worker events ─► ProjectEventLog.append (same TX: sequence + event_log insert,
                                                                      EventSanitizer first)
        after commit ─► EventNotifier ─► local EventStreamHub.wake()  +  Redis PUBLISH qai:events:live
                                                                         └─► other instances' hubs
EventStreamHub (one delivery thread): per stream cursor ─► SELECT … WHERE sequence > cursor ─► SSE
        poll fallback 2 s · heartbeat 15 s · access re-check 30 s · replay ≤ 5000 then `gap`
Browser: lib/events.ts (fetch + SseParser) ─► EventBuffer (order + dedup) ─► Live Logs / Studio / Execution
        reconnect with jittered backoff and Last-Event-ID
```

Dashboards are served by read-model services (`analytics.DashboardService`, `ExplorerReadService`,
`agents.AgentMonitorService`, per-module query services) that aggregate MySQL with bounded, paged queries.
The frontend keeps the selected project in `ProjectProvider` (id in localStorage, permissions from the server).