# Implementation status

Last updated: 2026-12-11 (protocol audit). **No phase is VERIFIED under the mandatory protocol (AGENTS.md):** the
phase gate fails. Earlier ✅ marks in the tables below mean "implemented, with the evidence listed"; they are not
gate verdicts. The authoritative per-requirement status is `docs/REQUIREMENT_TRACEABILITY.md`.

## Protocol audit (2026-12-11)

All 931 requirements extracted from the owner's phase prompts were traced to code, tests and runtime evidence
(`docs/verification/manifest.json`), and the full suite ran against the real stack with JUnit evidence
(`docs/TEST_RESULTS.md`: 587 test cases, 585 passed, 0 failed, 2 skipped; 21/21 smoke checks).

| Status | Count | Meaning |
|---|---|---|
| VERIFIED | 576 | Cited tests ran and passed in the recorded run, or a runtime record proves it |
| IMPLEMENTED | 296 | Code exists, nothing proves it yet (mostly UI without a browser-driven test, B-02) |
| BLOCKED | 49 | Needs a live AI provider (B-01) |
| FAILED | 9 | Implemented wrongly or partly (KNOWN_ISSUES.md) |
| NOT_STARTED | 1 | Page objects (Phase 7) |

Fixed in this audit: worker SIGKILL left the test runner and browsers running on Linux; backups listing archives
that were never written still passed verification; rule-only generation runs labelled as AI; the Studio token cap
was not enforced; 5xx/429 pages classified as changed; incomplete merged reports announced as complete; smoke checks
skipped silently; stale documentation. Open defects, blockers and resolution steps: `docs/KNOWN_ISSUES.md`.

## Phase 10 audit (2026-12-11)

A requirement-by-requirement audit of Phase 10 (and the approved e-mail, Prometheus/Grafana and S3 follow-ups),
run against real systems rather than files or UI. The requirement source is the Phase 10 list in
`PHASE_HANDOFF.md` ("Required next (Phase 10)"); the original prompt is not stored in the repository.

| Finding | Kind | Fix | Evidence |
|---|---|---|---|
| BUDGET_EXHAUSTED only fired when a job *failed* with AI_BUDGET_EXHAUSTED. Generation and script authoring continue without AI when the budget runs out, so they never notified. The IT only covered it with a hand-made event | Partially implemented (test used a synthetic event) | The budget service records `budget.exhausted` on the first refused reservation of a job (once per job, under the project lock it already holds; the refusal commits that event). It maps to BUDGET_EXHAUSTED; a failed job is JOB_FAILED only (no double notice) | `AiOrchestrationIT` (8 concurrent reservations, 6 refused, exactly 1 event), `NotificationTopicsTest`, `ProductionReadinessIT` |
| "Scheduled results" covered only scheduled *test runs*. A scheduled re-exploration produced no SCHEDULED_RESULT (nothing when it found no changes, or when it failed/was cancelled) | Missing | Jobs submitted by a schedule carry `trigger: SCHEDULE` in their lifecycle events; a scheduled `exploration.discover` reaching a terminal state is SCHEDULED_RESULT | `ProductionReadinessIT` (real schedule tick, job cancelled, in-app SCHEDULED_RESULT), `NotificationTopicsTest` |
| Phase 10 API responses (channels, deliveries, inbox, schedules, CI gate, insights) were never validated against their JSON Schemas (AGENTS.md rule 1); only sample objects were | Missing verification | Responses validated against `notification`, `execution` (ScheduleView, CiGateResult) and `analytics` schemas | `ProductionReadinessIT`, `ExecutionIT`, `IntegrationsIT` (all conform) |
| STALE worker registrations were never removed: every worker restart adds a row forever (seen live: 16 / 15 STALE), inflating `qai_workers` and the insights worker counts | Missing retention | `qai.jobs.worker-retention` (P7D): job maintenance deletes STALE workers silent for longer | `JobLifecycleIT.staleWorkerRegistrationsAreDeletedAfterRetention` |
| Backup/restore volume names were hardcoded `qai_*`: with `COMPOSE_PROJECT_NAME` set, backup archived the wrong volumes and restore wrote into the `qai` project's live volumes | Incorrect | Volume names (and the created volume's label) follow the compose project name in both script twins | Restore into an isolated `qai-restorecheck` project: database (89 tables, row counts) and both volumes restored, volume byte-identical to the source |
| Production images had never been built and the `app` stack never run in containers ("config only") | Unverified | Built all four images and ran the stack | All six services healthy; smoke 20/21 from inside the compose network (the 21st, OpenAPI export, is disabled in the prod profile by design); Prometheus scrapes `backend:8080` with the token (target up, 7 rules OK); container-mode backup VERIFICATION PASSED |
| A full restore had never been run (only the scratch-DB check) | Unverified | Run end to end in an isolated compose project (above) | `scripts\restore.ps1 -Files container`: RESTORE COMPLETE |
| `JobLifecycleIT` expected 17 migrations | Stale test | Expects 18 (V18) | `JobLifecycleIT` |

Verified and correct as found: schedule kinds, one-time runs, missed policy, pause/resume and duplicate prevention
(`ProductionReadinessIT`, `ScheduleCronTest`); signed webhooks, retries, DEAD, replay, retention; EMAIL channels
(real SMTP); CI gate, polling, JUnit and callbacks (`ExecutionIT`, smoke on a real run); MEASURED/ESTIMATED insights;
Flyway V18 with `ddl-auto: validate`; Nginx blocks `/internal/**` and every actuator path except health; the metrics
endpoint needs its token; secret scan clean. No mocks or placeholders found in production code.

Not verified on this machine: the bash twins of backup/restore beyond `bash -n` (they need `jq`, which is not
installed here; they target Linux hosts), AI behaviour against a live provider (no approved provider key), and a
production-volume benchmark.

Residual risk (accepted): a project's notification cursor is placed by the first sweep (every 10 s) after it is
created, so events in those first seconds are not notified. No run can start that quickly.

## Done in Phase 10: production readiness

| Area | Status | Evidence |
|---|---|---|
| Schedules: EXECUTION and EXPLORATION kinds, recurring (cron + IANA zone) and one-time, pause/resume, missed occurrences (RUN_ONCE / SKIP, 15 min grace), duplicate prevention across instances (SKIP LOCKED + occurrence idempotency key) | ✅ | `ScheduleCronTest`, `ProductionReadinessIT`, `ExecutionIT` |
| Notifications: in-app inbox with per-user read markers; signed webhooks (topics: generation/execution completed, tests failed, job failed, budget exhausted, app changed, repository inconsistent, scheduled result); retries, dead letters, replay, test delivery, secret rotation, retention | ✅ | `NotificationTopicsTest`, `ProductionReadinessIT` (real HTTP receiver on a private IPv4, signatures verified) |
| E-mail notifications (EMAIL channels through the outbox; activation and password-reset e-mails) | ✅ (approved follow-up) | `MailServiceTest`, `IntegrationsIT` (real SMTP via Mailpit), V18 (D75) |
| CI/CD: project tokens (Phase 8), polling, JUnit, server-side regression gate (pass rate, failure budget, flaky policy, not-run policy), signed webhook callbacks, deployment-smoke and GitHub Actions / GitLab examples | ✅ | `CiGateTest`, `ExecutionIT`, `ProductionReadinessIT`, smoke test (gate on a real run), `docs/CI.md` (YAML parsed, not run in GitHub/GitLab) |
| Analytics: pass/fail trend, run and test duration percentiles, flaky trend, browser compatibility, slowest tests, agent durations and tokens, AI tokens and estimated cost, queue latency, worker utilization; each section MEASURED or ESTIMATED; coverage/traceability from Phase 6 | ✅ | `InsightsPercentilesTest`, `ProductionReadinessIT`, benchmark |
| Production compose: Nginx edge, backend, both workers, MySQL, Redis; segmented networks, health checks, restart policies, resource limits, log rotation, scaling, TLS example, secrets guidance | ✅ | Images built, `--profile app` stack healthy, smoke 20/21 in-network (OpenAPI off in prod by design), container-mode backup verified (audit) |
| Prometheus metrics (token-protected), Grafana dashboard, alert rules | ✅ (approved follow-up) | `IntegrationsIT` (401/200), live scrape of the dev backend, `promtool check rules`, Grafana API and screenshot (D76, OPERATIONS.md §4a) |
| S3-compatible storage (hybrid) and off-host backup copy | ✅ (approved follow-up) | `S3StoragePropertiesTest`, `S3StorageIT`, smoke test with `QAI_STORAGE_BACKEND=s3`, backup copied to the bucket (D77, OPERATIONS.md §3, §7) |
| Reliability: verified backup and restore (scratch-DB restore check, manifest hashes, retention), stale jobs and DLQ (Phase 1 leases), worker health (heartbeats), abandoned workspace cleanup, notification retention, DR and upgrade runbooks | ✅ | backup run with VERIFICATION PASSED (OPERATIONS.md), `workspace-cleanup.test.ts`, `ProductionReadinessIT` (retention) |
| Security review of the new surface | ✅ | `SECURITY_MODEL.md` (Phase 10 review), `EventSanitizerTest` |
| Benchmarks (measured, small data) | ✅ | `docs/BENCHMARKS.md` |
| UI: Notifications page (inbox, webhooks, deliveries), schedule kinds/one-time/missed policy/pause, analytics insights | ✅ | frontend typecheck, tests, build |
| Flyway V17 | ✅ | ITs (clean migrate), dev DB migrated |

## Done in Phase 9: intelligent maintenance and change detection

| Area | Status | Evidence |
|---|---|---|
| Per-exploration graph snapshots; comparison with the previous successful snapshot of the same environment and role; dynamic values normalized | ✅ | `ChangeClassifierTest`, `MaintenanceIT` |
| Classification NEW / MODIFIED / REMOVED / LOCATOR / API_CONTRACT / BUSINESS_RULE / PERMISSION / VISUAL / INTEGRATION / UNCERTAIN; missing evidence → UNCERTAIN, verified removals only | ✅ | `ChangeClassifierTest`, `MaintenanceIT` (unvisited page kept) |
| Selective regeneration through traceability: unchanged re-exploration → no run, no new file version; UI-only change → only the UI spec gets a new version | ✅ | `MaintenanceIT` |
| Module ownership: parent discovered after child moves the module, regenerated file replaces the old path, case id/key and history kept | ✅ | `MaintenanceIT`, `DiscoveryIT` |
| Locator repair from evidence (equivalence checks, new case version with only evidence changed, validated regeneration, policy-gated auto-apply, revert on failed validation) | ✅ | `MaintenanceIT` |
| Failure analysis (rules for 9 categories, SIGNAL vs INFERENCE, review; optional AI via `failure-analysis` agent) | ✅ | `FailureClassifierTest`, `MaintenanceIT` (AI path: not tested at all; BLOCKED until a live provider is approved, and the AI agent can return only 5 of the 9 categories, see KNOWN_ISSUES.md) |
| Flaky management: history, thresholds, quarantine with reason, investigation, restoration, controlled rerun; never auto-disabled | ✅ | `MaintenanceIT` |
| Repository reconciliation: missing / modified / orphaned / manifest / blob checks; REPAIR quarantines and restores; audited | ✅ | `MaintenanceIT` |
| Rollback restores a valid version (reconciliation consistent afterwards) | ✅ | `MaintenanceIT` |
| Optional local Git export (no push, protected branches refused, manual commits never overwritten) | ✅ | `MaintenanceIT` (runs when Git is installed) |
| UI: Maintenance page (changes, repairs, failures, flaky, repository & Git) | ✅ | frontend typecheck, tests, build |
| Flyway V16 | ✅ | ITs (clean migrate) |

## Done in Phase 8: test execution engine and reporting

| Area | Status | Evidence |
|---|---|---|
| Modes: cases, scripts, modules, category, project, smoke, regression, tags, failed-test re-run, scheduled, CI; resolved on the server from the published repository (publication number + manifest hash recorded), confirmed by `playwright test --list` | ✅ | `ExecutionIT`, `execution.test.ts`, smoke test |
| Browsers Chromium, Firefox, WebKit (labelled "not Safari") + Chrome/Edge channels; desktop, mobile, tablet emulation; each target launched before tests (never substituted; unavailable targets reported, their tests NOT_RUN) | ✅ | `execution.test.ts` (3 engines × devices, Chrome unavailable in the container) |
| Administrator limits (workers, shards, retries, timeouts, run time, concurrency, engines, headed, video, isolation, container resources, retention) enforced on every request; project policy, environment and mutation capacity | ✅ | `ExecutionConfigTest`, `ExecutionIT` |
| Isolation: container (non-root, read-only, caps dropped, CPU/memory/PID limits, read-only snapshot, internal network + egress proxy, no Docker socket) and process (Node permission model, stripped env, proxy); allow-listed, address-pinned egress for browsers, API requests and Node HTTP | ✅ | `execution.test.ts` (both modes; egress blocked for browser and request fixture), `execution-plan.test.ts` (proxy) |
| Parallel workers, deterministic duration-weighted sharding without overlap, serial phase for approved mutations, unapproved mutations blocked | ✅ | `execution-plan.test.ts`, `execution.test.ts` (2 shards disjoint), `ExecutionIT` |
| Lifecycle: run and shard states, worker heartbeat, graceful cancel (no new waves, grace period), crash recovery (lease expiry → shard re-queued → re-run), overdue runs, stop after N failures | ✅ | `ExecutionIT` (recovery, cancel), `execution.test.ts` (cancel with grace) |
| Live logs from a custom reporter (test, step, retry, finish, egress) | ✅ | `execution.test.ts` (event types) |
| Reports: merged HTML (zip download), JSON, JUnit (CI); screenshots, videos, traces per attempt; project-scoped authorization, size limits, retention | ✅ | `ExecutionIT` (cross-project 404, report zip), `execution.test.ts` (merge), smoke test (JUnit) |
| Final outcomes kept distinct from retries (FLAKY, retries counted separately) in runs, summaries (browser, module, category), trends and dashboard | ✅ | `ExecutionIT`, frontend `executions.test.ts` |
| Schedules (cron + IANA zone, ≥ 5 min, one run per occurrence, pause), CI tokens (hashed, project-scoped, revocable, JUnit), cases → AUTOMATED after a passing run, module last execution status | ✅ | `ExecutionIT`, `ScheduleCronTest`, smoke test |
| UI: run dialog with preview, runs, run detail (shards, browsers, summaries, tests with attempts and artifacts, live log, cancel, re-run, report), history with trends, schedules CRUD, CI tokens tab, execution limits page | ✅ | frontend typecheck, tests, build |
| Flyway V15 (shards, tests, artifacts, limits, CI tokens; runs, results and schedules columns) | ✅ | ITs (clean migrate), dev DB migrated |
| Generated-script fixes found by real execution: fields and headings inside dialogs are revealed before they are asserted; API tests reach the application through the proxy | ✅ | `scripts.test.ts`, smoke test (19/19 executed tests pass) |

## Done in Phase 7: Playwright script generation and repository management

| Area | Status | Evidence |
|---|---|---|
| `@playwright/test` TypeScript generation from VALIDATED / READY_FOR_AUTOMATION cases: fixtures, helpers (semantic locators, API checks), per-spec test data, env config, role storage states; category layout `ui/{module}/rendering\|functionality.spec.ts`, `api`, `integration`, `security`, `accessibility`, `performance`, `visual` | ✅ | automation-engine `scripts.test.ts` (14), `ScriptRepositoryIT`, smoke test |
| Only executable expectations asserted; semantic locators, web-first assertions; no fixed waits, XPath, hard-coded credentials or URLs, swallowed failures | ✅ | `scripts.test.ts` (policy) |
| AI authoring of bodies for cases without a deterministic rendering (`script-authoring`, chunked, reused by input hash, NO_PROVIDER fallback) | ✅ | ai-engine `scripts.test.ts` (5) |
| Validation pipeline: paths, secrets, AST policy, imports, environment, `tsc`, ESLint, identity, traceability, sandboxed `playwright test --list`; tests never executed | ✅ | `scripts.test.ts`, smoke test (all checks PASSED) |
| Bounded repair (4 render rounds, 2 authoring rounds), quarantine, invalid files never published | ✅ | `scripts.test.ts`, `ScriptRepositoryIT` |
| Atomic, versioned publication: hashes, manifest, PREPARED journal, head lock + stale-base conflict, NO_CHANGES on identical trees, rollback as a new version, recovery and tree rebuild | ✅ | `ScriptRepositoryIT`, `ScriptPathsTest`, smoke test (rerun → NO_CHANGES) |
| Dashboard: tree, highlighting, metadata and mapped cases, validation results, version compare, editing through the pipeline, runs, publications/rollback, quarantine | ✅ | frontend `scripts.test.ts`, typecheck, build |
| Flyway V14 (5 new tables; test_scripts / test_script_versions columns) | ✅ | ITs (clean migrate) |

## Done in Phase 6: intelligent test case generation

| Area | Status | Evidence |
|---|---|---|
| Test case model: stable id + key, module, title, description, intent, category (13), scenario type (11), priority, severity, tags, preconditions, test data (descriptions only), steps and expected results with evidence basis, evidence refs, role, environment restrictions, mutation risk, automation feasibility, confidence, dependencies, assumptions, version, lifecycle status | ✅ | `TestCaseRulesTest`, `GenerationContractConformanceTest`, `GenerationIT` |
| Lifecycle DRAFT → VALIDATED → READY_FOR_AUTOMATION → AUTOMATED, BLOCKED (reason), DEPRECATED, ARCHIVED; AUTOMATED only with a script and evidence-backed expectations; edits return reviewed cases to DRAFT | ✅ | `GenerationIT`, frontend `testcases.test.ts` |
| Evidence basis OBSERVED / DOCUMENTED / INFERRED / UNKNOWN, re-checked on the server (foreign or unapproved refs dropped, unbacked claims downgraded, assumptions never asserted) | ✅ | `DraftEvidenceTest`, `GenerationIT` |
| Generation job `generation.test-cases` (queue `ai`): deterministic evidence rules (renders, required/boundary fields, revealed content, permissions, endpoints, acceptance criteria incl. one-line Given/When/Then, API operations) + 9 design agents (UI rendering, UI functionality, API, integration, security, accessibility, visual regression, performance, E2E) with budgets and reuse; runs without a provider (rules only) | ✅ | `generation.test.ts` (11), smoke test |
| Dedup: scenario fingerprint, unchanged content hash → no version, same scenario → new version with the same id, same-run duplicates, deterministic near-duplicate flags (token overlap ≥ 0.8, `TestCaseRules`) never merged | ✅ | `GenerationIT`, smoke test (rerun on unchanged evidence creates and updates nothing) |
| Approval policy (auto-accept; hold high-risk, low-confidence, unverified; max per run); held drafts approved/rejected by script.edit | ✅ | `GenerationIT` |
| Requirements: Markdown/text (stories, acceptance criteria, Gherkin), CSV, OpenAPI JSON/YAML (safe SnakeYAML); idempotent uploads, fingerprinted items, business rules need approval | ✅ | `RequirementParsersTest`, `GenerationIT` |
| Management API + UI: filters (status, category, scenario, priority, severity, basis, source, automation, tag, module, search), module counts, create/edit, bulk actions, versions + field comparison, evidence viewer, near-duplicate dismissal | ✅ | `GenerationIT`, frontend typecheck/tests/build, Playwright check of every view against the running stack |
| Export Excel/CSV/JSON (formula-neutralized, built-in xlsx writer) and validated import (preview, version check, all-or-nothing) | ✅ | `CsvXlsxTest`, `GenerationIT`, smoke test (export → import preview is a no-op) |
| Traceability matrix (requirements, pages, elements, endpoints, modules) and coverage reported separately (discovered, requirements, automation) with gaps, never "complete" | ✅ | `GenerationIT`, smoke test |
| Live Logs events and audit for generation, decisions, policy, requirements and case changes | ✅ | `GenerationIT`, `generation.test.ts` |
| Flyway V13 (5 new tables, test case/version/result columns, `ACTIVE` → `VALIDATED`) | ✅ | ITs (clean migrate), dev DB migrated on startup |
## Done in Phase 5: autonomous application discovery

| Area | Status | Evidence |
|---|---|---|
| Browser manager: Chromium, Firefox, WebKit (+ installed Chrome/Edge channels), shared processes with one isolated context per job, desktop/mobile/tablet emulation, context semaphore, idle close, timeouts, headed only when allowed, shutdown cleanup | ✅ | `discovery.test.ts` (one shared Chromium, two roles in separate contexts, contexts released after cancel/failure; Firefox and WebKit runs) |
| Sign-in: stored session (expiry + validation), cookie session, token header (same origin only), form sign-in (only sign-in endpoints may write), manual sign-in with visible browser + UI confirmation + encrypted session capture; MFA/CAPTCHA stop, never bypassed | ✅ | `discovery.test.ts` (signed in, stored/expired session, MFA stop, manual refused without display), `DiscoveryIT` (interaction + session storage), `discovery-policy.test.ts` |
| Exploration: bounded BFS queue (pages, depth, duration, concurrency), route + DOM-signature visited states, menus, breadcrumbs, sub-navigation, tabs, accordions, dialogs, tables, filters, pagination, forms and validation attributes, buttons, links, API calls with response shapes, third-party dependencies, permission evidence (DENIED / LOGIN_REDIRECT) | ✅ | `discovery.test.ts` against `samples/demo-app` |
| Safety: read-only default; non-GET aborted unless the environment approved mutation; GETs/links/labels naming state changes, environment blocked paths, downloads and dialogs blocked; reveal-only clicks; every block reported | ✅ | `discovery.test.ts` (sample app write counter stays 0, incl. a background POST and a GET reset link), `discovery-policy.test.ts`, smoke test |
| Evidence: masked screenshots, sanitized DOM, accessibility tree, network log; redacted in worker and backend; SHA-256 verified; deduplicated; stable ids | ✅ | `discovery.test.ts`, `DiscoveryIT`, `EvidenceRedactorTest` |
| Knowledge graph (V12): canonical module ids, slug paths + display names, aliases, merge, hierarchy precedence (breadcrumb > navigation > request > route), pages by route template, elements, endpoints, edges, per-role access | ✅ | `DiscoveryIT` (re-exploration, child before parent, parent after child, subsection URL as module, several URLs per page, same name in two branches), `RouteKeysTest`, smoke test (re-run adds no module) |
| Report: `ExplorationReport` with coverage statement, limitations and incomplete areas (never "complete") | ✅ | contract validation in worker + ai-engine tests |
| Live events: exploration started/page/module/error/completed, auth (valid, expired, signed in, challenge, waiting, stored), blocked-action counts, progress, graph changes | ✅ | `discovery.test.ts`, `DiscoveryIT`, smoke test |
| ai-engine: Studio explorations run `exploration.discover` with environment, auth profile, browser, viewport, headless and mode; generic jobs keep the anonymous crawl | ✅ | `handler.test.ts` |
| Frontend: Explorer › Discover application form; sign-in prompt (I have signed in / Cancel) on Studio, Explorer and Live logs | ✅ | typecheck, vitest, production build |
| Controlled sample app (`samples/demo-app`) | ✅ | used by worker tests and the smoke test |
## Done in Phase 4: multi-agent AI orchestration engine

| Area | Status | Evidence |
|---|---|---|
| Provider-independent gateway: Anthropic (streaming, structured output, strict tools, prompt caching), OpenAI (strict JSON schema / tools), Gemini (JSON schema, function calling) through the official SDKs; adapters injectable, no SDK retries | ✅ | `adapters.test.ts` (6, real SDK code paths with a stubbed transport) |
| Model routing by tier (FAST/BALANCED/DEEP) from the catalogue; no hard-coded model ids or prices | ✅ | `gateway.test.ts`, `AiOrchestrationIT` |
| Resilience: Retry-After + full-jitter backoff (bounded), per-provider rate limit, concurrency semaphore and circuit breaker shared by all jobs of a worker, timeouts, cancellation | ✅ | `gateway.test.ts` (19) |
| Fallback only when the project enables it and only to providers that are enabled, data-sharing approved, allowed by the project and have the project's key; never on request errors | ✅ | `gateway.test.ts`, `AiOrchestrationIT` |
| Budgets: worst-case reservation before each request (project monthly token/cost limits, job token/cost budgets), exactly-once settlement with server-side cost, release on failure; serialized per project | ✅ | `AiOrchestrationIT` (8 concurrent reservations → exactly 2 granted), `handler.test.ts` (budget stop) |
| Structured outputs validated against `agents.schema.json`; one repair turn, then INVALID_OUTPUT; response cache + in-flight dedup | ✅ | `gateway.test.ts` |
| 14 agents with input/output schemas, tools, limits, failure behaviour; prompt-injection hygiene (untrusted data blocks, delimiter neutralization, secret redaction, size bounds) | ✅ | `orchestrator.test.ts` |
| Orchestrator: deterministic or AI plan validated as a DAG (≤ 24 tasks, no recursion), bounded parallel execution, dependency gating, skip on missing required input, stop on budget exhaustion, cancellation propagation (incl. child crawl), recovery after restart, reuse of unchanged outputs | ✅ | `orchestrator.test.ts`, `handler.test.ts` |
| Tool permissions: only Discovery may crawl, call limit, same origin only; denied calls are logged | ✅ | `gateway.test.ts` (undeclared tool rejected), code review |
| Read-only crawler (`exploration.crawl`, real Chromium): policy check per navigation, origin and redirect; non-GET aborted; no values, bodies, cookies or headers recorded | ✅ | `crawl.test.ts` (3, local site, zero write requests reached the server) |
| Live Logs: orchestrator/agent/AI request lifecycle with provider, model, attempts, duration, tokens, cost, sanitized errors; no prompts, responses or reasoning | ✅ | `handler.test.ts` (no secret in events/result) |
| Backend: V11 (catalogue, project AI policies, reservations, response cache, `agent_tasks` extensions), admin catalogue + project policy APIs (audited), lease-bound engine runtime API, `ai.provider.manage` permission | ✅ | `AiOrchestrationIT` (5), `SecurityContractConformanceTest` |
| Frontend: Administration › AI providers (models, prices, enable, audited data-sharing approval), Project › AI policy, provider/model on AI Agents | ✅ | `ai-config.test.ts`, typecheck, build |
| Optional live-provider smoke test (env-gated) | ✅ (skipped unless configured) | `live-provider.test.ts` |

## Done in Phase 3: frontend dashboard and observability

| Area | Status | Evidence |
|---|---|---|
| Central event envelope (`platform-event.schema.json`): eventId, eventType, timestamp, projectId, jobId, runId, correlationId, agentId, moduleName, stage, severity, message, sanitized metadata, progress, gap-free per-project `sequenceNumber`; persisted in MySQL (`event_log`, V10) | ✅ | `ObservabilityIT` (8×20 concurrent appends, gap-free) |
| Secret redaction before storage (`EventSanitizer`: sensitive keys, bearer/basic/JWT/`sk-`/AWS/GitHub/Slack values, URL credentials, model reasoning keys; depth/size caps) | ✅ | `EventSanitizerTest` (6), `ObservabilityIT`, smoke test (no secret in stream) |
| Project event history (`after`/`before` paging, job/run/stage/severity/agent/text filters), NDJSON export | ✅ | `ObservabilityIT` |
| Authenticated, project-scoped SSE (`/events/stream`): ordered delivery, `Last-Event-ID` replay without duplicates, `gap` notice beyond replay limit, heartbeats, per-user/instance caps, access re-check and `revoked` on membership loss; Redis pub/sub wakes other instances | ✅ | `ObservabilityIT`, smoke test, dev-proxy check |
| Worker → backend events (`POST /internal/v1/jobs/{id}/events`, lease holder only); job lifecycle changes recorded as project events | ✅ | `ObservabilityIT`, worker-runtime tests |
| Capability-aware dispatch: workers advertise `jobTypes`; jobs nobody handles stay QUEUED (`job.awaiting_worker` event) instead of failing | ✅ | `JobLifecycleIT`, `ObservabilityIT`, smoke test |
| Project job API (`/api/v1/projects/{p}/jobs`: list/get/pause/resume/cancel, family permissions) | ✅ | `ObservabilityIT`, smoke test |
| AI Studio: options, real preflight (11 checks), idempotent submission that records a QUEUED `exploration.run` job and `exploration_jobs` row; read-only vs approved mutation mode | ✅ | `ObservabilityIT`, smoke test |
| Dashboard overview (per-section permissions, `restricted` list), trends, module tree, pages, test cases, scripts, manifests, execution runs/results, schedules, agent monitor (unavailable metrics listed) | ✅ | `ObservabilityIT` (empty-state zeros + contract validation) |
| Frontend: 16-section permission-based navigation, project selector, light/dark/system theme, responsive drawer, skip link; Overview, AI Studio, Projects, Explorer (keyboard tree), Test Cases, Repository, Execution, History, Reports (CSV/print), Live Logs, AI Agents, Schedules, Analytics, Integrations, Settings, Administration | ✅ | typecheck, production build, vitest (43), dev-proxy check |
| Shared UI: data table (sort, pagination, loading/error/empty), native `<dialog>` confirmations, toasts (live region), SVG charts with legends + table view, fetch-based SSE client (reconnect with backoff, resume, ordering/dedup buffer) | ✅ | `events.test.ts`, `dashboard.test.ts` |
| nginx: unbuffered proxy for `/api/v1/projects/*/events/(stream|export)` | ✅ | config review (container stack not re-run this phase) |
## Done in Phase 2: authentication, security and access management

| Area | Status | Evidence |
|---|---|---|
| Spring Security: separate chains for `/internal/**` (token) and `/api/**` (JWT), deny-by-default, CORS, CSP/HSTS/frame/referrer headers | ✅ | `SecurityIT`, smoke test |
| Login / logout, HS256 access tokens (15 min), sessions with idle + absolute expiry, session list/revoke | ✅ | `SecurityIT`, smoke test |
| Rotating single-use refresh tokens (HttpOnly cookie), reuse detection → session revoked, CSRF double-submit | ✅ | `SecurityIT`, smoke test, frontend `session.test.ts` |
| Argon2id hashing, password policy, lockout (5 / 15 min), per-IP login and per-user API rate limits (Redis) | ✅ | `SecurityIT` |
| Account lifecycle: admin invite + one-time activation link, admin reset link, deactivate/reactivate, change password (revokes sessions), bootstrap SUPER_ADMIN | ✅ | `SecurityIT` |
| MFA-ready schema; MFA-enabled accounts refused until the factor flow exists | ✅ | code + migration V7 |
| RBAC: 31-permission catalog, 5 default roles, custom project roles, global roles, membership with last-admin guards | ✅ | `DefaultRolesTest`, `SecurityIT`, `SecurityContractConformanceTest` |
| Server-side enforcement on every project-scoped route (404 non-member, 403 missing permission), denial auditing | ✅ | `SecurityIT` (cross-project isolation, unauthorized rejection) |
| Projects: CRUD, application info, allowed domains, execution/generation policies, retention, AI limits, archive/restore, members | ✅ | `SecurityIT`, smoke test |
| Environments: DEV/QA/STAGING/PROD/Custom, API base URL, origins, variables (secret names refused), restrictions; PROD mutation blocked by default | ✅ | `SecurityIT`, smoke test |
| SSRF / egress policy: scheme, user-info, domains, every resolved IP, metadata/loopback/link-local never allowed, private ranges via admin allowlist, redirect validation, worker check endpoint | ✅ | `UrlPolicyTest` (24), `SecurityIT`, smoke test |
| Credential vault: AES-256-GCM envelope encryption, AAD binding, key ids + previous keys, masking, rotate/revoke, lease-bound internal reveal, access auditing | ✅ | `EnvelopeCipherTest`, `CredentialMaskingTest`, `SecurityIT`, smoke test |
| Application auth profiles (manual browser, username/password, cookie session, token, storage state; per tested-app role; interaction flag) | ✅ | `SecurityIT` |
| Audit log API (`audit.read`) | ✅ | `SecurityIT` |
| Migrations V7–V9 (additive) | ✅ | `JobLifecycleIT`/`SecurityIT` (clean migrate), dev DB migrated on startup |
| Contracts: 9 new schemas, `project`/`environment` extended additively, TS types regenerated | ✅ | contracts tests, `SecurityContractConformanceTest` (7) |
| Frontend: sign-in, activation/reset, my account (sessions, password), users, roles, projects (settings, members, environments, credentials, auth profiles, audit), network allowlist; permission-based navigation | ✅ | vitest (18), typecheck, production build, dev-proxy check |
| Setup: new secrets generated; existing `.env` gets missing keys appended | ✅ | executed on Windows (idempotent) |

## Done in Phase 1

Monorepo and lock files; contracts v1 with TS/Java conformance; 24-module backend with ArchUnit boundaries;
Flyway V1–V6; durable jobs (lease, heartbeat, retry, dead-letter, cancel, pause/resume, recovery); transactional
outbox → Redis Streams; storage abstraction; ApiError/correlation IDs/JSON logs/health; internal API token; worker
runtime; ai-engine and automation-engine (real Chromium); frontend shell; Docker Compose + nginx; scripts. See
`PHASE_HANDOFF.md` history and git `1d89016`.

## Not implemented (later phases)

Not implemented: PDF/DOCX requirement uploads, embedding-based (semantic) similarity, form
submission in approved mutation environments, per-role comparison views, the integrations listed as "not available"
in the UI, the MFA factor flow (TOTP/WebAuthn), KMS-backed key wrapping, visual pixel baselines, remote browser
providers, DNS pinning for discovery and webhooks.
## Known limitations

* Webhook and callback URLs are checked by the network policy before every delivery, but the address is not pinned
  (DNS can change between the check and the connect); prefer allowed domains you control.
* A schedule keeps running after its creator loses access, until someone with `schedule.manage` pauses or deletes it.
* Benchmarks were measured on a small development dataset (docs/BENCHMARKS.md); production-volume performance is not
  measured.
* Webhook deliveries are sent sequentially by one sweep (at most 20 per 10 s cycle per instance); a slow receiver
  delays the others by up to its 10 s timeout.

* Change detection compares observed structure; visual changes are detected only from screenshot hashes (no pixel
  baseline), and VISUAL changes are informational.
* AI failure analysis has no automated test (the earlier claim of unit-level coverage was wrong, corrected 2026-12-11).
* Locator repair candidates come only from elements observed on the same page; a renamed control (different
  accessible name) is a removal + new element, proposed for review, not a repair.
* Git export is local; pushing and pull requests are left to people (PR-ready branch and commit summaries).

* Process isolation cannot stop test code from opening sockets that bypass the egress proxy (the Node permission
  model has no per-host network rule); use container isolation where Docker is available (D55). The proxy sees
  only host and port of HTTPS traffic.
* Remote browser providers (grids, cloud browsers) have an adapter interface only; no provider is implemented.
* Visual baselines are not created yet (visual tests compare only after a baseline exists).
* A shard whose worker dies is re-run from the beginning of its file list by the next worker (results are replaced,
  not duplicated).
* The script-authoring agent was exercised with scripted adapters, not a live provider.
* Publications are serialised per project inside one backend process (lock + head row); several backend replicas
  rely on the head row lock and the PREPARED journal.

* Test case similarity is lexical (token sets), not semantic: reworded duplicates with different vocabulary are not
  flagged. Requirement uploads accept text formats only (Markdown/text, CSV, OpenAPI JSON/YAML).
* Generation context is bounded (500 modules, 300 pages, 1500 elements, 300 endpoints, 500 existing cases); larger
  projects are generated per module (`truncated` is reported).
* Design agents run only when the project has an approved AI provider; they were exercised with scripted adapters,
  not live providers, in this phase.
* Without an SMTP server (`QAI_MAIL_*`), activation and reset links are shown once to the administrator who issues them.
* Rate limiting fails open when Redis is down (by design, D25); account lockout still applies.
* The crawler checks every navigation, redirect and request origin with `/internal/v1/network/check` but does not
  pin the resolved address (Chromium resolves DNS itself), so DNS rebinding between check and connect is not
  prevented yet. The same applies to discovery.
* Discovery identifies pages by route template: screens that differ only by query parameters share one page.
* Discovery screenshots cover the viewport only; content below the fold is in the DOM snapshot and accessibility tree.
* Manual sign-in needs a worker with a desktop session (`QAI_BROWSER_ALLOW_HEADED=true`); it was not exercised in
  automated runs. Chrome/Edge channels run only where those browsers are installed.
* During a manual sign-in the person drives the browser: requests are not limited to sign-in endpoints then.
* Provider token counts before a request are estimated (characters / 4) for the reservation; settlement uses the
  provider's reported usage.
* The circuit breaker, rate limiter and concurrency limits are per ai-engine process; with several ai-engine
  replicas each enforces its own share (budgets are global, in MySQL).
* Cancellation/pause latency is up to one heartbeat interval (≈ 20 s with the default 60 s lease).
* Linux shell scripts (`*.sh`) are kept in parity but were only executed on Windows.
* The symlink-rejection storage test is skipped on Windows without Developer Mode.
* Spring Boot 3.5 is out of OSS support; plan the Boot 4 upgrade (D9).
* Agent monitor: workers do not report CPU/memory and agent tasks do not report their current step; the UI labels
  these as unavailable instead of estimating them.
* The UI was verified by build, unit tests and the dev proxy; no automated browser (E2E) test exists yet.
