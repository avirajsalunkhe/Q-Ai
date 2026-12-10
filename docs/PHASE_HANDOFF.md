# Phase handoff: Phase 2 → Phase 3

## What Phase 3 can rely on

* **Identity**: `CurrentUser.require()` → `QaiPrincipal(userId, sessionId, globalRoles)` inside any `/api/**`
  request. Never trust ids from the request body for the actor.
* **Authorization**: inject `com.qai.common.security.ProjectAccess` and call
  `access.require(projectId, Permission.X)` at the start of every project-scoped service method (non-member → 404,
  missing permission → 403, audited). Use `requireGlobal` / `hasGlobal` for global permissions and
  `permissionsIn(projectId)` for UI hints. Add new permission codes to `Permission`, `permission.schema.json`
  (`PermissionCode` enum, checked by `SecurityContractConformanceTest`) and the role matrix in `DefaultRoles`.
  The seeder inserts new permission codes and re-syncs SUPER_ADMIN at startup, but writes other built-in roles'
  permissions only when it creates them (so admin edits survive restarts): granting a new permission to
  PROJECT_ADMIN/QA_ENGINEER/… on **existing** databases needs an explicit, idempotent migration or seeder step.
* **Projects**: `ProjectService.requireActive(projectId)` (409 PROJECT_ARCHIVED for archived projects),
  `executionPolicy`, `allowedDomains`; generation policy, artifact retention and AI limits are stored on the
  project and ready to be enforced by the features that need them.
* **Environments**: `EnvironmentService.mutationAllowed(projectId, environmentId)` must gate every state-changing
  automated action; production is blocked unless explicitly approved.
* **Network**: `NetworkPolicyService.validate(projectId, url)` / `validateRedirect(...)` in the backend; workers
  call `POST /internal/v1/network/check` before opening any URL and for every redirect hop.
* **Credentials**: workers obtain secrets only through `POST /internal/v1/credentials/{id}/reveal` with
  `{projectId, jobId, workerId, purpose}` while they hold the lease of a RUNNING job in that project. Never log,
  persist or return the plaintext; drop it when the job ends.
* **Auth profiles**: `requiresInteraction=true` (always for `MANUAL_BROWSER`) means the run must **pause**
  (job PAUSED with a checkpoint) and wait for an authorized user; never automate around MFA or CAPTCHA.
* **Audit**: `AuditService.record(...)` inside the transaction, `recordIndependently(...)` for denials/failures
  that must survive a rollback.
* Everything from Phase 1 (jobs, outbox/events, storage, worker runtime, ApiError, correlation IDs).

## Required next (Phase 3, in order)

1. **User-facing job API** under `/api/v1/projects/{projectId}/jobs` on top of `JobService`, guarded by
   `ProjectAccess` (carried over from the Phase 1 plan).
2. **Project-scoped real-time updates**: SSE relaying `qai:events` filtered by project membership. EventSource
   cannot send headers: use a short-lived, single-purpose stream ticket (issued via a bearer call) or fetch-based
   streaming; do not put access tokens in URLs.
3. Wire workers to `network/check` and credential reveal in the first feature that opens the application under
   test (exploration/execution), including DNS pinning and the pause-for-interaction flow.
4. Optional hardening when needed: e-mail delivery (`PasswordResetDelivery`), MFA factor flow (TOTP via the vault,
   or WebAuthn), KMS key wrapping, asymmetric JWT signing if other services verify tokens.

## Rules to keep

* Contracts first; contract tests on both sides (`*ContractConformanceTest`, contracts vitest).
* Module boundaries: update `ALLOWED` in `ModuleBoundariesTest` and `package-info.java` deliberately.
* Every new endpoint: authenticated by default (the chain denies unknown paths), permission check in the service,
  cross-project isolation test in an IT.
* Integration tests against real MySQL/Redis (`*IT`, auto-skipped when unreachable); `SecurityIT` shows how to
  sign in and call the API in tests.
* Migrations are append-only and additive (expand/contract).
* Secrets only via `.env` / environment; `scripts/setup` appends new keys for existing installs.

## Upgrade notes (existing Phase 1 installs)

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
