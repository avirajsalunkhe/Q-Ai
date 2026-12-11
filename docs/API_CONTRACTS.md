# API contracts

Source of truth: JSON Schema 2020-12 files in `packages/contracts/schemas/v1/` (`$id` prefix
`https://contracts.q-ai.internal/v1/`). TypeScript types are generated from them (`npm run contracts:generate`);
Java records are verified against them by `JavaContractConformanceTest` and `SecurityContractConformanceTest`. OpenAPI documents generated from the
running backend are exported to `docs/openapi/public.json` and `docs/openapi/internal.json`
(live at `/v3/api-docs/{public|internal}` and `/swagger-ui.html` in the `dev` profile).

## Conventions

| Topic | Rule |
|---|---|
| Versioning | URL prefix `/api/v1`, `/internal/v1`; schema folder `v1`. Breaking change → `v2` side by side |
| IDs | UUIDv7, lowercase canonical form |
| Time | ISO-8601 UTC with `Z` (`2026-12-10T10:15:30.123456Z`) |
| Nulls | Absent fields are omitted (never `null`) |
| Correlation | `X-Correlation-Id` accepted (8–128 chars of `[A-Za-z0-9._:-]`) or generated; echoed on every response |
| Idempotency | `Idempotency-Key` header (or `idempotencyKey` body field; both must agree) on job submission |
| Errors | `application/problem+json` body matching `api-error.schema.json` (below) |

### Error body (`api-error.schema.json`)

```json
{ "status": 409, "code": "JOB_NOT_LEASABLE", "message": "…", "path": "/internal/v1/jobs/…/lease",
  "timestamp": "…Z", "correlationId": "…", "fieldErrors": [ { "field": "type", "message": "…" } ] }
```

Codes: VALIDATION_FAILED, MALFORMED_REQUEST, UNAUTHENTICATED, FORBIDDEN, NOT_FOUND, METHOD_NOT_ALLOWED,
UNSUPPORTED_MEDIA_TYPE, CONFLICT, INVALID_STATE_TRANSITION, JOB_NOT_LEASABLE, LEASE_NOT_HELD, PAYLOAD_TOO_LARGE,
STORAGE_PATH_REJECTED, STORAGE_CONFLICT, STORAGE_FAILURE, SERVICE_UNAVAILABLE, INTERNAL_ERROR; Phase 2 added
INVALID_CREDENTIALS (401), TOO_MANY_REQUESTS (429, with `Retry-After`), CSRF_REJECTED (403), URL_REJECTED (400),
PROJECT_ARCHIVED (409).

## Public API (`/api/v1`)

Everything except the rows marked *public* requires `Authorization: Bearer <accessToken>` (401 otherwise).
Lists marked *paged* take `page` (0-based) and `size` (max 100) and return `{items, page, size, total}`.
Project-scoped routes answer **404** to non-members and **403** to members without the permission shown.

### System (public)

| Method | Path | Result |
|---|---|---|
| GET | `/api/v1/system/info` | `{name, version, contractVersion, phase, serverTime}` |
| GET | `/api/v1/system/stream` | SSE, `event: heartbeat` every 15 s |
| GET | `/actuator/health`, `/health/liveness`, `/health/readiness` | Spring Boot health |

### Authentication and account

| Method | Path | Auth | Body → result |
|---|---|---|---|
| POST | `/api/v1/auth/login` | public | `{email, password}` → `auth-token`; sets `qai_refresh` (HttpOnly) + `qai_csrf` cookies |
| POST | `/api/v1/auth/refresh` | refresh cookie + `X-CSRF-Token` | → `auth-token`, rotated cookies |
| POST | `/api/v1/auth/logout` | refresh cookie + `X-CSRF-Token` | → 204, session revoked, cookies cleared |
| GET | `/api/v1/auth/sessions` | bearer | → `session[]` (own sessions) |
| DELETE | `/api/v1/auth/sessions/{id}` | bearer | → 204 |
| POST | `/api/v1/auth/activate` | public, one-time token | `{token, password}` → 204 |
| POST | `/api/v1/auth/password-reset/request` | public | `{email}` → 202 (always; no enumeration) |
| POST | `/api/v1/auth/password-reset/confirm` | public, one-time token | `{token, newPassword}` → 204 |
| GET / PATCH | `/api/v1/me` | bearer | → `user` / `{displayName}` → `user` |
| PUT | `/api/v1/me/password` | bearer | `{currentPassword, newPassword}` → 204, all sessions revoked |
| GET | `/api/v1/me/permissions` | bearer | → `{roles, permissions}` (global) |

### Users, roles, permissions

| Method | Path | Permission | Body → result |
|---|---|---|---|
| GET | `/api/v1/users` | user.manage | paged `user` |
| POST | `/api/v1/users` | user.manage | `{email, displayName}` → 201 `{user, activationLink{url, expiresAt}}` |
| GET / PATCH | `/api/v1/users/{id}` | user.manage | `user` / `{displayName}` |
| POST | `/api/v1/users/{id}/deactivate`, `/reactivate` | user.manage | → `user` |
| POST | `/api/v1/users/{id}/password-reset-link` | user.manage | → `{url, expiresAt}` (single use) |
| GET / PUT | `/api/v1/users/{id}/global-roles` | user.manage / role.manage | `{roles}` |
| GET | `/api/v1/permissions` | role.manage | `permission[]` |
| GET | `/api/v1/roles` | signed in | `role[]` |
| POST | `/api/v1/roles` | role.manage | `{code, name, description?, permissions}` → 201 `role` (PROJECT scope) |
| PUT | `/api/v1/roles/{code}/permissions` | role.manage | `{permissions}` → `role` (project roles only) |
| DELETE | `/api/v1/roles/{code}` | role.manage | → 204 (not built-in, not in use) |

### Projects and members

| Method | Path | Permission | Body → result |
|---|---|---|---|
| GET | `/api/v1/projects?includeArchived=` | member | paged `project` (own projects only) |
| POST | `/api/v1/projects` | project.create | `{key, name, description?}` → 201 `project`; creator becomes PROJECT_ADMIN |
| GET | `/api/v1/projects/{p}` | project.read | `project` |
| PATCH | `/api/v1/projects/{p}` | project.update | partial: name, description, applicationName, applicationDescription, allowedDomains, executionPolicy, generationPolicy, artifactRetentionDays, aiMonthlyTokenLimit / aiMonthlyCostLimitUsd (`-1` = unlimited) |
| POST | `/api/v1/projects/{p}/archive`, `/restore` | project.archive | → `project` (archived projects reject changes with 409 PROJECT_ARCHIVED) |
| GET | `/api/v1/projects/{p}/my-permissions` | member | `{projectId, permissions}` |
| GET | `/api/v1/projects/{p}/members` | member.read | `project-member[]` |
| PUT / DELETE | `/api/v1/projects/{p}/members/{userId}` | member.manage | `{role}` → `project-member` / 204 |
| GET | `/api/v1/projects/{p}/audit?action=` | audit.read | paged `audit-event` |

### Environments and network policy

| Method | Path | Permission | Body → result |
|---|---|---|---|
| GET | `/api/v1/projects/{p}/environments[/{id}]` | environment.read | `environment[]` / `environment` |
| POST / PATCH | `/api/v1/projects/{p}/environments[/{id}]` | environment.manage | key, name, kind (`DEV`, `QA`, `STAGING`, `PROD`, `CUSTOM`→`OTHER`), baseUrl, apiBaseUrl, allowedOrigins, variables (non-secret), executionRestrictions, allowMutation, isDefault. URLs pass the SSRF/domain policy (400 URL_REJECTED). `allowMutation=true` on PROD needs global environment.production_mutation |
| GET / POST | `/api/v1/admin/network-allowlist` | network.manage | `network-allowlist-entry[]` / `{kind: CIDR\|HOST, value, description?}` → 201 |
| DELETE | `/api/v1/admin/network-allowlist/{id}` | network.manage | → 204 |

### Credentials and auth profiles

| Method | Path | Permission | Body → result |
|---|---|---|---|
| GET | `/api/v1/projects/{p}/credentials[/{id}]` | credential.read | `credential` (masked, never the secret) |
| POST | `/api/v1/projects/{p}/credentials` | credential.manage | `{name, kind, provider?, username?, environmentId?, secret}` → 201 `credential` |
| PATCH | `/api/v1/projects/{p}/credentials/{id}` | credential.manage | metadata only |
| POST | `/api/v1/projects/{p}/credentials/{id}/rotate` | credential.manage | `{secret}` → `credential` (secretVersion + 1) |
| POST | `/api/v1/projects/{p}/credentials/{id}/revoke` | credential.manage | → `credential` (irreversible) |
| GET | `/api/v1/projects/{p}/auth-profiles[/{id}]` | credential.read | `auth-profile` |
| POST / PATCH / DELETE | `/api/v1/projects/{p}/auth-profiles[/{id}]` | auth_profile.manage | environmentId, name, kind, appRole, credentialId, loginUrl, settings (non-secret), requiresInteraction |
### Phase 3: observability and dashboard (all project routes need membership; permission in brackets)

| Method & path | Purpose |
|---|---|
| `GET /api/v1/dashboard/overview?projectId=&days=` | Overview for one or all readable projects; sections the caller may not see are omitted and listed in `restricted` |
| `GET /projects/{p}/analytics/trends?days=` | Daily results, jobs, tokens, cost [report.read] |
| `GET /projects/{p}/events` | History: `after` (ascending) or `before`/latest page; `jobId, runId, stage, minSeverity, agentId, q, limit≤500` [project.read] |
| `GET /projects/{p}/events/stream` | SSE, see `EVENT_CONTRACTS.md` [project.read] |
| `GET /projects/{p}/events/export` | NDJSON, same filters, ≤ 50 000 events [project.read] |
| `GET /projects/{p}/jobs?family=&state=&page=&size=` · `GET …/jobs/{id}` | Project jobs + `workerAvailable` [family read permission] |
| `POST …/jobs/{id}/pause` · `/resume` · `/cancel` | Lifecycle control [family run permission] |
| `GET /projects/{p}/studio/options` | Environments, auth profiles, providers with keys, policy, token usage, worker availability [exploration.run] |
| `POST /projects/{p}/studio/preflight` | Runs every check, never throws for a failed check [exploration.run] |
| `POST /projects/{p}/studio/requests` (`Idempotency-Key` header) | Re-runs preflight; records a QUEUED `exploration.run` job (201) or 422 [exploration.run] |
| `GET /projects/{p}/modules/tree` · `GET /projects/{p}/pages?moduleId=&unassigned=` | Module explorer [exploration.read] |
| `GET /projects/{p}/test-cases` | Filters: moduleId, status, priority, category, q [generation.read] |
| `GET /projects/{p}/test-scripts` · `GET /projects/{p}/repository/manifests` | [script.read] |
| `GET /projects/{p}/execution-runs` · `GET …/execution-runs/{runId}/results` | [execution.read] |
| `GET /projects/{p}/schedules` | [schedule.read] |
| `GET /projects/{p}/agents/monitor` | Agent tasks, queues, workers; `unavailable` lists metrics not collected [project.read; tokens need ai_usage.read] |

Contracts: `platform-event`, `dashboard` (Overview, Trends, ModuleTree, AgentMonitor), `studio`, `listing`
schemas; `common` gained EventSeverity, EventStage, TestCategory, Browser.

### Phase 4: AI configuration

| Route | Purpose [permission] |
|---|---|
| `GET /admin/ai/providers` | Provider catalogue with models and prices [ai.provider.manage] |
| `PUT /admin/ai/providers/{providerKey}` | Create/update `{displayName, adapter: ANTHROPIC\|OPENAI\|GEMINI, enabled?, dataSharingApproved?, maxConcurrency?, requestsPerMinute?, requestTimeoutMs?}`; approval/revocation audited with the approver [ai.provider.manage] |
| `POST /admin/ai/providers/{providerKey}/models` | Add `{modelId, tier: FAST\|BALANCED\|DEEP, inputUsdPerMtok, outputUsdPerMtok, cacheReadUsdPerMtok?, cacheWriteUsdPerMtok?, maxOutputTokens, contextWindowTokens, enabled?}` → 201 [ai.provider.manage] |
| `PUT` / `DELETE /admin/ai/models/{modelId}` | Update / remove a catalogued model (by row id) [ai.provider.manage] |
| `GET /projects/{p}/ai/policy` | Effective policy (`configured:false` = defaults) plus the project's monthly limits [ai.usage.read] |
| `PUT /projects/{p}/ai/policy` | `{allowedProviders[] (order = preference), fallbackEnabled, jobTokenBudget?, jobCostBudgetMicros?, maxParallelAgents 1–16, agentOverrides{agent:{enabled?, tier?, maxOutputTokens?}}}`; unknown providers/agents and disabling the orchestrator → 400; audited [ai.configure] |

Provider API keys are project credentials (`kind: API_KEY`, `provider: <providerKey>`), never catalogue fields.
`AgentMonitor.agents[]` gained optional `provider` and `model`.

### Phase 5: application discovery (`discovery.schema.json`)

| Route | Purpose [permission] |
|---|---|
| `POST /projects/{p}/discovery/requests` | Start discovery without AI: `DiscoveryRequest` {environmentId, url, moduleName?, authProfileId?, browser? CHROMIUM\|FIREFOX\|WEBKIT\|CHROME\|EDGE, device? DESKTOP\|MOBILE\|TABLET, viewport?, headless?, maxPages 1–200, maxDepth 0–10, maxRunSeconds 10–3600, concurrency 1–4, captureScreenshots?, mode READ_ONLY\|MUTATION}; optional `Idempotency-Key`; URL checked by the network policy; MUTATION on an environment that does not allow it → 400 → 201 `ProjectJob` (`exploration.discover`, queue `automation`) [exploration.run] |
| `GET /projects/{p}/discovery/jobs/{jobId}/auth-interaction` | Latest manual sign-in request of the job (`AuthInteraction`, stale ones reported EXPIRED) / 204 [exploration.read] |
| `POST /projects/{p}/discovery/jobs/{jobId}/auth-interaction/{id}` | `{action: COMPLETE\|CANCEL}` by the person who signed in (audited `auth.interaction_complete` / `cancel`); 409 unless PENDING → `AuthInteraction` [exploration.run] |

Studio `exploration.run` jobs now start `exploration.discover` as a child job (environment, auth profile, first
browser, viewport, headless, mode). The job result is an `ExplorationReport`.
### Phase 6: test cases, generation, requirements, traceability (`test-case`, `test-generation` schemas)

Test cases (`/projects/{p}/test-cases`):

| Route | Purpose [permission] |
|---|---|
| `GET /test-cases` | `Page<TestCaseSummary>`; filters moduleId, status (`ACTIVE` = VALIDATED), priority, category, subcategory, severity, basis, source, automation, tag, q [generation.read] |
| `GET /test-cases/modules` | Non-archived case count per module id (`""` = no module) [generation.read] |
| `GET /test-cases/export?format=csv\|xlsx\|json` | Same filters plus `ids` (≤ 500); at most 5000 cases; formulas neutralized; attachment [generation.read] |
| `POST /test-cases/import?dryRun=true&fileName=` | Raw body (≤ 5 MB, ≤ 2000 rows; .xlsx/.csv/.json by content) → `ImportPreview`; `dryRun=false` applies all rows in one transaction or none; a row exported from an older version than the live one is an error [generation.run] |
| `POST /test-cases` | `TestCaseInput` {moduleId?, content: `TestCaseContent`, changeNote?} → 201 `TestCase` (DRAFT, MANUAL) [generation.run] |
| `POST /test-cases/bulk` | {ids ≤ 500, action SET_STATUS\|SET_PRIORITY\|ADD_TAGS\|REMOVE_TAGS\|MOVE_MODULE, status?, reason?, priority?, tags?, moduleId?} → `BulkResult` (per-id outcome) [generation.run] |
| `GET` / `PUT /test-cases/{id}` | `TestCase` with similar cases; PUT {content, moduleId?, baseVersion, changeNote?} → new version, same id (409 if `baseVersion` is stale; a reviewed case returns to DRAFT) [generation.read / generation.run] |
| `POST /test-cases/{id}/status` | {status, reason?}: lifecycle transitions only; BLOCKED needs a reason; AUTOMATED needs a linked script, an evidence-backed expectation, not LOW confidence, not MANUAL_ONLY (409 otherwise) [generation.run] |
| `GET /test-cases/{id}/versions[/{version}]` · `GET …/compare?from=&to=` | History and field-level `VersionComparison` [generation.read] |
| `GET /test-cases/{id}/evidence` | Resolved evidence refs (pages, elements, endpoints, requirements, artifacts; `missing` when gone) [generation.read] |
| `POST /test-cases/{id}/similar/{otherId}/dismiss` | Mark a near-duplicate pair as distinct [generation.run] |

Generation, requirements and coverage (`/projects/{p}`):

| Route | Purpose [permission] |
|---|---|
| `POST /generation/runs` | `GenerationRequest` {sources{exploration?, explorationJobId?, url?, prompt?, requirementSourceIds?, requirementIds?, allRequirements?, existingTestCases?}, moduleIds?, categories?, scenarioTypes?, agents?, useAi?, maxCases?, provider?, model?}; optional `Idempotency-Key` → 202 `ProjectJob` (`generation.test-cases`, queue `ai`) [generation.run] |
| `GET /generation/runs` · `GET /generation/results?jobId=&status=` | `GenerationRun` pages with totals; per-draft `GenerationResult` with reason code [generation.read] |
| `POST /generation/results/{id}/approve` · `…/reject` {reason?} | Decide a PROPOSED draft (approve creates or updates the case) [script.edit] |
| `GET` / `PUT /generation/policy` | Approval policy {autoAccept, approveHighRisk, approveLowConfidence, approveUnverified, maxCasesPerRun 1–1000} [generation.read / project.update] |
| `POST /requirements/sources` | {kind USER_STORIES\|ACCEPTANCE_CRITERIA\|REQUIREMENTS\|BUSINESS_RULES\|OPENAPI\|CSV, name, content ≤ 1 M chars} → 201 (200 when already uploaded) `RequirementUploadResult` [generation.run] |
| `GET /requirements/sources` · `GET /requirements?kind=&status=&sourceId=&q=` | Sources and parsed requirements [generation.read] |
| `PATCH /requirements/{id}` | {status APPROVED\|REJECTED\|RETIRED, moduleId?}; approving a BUSINESS_RULE needs project.update [generation.run] |
| `GET /traceability?view=requirements\|pages\|elements\|endpoints\|modules&uncovered=` | `TraceabilityRow` pages (target → cases, scripts) [generation.read] |
| `GET /coverage` | `CoverageReport`: discovered, requirements and automation coverage, gaps, and a statement that it is never complete [generation.read] |
### Phase 7: script generation and the script repository (`test-script.schema.json`)

| Route | Purpose [permission] |
|---|---|
| `POST /script-runs` | {moduleIds?, useAi?, overwriteManual?, provider?, model?}; optional `Idempotency-Key` → 202 `ScriptRun` (GENERATE). Uses VALIDATED / READY_FOR_AUTOMATION cases; never executes tests [script.edit] |
| `GET /script-runs` · `GET /script-runs/{id}` | Runs with state QUEUED → BUILDING ⇄ AUTHORING → PUBLISHING / REJECTING → PUBLISHED / NO_CHANGES / REJECTED / FAILED / CANCELLED, totals, validation checks and sanitized diagnostics [script.read] |
| `POST /script-runs/{id}/cancel` | Cancel an active run (its job is cancelled; nothing is published) [script.edit] |
| `GET /repository/tree` | Head publication number, `manifestSha256` and every active file (path, kind, category, version, hash, size, source, mapped case count); the manifest itself is not listed [script.read] |
| `GET /repository/files/{scriptId}[?version=]` · `GET …/compare?from=&to=` | Content (≤ 1 MiB), metadata, mapped cases, version history; two versions' contents for a diff [script.read] |
| `PUT /repository/files/{scriptId}` | {content, baseVersion} → 202 `ScriptRun` (VALIDATE): the edit runs the full validation pipeline and is published as a MANUAL version only when it passes (409 when `baseVersion` is stale) [script.edit] |
| `GET /repository/publications` · `GET /repository/manifests` | Publication history (kind GENERATE / EDIT / ROLLBACK / RESTORE, added / updated / removed) and manifests [script.read] |
| `POST /repository/rollback` | {publicationNumber} → 201 publication: the old tree is published as a new version (history is never rewritten; 409 when the repository already matches) [script.edit] |
| `GET /repository/quarantine` · `POST /repository/quarantine/{id}/dismiss` | Cases or files that stayed invalid after repair, with their diagnostics [script.read / script.edit] |
| `GET /test-scripts` | Active script files (Phase 1 route, now with kind, category, source) [script.read] |

### Phase 8: test execution, schedules, CI tokens and limits (`execution.schema.json`)

Under `/api/v1/projects/{projectId}` unless noted.

| Route | Purpose [permission] |
|---|---|
| `POST /executions` | `ExecutionRequest` {environmentId, selection {mode CASES / SCRIPTS / MODULES / CATEGORY / PROJECT / SMOKE / REGRESSION / TAGS, ids / categories / tags}, config?, publicationNumber?}; optional `Idempotency-Key` → 202 `ExecutionRunView`. 400 beyond the limits; 409 when project, environment, mutation or platform capacity is reached [execution.run] |
| `POST /executions/preview` | Same body → `ExecutionPreview` (publication, files, mapped cases, serial tags, blocked tests and reasons, roles without auth profile); nothing is queued [execution.read] |
| `GET /executions?state=&page=&size=` · `GET /executions/{runId}` | Runs (`ExecutionRunView`: state, counts of final outcomes + `retries`, browsers checked by the worker, shards with heartbeat, report state, blocked reasons) [execution.read] |
| `POST /executions/{runId}/cancel` | Graceful cancel → 202 (409 when the run has ended) [execution.run] |
| `POST /executions/{runId}/rerun-failed` | New RERUN_FAILED run of the failed, timed-out and interrupted tests (same publication, config and environment) → 202 [execution.run] |
| `GET /executions/{runId}/summary` | `ExecutionSummary`: counts by browser target, module and category [execution.read] |
| `GET /executions/{runId}/tests?outcome=&project=&q=&page=&size=` · `GET …/tests/{testId}` | Final outcomes; one test with every attempt and its artifacts (`ExecutionTestDetail`) [execution.read] |
| `GET /executions/{runId}/artifacts?kind=` · `GET …/artifacts/{artifactId}` | Artifact list; download (attachment, `nosniff`, `private, no-store`; 404 for another project's artifact) [execution.read] |
| `GET /executions/{runId}/report.zip` | The merged Playwright HTML report (409 until it is READY) [execution.read] |
| `GET /executions/trends?limit=` | `ExecutionTrendPoint[]`: final outcomes of the latest finished runs, oldest first [execution.read] |
| `GET` / `POST /ci-tokens` · `DELETE /ci-tokens/{id}` | `CiTokenView[]`; create {name, expiresInDays 1–730?} → 201 `CiTokenCreated` {view, token} (shown once, `no-store`); revoke → 204 [project.update] |
| `GET /schedules` · `GET /schedules/{id}` | `ScheduleSummary` page; `ScheduleView` [schedule.read] |
| `POST /schedules` · `PUT /schedules/{id}` · `DELETE /schedules/{id}` | `ScheduleInput` {name, environmentId, cronExpression (5 or 6 fields, ≥ 5 min apart), timezone (IANA), enabled, selection, config} → 201 / 200 / 204 [schedule.manage + execution.run] |
| `GET` / `PUT /api/v1/admin/execution-limits` | `ExecutionLimits` (global) [execution.limits.manage] |
| `POST /api/v1/ci/executions` · `GET /api/v1/ci/executions/{runId}` · `GET …/junit.xml` | CI: header `X-Qai-Ci-Token`, scoped to the token's project (docs/CI.md) |

The legacy `GET /execution-runs` and `/execution-runs/{id}/results` (Phase 1 listing) read the new run state and
attempts.

### Phase 9: intelligent maintenance (`maintenance.schema.json`)

Under `/api/v1/projects/{projectId}/maintenance`.

| Route | Permission | Purpose |
|---|---|---|
| `GET /change-reports` · `GET /change-reports/{id}` | `exploration.read` | Paged reports (state BASELINE / NO_CHANGES / CHANGES, counts, regeneration); detail with items and impacted cases |
| `GET /policy` · `PUT /policy` | `exploration.read` · `project.update` | Auto-regenerate, auto-apply HIGH repairs, flaky window/threshold, restore-after passes |
| `GET /repairs?state=` · `POST /repairs/{id}/approve` · `POST /repairs/{id}/reject` | `script.read` · `script.edit` | Locator repairs (PROPOSED → APPLIED → PUBLISHED; REJECTED / FAILED / SUPERSEDED) |
| `GET /failures?runId=&category=` · `POST /failures/{id}/review` `{review}` | `execution.read` · `execution.run` | Failure analyses (RULES / AI; SIGNAL / INFERENCE); CONFIRMED / REJECTED |
| `POST /failures/ai` `{runId}` (202) · `GET /failures/ai?runId=` | `execution.run` · `execution.read` | Optional AI analysis of a run's failures (`ai.orchestrate`, agent `failure-analysis`) |
| `GET /flaky?state=` · `POST /flaky/{testKey}/decision` `{state, reason, notes}` · `POST /flaky/{testKey}/rerun` `{retries}` (202) | `execution.read` · `execution.run` | Flaky history; QUARANTINED (reason required) / INVESTIGATING / RESTORED; controlled rerun |
| `POST /reconciliations` `{mode: CHECK\|REPAIR}` · `GET /reconciliations` | `script.edit` (REPAIR) / `script.read` | Repository reconciliation and its history |
| `GET /git` · `PUT /git` · `POST /git/export` · `POST /git/acknowledge` · `GET /git/exports` | `script.read` · `project.update` · `script.edit` | Optional local Git export (never pushed) |

### Phase 10: notifications, schedules, CI gates, insights (`notification`, `execution`, `analytics` schemas)

| Route | Permission | Purpose |
|---|---|---|
| `GET /projects/{p}/notifications/channels` | `project.read` | Webhook and e-mail channels (never the secret; `kind`, and `recipients` for EMAIL) |
| `POST /projects/{p}/notifications/channels` (201) · `PUT …/{id}` · `DELETE …/{id}` (204) | `project.update` | Create (`NotificationChannelCreated`: webhook secret shown once), update (omitted fields kept), delete (with its deliveries). `kind` WEBHOOK (default; URL checked by the network policy) or EMAIL (`recipients`, 1–10, allowed domains; 503 when SMTP is not configured); at most 20 channels |
| `POST …/channels/{id}/rotate-secret` · `POST …/channels/{id}/test` (202) | `project.update` | New secret (shown once; webhooks only, 400 for EMAIL); queue a TEST delivery |
| `GET /actuator/prometheus` | `Authorization: Bearer <QAI_METRICS_TOKEN>` | Prometheus metrics; 401 without the token or when it is blank. Not routed by Nginx |
| `GET /projects/{p}/notifications/deliveries?channelId=&state=&limit=` · `POST …/deliveries/{id}/retry` | `project.read` · `project.update` | Delivery outbox; replay a DEAD delivery |
| `GET /projects/{p}/notifications/inbox?limit=` · `POST …/inbox/read` `{upTo}` | `project.read` | In-app notifications with the caller's unread count; mark read up to a sequence number |
| `POST /projects/{p}/schedules/{id}/pause` · `…/resume` | `schedule.manage` + `execution.run` or `exploration.run` (by kind) | Pause; resume from the next future occurrence (409 for a past one-time schedule) |
| `ScheduleInput` additions | | `kind` EXECUTION / EXPLORATION (with `exploration`: `DiscoveryInput`), `runAt` (one-time, instead of `cronExpression`), `missedPolicy` RUN_ONCE / SKIP; views add `missedCount`, `lastMissedAt` |
| `GET /api/v1/ci/executions/{runId}/gate?minPassRate=&maxFailed=&flakyAsFailure=&allowNotRun=&minExecuted=` | CI token | `CiGateResult` (docs/CI.md) |
| `POST /api/v1/ci/executions` + header `X-Qai-Callback-Url` | CI token | Signed callback when the run finishes; 400 before the run starts if the URL is rejected |
| `GET /projects/{p}/analytics/insights?days=` (1-180, default 30) | `report.read` (+ `ai.usage.read` for `ai`) | `Insights`: run pass rate and durations, flaky trend, browsers, slowest tests, agents, AI tokens and cost, queues, workers; each section MEASURED or ESTIMATED |

## Internal API (`/internal/v1`, header `X-Qai-Internal-Token`, never exposed by nginx)

Phase 3 added `POST /internal/v1/jobs/{jobId}/events` (`WorkerEventsRequest` → `{accepted}`; 409 unless the
caller holds the lease of a RUNNING project job) and `jobTypes` on the worker heartbeat.

| Method | Path | Body (schema `$defs` in `worker-protocol.schema.json`) | Result |
|---|---|---|---|
| POST | `/internal/v1/jobs` | `SubmitJobRequest` | 201 `Job` (created) / 200 `Job` (idempotent repeat) |
| GET | `/internal/v1/jobs/{id}` | — | `Job` |
| POST | `/internal/v1/jobs/{id}/lease` | `LeaseRequest` | `Job` (RUNNING) / 409 `JOB_NOT_LEASABLE` |
| POST | `/internal/v1/jobs/{id}/heartbeat` | `HeartbeatRequest` (+ optional `progress`) | `HeartbeatResponse` {state, leaseExpiresAt, cancelRequested, pauseRequested} / 409 `LEASE_NOT_HELD` |
| POST | `/internal/v1/jobs/{id}/complete` | `CompleteRequest` {outcome, result?, checkpoint?, error?} | `Job` |
| POST | `/internal/v1/jobs/{id}/cancel` | — | `Job` (idempotent) |
| POST | `/internal/v1/jobs/{id}/pause` | — | `Job` (idempotent) |
| POST | `/internal/v1/jobs/{id}/resume` | — | `Job` |
| POST | `/internal/v1/workers/heartbeat` | `WorkerHeartbeat` | 204 |
| GET | `/internal/v1/workers` | — | active workers |
| POST | `/internal/v1/credentials/{id}/reveal` | `{projectId, jobId, workerId, purpose}` | `{credentialId, kind, username?, secret, secretVersion}` only while the worker holds the lease on a RUNNING job of the credential's project; audited; `no-store` |
| POST | `/internal/v1/network/check` | `{projectId, url, redirectFrom?}` | `{allowed, normalizedUrl?, reason?}`: call before opening any URL or following a redirect |

`Job` = `job.schema.json`. Outcomes in `CompleteRequest`: SUCCEEDED, PARTIALLY_SUCCEEDED, FAILED (with
`error.retryable`), CANCELLED (only after a cancel request), PAUSED (with checkpoint).

### AI engine runtime (Phase 4): `/internal/v1/ai/jobs/{jobId}`, header `X-Qai-Worker-Id` required

Every call returns 409 `LEASE_NOT_HELD` unless the worker holds the lease of the RUNNING job; data is scoped to
the job's project.

| Method | Path | Body | Result |
|---|---|---|---|
| GET | `/config` | — | `{projectId, jobId, providers[{providerKey, adapter, credentialId, maxConcurrency, requestsPerMinute, requestTimeoutMs, models[{modelId, tier, maxOutputTokens, contextWindowTokens}]}], fallbackEnabled, jobTokenBudget?, jobCostBudgetMicros?, maxParallelAgents, agentOverrides}`: only usable, allowed providers with an ACTIVE project key, in policy order; `no-store` |
| POST | `/budget/reserve` | `{provider, model, promptTokens, maxOutputTokens}` | `{id, tokens, costMicros}` / 409 `AI_BUDGET_EXHAUSTED` |
| POST | `/budget/{id}/settle` | `{provider, model, inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens, latencyMs?, agentAttemptId?}` | `{costMicros}` (server-priced; 409 if already closed) |
| POST | `/budget/{id}/release` | — | 204 (idempotent) |
| GET / PUT | `/cache/{sha256}` | PUT `{provider, model, response, inputTokens, outputTokens, ttlSeconds?}` | GET `{provider, model, response (JSON text), inputTokens, outputTokens}` / 404 |
| GET | `/tasks` | — | persisted task graph of the job |
| PUT | `/tasks/{taskKey}` | `{agentType, kind, state, dependsOn[], inputHash?, input?, output?, error?, attempt, maxAttempts, provider?, model?, inputTokens, outputTokens, costMicros, startedAt?, finishedAt?}` | 204 (upsert; ≤ 64 tasks per job, 256 KB JSON) |
| POST | `/tasks/{taskKey}/attempts` | `{attemptNumber, provider?, model?}` | `{attemptId}` |
| POST | `/attempts/{attemptId}/finish` | `{outcome, error?}` | 204 |
| GET | `/reuse?agentType=&inputHash=` | — | latest SUCCEEDED output of the same project with that hash / 404 |
| GET | `/context` | — | bounded project context (exploration, modules, pages, test cases, evidence, change sets) |
| POST | `/evidence` | `{pages[≤100]{url, title}, notes[≤200]{kind, summary}}` | 204 |

### Discovery runtime (Phase 5): `/internal/v1/discovery/jobs/{jobId}`, header `X-Qai-Worker-Id` required

409 `LEASE_NOT_HELD` unless the worker holds the lease of the RUNNING `exploration.discover` job.

| Method | Path | Body | Result |
|---|---|---|---|
| GET | `/context` | — | `DiscoveryContext` {explorationId, projectId, environment{id, name, kind, baseUrl}, mutationAllowed, denyPatterns (environment blocked paths), authProfile? (no secrets; `credentialId` for the audited reveal)}; `no-store` |
| POST | `/evidence` | `EvidenceUpload` {kind, contentType, contentBase64 ≤ 4 MiB, sha256, pageUrl?, summary} | `EvidenceReceipt` {evidenceId, sha256, deduplicated}; hash verified, PNG only for screenshots, text re-redacted, deduplicated per job/kind/hash |
| POST | `/pages` | `PageBatch` (≤ 25 `PageObservation`) | `ResolvedPages` (pageId, canonical moduleId/modulePath, created/moved counts) |
| POST | `/auth/interaction` | `{reason?}` | `AuthInteraction` (PENDING, 15 min TTL; idempotent while pending) |
| GET | `/auth/interaction/{id}` | — | `AuthInteraction` |
| POST | `/auth/session` | `CapturedSession` {storageState ≤ 256 KiB} | `{credentialId}`; only after a COMPLETED interaction; stored encrypted as the profile's STORAGE_STATE credential (rotated) |
| POST | `/complete` | `{stats}` (≤ 40 keys) | 204 |
Job types: `exploration.run` and `ai.orchestrate` (queue `ai`), `exploration.discover` (queue `automation`,
`discovery.schema.json` `DiscoveryRequest` → `ExplorationReport`), `exploration.crawl` (queue `automation`,
`crawl.schema.json` `CrawlRequest` → `CrawlResult`). Agent output formats: `agents.schema.json`.

### Generation runtime (Phase 6): `/internal/v1/generation/jobs/{jobId}`, header `X-Qai-Worker-Id` required

| Method | Path | Body → result |
|---|---|---|
| GET | `/context` | `GenerationContext`: request, policy, modules (≤ 500), pages (≤ 300) with access, elements (≤ 1500), endpoints (≤ 300), APPROVED requirements, existing cases (≤ 500), `truncated`; `no-store` |
| POST | `/drafts` | {agent, drafts ≤ 100 `TestCaseDraft`} → per-draft outcome (ACCEPTED/UNCHANGED/DUPLICATE/PROPOSED/INVALID with reason) and totals |

Both check the job lease like the AI runtime; generation jobs also use the AI runtime (`/internal/v1/ai/jobs/{id}/*`)
for config, budgets, agent tasks and reuse.

### Script runtime (Phase 7): `/internal/v1/scripts/jobs/{jobId}`, header `X-Qai-Worker-Id` required

| Method | Path | Body → result |
|---|---|---|
| GET | `/context` | `ScriptBuildContext` for `script.build` (automation-engine): mode GENERATE / VALIDATE, cases with executable expectations and evidence, authored bodies, preserved (MANUAL) files, the current non-manual specs (carry-forward) or the edited file, known case ids; `no-store` |
| POST | `/result` | `ScriptBuildResult`: valid, files (path, content, kind, case mappings), checks, diagnostics, rejected / unrendered cases. Unattributable errors → valid=false with no files: nothing is published |
| GET | `/author-context` | Cases to author or repair for `script.author` (ai-engine), with sanitized diagnostics of the failed attempt |
| POST | `/bodies` | {bodies[{testCaseId, body}], ai: USED / NO_PROVIDER / FAILED} once per round; the backend queues the next `script.build` |
### Execution runtime (Phase 8): `/internal/v1/executions/jobs/{jobId}`, header `X-Qai-Worker-Id` required

Every call checks that the worker holds the lease of the `execution.run` (or `execution.report`) job, RUNNING or
CANCELLING.

| Method | Path | Body → result |
|---|---|---|
| GET | `/context` | `ExecutionContext`: run, shard i/n, attempt, publication, environment, allowed origins, spec files, greps (run / serial / exclude / re-run keys), browser targets, config, isolation and container resources, roles with auth profiles, historical durations, deadline; `no-store` |
| GET | `/snapshot` | `ExecutionSnapshot`: every file of the publication with its SHA-256 |
| POST | `/heartbeat` | Shard progress (state, current wave, counts) → `{accepted}`; cancellation reaches the worker through the job heartbeat (`cancelRequested`) |
| POST | `/inventory` | `ExecutionInventoryReport`: listed tests of this shard, browser checks, not-run tests with reasons (placeholders NOT_RUN) |
| POST | `/results` | `{tests: ExecutionTestReport[]}` (≤ 200 per call; final outcome + attempts); re-sending replaces a test's attempts |
| POST | `/artifacts?kind=&name=&testKey=&retry=` | Raw bytes (screenshot, video, trace, log, blob; ≤ 256 MiB) → 201 `ExecutionArtifactReceipt` |
| POST | `/finish` | `ExecutionShardFinish` {status COMPLETED / FAILED / CANCELLED, stoppedEarly?, error?, durationMs} |
| GET | `/report-context` · `/blobs/{artifactId}` | (`execution.report`) the run's blob reports |
| POST | `/artifacts` (REPORT_HTML / REPORT_JSON / REPORT_JUNIT) · `/report-finish` | Merged report files; `{ok, error?}` |

## Phase 2 contracts

`user`, `auth-token`, `session` (UserSession), `role`, `permission` (+ `$defs/PermissionCode`, checked against
the Java enum), `project-member`, `credential` (masked view; additionalProperties false, so a secret field can
never pass validation), `auth-profile`, `network-allowlist-entry`. `project` and `environment` gained optional
fields only (Phase 1 documents remain valid).

## Domain contracts defined for later phases

`application-module`, `exploration-job`, `agent-task`, `evidence`, `test-case`,
`test-script`, `generation-job`, `artifact`, `change-set`,
`audit-event`, `application-event`. They are compiled and validated by the contract tests now so later phases build
on stable shapes.
