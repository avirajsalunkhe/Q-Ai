# Q-Ai

AI-powered QA automation platform, built in 10 phases. Phases 1 (core architecture + infrastructure), 2 (auth, RBAC, projects/environments, credential vault, SSRF policy), 3 (dashboard UI, project event log + SSE, AI Studio requests, read models), 4 (multi-agent AI engine: gateway, budgets, 14 agents, DAG orchestrator, read-only crawler) 5 (application discovery: browser manager, safe sign-in, reveal-only exploration, redacted evidence, knowledge graph V12) and 6 (evidence-based test case generation: 9 design agents + deterministic rules on job `generation.test-cases`, fingerprint dedup, lifecycle/versions, requirements, xlsx/csv/json import-export, coverage/traceability, V13) and 7 (Playwright script generation: `script.build` on automation, `script.author` on ai, validation pipeline incl. sandboxed `playwright test --list`, atomic versioned repository in `QAI_REPOSITORIES_ROOT`, V14) and 8 (test execution: `execution.run` shards + `execution.report` on automation, process or Docker isolation behind an egress proxy, schedules, CI tokens, V15) and 9 (maintenance: per-exploration graph snapshots + change reports, selective regeneration, locator repairs, failure analysis, flaky management, repository reconciliation, optional local Git export, V16) and 10 (production readiness: EXPLORATION/one-time schedules with missed policy + pause/resume, `notifications` module with event-log cursor, in-app inbox and signed webhook outbox, CI `/gate` + signed callbacks, `analytics/insights` MEASURED/ESTIMATED, segmented compose, `scripts/backup|restore`, `scripts/benchmark.mjs`, V17) are complete. Approved follow-ups: e-mail (SMTP; EMAIL channels, activation/reset mail), Prometheus/Grafana (compose profile `monitoring`, token-protected `/actuator/prometheus`) and hybrid S3 storage + off-host backup copy (D75–D78, V18). Dev stand-ins: profiles `mail-dev` (Mailpit) and `s3-dev` (SeaweedFS).
Read `AGENTS.md` (rules) and `docs/IMPLEMENTATION_STATUS.md` / `docs/PHASE_HANDOFF.md` (state, next steps) first.

## Stack
- `backend/`: Java 21, Spring Boot 3.5 modular monolith (24 modules under `com.qai`), JPA, Flyway, MySQL 8.4, Redis Streams. Maven wrapper + `lockfile.json`.
- `packages/contracts`: JSON Schemas (source of truth) → TS types; `packages/worker-runtime`: Node worker runtime.
- `ai-engine/` (AI gateway + orchestrator, official provider SDKs; Studio `exploration.run` runs on queue `ai`), `automation-engine/` (Playwright; `exploration.discover`, `script.build`, `execution.run`, `execution.report`, legacy `exploration.crawl`; `typescript` is a runtime dependency): Node workers. `samples/demo-app`: discovery test target (never deploy). AI keys are project `API_KEY` credentials, never `.env`. `frontend/`: React 19 + Vite 8 + Tailwind 4.
- `docker-compose.yml` (mysql, redis; profile `app` for the full stack), `infrastructure/`, `scripts/`.

## Commands (PowerShell, repo root)
- Setup: `scripts\setup.ps1` (creates `.env` with random secrets, never overwrites it)
- Start / stop: `scripts\start.ps1 [-InfraOnly|-Containers]`, `scripts\stop.ps1`
- Verify everything: `scripts\verify.ps1 -Smoke` (needs the stack running for ITs + smoke)
- Backup / restore / benchmark: `scripts\backup.ps1` (verifies via a scratch DB), `scripts\restore.ps1`, `node --env-file=.env scripts/benchmark.mjs`; see `docs/OPERATIONS.md`
- Node: `npm run build`, `npm test`, `npm run typecheck`; backend: `cd backend; .\mvnw.cmd verify`

## Machine gotchas
- `JAVA_HOME` on this machine is JDK 27; build with Temurin 21: `$env:JAVA_HOME='C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot'; $env:Path="$env:JAVA_HOME\bin;$env:Path"`.
- Port 3306 is a native MySQL (compose uses 3307). Port 8080 is often used by another local app: local `.env` sets `SERVER_PORT=8081` / `QAI_BACKEND_URL=http://localhost:8081`; run the UI with `VITE_BACKEND_URL=http://localhost:8081`.
- Integration tests silently skip unless `.env` is loaded into the same PowerShell call that runs `mvnw verify`.
- Never edit applied Flyway migrations (checksums); `.prettierignore` keeps the formatter off them.
- Discovery tests need Chromium/Firefox/WebKit (`npm run browsers:install -w @qai/automation-engine`); the smoke test's discovery step needs a private IPv4 on this machine (loopback is never allowed by the network policy).
- Execution tests (`automation-engine/test/execution.test.ts`) run real browsers; the container case needs Docker and `mcr.microsoft.com/playwright:v1.65.2-noble` (skipped otherwise). Under PowerShell 5.1 don't pipe `scripts\start.ps1` through `2>&1` (docker progress on stderr aborts it).

## Config & secrets
- Secrets only in `.env` (gitignored); all keys documented in `.env.example`. Required: `MYSQL_ROOT_PASSWORD`, `QAI_DB_PASSWORD`, `QAI_REDIS_PASSWORD`, `QAI_INTERNAL_TOKEN`, `QAI_JWT_SECRET`, `QAI_MASTER_KEY` (+ bootstrap admin). `scripts\setup.ps1` appends missing keys to an existing `.env`.
- Every project-scoped service method starts with `ProjectAccess.require(projectId, Permission.X)`; see `docs/SECURITY_MODEL.md`.
- Don't add `-q` to `spring-boot:run`: maven-lockfile 5.19.2 then fails its own checksum check.
- Never bypass the secret-scan pre-commit hook.

## Conventions
- Contracts first; MySQL authoritative, Redis only notifies; module boundaries enforced by ArchUnit; integration tests against real MySQL/Redis (auto-skip). Commit only when asked.
- Dev logs: Obsidian `DevLogs\Q-Ai\` (written automatically by hooks).
