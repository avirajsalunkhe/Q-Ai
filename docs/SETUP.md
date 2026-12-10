# Local setup (Windows and Linux)

## Prerequisites

| Tool | Version | Notes |
|---|---|---|
| Docker | Engine 24+ with Compose v2 | Docker Desktop on Windows/macOS |
| JDK | 21 | `JAVA_HOME` must point at a JDK 21. Newer JDKs are not supported by Spring Boot 3.5 tooling here. |
| Node.js | 24+ (26 used in images) | npm 10+ |

Maven is not required: `backend/mvnw(.cmd)` downloads Maven 3.9.16.

## Steps

1. `scripts\setup.ps1` / `scripts/setup.sh`
   - creates `.env` from `.env.example` with random passwords and a 48-byte internal token
     (**never overwrites** an existing `.env`; `.env` is gitignored),
   - `npm ci` from the committed `package-lock.json`, builds contracts and the worker runtime,
   - installs Playwright Chromium (`-SkipBrowsers` / `SKIP_BROWSERS=1` to skip),
   - pre-fetches Maven dependencies.
2. `scripts\start.ps1` / `scripts/start.sh`
   - starts MySQL 8.4 and Redis 8.4 (compose) and waits until healthy,
   - starts the backend (`dev` profile, reads `../.env`, runs Flyway migrations on startup) and both workers,
   - waits for `/actuator/health/readiness` and the workers' `/health/ready`.
   Options: `-InfraOnly` / `--infra-only`, `-Containers` / `--containers`.
3. `scripts\verify.ps1 [-Smoke]` runs every gate. Integration tests need MySQL/Redis running; they are **skipped**
   (not faked) when unreachable.
4. `scripts\stop.ps1 [-RemoveVolumes]` / `scripts/stop.sh [--remove-volumes]`.

## Ports

| Service | Host port | Configure with |
|---|---|---|
| Backend | 8080 | `SERVER_PORT` + `QAI_BACKEND_URL` in `.env` |
| MySQL | 3307 (127.0.0.1 only) | `QAI_DB_HOST_PORT` (+ `QAI_DB_URL`) |
| Redis | 6379 (127.0.0.1 only) | `QAI_REDIS_PORT` |
| ai-engine health | 8091 | `WORKER_HEALTH_PORT` |
| automation-engine health | 8092 | `WORKER_HEALTH_PORT` |
| Frontend dev server | 5173 | proxies to `VITE_BACKEND_URL` (default `http://localhost:8080`) |
| Frontend (nginx container) | 8088 | `QAI_FRONTEND_HOST_PORT` |

If port 8080 is taken by another application, `start.ps1` stops with a clear message. Set `SERVER_PORT=8081` and
`QAI_BACKEND_URL=http://localhost:8081` in `.env` and run the UI with `VITE_BACKEND_URL=http://localhost:8081`.

## Environment variables

All variables are documented in [`.env.example`](../.env.example). Values that **must** be set (setup generates
them): `MYSQL_ROOT_PASSWORD`, `QAI_DB_PASSWORD`, `QAI_REDIS_PASSWORD`, `QAI_INTERNAL_TOKEN` (≥ 32 chars).
The backend refuses to start without `QAI_DB_PASSWORD` and `QAI_INTERNAL_TOKEN`; compose refuses to start without
any of the four.

## Profiles

| Profile | Use | Differences |
|---|---|---|
| `dev` (default) | host development | imports `../.env`, health details shown, DEBUG for `com.qai` |
| `prod` | containers / deployments | all settings from environment, API docs disabled, `QAI_STORAGE_ROOT` required |
| `it` | integration tests | settings injected from the environment by the tests; never imports `.env` |

## Troubleshooting

- **`release version 21 not supported` / odd Maven errors**: `JAVA_HOME` points at another JDK.
- **MySQL port 3306 in use**: expected if MySQL is installed locally; compose uses 3307.
- **Integration tests skipped**: start infrastructure (`scripts\start.ps1 -InfraOnly`) and run via `verify.ps1`,
  which loads `.env` into the test process.
- **The `qai_it` database is missing**: it is created by `infrastructure/mysql/init` only when the MySQL volume is
  first initialised. Recreate with `scripts\stop.ps1 -RemoveVolumes` (deletes local data).
- **Symlink storage test skipped on Windows**: creating symlinks needs Developer Mode or admin rights.
