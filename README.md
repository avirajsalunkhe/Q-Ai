# Q-AI

AI-powered QA automation platform, built in 10 phases. **All ten phases are complete**: the modular backend,
versioned contracts, durable job system, storage, worker runtime and local infrastructure (Phase 1), plus
authentication, RBAC, projects, environments, the credential vault, application auth profiles and SSRF-safe
network policy with their admin UI (Phase 2), the enterprise dashboard with a sanitized, ordered,
project-scoped live event stream, AI Studio requests, explorer, agent monitoring and analytics (Phase 3), and the
provider-independent multi-agent AI engine (Anthropic, OpenAI, Gemini) with budgets, fallback policy, a read-only
crawler and 14 bounded agents (Phase 4), and autonomous, read-only application discovery with a browser manager
(Chromium, Firefox, WebKit, isolated contexts), safe sign-in (manual for MFA/CAPTCHA), redacted evidence and a
knowledge graph with canonical module identities (Phase 5), and evidence-based test case generation with nine
design agents, versioned and deduplicated test cases, requirements import, approval policy, Excel/CSV/JSON
export/import and separate discovered/requirements/automation coverage with a traceability matrix (Phase 6), and
Playwright script generation with a validation pipeline, bounded AI repair, quarantine and an atomic, versioned
script repository with rollback and a code viewer/editor (Phase 7), and isolated Playwright execution of the
published repository (Chromium, Firefox, WebKit, Chrome/Edge; desktop, mobile, tablet) in hardened containers or a
permission-restricted process behind an egress proxy, with sharding, retries kept apart from final outcomes, live
logs, merged HTML/JSON/JUnit reports, artifacts, schedules and CI tokens (Phase 8; see [docs/CI.md](docs/CI.md)).
Intelligent maintenance (Phase 9) compares every exploration with the previous one (missing evidence is never a
removal), regenerates only affected scripts, repairs locators from evidence without weakening assertions, classifies
failures (labelled inferences), manages flaky tests, reconciles the repository and optionally commits validated
versions to a local Git branch. Production readiness (Phase 10) adds re-exploration and one-time schedules with
missed-occurrence handling, an in-app inbox and signed webhooks for notable events, CI regression gates and signed
callbacks, measured-vs-estimated analytics, a segmented production compose file, and verified backup and restore. See
[docs/ACCEPTANCE_REPORT.md](docs/ACCEPTANCE_REPORT.md), [docs/OPERATIONS.md](docs/OPERATIONS.md),
[docs/BENCHMARKS.md](docs/BENCHMARKS.md), [docs/PHASE_HANDOFF.md](docs/PHASE_HANDOFF.md) and
[docs/SECURITY_MODEL.md](docs/SECURITY_MODEL.md). Optional integrations: e-mail (SMTP), Prometheus/Grafana monitoring
(compose profile `monitoring`) and S3-compatible storage; see [docs/OPERATIONS.md](docs/OPERATIONS.md).

First sign-in: the backend creates a SUPER_ADMIN from `QAI_BOOTSTRAP_ADMIN_EMAIL` / `QAI_BOOTSTRAP_ADMIN_PASSWORD`
in `.env` (setup generates the password). Change it after signing in.

| Part | Path | Stack |
|---|---|---|
| Backend (modular monolith) | `backend/` | Java 21, Spring Boot 3.5, JPA, Flyway, MySQL 8.4, Redis Streams |
| Contracts | `packages/contracts/` | JSON Schema 2020-12 (source of truth) → TypeScript types, Ajv validators |
| Worker runtime | `packages/worker-runtime/` | Node 24+, TypeScript, ioredis, pino |
| AI worker | `ai-engine/` | Node worker on queue `ai`: AI gateway + multi-agent orchestrator (official Anthropic/OpenAI/Gemini SDKs) |
| Automation worker | `automation-engine/` | Node worker on queue `automation`, Playwright (browser manager, application discovery, browser check) |
| Sample app | `samples/demo-app/` | Controlled test target for discovery (plain Node; never deploy) |
| Frontend | `frontend/` | React 19, Vite 8, Tailwind 4, shadcn-style components |
| Infrastructure | `docker-compose.yml`, `infrastructure/` | Docker Compose, Nginx |

## Quick start

Prerequisites: Docker (engine running), JDK 21 (`JAVA_HOME` pointing at it), Node.js 24+.

**Windows (PowerShell)**

```powershell
scripts\setup.ps1          # creates .env with random secrets, installs deps, Chromium, Maven deps
scripts\start.ps1          # MySQL + Redis in Docker; backend + workers on the host (logs\*.log)
scripts\verify.ps1 -Smoke  # build, typecheck, all tests, integration tests, end-to-end smoke test
npm run dev -w @qai/frontend   # UI on http://localhost:5173
scripts\stop.ps1
```

**Linux / macOS**

```bash
scripts/setup.sh && scripts/start.sh
node --env-file=.env scripts/smoke-test.mjs
scripts/stop.sh
```

Everything in containers instead: `scripts\start.ps1 -Containers` (or `docker compose --profile app up -d --build`),
UI on http://localhost:8088.

Details, ports and troubleshooting: [docs/SETUP.md](docs/SETUP.md). Contributor and agent rules: [AGENTS.md](AGENTS.md).
