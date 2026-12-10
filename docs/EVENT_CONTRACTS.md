# Event and stream contracts

Stream names and consumer groups are defined once in `packages/contracts/schemas/v1/streams.json` and verified on
both sides (`StreamNames` in Java, `@qai/contracts` `QUEUES` in TS). Every stream entry stores its JSON message in
the field `envelope` (plus `messageType`). All streams are trimmed approximately (`MAXLEN ~ 100000`).

| Stream | Group | Producer | Message schema | Purpose |
|---|---|---|---|---|
| `qai:jobs:ai` | `qai-ai-workers` | backend outbox | `job-envelope.schema.json` | dispatch to ai-engine |
| `qai:jobs:automation` | `qai-automation-workers` | backend outbox | `job-envelope.schema.json` | dispatch to automation-engine |
| `qai:jobs:dead-letter` | — | backend outbox | dead-letter message (below) | finally failed jobs, for operators |
| `qai:events` | — (Phase 2 consumers) | backend outbox | `application-event.schema.json` | domain events |

## Delivery semantics

* **At-least-once** from MySQL to Redis (outbox rows are marked published only after XADD succeeds; failures
  retry with backoff).
* Dispatch messages are **notifications**, not commands: a worker acts only after the backend grants a lease.
  Duplicates, late messages and messages for cancelled jobs are therefore harmless (lease returns 409, worker ACKs).
* Workers ACK after a lease decision; entries of crashed consumers are reclaimed with `XAUTOCLAIM`
  (`WORKER_CLAIM_IDLE_MS`). Lost messages are covered by backend re-dispatch of due QUEUED jobs.
* Consumers must be idempotent and tolerate unknown fields (additive changes keep `schemaVersion` 1).

## Job envelope (`job-envelope.schema.json`)

```json
{ "schemaVersion": 1, "messageId": "<uuid>", "jobId": "<uuid>", "projectId": "<uuid, optional>",
  "type": "system.echo", "queue": "ai", "correlationId": "…", "dispatchedAt": "…Z" }
```

No payload: workers fetch the job (including payload) through the lease response, so secrets and large payloads
never sit in Redis.

## Application event (`application-event.schema.json`)

```json
{ "eventId": "<uuid>", "eventType": "job.state_changed", "schemaVersion": 1, "occurredAt": "…Z",
  "correlationId": "…", "projectId": "<uuid, optional>", "jobId": "<uuid, optional>", "source": "orchestration",
  "payload": { "jobId": "…", "type": "…", "queue": "…", "from": "QUEUED", "to": "RUNNING", "attempt": 1, "maxAttempts": 3 } }
```

| eventType | When | payload |
|---|---|---|
| `job.created` | job submitted | jobId, type, queue, to, attempt, maxAttempts |
| `job.state_changed` | any state transition | as above + `from` |

Events are also persisted in `application_events` in the same transaction.

## Dead-letter message

`schemaVersion, jobId, projectId?, type, queue, attempt, errorCode, errorMessage, correlationId, deadLetteredAt`.

## Job types (Phase 1)

| Type | Queue | Payload | Result |
|---|---|---|---|
| `system.echo` | ai, automation | any object; optional `delayMs` (≤ 60000) to simulate work | `{ echo: <payload>, … }` |
| `automation.browser-check` | automation | — | `{ browserVersion, title, … }` (real headless Chromium) |
