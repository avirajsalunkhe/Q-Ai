<!-- Requirement source for Phase 10: RECONSTRUCTED. The owner's original Phase 10 prompt was pasted mid-turn and is no
     longer stored verbatim; this is the structured summary recorded in the session at the time (2026-12-11).
     Requirements traced from it may be less specific than the original wording. -->

**Phase 10 spec** (Production Readiness):
1. Full lifecycle integration with no production mocks.
2. Scheduling: one-time, recurring, scheduled re-exploration and regression, time zones, pause and resume, duplicate prevention, missed-schedule handling, persistent records and distributed locks.
3. Notifications: email and webhook adapters for generation and execution completion, failed tests and jobs, budget exhaustion, app changes, repository inconsistencies and scheduled results. Protected webhooks.
4. CI/CD: project tokens, pipeline metadata, deployment smoke tests, regression quality gates, polling, JUnit export, pass-rate thresholds, webhook callbacks, GitHub Actions and GitLab CI examples.
5. Analytics: trends, pass and fail rates, flaky trends, coverage, traceability, browser compatibility, durations, agent durations, tokens, estimated cost, queue and worker utilization. Distinguish measured from estimated.
6. Production Dockerfiles and Compose: frontend, backend, AI workers, exploration and execution workers, MySQL, Redis, Nginx, optional S3, Prometheus, Grafana. Health checks, volumes, restart policies, network segmentation, limits, scaling, HTTPS and secrets guidance.
7. Reliability: backup and restore (verified), retention, workspace and orphaned-browser cleanup, stale jobs, DLQ, worker health, migrations, DR docs.
8. Security hardening review.
9. Comprehensive tests.
10. Performance benchmarking (no fabricated results).
11. Full documentation.
12. Final acceptance report.
