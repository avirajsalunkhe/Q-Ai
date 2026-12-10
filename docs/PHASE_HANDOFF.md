# Phase handoff: Phase 4 → Phase 5

## What Phase 5 can rely on

* **AI gateway** (`ai-engine/src/gateway`): `AiGateway.generate({ agent, tier, system, prompt, output, maxOutputTokens,
  tools?, executeTool?, signal, attemptId?, onEvent? })` returns a schema-validated value plus provider, model,
  usage and cost. It handles provider selection by tier, fallback (only if the project enables it, only between
  usable providers), retries with jittered backoff and Retry-After, per-provider rate limits/concurrency/circuit
  breakers (process-wide `ProviderRegistry`), budget reservation and settlement, response cache and in-flight
  dedup. Adding a provider = a `ProviderAdapter` + one case in `providers/index.ts`; agents do not change.
* **Agents** (`ai-engine/src/agents/definitions.ts`): 14 declarative definitions (input context slices, output
  schema in `agents.schema.json`, tier, tools, limits, upstream, failure behaviour). Prompts put all variable content
  in `<untrusted_data>` blocks (`untrusted.ts`); bump `PROMPT_VERSION` when prompts change.
* **Orchestrator** (`ai-engine/src/orchestrator`): `exploration.run` (Studio) and `ai.orchestrate` (generic:
  `agents`, `categories`, `inputs`, `prompt`) jobs on the `ai` queue. Plans are deterministic from categories or an
  AI plan validated as a DAG (≤ 24 tasks, no orchestrator node, allowed agents only, canonical edges added); runs
  with bounded parallelism; persists every task in `agent_tasks` (unique per job + task key) so a restarted worker
  resumes; reuses outputs whose input hash is unchanged.
* **Validated outputs** are stored per task in `agent_tasks.output` (test cases, scripts, findings, verdicts,
  change impact, failure diagnoses, maintenance proposals). The job result is a compact consolidated summary.
* **Crawler** (`automation-engine`, `exploration.crawl` child job): read-only, policy-checked map of pages, forms
  (field names/types only), buttons and endpoints. Evidence is written to `application_pages` / `exploration_evidence`.
* **Backend runtime API** (`/internal/v1/ai/jobs/{id}/…`, lease-bound with `X-Qai-Worker-Id`): config, budget
  reserve/settle/release, cache, tasks, attempts, reuse, context, evidence. Admin catalogue and project AI policy
  APIs with UI (Administration › AI providers, Project › AI policy).

## Required next (Phase 5)

1. **Publish agent outputs**: turn validated `TestDesignOutput` into `test_cases` rows and `ScriptOutput` into
   repository scripts (review/approval step; scripts are text only today and are never executed or committed).
2. **Authenticated and mutation exploration**: apply Studio auth profiles in the crawler (lease-bound credential
   reveal, `requiresInteraction` pause) and the approved mutation mode. Today both are reported in Live Logs as
   unsupported and the crawl stays anonymous and read-only.
3. **DNS pinning in the crawler**: Chromium resolves names itself; every request origin is checked with the
   network policy, but a rebinding between check and connect is not prevented. Route through a pinning proxy.
4. **Execution engine** consuming the published scripts; feed failures into `ai.orchestrate` with
   `agents: ["failure-analysis"]` and change sets into `change-detection` / `maintenance`.
5. Optional: stream provider output to Live Logs as progress (the gateway uses streaming for Anthropic already;
   only final, validated output is exposed by design).

## Rules to keep (Phase 4 additions)

* Agents never get tools beyond their definition; every tool call is checked (agent, call count, same origin)
  before it runs. No shell, file system or repository tool exists.
* Model identifiers and prices only come from the catalogue (`ai_models`); never hard-code them.
* Never log or emit prompts, raw responses, API keys or model reasoning. Events carry provider, model, tokens,
  cost, duration and sanitized error codes only.
* Treat everything from the application under test (DOM, API data, documents, crawl output) as untrusted data.

## Upgrade notes (Phase 3 → 4)

1. No new required secrets. Optional `QAI_LIVE_AI_ADAPTER` / `QAI_LIVE_AI_MODEL` / `QAI_LIVE_AI_API_KEY` enable the
   live-provider smoke test only.
2. Deploy order: backend first (Flyway V11 is additive), then the ai-engine (handles `exploration.run` and
   `ai.orchestrate` on queue `ai`) and the automation-engine (`exploration.crawl`), then the frontend.
3. Studio requests now go to the `ai` queue. Requests recorded by Phase 3 on the `automation` queue stay QUEUED
   (no automation worker handles `exploration.run`); cancel and resubmit them.
4. To use AI: an admin adds a provider + models with prices (Administration › AI providers), enables it and
   approves data sharing; each project stores its provider key as an `API_KEY` credential whose `provider` is the
   provider key; optionally set a project AI policy (allowed providers, fallback, job budgets, agent overrides).
5. Rollback: redeploy the Phase 3 build. V11 only adds tables/columns; Phase 3 ignores them. Studio requests made
   after the upgrade sit on the `ai` queue until Phase 4 workers return.

## Phase 4 verification record (2026-12-10, Windows 11, Docker 29.9, JDK 21.0.13, Node 26.13)

See `IMPLEMENTATION_STATUS.md` for the per-area evidence. Gates: `mvnw verify` (unit + all ITs incl.
`AiOrchestrationIT`), `npm run build` / `typecheck` / `test` for every workspace, smoke test against the host
stack, secret scan. The live-provider smoke test was not run (no provider key configured).

## Phase 3 → 4 handoff (history)

### What Phase 4 could rely on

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

### Required next (Phase 4) — done, see above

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
