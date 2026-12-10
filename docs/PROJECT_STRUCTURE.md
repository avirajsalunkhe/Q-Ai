# Project structure

```
Q-Ai/
├── AGENTS.md, README.md, CLAUDE.md
├── package.json, package-lock.json      npm workspaces (contracts, worker-runtime, ai-engine, automation-engine, frontend)
├── tsconfig.base.json, .nvmrc, .editorconfig, .gitattributes, .prettierignore, .dockerignore
├── .env.example                         all environment variables (copy to .env; never commit .env)
├── docker-compose.yml                   mysql, redis (+ profile "app": backend, workers, frontend)
├── backend/                             Spring Boot modular monolith (Maven wrapper, lockfile.json)
│   └── src/main/java/com/qai/<module>/  24 modules; see ARCHITECTURE.md
│       └── {api, domain, internal, web} subpackages where implemented
│   └── src/main/resources/
│       ├── application.yml, application-dev.yml, application-prod.yml
│       └── db/migration/V1..V6__*.sql   Flyway (append-only)
│   └── src/test/java/com/qai/
│       ├── architecture/                ArchUnit module rules
│       ├── contracts/                   Java ↔ JSON Schema conformance
│       ├── it/                          *IT integration tests (real MySQL/Redis, auto-skip)
│       └── …                            unit tests per module
├── packages/
│   ├── contracts/                       schemas/v1/*.json (source of truth), generated TS types, Ajv validator
│   └── worker-runtime/                  Redis Streams consumer, backend client, worker loop, health server
├── ai-engine/                           AI worker (queue "ai")
├── automation-engine/                   Playwright worker (queue "automation")
├── frontend/                            React + Vite + Tailwind UI (auth, admin and project screens; src/auth, src/pages, src/lib/session.ts)
├── infrastructure/
│   ├── docker/                          backend, worker, frontend Dockerfiles
│   ├── mysql/init/                      creates the qai_it test database on first start
│   └── nginx/nginx.conf                 SPA + /api proxy; blocks /internal and non-health actuator
├── scripts/                             setup, start, stop (.ps1 + .sh), verify.ps1, smoke-test.mjs
├── docs/                                this documentation; openapi/*.json exported by the smoke test
└── workspace/                           local runtime storage root (contents gitignored)
```

Generated / local-only (gitignored): `.env`, `workspace/*`, `logs/`, `node_modules/`, `dist/`, `target/`,
`packages/contracts/src/generated/`.
