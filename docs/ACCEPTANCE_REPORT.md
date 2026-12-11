# Final acceptance report (Phase 10)

Date: 2026-12-11. Scope: the Phase 10 requirements, plus an end-to-end check that phases 1–9 still work together.
Status legend: ✅ met and verified · ✅ (config) met as configuration and validated, not run in containers ·
⏸ pending the owner's approval of a new dependency · ✗ not met.

## Summary

All Phase 10 requirements are met. The three integrations that needed new dependencies (e-mail, Prometheus/Grafana
and S3) were approved and added afterwards (D75–D78, Flyway V18), each verified against a real server: SMTP
(Mailpit), Prometheus and Grafana, and an S3-compatible store (SeaweedFS). The platform runs end to end with no production
mocks. The smoke test drives real workers, real Chromium, a real discovery of the demo application, a published
repository, a real test run started by a CI token, JUnit, the regression gate and OpenAPI export against the real
backend, MySQL and Redis.

## Requirements

| Requirement | Status | Evidence |
|---|---|---|
| Full lifecycle without production mocks | ✅ | `scripts/smoke-test.mjs` 21/21 (sign-in → project → discovery → generation → scripts → execution via CI token → JUnit → gate); integration tests against real MySQL/Redis |
| One-time and recurring schedules, time zones | ✅ | `ScheduleCronTest` (IANA zones, DST), `ProductionReadinessIT` (one-time fires once, no next occurrence) |
| Re-exploration and regression schedules | ✅ | `ProductionReadinessIT` (EXPLORATION starts a discovery job), `ExecutionIT` (EXECUTION) |
| Pause/resume, duplicate prevention, missed schedules | ✅ | `ProductionReadinessIT` (paused never starts; resume continues from the next future occurrence; a second tick starts nothing; SKIP counts the miss, RUN_ONCE runs once) |
| Persistence and distributed locks | ✅ | Schedules in MySQL; `FOR UPDATE SKIP LOCKED` claims plus occurrence idempotency keys (D70) |
| Notifications: protected webhooks | ✅ | `ProductionReadinessIT`: delivered to a real HTTP server, HMAC verified, loopback rejected, secret never listed, rotation, test delivery |
| Notifications: e-mail | ✅ | Added after approval (D75): `IntegrationsIT` (real SMTP via Mailpit) |
| Events: generation/execution complete, failed tests/jobs, budget exhausted, app changes, repository inconsistencies, scheduled results | ✅ | `NotificationTopicsTest` (all eight topics), `ProductionReadinessIT` (TESTS_FAILED + SCHEDULED_RESULT for runs and scheduled explorations), `AiOrchestrationIT` (real budget refusals record one `budget.exhausted`) — fixed in the audit, see IMPLEMENTATION_STATUS |
| Delivery reliability (retry, DLQ, replay, retention) | ✅ | `ProductionReadinessIT` (RETRYING → DEAD → replay; retention purge) |
| CI/CD: project tokens, pipeline polling, JUnit | ✅ | `ExecutionIT`, smoke test |
| Regression gates, pass-rate thresholds | ✅ | `CiGateTest` (rate, budget, flaky, not-run, unfinished, empty), smoke test (gate on a finished real run, contract-validated) |
| Webhook callbacks | ✅ | `ProductionReadinessIT` (signed with the token's SHA-256, verified by the receiver), `ExecutionIT` (rejected URL → 400 and no run) |
| Deployment smoke, GitHub Actions and GitLab examples | ✅ | `docs/CI.md` (YAML parsed; not run on GitHub/GitLab) |
| Pipeline metadata | ✅ (partial) | Runs record trigger CI, the token as requester and the pipeline's `Idempotency-Key`. Free-form pipeline fields (commit, branch) are not stored |
| Analytics: trends, pass/fail, flaky trends, browser compatibility, durations, agent durations, tokens and cost, queue/worker utilization | ✅ | `InsightsService`, `InsightsPercentilesTest`, `ProductionReadinessIT`, Analytics page |
| Analytics: coverage and traceability | ✅ | Phase 6 coverage/traceability endpoints and the Coverage page |
| Measured vs estimated distinguished | ✅ | Every section has a `basis`; AI cost is ESTIMATED (D71) |
| Production Dockerfiles and compose: frontend/Nginx, backend, workers, MySQL, Redis, Prometheus, Grafana | ✅ | Audit: images built, stack healthy in containers, smoke 20/21 in-network, Prometheus scrapes the container backend |
| Health checks, volumes, restart policies, network segmentation, resource limits, scaling, HTTPS and secrets guidance | ✅ (config) | `docker-compose.yml`, OPERATIONS.md §1–2 |
| Prometheus, Grafana, optional S3 | ✅ | Approved follow-ups (D76, D77): `IntegrationsIT`, `S3StorageIT`, Prometheus scrape and alert rules (OPERATIONS.md §4a) |
| Verified backup/restore, retention | ✅ | `scripts/backup.ps1`: manifest hashes, scratch restore and row-count comparison PASSED; tampered backup rejected. Audit: full `restore.ps1` into an isolated compose project, database and volumes verified identical |
| Workspace and orphaned-browser cleanup | ✅ | Workspaces: `sweepStaleWorkspaces` (`workspace-cleanup.test.ts`). Browsers and test runners: a SIGKILLed worker leaves none behind on Windows or Linux after the 2026-12-11 fix (`execution-orphans.test.ts`, docs/verification/phase-10/runtime/orphan-cleanup.md); the pool closes idle browsers and all browsers on shutdown; container runs of a crashed shard are removed when the shard is retried |
| Stale jobs, DLQ, worker health | ✅ | Phase 1 leases and dead-letter (`JobLifecycleIT`), worker heartbeats (STALE), execution reconciliation (Phase 8) |
| Migrations and DR docs | ✅ | Flyway V1–V18 (expand-only), OPERATIONS.md §5–6 |
| Security hardening review | ✅ | SECURITY_MODEL.md "Phase 10 security review"; fixed: `passed` counts were redacted by the sanitizer (`EventSanitizerTest`) |
| Comprehensive tests | ✅ | See the verification record in PHASE_HANDOFF.md |
| Performance benchmarking, no fabricated results | ✅ | `scripts/benchmark.mjs`, `docs/BENCHMARKS.md` (measured; small dataset stated) |
| Full documentation | ✅ | README, SETUP, OPERATIONS, CI, ARCHITECTURE, API/EVENT contracts, DATABASE_SCHEMA, SECURITY_MODEL, DECISIONS D67–D79 |

## Residual risks

- Webhook and discovery DNS is not pinned (time-of-check/time-of-use); mitigate with allowed domains.
- The container stack was built and run in the Phase 10 audit (2026-12-11); rerun it after image changes.
- Benchmarks cover small data only.
- Schedules outlive their creator's access until someone pauses them.
