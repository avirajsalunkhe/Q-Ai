# Phase handoff: Phase 10 (final) → operations and the next release

All ten phases are implemented. `docs/ACCEPTANCE_REPORT.md` maps every requirement to its evidence, and
`docs/IMPLEMENTATION_STATUS.md` lists what is not implemented. E-mail, Prometheus/Grafana and S3 were added after
Phase 10 (D75–D78, V18).

## Protocol audit (2026-12-11): PHASE STATUS BLOCKED

The owner's mandatory protocol (AGENTS.md) now governs completion: a phase is complete only when
`node scripts/verification/gate.mjs` passes and the owner approves. It does not pass for any phase yet. Read
`docs/VERIFICATION_REPORT.md` (gate summary), `docs/KNOWN_ISSUES.md` (blockers B-01 to B-04, defects D-01 to D-24)
and `docs/REQUIREMENT_TRACEABILITY.md` before any further work. Do not start new features before the gate passes.

Working loop for the next session: fix or verify requirements → update `docs/verification/manifest.json` →
`scripts\verify.ps1 -Evidence` (stack running) → `node scripts/verification/gate.mjs --render`.

## What the next release can rely on

* **Notifications** (`notifications` module): a per-project event-log cursor, an in-app inbox, signed webhooks with a
  durable outbox (retry, DEAD, replay) and retention. New channel kinds (e-mail) plug into the same topics and
  outbox (D67, D68, D72); EMAIL channels use them (D75).
* **Schedules**: EXECUTION and EXPLORATION kinds, recurring or one-time, missed policy, pause/resume (D70).
* **CI**: tokens, polling, JUnit, the server-side `/gate` and signed callbacks (D69, `docs/CI.md`).
* **Insights**: `GET /analytics/insights`, with every section MEASURED or ESTIMATED (D71).
* **Operations**: segmented compose, verified backup/restore, DR and upgrade runbooks (`docs/OPERATIONS.md`, D74).

## Phase 10 audit (2026-12-11)

Findings, fixes and evidence: `IMPLEMENTATION_STATUS.md` → "Phase 10 audit". In short: BUDGET_EXHAUSTED now fires
for every job that hits its budget (`budget.exhausted`, once per job); scheduled re-explorations report
SCHEDULED_RESULT; Phase 10 responses are validated against their schemas in ITs; STALE workers expire after
`qai.jobs.worker-retention` (P7D); backup/restore follow the compose project name; the container stack, a full
restore and monitoring of the container backend were run for the first time.

| Check | Result |
|---|---|
| `mvnw verify` (real MySQL, Redis, Mailpit, SeaweedFS) | 264 unit (1 skipped: symlink on Windows), 65 integration, 0 skipped; BUILD SUCCESS |
| Node | contracts 16, worker-runtime 16, ai-engine 61 + 1 skipped (live provider), automation-engine 62 (real browsers), frontend 76; typecheck clean |
| Container stack (`--profile app`, images built) | 6/6 healthy; smoke 20/21 from the compose `app` network (OpenAPI export is off in prod) |
| Monitoring (containers) | Prometheus target `backend:8080` up with the token, 7 rules OK |
| Backup / restore | container-mode backup VERIFICATION PASSED; full restore into an isolated compose project: 89 tables match, volumes byte-identical |

## Required next

1. Superseded by the protocol audit of 2026-12-11: see `docs/VERIFICATION_REPORT.md` and `docs/KNOWN_ISSUES.md`
   (the follow-up and Phase 10 audit work is committed as `a625cd8` and `2c50fce`; the bash backup/restore twins
   were run on Linux in that audit).
2. AI flows against an approved live provider (BLOCKED: needs the owner's provider key).
3. A production-volume benchmark with a seeded dataset and a raised rate limit (`docs/BENCHMARKS.md`).
4. Carried over: DNS pinning (discovery and webhooks), visual pixel baselines, remote browser providers, per-role
   comparison views, semantic similarity, PDF/DOCX requirements, MFA, KMS key wrapping, the Spring Boot 4 upgrade (D9).

## Rules to keep (Phase 10 additions)

* Notifications derive from the event log; never send from inside a business transaction. Always go through the
  outbox (`notification_deliveries`).
* Every outbound URL passes the project network policy when saved and again before each request. No redirects,
  always timeouts.
* Secrets the server generates are shown once and stored sealed (`SecretSealer`, with AAD bound to the owner row).
* Analytics never present an estimate as a measurement; label the basis and say "no data" instead of 0.
* No placeholder integrations: a feature that needs an unapproved dependency is documented as pending, not faked.

## Upgrade notes (Phase 9 → 10)

1. No new required secrets. New optional settings: `qai.notifications.sweep-interval` (PT10S),
   `delivery-retention-days` (30), `retention-days` (90). Compose-only variables `QAI_FRONTEND_BIND_ADDRESS`,
   `QAI_COMPOSE_PUBLIC_BASE_URL`, `QAI_BACKUP_ROOT` and `QAI_BACKUP_KEEP` are all optional (`.env.example`).
2. Deploy order: take a backup (`scripts/backup.ps1`), then the backend (Flyway V17), then the automation engine
   (workspace cleanup), then the frontend. The ai-engine is unchanged.
3. V17 is additive. Rollback: redeploy the Phase 9 backend. Before that, pause EXPLORATION and one-time schedules,
   because Phase 9 code only understands cron EXECUTION schedules. The V17 tables are then ignored. Restore from the
   pre-upgrade backup only if data must be rolled back.
4. The next `docker compose up -d` recreates mysql and redis once (new networks and limits). Data stays in the
   named volumes.

## Phase 10 verification record (2026-12-11, Windows 11, Docker 29.9, JDK 21.0.13, Node 26.13)

| Check | Result |
|---|---|
| `mvnw verify` (real MySQL 8.4 + Redis) | 254 unit tests (1 skipped: symlink test on Windows), 59 integration tests incl. `ProductionReadinessIT` (3) and `ExecutionIT` gate checks, ArchUnit module boundaries; BUILD SUCCESS |
| Node | contracts 16, worker-runtime 16, ai-engine 61 + 1 skipped, automation-engine 62 (incl. workspace cleanup), frontend 74; `npm run typecheck` and `npm run build` clean |
| Smoke (`scripts/smoke-test.mjs`, backend migrated to V17) | 21/21, incl. the regression gate on a real CI-token run (contract-validated) |
| Backup | `scripts/backup.ps1`: VERIFICATION PASSED (83 tables, 11,584 rows restored into the scratch DB, then dropped) |
| Compose / Nginx | `docker compose --profile app config -q`, `nginx -t` OK (images not rebuilt) |
| Benchmark | `docs/BENCHMARKS.md` (measured, small dataset) |
| Secret scan | no findings (615 files) |

## Phase 9 → 10 handoff (history)

### What Phase 10 could rely on

* **Change reports** (`change_reports` / `change_items`, `GET /maintenance/change-reports`): one per completed
  exploration, state BASELINE / NO_CHANGES / CHANGES with counts by classification; emitted as
  `maintenance.changes_detected` — the "application changed" notification source.
* **Repository health** (`repository_reconciliations`, event `repository.reconciled`, scheduled CHECK every 6 h) — the
  "repository inconsistency" notification source.
* **Failure analyses and flaky history** (`failure_analyses`, `flaky_tests`) for analytics: categories with
  confidence and basis (SIGNAL vs INFERENCE — keep the distinction in every chart), flaky trends per test.
* **Events for notifications**: `execution.finished`, `generation.*`, `maintenance.*`, `repository.*` and budget
  events already flow through the project event log (MySQL authoritative, Redis notifies).
* **Sweeps**: `MaintenanceSweep` (30 s) shows the pattern for idempotent background processing (claim rows, retry on
  conflict, never hold a transaction across file or Git I/O).

### Required next (Phase 10) — done in Phase 10 (e-mail, Prometheus/Grafana and S3 added afterwards; carried items listed above)

1. Scheduling of re-exploration and regression (one-time and recurring, time zones, pause/resume, duplicate
   prevention, missed occurrences, distributed locks) on top of Phase 8 schedules.
2. Notifications (e-mail, protected webhooks) for generation/execution completion, failures, budget exhaustion,
   application changes, repository inconsistencies and scheduled results.
3. CI/CD gates (pass-rate thresholds, deployment smoke, polling, webhook callbacks, GitHub Actions / GitLab examples).
4. Analytics (measured vs estimated), production Dockerfiles and Compose (nginx, workers, Prometheus, Grafana),
   backup/restore, retention, cleanup, DLQ, security review, benchmarks, final acceptance report.
5. Carried over: visual pixel baselines, remote browser providers, DNS pinning for discovery, per-role comparison
   views, semantic similarity, PDF/DOCX requirements.

## Rules to keep (Phase 9 additions)

* Missing evidence is never a removal; removals, permission and rule changes go to a person.
* Repairs change evidence references only; steps and expected results are never weakened; every repair is validated
  before publication and reverted if validation fails.
* Inferences are labelled as such until a person reviews them; flaky tests are never disabled automatically.
* Reconciliation and maintenance never delete files or history: quarantine, restore from trusted versions, audit.
* Git: never push, never write to a protected branch, never overwrite commits Q-AI did not make.

## Upgrade notes (Phase 8 → 9)

1. New optional variables: `QAI_GIT_EXPORT_ROOT`, `QAI_GIT_EXECUTABLE` (backend); intervals
   `qai.maintenance.sweep-interval` (PT30S) and `qai.maintenance.reconcile-interval` (PT6H). No new secrets, no new
   permissions. Git on the backend host only if the Git export is used.
2. Deploy order: backend (Flyway V16), then the frontend. Workers are unchanged.
3. V16 is additive (new tables; `ck_test_case_versions_source` re-created with MAINTENANCE). Rollback: redeploy the
   Phase 8 backend; the V16 tables stay and are ignored. Explorations before V16 have no snapshot, so the first
   exploration after the upgrade is a BASELINE.

## Phase 9 verification record (2026-12-11, Windows 11, Docker 29.9, JDK 21.0.13, Node 26.13)

Backend `mvnw verify` against real MySQL/Redis: 239 unit tests (1 skipped: symlink test on Windows) incl.
`ChangeClassifierTest` (7), `FailureClassifierTest` (4), ArchUnit; 56 integration tests incl. `MaintenanceIT` (2:
baseline, unchanged re-exploration → NO_CHANGES/SKIPPED with no run and no new file version; locator change → HIGH
repair auto-applied by policy with only `evidenceRefs` changed, regeneration publishes only the UI spec, API spec
version unchanged, repair PUBLISHED; unvisited page → UNCERTAIN with nothing deleted; rule change → review change set;
reconciliation detects modified/missing/orphaned files and REPAIR restores with quarantine; rollback restores a valid
version; Git export commits, refuses protected branches and a manually moved branch; module moved under a later
discovered parent keeps case id/key with the old file replaced; flaky history, quarantine with reason, rules analysis
SIGNAL vs INFERENCE, review; idempotent run processing). Node: contracts 15, worker-runtime 16, ai-engine 61 (+1
live-provider skipped), automation-engine 60, frontend 69; typecheck and build. Smoke test 21/21 against the host stack
on 8081; its two real explorations of `samples/demo-app` produced a BASELINE and a NO_CHANGES report (266 snapshot
items each, regeneration SKIPPED). Not run: AI failure analysis against a live provider, the container stack.

## Phase 8 → 9 handoff (history)

### What Phase 9 could rely on

* **Execution runs** (backend `execution`, contract `execution.schema.json`): every run records its publication number
  and manifest hash, selection, config, browsers and final outcomes per test and browser target
  (`execution_tests`, unique by `test_key` = sha256 of project, path and title path) with every attempt
  (`execution_results`, sanitized errors with location) and artifacts (screenshots, videos, traces per attempt). Use
  final outcomes for health and FLAKY (failed then passed) plus `retries` for flakiness; never count retries as
  outcomes (D52).
* **History for flakiness and failure analysis**: query `execution_tests` by `test_key` or `test_case_id` across runs
  (indexes on project + created_at + outcome); `ExecutionReadService.trends` gives run-level series.
* **Selective re-runs**: `POST /executions` with mode CASES / SCRIPTS / MODULES / TAGS, or `rerun-failed`; runs are
  reproducible by publication number.
* **Worker**: automation-engine `src/execution/` runs any published version in isolation; `plan.ts` helpers
  (`testKey`, `finalOutcome`) and the custom reporter are reusable for repair validation runs.
* **Lifecycle hook**: `TestCaseService.markAutomated` (system, after a passing run) and modules'
  `last_executed_at` / `last_execution_status`.

### Required next (Phase 9) — done in Phase 9 (item 5 partly carried to Phase 10)

1. Change detection between explorations (module ids, content hashes, DOM structure, semantics, navigation, API
   routes/schemas, rules, validation, permissions, visual baselines) with classification; missing evidence is never
   removal.
2. Selective regeneration through the traceability graph (preserve stable ids and unaffected files; skip when nothing
   changed); module ownership maintenance.
3. Locator recovery from evidence (validated, never weakening assertions, policy-gated auto-publish); AI failure
   analysis over `execution_tests` + attempts + artifacts with evidence and confidence; flaky management
   (history, quarantine, controlled retries, restoration).
4. Repository reconciliation (filesystem / DB / manifests / artifacts) and optional Git integration.
5. Carried over: visual baselines on the first approved run, remote browser providers, DNS pinning for discovery,
   per-role comparison views, semantic similarity, PDF/DOCX requirements.

## Rules to keep (Phase 8 additions)

* Run only published versions; never execute files outside a snapshot whose hashes match the publication.
* Never substitute a browser: an unavailable target is reported and its tests are NOT_RUN.
* Unapproved create/update/delete scenarios never run; approved ones run serially, one mutation run per environment.
* Tests never receive credentials, only storage states; every origin goes through the network policy and the egress
  proxy; container isolation is the security boundary, process mode is defence in depth.
* Final outcomes and retries stay separate everywhere (API, UI, analytics).

## Upgrade notes (Phase 7 → 8)

1. New optional variables: `QAI_EXECUTION_WORKSPACE`, `QAI_EXECUTION_DOCKER_IMAGE`, `QAI_EXECUTION_CANCEL_GRACE_MS`
   (automation-engine); backend `qai.executions.reconcile-interval`, `qai.executions.retention-interval`,
   `qai.schedules.tick-interval`. No new secrets. Install browsers on automation workers; pull the Playwright image
   where container isolation is used.
2. Deploy order: backend first (Flyway V15; new permission `execution.limits.manage` for SUPER_ADMIN), then the
   automation-engine (registers `execution.run` and `execution.report`), then the frontend. Without the worker, runs
   stay QUEUED.
3. V15 extends existing tables (defaulted columns) and adds new ones; `fk_execution_tests_case` has no ON DELETE
   action. Rollback: redeploy the Phase 7 builds; the V15 schema stays (applied migrations are immutable) and the
   Phase 7 code ignores the new tables and columns.
4. CI: create project CI tokens and follow docs/CI.md.

## Phase 8 verification record (2026-12-11, Windows 11, Docker 29.9, JDK 21.0.13, Node 26.13)

Real execution: automation-engine `execution.test.ts` (5) runs generated-style specs in Chromium, Firefox and
WebKit (desktop, mobile, tablet) against `samples/demo-app` on a private address, in process isolation and in the
hardened container (Chrome reported unavailable there), with pass, fail with retry, flaky, egress blocked for the
browser and the request fixture, failure artifacts, two disjoint shards, graceful cancel and the report merge;
`execution-plan.test.ts` (15: selection, balancing, waves, outcomes, config, proxy). Backend: `ExecutionIT` (2:
sharded run, lease-expiry recovery, aggregation, artifact authorization across projects, report zip, re-run failed →
AUTOMATED, cancel, idempotency, capacity, mutation gate, CI tokens, schedule tick, limits) and every other IT against
real MySQL/Redis, `ExecutionConfigTest`, `ScheduleCronTest`, ArchUnit and contract tests (282 backend tests). Node:
contracts 15, worker-runtime 16, ai-engine 61 (+1 live-provider skipped), automation-engine 60, frontend 64;
typecheck and build. Smoke test 21/21 against the host stack on 8081: discovery → generation → scripts PUBLISHED →
CI-token run of the published repository in Chromium: 19 executed, 19 passed, 2 mutation scenarios blocked, report
READY, JUnit exported. Not run: the full container stack (`-Containers`), remote browser providers, Linux scripts.

## Phase 7 → 8 handoff (history)


### What Phase 8 could rely on

* **Script repository** (`QAI_REPOSITORIES_ROOT/{project}/tests`, backend `testrepository`): a self-contained
  `@playwright/test` 1.65.2 project (package.json, playwright.config.ts with retries 0 and forbidOnly, tsconfig,
  fixtures, helpers, test data, `manifests/manifest.json` with every file's SHA-256). The active tree always equals
  the head publication (`repository_heads`); read it through `PublicationService.head` / the tree API, never by
  listing the folder. Run it with `npx playwright test` and `QAI_BASE_URL` (+ `QAI_API_BASE_URL`,
  `QAI_ENVIRONMENT`, `QAI_AUTH_DIR` holding `{role}.json` storage states).
* **Test identity**: each test is titled `TC-n Title`, tagged `@TC-n` and annotated `testCaseId` = case UUID;
  `test_script_cases` maps case → file. Use `--grep @TC-n` to run one case and the annotation to map results back.
* **Validation**: the same pipeline (automation-engine `src/scripts/validate.ts`) checks generated and edited files;
  `listTests` already runs `playwright test --list` in a permission-restricted sandbox and can be the base for a
  sandboxed executor.
* **Runs and events**: `script_runs` state machine, `script.*` / `repository.*` events, audit, quarantine.
* **UI**: Script repository page (tree, viewer, compare, edit, runs, publications/rollback, quarantine).

### Required next (Phase 8)

1. **Execution engine**: run published scripts (by publication number, so a run is reproducible) on the Phase 5
   browser manager in isolated contexts, with auth states produced from project auth profiles into `QAI_AUTH_DIR`,
   the network policy enforced on every request and per-environment mutation rules. Record per-test results against
   case ids (`execution_runs`, `execution_results`), traces/screenshots as artifacts, and AUTOMATED status once a
   case's script has passed.
2. Feed failures into `failure-analysis`; knowledge-graph changes into `change-detection` / `maintenance` (mark cases
   and scripts whose evidence changed for review instead of editing them silently); create visual baselines on the
   first approved run.
3. Carried over: mutation flows with per-action approval and test data management, per-role comparison views, DNS
   pinning for browser egress, query-parameter page identities, semantic similarity, PDF/DOCX requirements,
   live-provider runs of the design and script-authoring agents in an env-gated test.

## Rules to keep (Phase 7 additions)

* Generated and edited code is untrusted: never import, eval or execute it outside the sandbox; never publish a file
  that failed validation; quarantine instead of hiding failures.
* Never assert INFERRED/UNKNOWN expectations; never hard-code credentials, URLs or fixed waits in scripts.
* Publish only through `PublicationService` (journal, head lock, atomic swap); never write into the active tree.
  History is never rewritten: rollback is a new publication.
* Regeneration keeps MANUAL files unless `overwriteManual` is requested.

## Upgrade notes (Phase 6 → 7)

1. New optional variables `QAI_REPOSITORIES_ROOT`, `QAI_TEMPORARY_ROOT` (blank = under `QAI_STORAGE_ROOT`) and
   `qai.repository.recovery-interval` (default PT1M). No new secrets.
2. Deploy order: backend first (Flyway V14), then automation-engine (registers `script.build`; needs `typescript` at
   run time, now a regular dependency) and ai-engine (`script.author`), then frontend. Without the workers runs stay
   QUEUED with `job.awaiting_worker`.
3. V14 is additive (new tables, defaulted columns, a backfill of `test_script_cases`). Rollback: redeploy the Phase 6
   builds; the V14 schema stays (applied migrations are immutable). Published repository folders are left in place.

## Phase 7 verification record (2026-12-11, Windows 11, Docker 29.9, JDK 21.0.13, Node 26.13)

`ScriptRepositoryIT` (2: atomic publication, NO_CHANGES rerun, versions/compare, rollback, failed build, quarantine,
stale base 409, rejected and MANUAL edits, PREPARED recovery, tree rebuild) and the existing ITs against real
MySQL/Redis, backend unit/ArchUnit/contract tests incl. `ScriptPathsTest`, `npm run build` / `typecheck` / `test`
(automation-engine `scripts.test.ts` 14, ai-engine `scripts.test.ts` 5, contracts 15, frontend 60), smoke test 21/21
against the host stack on 8081 (discovery → generation → validated cases → script run PUBLISHED with every check
PASSED → rerun NO_CHANGES). Not run: the script-authoring agent against a live provider, the generated tests against
the application, the container stack.

## Phase 6 → 7 handoff (history)

### What Phase 7 could rely on

* **Test cases** (backend `testcases`, contract `test-case.schema.json`): structured, versioned cases with stable ids
  and keys (`TC-n`), scenario fingerprints, content hashes, evidence refs resolved into `test_case_links`, and a
  lifecycle DRAFT → VALIDATED → READY_FOR_AUTOMATION → AUTOMATED (plus BLOCKED, DEPRECATED, ARCHIVED). Every
  expectation carries its evidence basis; only OBSERVED/DOCUMENTED results are `executable` assertions, so script
  generation must never assert INFERRED/UNKNOWN lines. Cases list `scriptCount`; AUTOMATED is refused without a linked
  script.
* **Generation** (`generation.test-cases`, queue `ai`; ai-engine `src/generation/`): deterministic evidence rules
  plus nine design agents, evaluated draft by draft on the server (`GenerationRuntimeService`) with dedup, policy
  holds and reasons in `generation_results`. Rerunning on unchanged evidence is a no-op (D41, smoke test).
* **Requirements** (`requirements`, `requirement_sources`): parsed stories, acceptance criteria, business rules and
  OpenAPI operations with REQ-n keys; only APPROVED ones feed generation.
* **Traceability and coverage** (`TraceabilityService`): case ↔ requirement/page/element/endpoint/module matrix and
  three separate coverage measures; the `scripts` column is ready for Phase 7 links.
* **Exchange**: Excel/CSV/JSON export and validated, all-or-nothing import (`TestCaseExchange`, `common.io`).
* **UI**: Test cases › Cases (filters, module counts, bulk, detail with versions/compare/evidence/duplicates,
  editor, import/export), Generation (run form, policy, held drafts, runs), Requirements, Coverage & traceability.

### Required next (Phase 7) — item 1 (script generation and publishing) done in Phase 7; execution moves to Phase 8

1. **Script generation and publishing**: turn READY_FOR_AUTOMATION cases into repository scripts (Phase 4
   `ScriptOutput` is still stored per agent task only), with review; link scripts to cases (`test_scripts.test_case_id`)
   so AUTOMATED and the automation coverage become reachable. Map steps to knowledge-graph locators.
2. **Execution engine** on the Phase 5 browser manager (isolated contexts, auth sessions) running published scripts;
   feed failures into `failure-analysis`, and knowledge-graph changes into `change-detection` / `maintenance` (mark
   cases whose evidence changed for review instead of editing them silently).
3. Carried over: mutation flows with per-action approval and test data management, per-role comparison views, DNS
   pinning for browser egress, query-parameter page identities.
4. Generation follow-ups: semantic (embedding) similarity alongside the lexical check, PDF/DOCX requirement
   uploads, live-provider runs of the design agents in an env-gated test.

## Rules to keep (Phase 6 additions)

* Never invent behaviour: an expectation is OBSERVED only with an observation ref the project holds, DOCUMENTED only
  with an approved requirement; everything else is an assumption and is never asserted.
* Never create a second case for the same scenario fingerprint; update the existing id. Never merge near-duplicates
  automatically, and never change a reviewed case without approval.
* Never mark a case AUTOMATED without a linked script and evidence-backed expectations.
* Coverage is always reported as separate measures with gaps; never claim complete coverage.
* Uploaded and imported content is untrusted data: bounded parsers, no formula evaluation, no instructions taken from it.

## Upgrade notes (Phase 5 → 6)

1. No new environment variables or secrets.
2. Deploy order: backend first (Flyway V13), then ai-engine (registers `generation.test-cases`; without it runs stay
   QUEUED with `job.awaiting_worker`), then frontend.
3. V13 is additive except for one data change: `test_cases.status` `ACTIVE` → `VALIDATED` (column widened, new check
   constraint). Phase 5 never wrote test cases, so a rollback to the Phase 5 build keeps working on the V13 schema;
   its dashboard shows the new status names as they are. Do not roll the schema back (applied migrations are
   immutable); a forward fix is the rollback path for data.
4. Rollback: redeploy the Phase 5 backend, ai-engine and frontend. Queued `generation.test-cases` jobs wait until a
   Phase 6 ai-engine returns.

## Phase 6 verification record (2026-12-10, Windows 11, Docker 29.9, JDK 21.0.13, Node 26.13)

`mvnw verify` (205 unit tests, 1 skipped; 50 ITs incl. `GenerationIT`), `npm run build` / `typecheck` / `test` for
every workspace (contracts 15, worker-runtime 16, ai-engine 56 + 1 skipped, automation-engine 25, frontend 54),
smoke test 21/21 against the host stack on 8081 (discovery of the sample app, generation from its evidence, rerun
without new or changed cases, export → import preview with no changes, coverage statement), a Playwright pass over
every new view against the running stack, secret scan. Not run: design agents against a live AI provider (scripted
adapters only), the container stack.

## Phase 5 → 6 handoff (history)

### What Phase 6 could rely on

* **Application discovery** (`exploration.discover`, queue `automation`, `automation-engine/src/discovery`):
  bounded breadth-first exploration (pages, depth, duration, concurrency 1–4 lanes in one isolated browser context)
  with a route-template + DOM-signature visited set. Requested directly (`POST /api/v1/projects/{p}/discovery/requests`,
  no AI) or as a child of a Studio `exploration.run` (the orchestrator passes environment, auth profile, first
  browser, viewport, headless and mode). The job result is a validated `ExplorationReport` (pages, modules, APIs,
  relationships, blocked actions, dependencies, evidence ids, limitations, incomplete areas; coverage is `BOUNDED`,
  `PARTIAL` or `NONE` and never claims completeness).
* **Browser manager** (`automation-engine/src/browser/pool.ts`): Chromium, Firefox, WebKit, plus installed Chrome
  and Edge channels; shared processes per engine, one `BrowserContext` per job (cookies, storage, credentials and
  projects never mix); desktop/mobile/tablet emulation; `QAI_BROWSER_MAX_CONTEXTS` semaphore; idle close; visible
  browsers only with `QAI_BROWSER_ALLOW_HEADED=true`; all processes closed on worker shutdown.
* **Sign-in** (`discovery/auth.ts`): STORAGE_STATE / MANUAL_BROWSER (stored session validated, expiry checked),
  COOKIE_SESSION, TOKEN (header sent to the application origin only), USERNAME_PASSWORD (form sign-in; only
  sign-in endpoints may write). MFA and CAPTCHA stop the job (`AUTH_MFA_REQUIRED` / `AUTH_CAPTCHA_REQUIRED`);
  MANUAL_BROWSER opens a visible browser on the worker, waits for a person to confirm in the UI, then encrypts the
  captured storage state into the vault (`credential.session_captured` audit).
* **Safety policy** (`discovery/safety.ts`, `guard.ts`): read-only by default; every request passes the network
  policy; non-GET requests are aborted unless the environment approved mutation; same-origin GETs, links and labels
  that name a state-changing action (delete, reset, approve, logout, …) and environment `blockedPaths` are never
  followed; only tabs, disclosures, menus and dialog openers are clicked; dialogs are dismissed; downloads refused.
* **Knowledge graph** (backend `KnowledgeGraphService`, Flyway V12): canonical module ids (not folder names) with
  slug paths (`inventory/products`), display names, ROUTE/NAME_PATH aliases, merge of duplicates, hierarchy from
  breadcrumbs > navigation > request > route; pages keyed by route template; UI elements, API endpoints (method,
  route, statuses, response shape), `NAVIGATES_TO` / `CALLS` / `EVIDENCED_BY` edges, per-role page access.
* **Evidence**: masked screenshots, sanitized DOM, accessibility tree (ARIA snapshot), network log (no bodies) —
  redacted in the worker and again in the backend, SHA-256 verified, deduplicated per job, stored under
  `explorations/<job>/<kind>/<sha>.<ext>`.
* **Controlled sample app** (`samples/demo-app`): nested modules, roles, JS navigation, forms, APIs, an MFA
  account and disguised destructive actions; counts every write (`stats.mutations`).

### Required next (Phase 6) — item 1 (publish test design output as test cases) done in Phase 6; script publishing moves to Phase 7

1. **Publish agent outputs** (carried over): `TestDesignOutput` → `test_cases`, `ScriptOutput` → repository
   scripts, with review/approval; the knowledge graph now gives stable module ids and locators to attach them to.
2. **Execution engine** using the browser manager (`BrowserPool`, isolated contexts, auth sessions) to run
   published scripts; feed failures into `ai.orchestrate` (`failure-analysis`) and graph changes into
   `change-detection` / `maintenance`.
3. **Mutation flows**: an approved environment lets non-GET requests through, but discovery still only clicks
   reveal controls. Submitting forms needs explicit per-action approval and test data management.
4. **Role comparison**: run discovery once per auth profile and diff `page_access` / module visibility per role
   (data is stored; no comparison view yet).
5. **DNS pinning** (carried over): the browser resolves names itself; route through a pinning proxy.
6. Query-parameter screens share one page record (route templates); add per-route query keys if an application
   needs them.

## Rules to keep (Phase 5 additions)

* Never trust a GET or a label: classify by URL, label and ARIA semantics; anything unclassified is not clicked.
* Never bypass MFA or CAPTCHA; a person signs in (MANUAL_BROWSER) and the session is stored only in the vault.
* Module identity comes from navigation evidence, never from URLs or folder names alone; never create a sibling
  with the same slug — merge into the older module.
* Redact before evidence leaves the worker and again before storage or AI processing; never capture field values,
  request/response bodies, cookies or headers.
* The sample app is a test fixture only: never deploy it.

## Upgrade notes (Phase 4 → 5)

1. No new required secrets. Optional worker settings: `QAI_BROWSER_MAX_CONTEXTS`, `QAI_BROWSER_ALLOW_HEADED`,
   `QAI_BROWSER_IDLE_CLOSE_MS`, `QAI_BROWSER_NAV_TIMEOUT_MS`, `QAI_BROWSER_ACTION_TIMEOUT_MS` (`.env.example`).
2. Deploy order: backend first (Flyway V12 is additive except widening `credentials.secret_ciphertext` to
   MEDIUMBLOB for storage states), then automation-engine (registers `exploration.discover`), ai-engine (Studio
   explorations now run discovery), frontend.
3. Manual sign-in needs an automation worker on a machine with a desktop session and
   `QAI_BROWSER_ALLOW_HEADED=true`; container workers keep it false and fail such jobs with
   `MANUAL_SIGN_IN_UNAVAILABLE`.
4. `exploration.crawl` stays registered for jobs queued by Phase 4 orchestrators and generic `ai.orchestrate`
   jobs without an environment.
5. Rollback: redeploy the Phase 4 build. V12 only adds tables/columns (the widened column still holds the old
   values); Phase 4 ignores them. Queued `exploration.discover` jobs wait until a Phase 5 worker returns.

## Phase 5 verification record (2026-12-10, Windows 11, Docker 29.9, JDK 21.0.13, Node 26.13)

`mvnw verify` (180 unit tests, 45 ITs incl. `DiscoveryIT`), `npm run build` / `typecheck` / `test` for every
workspace (automation-engine against the sample app on real Chromium, Firefox and WebKit), smoke test 21/21
against the host stack (discovery signed in to the sample app on an approved private address, re-run without new
modules, zero writes), secret scan. Not run: headed manual sign-in (no visible-browser worker in CI; covered by
`DiscoveryIT` for the backend flow and by the refusal test in the worker), installed Chrome/Edge channels.
## Phase 4 → 5 handoff (history)

### What Phase 5 could rely on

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

### Required next (Phase 5) — item 2 (authenticated and mutation-aware exploration) done in Phase 5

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
