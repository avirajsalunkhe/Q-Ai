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
| Backend tests | `cd backend; .\mvnw.cmd verify` (JDK 21) |
| Node build/test | `npm run build`, `npm test`, `npm run typecheck` |
| Regenerate TS types | `npm run contracts:generate` |
| Refresh Maven lockfile after dependency changes | `cd backend; .\mvnw.cmd io.github.chains-project:maven-lockfile:5.19.2:generate` |
| Export OpenAPI | `node --env-file=.env scripts/smoke-test.mjs` (writes `docs/openapi/*.json`) |

## Definition of done

Build, typecheck, unit, contract, architecture and integration tests pass; the smoke test passes against a running
stack; docs touched by the change are updated (`IMPLEMENTATION_STATUS.md` at minimum); no secrets or generated
files are staged.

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
