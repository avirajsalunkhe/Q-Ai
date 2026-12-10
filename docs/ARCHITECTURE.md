# Architecture

## Overview

```
 Browser ──► nginx (frontend container) ──► /api, /actuator/health ──► Backend (Spring Boot, modular monolith)
                       ✕ /internal (blocked)                              │  MySQL 8.4  (authoritative state)
                                                                          │  Redis 8.4  (streams: dispatch + events)
                                                                          ▼
                 Redis Streams  qai:jobs:ai / qai:jobs:automation  ◄── outbox relay
                       │                         │
                 ai-engine (Node)          automation-engine (Node + Playwright)
                       └──── internal REST: lease / heartbeat / complete (X-Qai-Internal-Token) ────► Backend
```

* **Backend**: one deployable, 24 feature modules under `com.qai.*`, each owning its tables.
* **Workers**: stateless Node services built on `@qai/worker-runtime`; scale horizontally.
* **Contracts**: JSON Schemas in `packages/contracts/schemas/v1` are the single source of truth for both sides.

## Modules

Each module is a package `com.qai.<module>` with a `package-info.java` stating responsibility, owned tables and
allowed dependencies. Public surface: the module's root package and `api` subpackage. Private: `domain`
(entities, repositories), `internal` (adapters, schedulers), `web` (controllers). `common` is the shared kernel and
is exempt from the private-subpackage rule. Enforced by `backend/src/test/java/com/qai/architecture/ModuleBoundariesTest.java`.

| Layer | Modules | Phase 1 status |
|---|---|---|
| Kernel | common, configuration | implemented |
| Platform | authentication (internal token), events (outbox, domain events), audit, artifacts (storage), orchestration (jobs, workers) | implemented |
| Identity & tenancy | users, authorization, projects, environments, credentials | boundary + schema |
| AI | ai, agents | boundary + schema |
| QA domain | discovery, testcases, testrepository, generation, execution, reporting, scheduling, maintenance | boundary + schema |
| Cross-cutting | notifications, analytics | boundary + schema |

Dependency direction (simplified): kernel ← platform ← identity/tenancy ← AI ← QA domain. The authoritative table
is `ALLOWED` in `ModuleBoundariesTest`.

## Durable jobs

The `jobs` table is the control plane for every asynchronous unit of work; domain tables
(`exploration_jobs`, `generation_jobs`, `execution_runs`) share the job's primary key and hold domain data only.

**State machine** (`packages/contracts/schemas/v1/job-states.json`, mirrored by `JobState` in Java and
`@qai/contracts` in TS, verified by contract tests on both sides):

```
QUEUED ──lease──► RUNNING ──► SUCCEEDED | PARTIALLY_SUCCEEDED | FAILED
  │  ▲               │  ├─ retryable failure / lease expired ──► QUEUED (next_attempt_at = now + backoff)
  │  │               │  ├─ pause requested ──► PAUSED (checkpoint kept) ──resume──► QUEUED
  │  └── resume ─────┘  └─ cancel requested ──► CANCELLING ──► CANCELLED
  ├──pause──► PAUSED
  └──cancel─► CANCELLED
```

**Guarantees and mechanisms**

| Concern | Mechanism |
|---|---|
| Authoritative state | MySQL row per job, `SELECT … FOR UPDATE` on every transition, `@Version` optimistic check |
| Dispatch | Transactional outbox (`outbox_events`) written in the same transaction as the state change; `OutboxRelay` XADDs to the queue stream (`MAXLEN ~`), at-least-once |
| Duplicate messages | Harmless: a worker must **lease** the job (`POST /internal/v1/jobs/{id}/lease`); only a QUEUED, due job is leasable |
| Idempotent submission | `Idempotency-Key` header or body field; unique index on (project scope, type, key); concurrent duplicates resolved by re-read |
| Ownership | Lease (`lease_owner`, `lease_expires_at`) renewed by heartbeats; only the owner may heartbeat/complete |
| Crash recovery | `JobMaintenance` reaps expired leases (retry or fail), re-dispatches due jobs without a live message (`redispatch-after`), and XAUTOCLAIM in workers reclaims pending stream entries |
| Retry | Bounded `max_attempts`, exponential backoff with equal jitter (`RetryPolicy`), only for `retryable` errors |
| Dead letter | Final failures are `FAILED` with `dead_lettered_at` and a message on `qai:jobs:dead-letter` |
| Cancellation / pause | Cooperative: flags returned in heartbeat responses; workers abort via `AbortSignal` and report `CANCELLED` / `PAUSED` with a checkpoint |
| Concurrency | Per-worker concurrency slots; multi-instance maintenance with `FOR UPDATE SKIP LOCKED` |
| History | `job_attempts` row per lease; `application_events` + `qai:events` stream for every state change; `audit_logs` for control actions |

## Storage

`StorageService` (module `artifacts`) is the only way to touch files. Keys are validated relative paths
(`StorageKey`: no `..`, absolute paths, drive letters, reserved Windows names, hidden segments; ≤ 512 chars,
≤ 16 levels). Layout: `<root>/projects/<projectId>/<area>/<key>` — project isolation by construction. Writes go
to `<root>/.staging`, are fsynced and atomically moved; whole trees are published atomically via
`openStaging(...).publish(...)`. Symlinks inside the tree are rejected. The local backend is the only Phase 1
implementation; the interface is shaped for an S3 implementation (keys, not paths, cross the boundary).

## Observability

JSON logs (logstash layout) with `correlationId` in MDC; the `X-Correlation-Id` header is accepted (sanitised)
or generated and echoed, and propagated into jobs, events, outbox rows and audit records. Health:
`/actuator/health/liveness`, `/actuator/health/readiness` (db, redis, storage); outbox backlog is exposed as an
`outbox` health contributor. Workers expose `/health/live` and `/health/ready` and send registry heartbeats.

## Real-time

`GET /api/v1/system/stream` (SSE) emits `heartbeat` events. Project-scoped job progress over SSE/WebSocket
requires user authentication and is part of Phase 2.
