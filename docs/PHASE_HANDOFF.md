# Phase handoff: Phase 3 → Phase 4

## What Phase 4 can rely on

* **Project events**: inject `com.qai.events.ProjectEventLog` and call `append(EventDraft.of(type, projectId,
  stage, severity, message).withJob(..).withRun(..).withMetadata(..).withModule(..))` inside the business
  transaction. Sanitizing, sequencing and live delivery are handled. Never put secrets or model reasoning in
  messages; metadata keys that look sensitive are redacted anyway.
* **Worker events**: handlers call `ctx.emitEvent({ eventType, stage, severity, message, metadata?, agentId?,
  moduleName?, progressPercent?, runId? })` (best effort; only for project-scoped jobs while holding the lease).
  Emit concise decision summaries and observable actions only.
* **Capabilities**: a worker advertises the types it registered (`jobTypes` on heartbeats). The first worker that
  registers an `exploration.run` handler on the `automation` queue makes waiting Studio requests dispatch on the
  next redispatch sweep (≤ 2 min) or on resume.
* **Studio requests**: payload of the `exploration.run` job + the `exploration_jobs` row hold the validated scope
  (environment, URL, module, prompt, auth profile, categories, depth, provider/model, maxTokens, browsers,
  viewport, headless, maxRunMinutes, mode). Re-validate at execution time (policies can change while queued).
* **Job control**: `/api/v1/projects/{p}/jobs/{id}/pause|resume|cancel` already work; RUNNING jobs see
  `pauseRequested` / `cancelRequested` through heartbeats (Phase 1 runtime).
* **Read models**: dashboard, explorer, agent monitor, listings already read `application_modules` (status,
  change_status, last_* timestamps), `discovered_pages`, `agent_tasks`, `ai_usage_records`, `test_cases.category`,
  `execution_results.browser`. Populate these and the UI shows real data with no frontend change.
* Everything from Phases 1–2 (jobs, outbox, storage, auth, RBAC, `ProjectAccess`, vault, network policy).

## Required next (Phase 4)

1. **Exploration worker** (`exploration.run` on `automation`): call `/internal/v1/network/check` for every URL and
   redirect (and pin the address), reveal credentials only through the lease-bound endpoint, pause for
   `requiresInteraction` auth profiles, respect read-only vs mutation mode, write discovered pages/modules and
   update `application_modules.last_explored_at` / `change_status`.
2. **AI provider adapters and agents** in `ai-engine`: record `agent_tasks` and `ai_usage_records` (tokens, cost)
   per request and enforce the project token/cost limits and the request's `maxTokens`.
3. Emit project events at each stage (`EXPLORATION`, `AGENT_TASK`, `AI_REQUEST`) with progress.
4. Report worker CPU/memory and the agent's current step if the monitor should show them (currently labelled
   unavailable).
5. Add a browser E2E test (e.g. Playwright, already used by automation-engine) for sign-in, navigation and live
   logs once there is real activity to render.

## Rules to keep (Phase 3 additions)

* No fake data: empty sections show empty states; metrics that are not collected are listed as unavailable.
* New event types: document them in `EVENT_CONTRACTS.md`; keep stages/severities in the shared enums.
* New dashboard data: extend the contract (`dashboard`/`listing`) first, keep queries bounded and paged.

## Upgrade notes (Phase 2 → 3)

1. Optional `.env` key `QAI_EVENT_STREAM_MAX` (default 500); no new required secrets.
2. Deploy order: backend first (Flyway V10 is additive), then workers (they send `jobTypes`; older workers
   without it are treated as handling every type), then the frontend; nginx gets the new SSE location.
3. Rollback: redeploy the Phase 2 build. V10 only adds tables/columns, which Phase 2 ignores. Event history stays
   for the next roll-forward.

## Phase 3 verification record (2026-12-10, Windows 11, JDK 21.0.13, Node 26.13)

| Gate | Result |
|---|---|
| `mvnw verify`: 171 unit/contract/architecture tests (1 skipped: symlinks on Windows) | pass |
| `mvnw verify`: 34 integration tests against real MySQL + Redis (`JobLifecycleIT` 9, `SecurityIT` 17, `ObservabilityIT` 8) | pass |
| `npm run build` / `typecheck` / `test` (contracts 15, worker-runtime 16, automation 1, frontend 43) | pass |
| Smoke test against host stack (backend 8081 + both workers): 20/20, incl. studio request → QUEUED awaiting worker → SSE delivery in order → cancel → CANCELLED event, no secret in stream, overview contract | pass |
| Frontend dev proxy: SPA deep links, authenticated SSE through the proxy (ready in < 100 ms) | pass |
| Not run this phase: full container stack (`start.ps1 -Containers`), browser-based visual check | — |

## Phase 2 → 3 handoff (history)

Phase 3 delivered the items listed for it: user-facing job API, project-scoped real-time updates (fetch-based
SSE, no tokens in URLs). Wiring workers to `network/check` and credential reveal moves to Phase 4 (first worker
that opens the application under test).
## Rules to keep

* Contracts first; contract tests on both sides (`*ContractConformanceTest`, contracts vitest).
* Module boundaries: update `ALLOWED` in `ModuleBoundariesTest` and `package-info.java` deliberately.
* Every new endpoint: authenticated by default (the chain denies unknown paths), permission check in the service,
  cross-project isolation test in an IT.
* Integration tests against real MySQL/Redis (`*IT`, auto-skipped when unreachable); `SecurityIT` shows how to
  sign in and call the API in tests.
* Migrations are append-only and additive (expand/contract).
* Secrets only via `.env` / environment; `scripts/setup` appends new keys for existing installs.

## Upgrade notes (Phase 1 → 2)

1. `scripts\setup.ps1` (or `setup.sh`): appends `QAI_JWT_SECRET`, `QAI_MASTER_KEY`, the bootstrap admin and the
   other Phase 2 keys to `.env` without touching existing values.
2. Start the backend: Flyway applies V7–V9 (additive), the RBAC seeder adds roles/permissions, the bootstrap
   admin is created. Sign in with `QAI_BOOTSTRAP_ADMIN_EMAIL` / `QAI_BOOTSTRAP_ADMIN_PASSWORD` and change the password.
3. Back up `QAI_MASTER_KEY`.
4. Rollback: redeploy the Phase 1 build; V7–V9 do not break it (no column it uses was changed or removed).
   Existing users, sessions and credentials stay in the database for the next roll-forward.

## Phase 2 verification record (2026-12-10, Windows 11, Docker 29.9, JDK 21.0.13, Node 26.13)

| Gate | Result |
|---|---|
| `mvnw verify`: 165 unit/contract/architecture tests (1 skipped: symlinks on Windows) | pass |
| `mvnw verify`: 26 integration tests against real MySQL 8.4 + Redis 8.4 (`JobLifecycleIT` 9, `SecurityIT` 17) | pass |
| `npm run build` / `typecheck` / `test` (contracts 15, frontend 18, worker-runtime, engines) | pass |
| Smoke test against host stack (backend on 8081 + both workers): 19/19, incl. sign-in, refresh rotation + CSRF, contracts, masking, SSRF, logout revocation | pass |
| Frontend dev proxy: SPA deep links, sign-in through the proxy with hardened cookies | pass |
| `.env` upgrade: missing keys appended, existing 40 lines unchanged, second run no-op | pass |

## Phase 1 verification record (2026-12-10)

Build/typecheck/tests, `mvnw verify` (116 unit + 9 IT), smoke test 13/13, dev proxy, and the full container stack
(7 services healthy, nginx blocks `/internal`, echo + Chromium jobs in containers): all pass.
