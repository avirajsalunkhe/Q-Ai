# Runtime evidence: Prometheus scrape, alert rules and Grafana

Recorded: 2026-12-11 12:20 (IST)
Commit: 2c50fce plus the uncommitted protocol-audit changes (none touch monitoring)
Environment: compose profile `monitoring` (Prometheus and Grafana images from `docker-compose.yml`, Grafana 13.4.0),
dev backend on the host (`scripts\start.ps1`, port 8081). For this run the scrape target was overridden for the
container only: `QAI_PROMETHEUS_BACKEND_TARGET=host.docker.internal:8081` (the production default is `backend:8080`).
Requirement: Phase 10 items 6 and 7 (Prometheus, Grafana, worker health) and the token-protected metrics endpoint.

## Results

| Check | Result |
|---|---|
| Prometheus active targets (`/api/v1/targets`) | `prometheus 127.0.0.1:9090 up`; `qai-backend host.docker.internal:8081 up` (scraped with `QAI_METRICS_TOKEN`) |
| Platform gauges arrive | `qai_workers{service="ai-engine",status="ACTIVE"} 1`, `qai_workers{service="automation-engine",status="ACTIVE"} 1` (plus STALE registrations awaiting the 7-day retention) |
| Alert rules (`/api/v1/rules`) | 7 rules, all `health: ok`: QaiBackendDown, QaiHighServerErrorRate, QaiSlowRequests, QaiQueueBacklog, QaiNoActiveWorker, QaiDeadNotifications, QaiHeapPressure |
| Grafana (`/api/health`) | `database: ok`, version 13.4.0 |
| Metrics endpoint without the token | `GET /actuator/prometheus` → 401; with a wrong bearer token → 401 |

Before the target override, with no `backend` container running, the same Prometheus reported the backend target
`down` (`lookup backend … no such host`) and `QaiBackendDown` went pending: the alert path works in both directions.

RESULT: PASS
