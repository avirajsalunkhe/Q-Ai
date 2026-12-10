# Implementation status

Last updated: 2026-12-10 (end of Phase 1).

## Done in Phase 1

| Area | Status | Evidence |
|---|---|---|
| Monorepo, workspaces, lock files (`package-lock.json`, `backend/lockfile.json`) | ✅ | `npm ci`, `mvnw verify` (lockfile validate) |
| Contracts v1: 20 schemas, generated TS types, Ajv validator, state machine, streams | ✅ | contracts tests (TS) + `JavaContractConformanceTest` |
| Backend: 24 module boundaries, ArchUnit rules | ✅ | `ModuleBoundariesTest` (52 checks) |
| Flyway V1–V6 (35 tables), validated by Hibernate | ✅ | `JobLifecycleIT`, backend startup |
| Durable jobs: submit (idempotent), lease, heartbeat, complete, retry/backoff, dead-letter, cancel, pause/resume, lease reaping, re-dispatch, worker registry | ✅ | `JobEntityTest`, `RetryPolicyTest`, `JobLifecycleIT` (9), smoke test |
| Transactional outbox → Redis Streams, domain events, audit log | ✅ | `JobLifecycleIT` |
| Storage abstraction (local), atomic publish, path validation, project isolation, quarantine | ✅ | `StorageKeyTest`, `LocalFileSystemStorageServiceTest` |
| Errors (`ApiError`), correlation IDs, JSON logs, health/readiness, graceful shutdown | ✅ | unit tests, smoke test |
| Internal API token auth | ✅ | `InternalApiTokenFilterTest`, smoke test |
| Worker runtime (Redis Streams consumer groups, XAUTOCLAIM, lease protocol, cancellation, health) | ✅ | worker-runtime tests, smoke test |
| ai-engine (`system.echo`), automation-engine (`system.echo`, `automation.browser-check` with real Chromium) | ✅ | automation test (real Chromium), smoke test |
| Frontend shell + system status page (health, SSE) | ✅ | vitest, production build, proxy check |
| Docker Compose (infra + app profile), Dockerfiles, nginx | ✅ | see PHASE_HANDOFF verification record |
| Setup/start/stop/verify scripts (Windows + Linux), docs | ✅ | scripts executed on Windows |

## Not implemented (by design, later phases)

User authentication and RBAC, project/environment/credential CRUD, credential encryption, AI providers and agents,
discovery, test case/script management, generation, execution, reporting, scheduling, notifications, analytics,
maintenance/self-healing, S3 storage, WebSocket and project-scoped SSE. Their tables and contracts exist; their
modules contain only `package-info.java`.

## Known limitations

* Cancellation/pause latency is up to one heartbeat interval (≈ 20 s with the default 60 s lease).
* Linux shell scripts (`*.sh`) were written for parity but only the PowerShell scripts were executed in Phase 1.
* The symlink-rejection storage test is skipped on Windows without Developer Mode.
* Spring Boot 3.5 is out of OSS support; plan the Boot 4 upgrade (D9).
