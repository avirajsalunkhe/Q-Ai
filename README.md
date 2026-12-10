# Q-AI

AI-powered QA automation platform. **Phase 1 of 10: core architecture and infrastructure.** This phase provides
the modular backend, versioned contracts, the durable job system, storage, worker runtime, local infrastructure
and a system-status UI. Product features (projects, discovery, generation, execution, …) arrive in later phases;
see [docs/PHASE_HANDOFF.md](docs/PHASE_HANDOFF.md).

| Part | Path | Stack |
|---|---|---|
| Backend (modular monolith) | `backend/` | Java 21, Spring Boot 3.5, JPA, Flyway, MySQL 8.4, Redis Streams |
| Contracts | `packages/contracts/` | JSON Schema 2020-12 (source of truth) → TypeScript types, Ajv validators |
| Worker runtime | `packages/worker-runtime/` | Node 24+, TypeScript, ioredis, pino |
| AI worker | `ai-engine/` | Node worker on queue `ai` |
| Automation worker | `automation-engine/` | Node worker on queue `automation`, Playwright |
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
