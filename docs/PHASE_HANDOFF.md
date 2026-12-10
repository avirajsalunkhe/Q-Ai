# Phase handoff: Phase 1 → Phase 2

## What Phase 2 can rely on

* `JobService` / internal job API for any asynchronous work (submit with idempotency key, lease protocol,
  retries, cancellation, pause/resume with checkpoints, dead-lettering, recovery).
* `DomainEventPublisher` + `qai:events` stream, `AuditService`, `StorageService`, `ApiError` / `QaiException`,
  correlation IDs, `Ids.newId()`.
* `@qai/worker-runtime`: register a `JobHandler`, `async ({ job, signal, reportProgress }) => ({ result })`, in a
  worker's `runWorkerService(...)` map; honour `signal` for cancel/pause/shutdown (return `{ checkpoint }` when
  paused), call `reportProgress(...)` (sent with heartbeats), throw `RetryableJobError` / `PermanentJobError`.
* Schema for every Phase 2+ table already exists (V1–V6). Add columns with new migrations only.

## Required for Phase 2 (in order)

1. **User authentication**: Spring Security, login, password hashing (Argon2/bcrypt) for `users`, session or
   JWT strategy, CSRF for cookie sessions. Keep `/internal/**` on the internal-token filter.
2. **Authorization**: RBAC over `roles`/`permissions`/`user_roles`, project membership checks
   (`project_members`) enforced in the `authorization` module for every `/api/v1/projects/{projectId}/**` route.
3. **Projects and environments CRUD** using the existing `project.schema.json` / `environment.schema.json`.
4. **Credentials** with envelope encryption (key id in `encryption_key_id`; key from env/KMS, never in DB).
5. **User-facing job API** under `/api/v1/projects/{projectId}/jobs` reusing `JobService`, scoped by project.
6. **Project-scoped real-time updates**: SSE (or WebSocket) relaying `qai:events` filtered by project and
   authorization.
7. **Frontend**: auth flow, project switcher, routes per feature; reuse `src/components/ui`.

## Rules to keep

* Contracts first (`packages/contracts/schemas/v1`), contract tests on both sides.
* New module code respects `ModuleBoundariesTest`; update the `ALLOWED` table and `package-info.java` deliberately.
* Integration tests against real MySQL/Redis (`*IT`, `@RequiresInfrastructure`).
* Plan the Spring Boot 4 upgrade (see DECISIONS D9) before the codebase grows.

## Phase 1 verification record (2026-12-10, Windows 11, Docker 29.9, JDK 21.0.13, Node 26.13)

| Gate | Result |
|---|---|
| `npm run build` / `typecheck` / `test` (contracts, worker-runtime, automation Chromium test, frontend) | pass |
| `mvnw verify`: 116 unit/contract/architecture tests (1 skipped: symlinks on Windows) | pass |
| `mvnw verify`: 9 integration tests against real MySQL 8.4 + Redis 8.4 | pass |
| Smoke test against host stack (backend + both workers): 13/13 | pass |
| Frontend dev proxy: `/api`, `/actuator/health` proxied, `/internal` not proxied | pass |
| Container stack (`docker compose --profile app`) | see IMPLEMENTATION_STATUS / final report |
