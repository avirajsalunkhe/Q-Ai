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

Phase 4 job types: `exploration.run` (Studio) and `ai.orchestrate` (generic: `agents`, `categories`, `inputs`,
`prompt`) on queue `ai`; `exploration.crawl` on queue `automation` (`crawl.schema.json`).

### Phase 4 worker events

| Event type | Stage | Meaning (metadata) |
|---|---|---|
| `orchestrator.started` / `orchestrator.finished` | AGENT_TASK | Start or resume (`recovering`, `providers`); end (`succeeded`, `total`, token/cost totals) |
| `orchestrator.plan_created` / `orchestrator.plan_rejected` | AGENT_TASK | Task graph (`source` ai/deterministic, `tasks` with dependencies); invalid AI plan (`reasons`) |
| `orchestrator.no_provider` | AI_REQUEST | No enabled, approved, allowed provider with a project key |
| `agent.task_started` / `task_succeeded` / `task_failed` / `task_skipped` / `task_reused` / `task_retry` | per agent | `agent`, `provider`, `model`, `attempt`, `durationMs`, `inputTokens`, `outputTokens`, `cacheReadTokens`, `costMicros`, `cached`, error `code` |
| `agent.tool_call` / `agent.tool_denied` | EXPLORATION / AGENT_TASK | Permitted crawl request; refused tool call (`tool`, reason in message) |
| `ai.request_retry` / `ai.provider_fallback` / `ai.cache_hit` / `ai.budget_exhausted` | AI_REQUEST | `provider`, `model`, `attempt`, `delayMs`, `code`; `from`/`to` |
| `exploration.crawl_requested` / `crawl_finished` / `crawl_failed` / `option_unsupported` / `page_visited` | EXPLORATION | Page/endpoint counts, blocked requests, truncation; auth profile or mutation mode not applied |

`agentId` is the task key. Messages and metadata never contain prompts, responses, keys or model reasoning.

### Phase 5 discovery events (job type `exploration.discover`, queue `automation`)

| Event type | Stage | Meaning (metadata) |
|---|---|---|
| `discovery.requested` | EXPLORATION | Direct request accepted (browser, device, limits, mode) |
| `exploration.started` / `exploration.completed` | EXPLORATION | Start (browser, device, headless, mode, limits); end (coverage, `limitsReached`), progress 100 |
| `exploration.page_discovered` | EXPLORATION | Route + title, `depth`, `status`, `access`, element/API/evidence counts; progress percent |
| `exploration.module_discovered` | EXPLORATION | New canonical module path (`moduleName`) |
| `exploration.error` | EXPLORATION | A page could not be explored (navigation or extraction error); the run continues |
| `discovery.module_created` / `module_moved` / `module_merged` / `hierarchy_conflict` | EXPLORATION | Knowledge-graph changes recorded by the backend |
| `auth.session_valid` / `session_expired` / `signed_in` / `sign_in_failed` / `session_lost` | EXPLORATION | Sign-in status for the profile (never values) |
| `auth.challenge_detected` | EXPLORATION | MFA or CAPTCHA met during automated sign-in; the job stops (never bypassed) |
| `auth.interaction_required` / `waiting_for_user` / `interaction_completed` / `interaction_cancelled` / `session_stored` | EXPLORATION | Manual sign-in lifecycle (interaction id, expiry); the UI prompt is driven by these |

Blocked actions are listed in the report (`blockedActions`) and counted in `exploration.completed`; Studio
orchestrations emit `exploration.discovery_requested` / `discovery_finished` / `discovery_failed` instead of the
crawl events when the request has an environment.
### Phase 6 generation and test case events (job type `generation.test-cases`, queue `ai`)

| eventType | Stage | Meaning |
|---|---|---|
| `generation.requested` | TEST_DESIGN | A run was queued (sources, categories, scenario types, agents, `useAi`, `maxCases`) |
| `generation.started` / `generation.rules_finished` | TEST_DESIGN | Context loaded (counts, `truncated`); evidence-rule drafts submitted with their totals and gaps |
| `generation.ai_skipped` (WARN) | TEST_DESIGN | No approved AI provider for the project: the run continues with evidence rules only |
| `agent.task_started` / `task_reused` / `task_succeeded` / `task_failed` | AGENT_TASK | One design agent (provider, model, attempts, tokens, cost; never prompts or responses) |
| `generation.drafts_processed` | TEST_DESIGN | A batch was evaluated by the backend: created / updated / unchanged / duplicate / proposed / invalid |
| `generation.finished` | TEST_DESIGN | Totals for the run; WARN when an agent failed (job PARTIALLY_SUCCEEDED) |
| `generation.result_approved` | TEST_DESIGN | A held draft was approved and became (or updated) a case |
| `testcase.created` / `updated` / `status_changed` / `bulk_updated` / `imported` | TEST_DESIGN | Manual changes, lifecycle transitions, bulk actions, applied imports |
| `requirement.source_added` / `requirement.status_changed` | TEST_DESIGN | A requirements document was parsed; a requirement was approved, rejected or retired |

Audit actions (`audit_logs`): `testcase.create` / `update` / `status` / `import`, `generation.result_approve` /
`result_reject`, `generation.policy_update`, `requirement.upload`, `requirement.decide`.
### Phase 7 script events (job types `script.build`, queue `automation`, and `script.author`, queue `ai`)

| eventType | Stage | Meaning |
|---|---|---|
| `script.run_requested` / `script.generation_requested` | SCRIPT_GENERATION | A GENERATE run was queued (cases, `useAi`, `overwriteManual`) |
| `script.build_started` / `script.build_finished` | SCRIPT_GENERATION | The automation engine rendered and validated a candidate tree (checks, rendered / rejected counts) |
| `script.authoring_requested` / `script.authoring_finished` | SCRIPT_GENERATION | Cases without a deterministic rendering or with rejected bodies went to the `script-authoring` agent (bounded: 2 rounds) |
| `agent.task_*` | AGENT_TASK | The `script-authoring` agent's chunks, as in Phase 4 |
| `script.published` / `script.no_changes` | PUBLICATION | A new repository version (added / updated / removed) or an identical tree |
| `script.run_failed` (ERROR) / `script.run_cancelled` | SCRIPT_GENERATION | Nothing was published; the error is sanitized |
| `script.edit_submitted` / `script.edit_published` / `script.edit_rejected` | VALIDATION | A manual edit went through the validation pipeline |
| `script.quarantine_dismissed` | VALIDATION | A quarantined case or file was dismissed |
| `repository.published` / `repository.rolled_back` / `repository.recovered` / `repository.restored` | PUBLICATION | Publication, rollback, recovery of an interrupted publication, rebuild of a tampered or missing tree |

Audit actions: `script.generation_requested`, `script.edited`, `repository.rollback`, `script.quarantine_dismissed`. Events never
carry file contents, prompts or credentials.

### Phase 8 execution events (job types `execution.run` and `execution.report`, queue `automation`)

| eventType | Stage | Meaning |
|---|---|---|
| `execution.requested` | EXECUTION | A run was queued (trigger MANUAL / SCHEDULE / API / CI; a re-run is mode RERUN_FAILED; selection, files, shards) |
| `execution.tests_blocked` (WARN) | EXECUTION | Selected tests that will not run (mutation not approved, role without auth profile) |
| `execution.shard_started` · `execution.initialized` | EXECUTION | A worker took a shard and prepared its workspace (snapshot verified) |
| `execution.browser_ready` / `execution.browser_unavailable` | EXECUTION | Each browser target was launched (version) or is missing (never substituted) |
| `execution.role_ready` / `execution.role_failed` | EXECUTION | A role's session was produced from its auth profile, or could not be |
| `execution.inventory` | EXECUTION | Tests listed by Playwright for this shard |
| `execution.serial_phase` | EXECUTION | Approved mutation and dependent tests start one at a time |
| `execution.test_started` / `execution.step` / `execution.test_retry` / `execution.test_finished` | EXECUTION | Live progress from the custom reporter (steps capped per shard); retries are separate from the final outcome |
| `execution.egress_blocked` / `execution.origin_blocked` (WARN) | EXECUTION | The egress proxy refused a request; an environment origin failed the network policy |
| `execution.artifact_failed` (WARN) | EXECUTION | An artifact could not be uploaded (the result is kept) |
| `execution.stopped` · `execution.timeout` | EXECUTION | Stop-after-failures limit reached; run deadline reached |
| `execution.cancel_requested` / `execution.cancelling` | EXECUTION | Cancel requested; the shard stops after the grace period |
| `execution.shard_recovered` / `execution.shard_failed` / `execution.shard_finished` | EXECUTION | Worker crash recovery (shard re-queued), shard failure, shard end |
| `execution.finished` | EXECUTION | Run final state and counts (final outcomes, retries) |
| `execution.report_built` / `execution.report_ready` / `execution.report_failed` | REPORTING | Merged HTML/JSON/JUnit report |
| `testcase.status_changed` | TEST_DESIGN | A READY_FOR_AUTOMATION case became AUTOMATED after its script passed (D58) |

Audit actions: `execution.start`, `execution.cancel`, `execution.limits_update`, `ci_token.create`, `ci_token.revoke`,
`schedule.create`, `schedule.update`, `schedule.delete`. Events never carry credentials, storage states or file
contents; error texts are sanitized.

### Phase 9 maintenance events

| Event | Stage | Meaning |
|---|---|---|
| `maintenance.changes_detected` | EXPLORATION | A change report was produced (counts by classification) |
| `maintenance.review_proposed` (WARN) | TEST_DESIGN | Removals, permission or rule changes proposed to a person (change set) |
| `maintenance.repair_proposed` / `maintenance.repair_applied` / `maintenance.repair_failed` | VALIDATION | Locator repair lifecycle |
| `maintenance.run_analysed` | EXECUTION | Failures of a finished run classified (inferences); tests that became flaky |
| `maintenance.flaky_quarantined` / `flaky_investigating` / `flaky_restored` | EXECUTION | A person's flaky-test decision |
| `testcase.updated` | TEST_DESIGN | A repair re-pointed a case's evidence (new version, source MAINTENANCE) |
| `repository.reconciled` | PUBLICATION | Reconciliation result (CONSISTENT / REPAIRED / CONFLICTS / INCONSISTENT) |
| `repository.git_committed` / `repository.git_refused` / `repository.git_failed` | PUBLICATION | Git export result |

No new job types: regeneration uses `script.build`, controlled reruns `execution.run`, AI analysis `ai.orchestrate`.

### Phase 10: notifications

No new events. `execution.finished` metadata now also carries `trigger` (MANUAL / SCHEDULE / API / CI) and, for
scheduled runs, `scheduleId`. Notification topics are derived from existing events:

| Topic | From |
|---|---|
| `EXECUTION_COMPLETED` | `execution.finished` |
| `TESTS_FAILED` | `execution.finished` with failed + timedOut + interrupted > 0, or state FAILED |
| `SCHEDULED_RESULT` | `execution.finished` with `trigger` SCHEDULE; `job.state_changed` of an `exploration.discover` job to a terminal state with `trigger` SCHEDULE (scheduled re-exploration, also when it failed or was cancelled) |
| `GENERATION_COMPLETED` | `generation.finished` |
| `JOB_FAILED` | `job.state_changed` to FAILED (title says so when `errorCode` is AI_BUDGET_EXHAUSTED) |
| `BUDGET_EXHAUSTED` | `budget.exhausted`: the first refused budget reservation of a job, once per job, whether the job then fails or carries on without AI |
| `APP_CHANGED` | `maintenance.changes_detected` with state CHANGES |
| `REPOSITORY_INCONSISTENT` | `repository.reconciled` with a state other than CONSISTENT / REPAIRED |

Added after Phase 10 (audit): **`budget.exhausted`** (stage AI_REQUEST, ERROR, job id set; metadata `limit`:
PROJECT_MONTH_TOKENS / PROJECT_MONTH_COST / JOB_TOKENS / JOB_COST), recorded by the backend's budget service under
the project lock, and **`trigger: SCHEDULE`** in `job.created` / `job.state_changed` metadata for jobs a schedule
submitted (idempotency key prefix `schedule:`).

Webhook body: `WebhookPayload` (`notification.schema.json`). Its `event` holds the sanitized event: id, type,
sequence, time, severity, message, job/run ids and metadata. Headers: `X-Qai-Delivery` (deduplicate on it),
`X-Qai-Event`, `X-Qai-Topic`, `X-Qai-Timestamp`, `X-Qai-Signature`.

## Project events (Phase 3, `platform-event.schema.json`)

The observable activity log of a project, separate from the internal `qai:events` stream. Stored in MySQL
(`event_log`); Redis only notifies.

```json
{ "eventId": "<uuid>", "eventType": "job.state_changed", "timestamp": "…Z", "projectId": "<uuid>",
  "jobId": "<uuid?>", "runId": "<uuid?>", "correlationId": "…", "agentId": "…?", "moduleName": "…?",
  "stage": "EXPLORATION", "severity": "INFO", "message": "Job exploration.run: QUEUED -> CANCELLED",
  "metadata": { "…": "sanitized" }, "progressPercent": 40, "sequenceNumber": 1234 }
```

* **Ordering**: `sequenceNumber` is allocated per project from `project_event_sequences` inside the writing
  transaction (row lock until commit), so it is gap-free and in commit order. Clients order and de-duplicate by it.
* **Redaction**: `EventSanitizer` runs before insert (keys such as password/token/secret/cookie/session/
  authorization/credential/private key/request or response body/reasoning/chain of thought are replaced with
  `[REDACTED]`; token-like values are masked in any string; numeric `*Tokens` counts are kept). Messages are capped
  at 2000 chars, metadata at depth 5 / 50 keys / 50 items / 1000 chars per string.
* **Stages**: SYSTEM, EXPLORATION, AGENT_TASK, AI_REQUEST, TEST_DESIGN, SCRIPT_GENERATION, VALIDATION,
  PUBLICATION, EXECUTION. **Severities**: DEBUG < INFO < WARN < ERROR.
* **Producers**: `ProjectEventLog.append(EventDraft)` in the backend (joins the caller's transaction, notifies
  after commit); workers via `POST /internal/v1/jobs/{jobId}/events` (`WorkerEventsRequest`, ≤ 50 events, lease
  holder of a project job only; best effort, `JobContext.emitEvent`).

| eventType | Producer | Notes |
|---|---|---|
| `job.created`, `job.state_changed` | orchestration | for project jobs; metadata = transition details (+ errorCode) |
| `job.awaiting_worker` | orchestration | no active worker advertises the job type; the job stays QUEUED |
| `studio.request_submitted` | discovery | URL-only or instruction-driven request recorded |
| worker-defined (e.g. `echo.started`) | workers | stage/severity/progress chosen by the worker |

### SSE stream (`GET /api/v1/projects/{p}/events/stream`)

Bearer-authenticated (fetch streaming, no tokens in URLs), `PROJECT_READ`. Resume with `Last-Event-ID: <seq>`
(or `?after=`); optional `jobId` / `runId` filters. Events:

| SSE event | id | data |
|---|---|---|
| `ready` | — | `{ "latestSequence": n }` once the subscription is registered |
| `platform-event` | sequenceNumber | a platform event |
| `gap` | — | `{ "fromSequence", "resumeSequence" }`: more than `max-replay` (5000) missed; read the range through history |
| `revoked` | — | access lost (session ended, membership removed); the server closes the stream |

Comment lines (`:hb`) every 15 s keep proxies open. Streams close after 30 min; clients reconnect with
`Last-Event-ID`. Limits: `QAI_EVENT_STREAM_MAX` per instance (503), 10 per user (429).