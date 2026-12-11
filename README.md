# Q-AI

AI-powered QA automation platform. Q-AI explores a web application, builds a knowledge graph of what it finds,
designs test cases from that evidence (and from your requirements), turns them into Playwright TypeScript scripts,
runs them in isolated browsers, reports the results and keeps the suite up to date as the application changes.

All ten development phases are implemented. Under the owner's verification protocol the phase gate is **not passed
yet**: 576 of 931 traced requirements are VERIFIED; the rest wait mainly on a live AI provider and browser-driven UI
tests. See [Project status](#project-status).

## Contents

- [Features](#features)
- [Architecture](#architecture)
- [Prerequisites](#prerequisites)
- [Setup](#setup)
- [First steps after setup](#first-steps-after-setup)
- [End-to-end workflow](#end-to-end-workflow)
- [Running in containers](#running-in-containers)
- [Optional integrations](#optional-integrations)
- [Configuration reference](#configuration-reference)
- [Commands](#commands)
- [Testing and verification](#testing-and-verification)
- [Operations](#operations)
- [Troubleshooting](#troubleshooting)
- [Project status](#project-status)
- [Documentation map](#documentation-map)

## Features

### Platform and security (Phases 1–2)
- Modular Spring Boot monolith (24 modules, boundaries enforced by ArchUnit) with versioned JSON Schema contracts
  shared by the backend, workers and UI.
- Durable job system on MySQL with Redis Streams notifications: leases, heartbeats, retries, cancellation,
  idempotent submission, worker registry.
- Sign-in with short-lived access tokens and rotating refresh tokens, hardened cookies, CSRF double-submit, account
  lockout and rate limits, activation and password-reset links.
- Role-based access control: global roles (SUPER_ADMIN) and project roles (PROJECT_ADMIN, QA_ENGINEER,
  TEST_EXECUTOR, VIEWER, plus custom roles); every project-scoped call checks a permission.
- Projects and environments (DEV / QA / STAGING / PROD) with execution restrictions; production is protected from
  mutating tests.
- Credential vault (AES-256-GCM, key rotation) for passwords, tokens, API keys and Playwright sessions; secrets are
  masked everywhere and never logged.
- Application auth profiles per environment and tested-app role (form login, token, stored session, manual MFA/SSO).
- SSRF-safe network policy: loopback and cloud metadata addresses are never reachable; private addresses need an
  administrator's approval.
- Audit log of security-relevant actions.

### Dashboard and observability (Phase 3)
- React dashboard: overview, projects, explorer, test cases, repository, execution, maintenance, reports, live logs,
  AI agents, schedules, notifications, analytics, integrations, settings and administration.
- Ordered, sanitized, project-scoped live event stream (Server-Sent Events) with replay after reconnect.
- AI Studio: describe a goal in plain language, choose environment, browsers, provider and token budget, and follow
  the run live.

### Multi-agent AI engine (Phase 4)
- Provider-independent AI gateway using the official Anthropic, OpenAI and Gemini SDKs; providers and models are
  configured in the UI, keys live in the vault (never in `.env`).
- 14 bounded agents orchestrated as a DAG, with per-agent tier, output limit and tool permissions.
- Budgets per job and per month (tokens and cost), fallback between providers, retries with backoff, usage and cost
  accounting.

### Application discovery (Phase 5)
- Browser manager for Chromium, Firefox and WebKit (Chrome/Edge where installed) with isolated contexts.
- Read-only exploration: reveals menus, tabs and dialogs but never submits forms or performs destructive actions.
- Safe sign-in with stored sessions; manual sign-in for MFA, CAPTCHA and SSO.
- Redacted evidence (screenshots, DOM snapshots, network summaries) and a knowledge graph of modules, pages,
  elements, forms and relations with stable module identities.

### Test case generation (Phase 6)
- Deterministic evidence rules plus nine AI design agents (when a provider is approved); each run records whether AI
  actually ran.
- Test cases with versions, lifecycle states, fingerprint deduplication, near-duplicate flags and a review queue.
- Requirements import (Markdown/text, CSV, OpenAPI) with approval of business rules.
- Excel, CSV and JSON export and re-import with preview; coverage (discovered, requirements, automation) and a
  traceability matrix.

### Playwright script generation (Phase 7)
- Deterministic rendering of reviewed cases into Playwright TypeScript, with optional AI authoring.
- Validation pipeline: TypeScript compile, lint rules, and a sandboxed `playwright test --list`; failures go to
  quarantine.
- Atomic, versioned script repository with publications, rollback, diff and an in-browser code editor; the published
  repository runs on its own with `npx playwright test`.

### Test execution and reporting (Phase 8)
- Run cases, scripts, modules, categories, tags, smoke, regression or the whole project on Chromium, Firefox, WebKit,
  Chrome or Edge, on desktop, tablet and mobile profiles.
- Isolation in hardened Docker containers or a permission-restricted process, behind an egress proxy.
- Sharding, workers, retries kept apart from final outcomes, flaky detection, timeouts and cancellation.
- Live progress and logs; merged HTML, JSON and JUnit reports; screenshots, videos and traces; artifact retention.
- Cron schedules and CI tokens for pipelines.

### Intelligent maintenance (Phase 9)
- Every exploration is compared with the previous one; changes are classified (missing evidence or an unavailable
  page is never treated as a removal).
- Only affected scripts are regenerated; locator repairs come from observed evidence and never weaken assertions.
- Failure analysis into categories (labelled signal vs inference), flaky test management, repository reconciliation
  and an optional local Git export.

### Production readiness (Phases 10 and follow-ups)
- Re-exploration and one-time schedules with missed-occurrence policy, pause and resume.
- Notifications: in-app inbox, signed webhooks and e-mail channels through a delivery outbox with retries and dead
  letters.
- CI regression gate (`/gate`) and signed callbacks; GitHub Actions and GitLab CI examples.
- Analytics that separate MEASURED from ESTIMATED figures.
- Segmented production compose file, Prometheus metrics (token-protected) with alert rules and a Grafana dashboard.
- Optional S3-compatible storage for evidence, artifacts and reports.
- Verified backup and restore scripts (PowerShell and bash) with an off-host copy option, and a benchmark script.

## Architecture

| Part | Path | Stack |
|---|---|---|
| Backend (modular monolith) | `backend/` | Java 21, Spring Boot 3.5, JPA, Flyway (V1–V18), MySQL 8.4, Redis Streams |
| Contracts | `packages/contracts/` | JSON Schema 2020-12 (source of truth) → TypeScript types, Ajv validators |
| Worker runtime | `packages/worker-runtime/` | Node 24+, TypeScript, ioredis, pino |
| AI worker | `ai-engine/` | Node worker on queue `ai`: AI gateway and multi-agent orchestrator |
| Automation worker | `automation-engine/` | Node worker on queue `automation`: Playwright discovery, script build, execution, reports |
| Frontend | `frontend/` | React 19, Vite 8, Tailwind 4 |
| Sample app | `samples/demo-app/` | Controlled discovery target for tests (never deploy) |
| Infrastructure | `docker-compose.yml`, `infrastructure/` | Docker Compose, Nginx, Prometheus, Grafana |

```
Browser ──► Nginx / Vite ──► Backend (REST + SSE) ──► MySQL (authoritative state)
                                   │      ▲
                         Redis Streams    │ internal API (token)
                                   ▼      │
                     ai-engine (queue ai)   automation-engine (queue automation)
                     AI providers           Playwright browsers ──► application under test
```

MySQL holds all state; Redis only notifies workers. Details: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Prerequisites

| Tool | Version | Notes |
|---|---|---|
| Docker | Engine 24+ with Compose v2 | Docker Desktop on Windows/macOS; must be running |
| JDK | 21 | `JAVA_HOME` must point at JDK 21 (newer JDKs are not supported by the build) |
| Node.js | 24+ (26 in the images) | npm 10+ |
| Git | any recent | needed for the optional Git export |

Maven is not required: `backend/mvnw` downloads it.

## Setup

### Windows (PowerShell)

```powershell
git clone https://github.com/avirajsalunkhe/Q-Ai.git
cd Q-Ai
scripts\setup.ps1              # creates .env with random secrets, npm ci, builds packages, installs Chromium, Maven deps
scripts\start.ps1              # MySQL + Redis in Docker; backend + both workers on the host (logs\*.log)
npm run dev -w @qai/frontend   # UI on http://localhost:5173
```

### Linux / macOS

```bash
git clone https://github.com/avirajsalunkhe/Q-Ai.git
cd Q-Ai
scripts/setup.sh
scripts/start.sh
npm run dev -w @qai/frontend
```

What setup does:
- creates `.env` from `.env.example` with random database, Redis, internal-token, JWT and vault keys and a
  bootstrap-admin password. An existing `.env` is never overwritten; only missing keys are appended;
- installs Node dependencies from the lockfile and builds the shared packages;
- installs Playwright Chromium (skip with `-SkipBrowsers` / `SKIP_BROWSERS=1`);
- pre-fetches Maven dependencies.

Additional browsers for discovery and execution: `npm run browsers:install -w @qai/automation-engine` (Chromium,
Firefox, WebKit).

Stop everything with `scripts\stop.ps1` (or `scripts/stop.sh`); add `-RemoveVolumes` / `--remove-volumes` to delete
local data.

### Ports

| Service | Default | Change with |
|---|---|---|
| Backend | 8080 | `SERVER_PORT` and `QAI_BACKEND_URL` in `.env` |
| Frontend dev server | 5173 | proxies to `VITE_BACKEND_URL` (default `http://localhost:8080`) |
| Frontend (Nginx container) | 8088 | `QAI_FRONTEND_HOST_PORT` |
| MySQL | 3307 (localhost only) | `QAI_DB_HOST_PORT` |
| Redis | 6379 (localhost only) | `QAI_REDIS_PORT` |
| ai-engine / automation-engine health | 8091 / 8092 | `WORKER_HEALTH_PORT` |
| Grafana | 3000 | `QAI_GRAFANA_HOST_PORT` |

If port 8080 is taken, set `SERVER_PORT=8081` and `QAI_BACKEND_URL=http://localhost:8081` in `.env` and start the UI
with `VITE_BACKEND_URL=http://localhost:8081` (PowerShell: `$env:VITE_BACKEND_URL='http://localhost:8081'`).

## First steps after setup

1. Open the UI (http://localhost:5173) and sign in with `QAI_BOOTSTRAP_ADMIN_EMAIL` and
   `QAI_BOOTSTRAP_ADMIN_PASSWORD` from `.env`. Change the password under **My account**.
2. **Users**: invite team members (activation link, or e-mail if SMTP is configured) and give them roles.
3. **Administration › AI providers** (optional but needed for AI features): add a provider (Anthropic, OpenAI or
   Gemini), its models with exact API identifiers and prices, enable it and approve data sharing. Then add an
   `API_KEY` credential for that provider in each project (**Project › Credentials**). Without a provider, Q-AI
   still works with deterministic rules and says so wherever AI would have run.
4. **Administration › Network allowlist**: approve the private addresses of the applications you want to test
   (public addresses are allowed; loopback is never allowed).
5. **Administration › Execution limits**: choose PROCESS or CONTAINER isolation, browsers, workers, shards,
   retries, timeouts and artifact retention.

## End-to-end workflow

| Step | Where in the UI | What happens |
|---|---|---|
| 1. Create a project | **Projects › New** | Project with members, settings and audit log |
| 2. Add environments | **Project › Environments** | Base URL and type (DEV/QA/STAGING/PROD) with execution restrictions |
| 3. Store credentials | **Project › Credentials** | Encrypted in the vault; never shown again in full |
| 4. Configure sign-in | **Project › Auth profiles** | One per environment and tested-app role, with its stored credential |
| 5. Discover the application | **Application Explorer › Discover** or **AI Studio** | Read-only exploration builds modules, pages, elements and evidence; follow it in **Live Logs** |
| 6. Add requirements (optional) | **Test Cases › Requirements** | Import Markdown, CSV or OpenAPI; approve business rules |
| 7. Generate test cases | **Test Cases › Generation** | Evidence rules (+ AI design agents with a provider); review held drafts |
| 8. Review and approve | **Test Cases › Cases** | Edit (new version on each save), move to VALIDATED / READY_FOR_AUTOMATION, export/import |
| 9. Generate scripts | **Test Repository › Generate** | Playwright TypeScript, validated, published to the versioned repository |
| 10. Run tests | **Test Execution › New run** | Choose selection, browsers, devices, shards and retries; watch it live |
| 11. Review results | **Execution History**, **Reports** | Per-test outcomes, attempts, artifacts, HTML/JSON/JUnit reports; re-run failures |
| 12. Automate | **Schedules**, **Project › CI tokens** | Cron and one-time schedules; CI pipelines start runs and check the `/gate` ([docs/CI.md](docs/CI.md)) |
| 13. Stay informed | **Notifications** | In-app inbox, webhooks and e-mail for failures, budget limits and scheduled results |
| 14. Maintain | **Maintenance** | Change reports after re-exploration, regenerated scripts, locator repairs, failure analysis, flaky tests, reconciliation, Git export |
| 15. Measure | **Analytics**, **AI Agents** | Pass rates, trends, coverage, AI usage and cost (measured vs estimated) |

Try it safely with the sample app: `node samples/demo-app/server.mjs` prints its URL and its `admin` and `viewer`
passwords. It listens on 127.0.0.1, which the network policy never allows, so for a full run set `DEMO_HOST` to this
machine's private IPv4 and approve that address in the network allowlist. Never deploy the sample app.

## Running in containers

```powershell
scripts\start.ps1 -Containers          # or: docker compose --profile app up -d --build
```

The UI is then on http://localhost:8088 (Nginx serves the UI and proxies the public API; internal endpoints are not
exposed). Production deployment, HTTPS termination, worker scaling and secrets: [docs/OPERATIONS.md](docs/OPERATIONS.md).

## Optional integrations

| Integration | Enable with | Local stand-in |
|---|---|---|
| E-mail (notification channels, activation and reset mail) | `QAI_MAIL_HOST`, `QAI_MAIL_PORT`, `QAI_MAIL_FROM` (+ username/password, TLS, `QAI_MAIL_ALLOWED_DOMAINS`) | `docker compose --profile mail-dev up -d mailpit` (SMTP `localhost:1025`, inbox http://localhost:8025) |
| Prometheus + Grafana | `QAI_METRICS_TOKEN`, `QAI_GRAFANA_ADMIN_PASSWORD`; `docker compose --profile monitoring up -d` | Grafana on http://localhost:3000 (dashboard "Q-AI platform") |
| S3-compatible storage | `QAI_STORAGE_BACKEND=s3`, `QAI_S3_BUCKET`, `QAI_S3_REGION`, `QAI_S3_ENDPOINT`, keys | `docker compose --profile s3-dev up -d s3-dev` (SeaweedFS on `localhost:8333`) |
| Off-host backup copy | `QAI_S3_*` with the backup scripts | same stand-in |
| CI/CD | **Project › CI tokens** | examples in [docs/CI.md](docs/CI.md) |

Mailpit and SeaweedFS are for local testing only; never deploy them.

## Configuration reference

All variables are documented in [`.env.example`](.env.example). `.env` is gitignored; never commit it.

Required (setup generates them): `MYSQL_ROOT_PASSWORD`, `QAI_DB_PASSWORD`, `QAI_REDIS_PASSWORD`,
`QAI_INTERNAL_TOKEN` (32+ characters), `QAI_JWT_SECRET` (32+ characters), `QAI_MASTER_KEY` (base64 of 32 bytes),
`QAI_BOOTSTRAP_ADMIN_PASSWORD`.

- **Back up `QAI_MASTER_KEY`.** Stored credentials cannot be decrypted without it.
- Changing `QAI_JWT_SECRET` signs everyone out.
- AI provider keys are never set in `.env`; they are project `API_KEY` credentials in the vault.

Frequently changed optional settings:

| Area | Variables |
|---|---|
| Storage | `QAI_STORAGE_ROOT`, `QAI_REPOSITORIES_ROOT`, `QAI_TEMPORARY_ROOT`, `QAI_STORAGE_BACKEND` |
| Browsers (automation-engine) | `QAI_BROWSER_MAX_CONTEXTS`, `QAI_BROWSER_ALLOW_HEADED`, `QAI_BROWSER_NAV_TIMEOUT_MS`, `QAI_BROWSER_ACTION_TIMEOUT_MS` |
| Execution | `QAI_EXECUTION_WORKSPACE`, `QAI_EXECUTION_DOCKER_IMAGE`, `QAI_EXECUTION_CANCEL_GRACE_MS` |
| Git export | `QAI_GIT_EXPORT_ROOT`, `QAI_GIT_EXECUTABLE` |
| Web UI and auth | `QAI_PUBLIC_BASE_URL`, `QAI_CORS_ALLOWED_ORIGINS`, `QAI_COOKIE_SECURE`, rate-limit settings |
| Backups | `QAI_BACKUP_ROOT`, `QAI_BACKUP_KEEP` |

Backend profiles: `dev` (default, imports `../.env`), `prod` (containers; API docs off), `it` (integration tests).

## Commands

Run from the repository root (PowerShell shown; `.sh` twins exist for Linux/macOS).

| Task | Command |
|---|---|
| Setup / start / stop | `scripts\setup.ps1`, `scripts\start.ps1 [-InfraOnly \| -Containers]`, `scripts\stop.ps1` |
| UI dev server | `npm run dev -w @qai/frontend` |
| Node build, tests, typecheck | `npm run build`, `npm test`, `npm run typecheck` |
| Backend build and tests (JDK 21) | `cd backend; .\mvnw.cmd verify` |
| Everything, with end-to-end smoke | `scripts\verify.ps1 -Smoke` (stack running) |
| Evidence run for the phase gate | `scripts\verify.ps1 -Evidence` (stack running) |
| Phase completion gate | `node scripts/verification/gate.mjs [--phase N] [--render]` |
| Regenerate contract types | `npm run contracts:generate` |
| Backup / restore | `scripts\backup.ps1`, `scripts\restore.ps1` |
| Benchmark | `node --env-file=.env scripts/benchmark.mjs` |

## Testing and verification

- **Unit, contract and architecture tests** run without infrastructure.
- **Integration tests** run against real MySQL and Redis and are skipped (never faked) when those are unreachable;
  `verify.ps1` loads `.env` into the test process.
- **Smoke test** (`scripts/smoke-test.mjs`) drives the running stack end to end: sign-in, projects, SSRF guard,
  AI Studio, discovery of the sample app, generation, workers, real Chromium, idempotency and cancellation.
- **Live AI test**: set `QAI_LIVE_AI_ADAPTER`, `QAI_LIVE_AI_MODEL` and `QAI_LIVE_AI_API_KEY` in the shell and run
  `npm test -w @qai/ai-engine` (sends one small billed request).
- **Phase gate**: `scripts\verify.ps1 -Evidence` records one full run with JUnit evidence; `gate.mjs` checks every
  requirement in `docs/verification/manifest.json` against it and exits non-zero if anything mandatory is not
  verified. Rules: [AGENTS.md](AGENTS.md).

## Operations

Production deployment, HTTPS, scaling, secrets, backup and verified restore, health checks, monitoring, disaster
recovery, upgrade and rollback: [docs/OPERATIONS.md](docs/OPERATIONS.md). Health endpoints: backend
`/actuator/health/readiness`, workers `/health/ready`.

## Troubleshooting

| Symptom | Fix |
|---|---|
| `release version 21 not supported` or odd Maven errors | `JAVA_HOME` points at another JDK; use JDK 21 |
| Port 3306 in use | Expected with a local MySQL; compose uses 3307 |
| Port 8080 in use | Use 8081 as described under [Ports](#ports) |
| Integration tests skipped | Start the infrastructure (`scripts\start.ps1 -InfraOnly`) and run through `verify.ps1` |
| Backend refuses to start (JWT secret / master key) | Old `.env`; rerun `scripts\setup.ps1` to append missing keys |
| Sign-in returns 429 | Login rate limit hit; wait a minute. Five wrong passwords lock the account for 15 minutes |
| Symlink storage test skipped on Windows | Creating symlinks needs Developer Mode or admin rights |
| AI features say "no usable AI provider" | Approve a provider and add the project `API_KEY` credential ([First steps](#first-steps-after-setup)) |
| Discovery refuses a URL | Approve the private address in the network allowlist; loopback is never allowed |

More: [docs/SETUP.md](docs/SETUP.md).

## Project status

| Status (gate, 2026-12-11) | Requirements |
|---|---|
| VERIFIED | 576 |
| IMPLEMENTED, not yet proven | 296 (mostly UI without browser-driven tests) |
| BLOCKED | 49 (need a live AI provider) |
| FAILED / NOT_STARTED | 9 / 1 |

Open blockers, defects and how to resolve them: [docs/KNOWN_ISSUES.md](docs/KNOWN_ISSUES.md). Per-requirement
evidence: [docs/REQUIREMENT_TRACEABILITY.md](docs/REQUIREMENT_TRACEABILITY.md). Latest results:
[docs/VERIFICATION_REPORT.md](docs/VERIFICATION_REPORT.md), [docs/TEST_RESULTS.md](docs/TEST_RESULTS.md).

## Documentation map

| Document | Contents |
|---|---|
| [AGENTS.md](AGENTS.md) | Rules for contributors and AI agents, including the verification protocol |
| [docs/SETUP.md](docs/SETUP.md) | Detailed local setup per phase |
| [docs/OPERATIONS.md](docs/OPERATIONS.md) | Deployment, backup/restore, monitoring, e-mail and storage |
| [docs/CI.md](docs/CI.md) | CI tokens, API, gate, callbacks, GitHub Actions and GitLab CI |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), [docs/PROJECT_STRUCTURE.md](docs/PROJECT_STRUCTURE.md) | Design and layout |
| [docs/API_CONTRACTS.md](docs/API_CONTRACTS.md), [docs/EVENT_CONTRACTS.md](docs/EVENT_CONTRACTS.md), [docs/openapi/](docs/openapi/) | API and event contracts |
| [docs/DATABASE_SCHEMA.md](docs/DATABASE_SCHEMA.md) | Tables and migrations |
| [docs/SECURITY_MODEL.md](docs/SECURITY_MODEL.md) | Authentication, RBAC, vault, network policy, isolation |
| [docs/DECISIONS.md](docs/DECISIONS.md) | Architecture decisions D1–D80 |
| [docs/IMPLEMENTATION_STATUS.md](docs/IMPLEMENTATION_STATUS.md), [docs/PHASE_HANDOFF.md](docs/PHASE_HANDOFF.md) | Status and next steps |
| [docs/BENCHMARKS.md](docs/BENCHMARKS.md) | Performance measurements |
