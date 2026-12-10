# Implementation status

Last updated: 2026-12-10 (end of Phase 3).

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

Exploration, AI agents and providers (no worker handles `exploration.run` yet: Studio requests wait honestly in
QUEUED), test design and script generation, validation/publication, execution engine, scheduler, notifications and
the integrations listed as "not available" in the UI, self-healing, S3 storage, e-mail delivery of
activation/reset links, the MFA factor flow (TOTP/WebAuthn), KMS-backed key wrapping.
## Known limitations

* No e-mail channel: activation and reset links are shown once to the administrator who issues them.
* Rate limiting fails open when Redis is down (by design, D25); account lockout still applies.
* Workers do not yet open URLs; when they do (exploration/execution), they must call `/internal/v1/network/check` for every URL
  and redirect and pin the validated address (DNS rebinding).
* Cancellation/pause latency is up to one heartbeat interval (≈ 20 s with the default 60 s lease).
* Linux shell scripts (`*.sh`) are kept in parity but were only executed on Windows.
* The symlink-rejection storage test is skipped on Windows without Developer Mode.
* Spring Boot 3.5 is out of OSS support; plan the Boot 4 upgrade (D9).
* Agent monitor: workers do not report CPU/memory and agent tasks do not report their current step; the UI labels
  these as unavailable instead of estimating them.
* The UI was verified by build, unit tests and the dev proxy; no automated browser (E2E) test exists yet.
