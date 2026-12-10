# Implementation status

Last updated: 2026-12-10 (end of Phase 2).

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

User-facing job API and project-scoped SSE/WebSocket, AI providers and agents, discovery, test case/script
management, generation, execution, reporting, scheduling, notifications, analytics, self-healing, S3 storage,
e-mail delivery of activation/reset links, the MFA factor flow (TOTP/WebAuthn), KMS-backed key wrapping.

## Known limitations

* No e-mail channel: activation and reset links are shown once to the administrator who issues them.
* Rate limiting fails open when Redis is down (by design, D25); account lockout still applies.
* Workers do not yet open URLs; when they do (Phase 3+), they must call `/internal/v1/network/check` for every URL
  and redirect and pin the validated address (DNS rebinding).
* Cancellation/pause latency is up to one heartbeat interval (≈ 20 s with the default 60 s lease).
* Linux shell scripts (`*.sh`) are kept in parity but were only executed on Windows.
* The symlink-rejection storage test is skipped on Windows without Developer Mode.
* Spring Boot 3.5 is out of OSS support; plan the Boot 4 upgrade (D9).
