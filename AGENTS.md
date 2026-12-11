# AGENTS.md — rules for humans and AI agents working on Q-AI

Read this before changing anything. Architecture: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).
Current state and next steps: [docs/IMPLEMENTATION_STATUS.md](docs/IMPLEMENTATION_STATUS.md),
[docs/PHASE_HANDOFF.md](docs/PHASE_HANDOFF.md).

## Golden rules

1. **Contracts first.** Any data crossing a process boundary (HTTP, Redis Streams, files) is defined in
   `packages/contracts/schemas/v1/*.schema.json` before code. Java DTOs and TS types must validate against them
   (contract tests do this). Breaking changes require a new version (`v2/`), never an edit of `v1`.
2. **MySQL is authoritative.** Redis Streams carry notifications only. Never derive job state from Redis.
   State changes go through `JobService` (row lock + `JobState` transition check + outbox in one transaction).
3. **Migrations are append-only.** Never edit a released `V*__*.sql` (Flyway checksums). Add a new version.
   Expand-and-contract for column changes. `.prettierignore` protects migrations from reformatting.
4. **Module boundaries are enforced** by `ModuleBoundariesTest` (ArchUnit): no cycles, only allowed dependencies,
   and other modules may not touch a module's `domain`, `internal` or `web` packages. Update the allowed table and
   the module's `package-info.java` together, deliberately.
5. **No secrets in the repository.** Secrets come from the environment (`.env` locally, gitignored). Never log
   tokens or passwords. The secret-scan pre-commit hook must never be bypassed.
6. **Generated files are never committed**: `workspace/` contents, `packages/contracts/src/generated/`, `dist/`,
   `target/`, `logs/`. Storage goes through `StorageService` only.
7. **Tests use real systems or none**: unit tests are deterministic and isolated; integration tests (`*IT`) run
   against real MySQL/Redis and skip themselves when unreachable. No fake infrastructure.
8. **Every write is idempotent or guarded**: idempotency keys for submissions, leases for job ownership,
   `SKIP LOCKED` for multi-instance maintenance.

## Where things go

| You are adding… | Put it in |
|---|---|
| A REST endpoint | `com.qai.<module>.web` (controllers), DTO records in `com.qai.<module>.api` |
| Business logic | `com.qai.<module>` (service classes, public API of the module) |
| Entities / repositories | `com.qai.<module>.domain` |
| Scheduled jobs, adapters | `com.qai.<module>.internal` |
| A new job type | a handler registered in the `runWorkerService(...)` map in `ai-engine/src/main.ts` or `automation-engine/src/main.ts` + payload schema + docs |
| A new event | schema + `docs/EVENT_CONTRACTS.md`, publish via `DomainEventPublisher` |
| Shared cross-cutting code | `com.qai.common` (keep it free of business logic) |

## Commands

| Task | Command |
|---|---|
| Everything | `scripts\verify.ps1 -Smoke` |
| Evidence run for the phase gate (stack running) | `scripts\verify.ps1 -Evidence` |
| Phase completion gate (fails closed) | `node scripts/verification/gate.mjs [--phase N] [--render]` |
| Backend tests | `cd backend; .\mvnw.cmd verify` (JDK 21) |
| Node build/test | `npm run build`, `npm test`, `npm run typecheck` |
| Regenerate TS types | `npm run contracts:generate` |
| Refresh Maven lockfile after dependency changes | `cd backend; .\mvnw.cmd io.github.chains-project:maven-lockfile:5.19.2:generate` |
| Export OpenAPI | `node --env-file=.env scripts/smoke-test.mjs` (writes `docs/openapi/*.json`) |

## Definition of done

Build, typecheck, unit, contract, architecture and integration tests pass; the smoke test passes against a running
stack; docs touched by the change are updated (`IMPLEMENTATION_STATUS.md` at minimum); no secrets or generated
files are staged. A phase is done only when the phase gate passes (below) and the owner approves it.

## Mandatory implementation, testing and phase completion protocol (owner's rules, 2026-12-11)

These override anything that allows incomplete work, skipped verification or workarounds.

1. **No dummy functionality.** No placeholders, production mocks, hard-coded statistics, fake success responses,
   simulated AI or browser work, rule output presented as AI output, artificial progress, non-functional controls,
   empty services, silent fallbacks that hide failures, or TODO/FIXME for current-phase work. Mocks and fixtures only
   in isolated tests. Unavailable or later-phase features are labelled unavailable, never shown as working.
2. **Phase sequence.** Inspect the repo and earlier reports, verify earlier phases still work, extract every
   requirement into `docs/verification/manifest.json`, implement backend, database, frontend and workers, integrate,
   verify contracts, build, start the real infrastructure, then unit, integration, runtime, end-to-end, security and
   regression testing; fix and retest; audit the checklist; update the docs; report with evidence; ask the owner
   before starting the next phase. A non-applicable step needs a written justification.
3. **Real runtime verification** (MySQL, Flyway, Redis, Docker, Spring Boot, React, AI provider, Playwright, events,
   authentication and authorization), each once it is part of the phase. A mock test never replaces it.
4. **Whole workflows.** Frontend action → API → authorization → backend → database/queue → worker → persistence →
   event → frontend update, including invalid input, unauthorized access, failure, cancellation, retry and recovery.
   A component, endpoint, table or class existing is not completion.
5. **Test integrity.** Never disable or skip failing tests, remove assertions, ignore compile errors, swallow
   exceptions, swap real integrations for mocks, hard-code expected results, raise timeouts without a cause, weaken
   security checks, report unexecuted tests as passed or change requirements to fit the code.
6. **Dependencies.** Before a phase starts, the previous phases' reports, services, migrations, contracts, APIs and
   regression tests must be green. Do not rebuild or duplicate working modules.
7. **Traceability.** Every requirement has an id, phase, text, files, endpoints, tables, tests, runtime evidence,
   status (NOT_STARTED, IN_PROGRESS, IMPLEMENTED, VERIFIED, FAILED, BLOCKED), result and outstanding issues
   (`docs/verification/manifest.json`, rendered to `docs/REQUIREMENT_TRACEABILITY.md`). IMPLEMENTED is not VERIFIED;
   only VERIFIED counts.
8. **Blockers.** Stop the affected workflow, name the blocker and its root cause, give exact resolution steps, ask the
   owner, keep working features intact and resume verification afterwards. Never skip verification silently.
9. **Performance and security claims** (concurrency, resources, browser cleanup, duplicates, races, recovery, rate
   limits, secrets, project isolation, RBAC, network limits, code isolation, error handling) need evidence.
10. **Regression.** All earlier phases' tests run after every phase; any regression blocks completion.
11. **Reports.** Keep `docs/IMPLEMENTATION_STATUS.md`, `PHASE_HANDOFF.md`, `REQUIREMENT_TRACEABILITY.md`,
    `VERIFICATION_REPORT.md`, `KNOWN_ISSUES.md`, `TEST_RESULTS.md`, `DECISIONS.md` and `docs/verification/phase-N/`
    current. Never fabricate evidence.
12. **Gate.** `node scripts/verification/gate.mjs` exits non-zero unless every mandatory requirement is VERIFIED by
    evidence from the current code, all recorded tests passed with no unauthorized skips, no placeholder markers are
    in production code and the required docs exist. It fails closed on missing or stale evidence. Never weaken it.
13. **Approval.** Report `PHASE STATUS: VERIFIED — AWAITING USER APPROVAL` only when the gate passes; otherwise
    `PHASE STATUS: BLOCKED — NOT READY FOR NEXT PHASE` with the outstanding requirements and how to resolve them.
    Never start the next phase without the owner's explicit approval.

## Lessons from the Phase 10 audit

* **A requirement is done when a real flow proves it.** A test that appends a hand-made event proves the mapping,
  not the feature. Trigger the real source (a refused budget reservation, a schedule tick) at least once.
* **Validate real responses against the contracts.** Every new endpoint's IT checks its response with
  `ContractSchemas.validate(...)`; sample objects in `packages/contracts/test` are not enough.
* **Registries and logs need retention.** Any table that grows per restart, run or event gets an expiry rule.
* **No hardcoded compose names in scripts.** Derive volume and container names from the compose project
  (`COMPOSE_PROJECT_NAME`, default `qai`).
* **Configuration that was never run is unverified.** Build the images and run `--profile app` (smoke from the
  compose network, see `docs/OPERATIONS.md`) before calling compose work done.
* The editor format hook may reflow whole Java test files; re-check `git diff --stat` and keep diffs surgical.
