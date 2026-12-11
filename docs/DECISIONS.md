# Architecture decision log

Format: decision, why, consequences. Newest last. Date: 2026-12-10 (Phase 1) unless noted.

**D1. Modular monolith, not microservices (backend).**
One deployable keeps transactions local (state change + outbox + audit in one commit) while 24 packages with
ArchUnit-enforced boundaries keep the option to extract services later. Node workers are separate processes
because their runtime (Playwright, AI SDKs) and scaling differ.

**D2. JSON Schema 2020-12 as the contract source of truth.**
Language-neutral, validates at runtime on both sides (Ajv, networknt), generates TS types. OpenAPI is generated
from the backend and exported; it documents HTTP shapes but is not the master. Data files
(`job-states.json`, `streams.json`) are verified by contract tests in Java and TS.

**D3. MySQL is authoritative; Redis Streams only notify.**
Workers must lease jobs over REST. Lost, duplicated or late stream messages can never corrupt state; Redis data
loss costs at most a re-dispatch delay (`redispatch-after`).

**D4. Transactional outbox for every message to Redis.**
Avoids dual writes. At-least-once relay with `FOR UPDATE SKIP LOCKED`, safe with multiple backend instances.

**D5. One `jobs` control-plane table; domain job tables share its primary key.**
Single implementation of leases, retries, cancellation and recovery; domain tables have no state column, so state
cannot diverge.

**D6. UUIDv7 in `CHAR(36)`, `DATETIME(6)` UTC.**
Time-ordered IDs keep B-tree inserts local; CHAR(36) stays human-readable in SQL and logs (binary(16) is a possible
later optimisation behind the same API). All instants are UTC at JDBC, Jackson and container level.

**D7. Composite `(project_id, id)` foreign keys for project isolation.**
Cross-project references are impossible at the database level, not just in application code.

**D8. Internal API protected by a shared token in Phase 1.**
Simple and sufficient for a private network; nginx never routes `/internal`. To be replaced or complemented by
mTLS or signed service tokens when deployed beyond a single host (Phase 2+).

**D9. Spring Boot 3.5.x (last 3.x line) on Java 21.**
The requirement is Boot 3.x. Open-source support for 3.5 ended in mid-2026, so **migration to Boot 4 should be
planned early** (Jakarta EE 11, Jackson 3). Pinned versions and `backend/lockfile.json` (maven-lockfile, checksums)
make builds reproducible.

**D10. Boot's built-in structured logging (logstash JSON) instead of an encoder dependency.**
One less dependency; MDC (`correlationId`) is included automatically.

**D11. Hand-written shadcn-style UI primitives.**
The shadcn CLI copies source into the repo anyway; writing the three needed components directly avoids a
generator step while keeping the same conventions (cva, tailwind-merge, Radix Slot).

**D12. TypeScript 6.0 (not 7).**
typescript-eslint and parts of the toolchain did not yet support TS 7 at the time of writing.

**D13. Local filesystem storage behind `StorageService`; S3 later.**
Keys (not paths) cross the interface; atomic publish via staging directories maps to S3 multipart/copy semantics.
`qai.storage.backend` accepts only `local` until an S3 implementation exists.

**D14. Cooperative cancellation via heartbeat flags.**
No extra channel is needed; worst-case cancel latency equals the heartbeat interval (≈ lease/3, 20 s by default).
A push channel (`qai:control` stream) can cut this if needed.

**D15. Integration tests against real infrastructure, auto-skipped when unavailable.**
No mocks of MySQL/Redis (they hide locking and SQL-dialect behaviour). Tests use database `qai_it` (cleaned only if
the name ends in `_it`) and Redis logical DB 15 so they never touch dev data or the streams dev workers consume.

**D16. Migrations excluded from code formatting.**
Reformatting changes Flyway checksums; `.prettierignore` covers `db/migration`.

## Phase 2

**D17. Bearer access token in memory + HttpOnly refresh cookie (not a cookie session, not localStorage).**
Short-lived (15 min) HS256 JWTs keep API calls stateless and CSRF-free; the rotating refresh token sits in an
HttpOnly, SameSite=Strict cookie scoped to `/api/v1/auth`, so XSS cannot read it and cross-site requests cannot
use it. Refresh/logout add a double-submit CSRF header. HS256 (shared secret) suffices for one issuer/verifier;
switch to an asymmetric key (RS256/EdDSA + JWKS) when other services must verify tokens.

**D18. Session check on every request instead of roles-in-token.**
The token carries `sub` + `sid` only; the converter loads session state and roles per request (indexed primary-key
reads). Costs one small query per request but makes logout, deactivation, password change and role changes
effective immediately. Cache later if profiling demands it.

**D19. Refresh-token rotation with reuse detection and a short grace window.**
Single-use tokens; a reused token outside `refresh-reuse-grace` (10 s, for parallel tabs/retries) revokes the
whole session. The UI shares one in-flight refresh to avoid self-inflicted reuse.

**D20. Argon2id via Spring's DelegatingPasswordEncoder (BouncyCastle).**
Memory-hard default with an upgrade path: `{bcrypt}` hashes are still accepted, and re-hashing on login can be
added with `PasswordEncoder.upgradeEncoding` (not implemented yet; no legacy hashes exist).

**D21. Admin-issued one-time links until an e-mail channel exists.**
Activation/reset tokens are random, hashed at rest, single-use, short-lived and sent in the URL fragment.
`PasswordResetDelivery` is the seam for e-mail; until one is configured self-service requests are accepted but
issue nothing (no enumeration).

**D22. Not-member → 404, member-without-permission → 403.**
Prevents enumeration of other projects while still telling members why an action failed. Permission checks live
in services (`ProjectAccess`), not only in controllers, so non-HTTP callers are covered too.

**D23. Envelope encryption with an environment-supplied master key (KMS-ready).**
AES-256-GCM per-secret data keys wrapped by `QAI_MASTER_KEY`, AAD bound to project/credential/version, key id
stored per row, previous keys configurable. A KMS implementation can replace the key-wrapping step without
changing the schema. Plaintext only reaches a worker holding the lease of a running job in the same project.

**D24. Default-deny egress for private networks; some ranges are never approvable.**
Public destinations are allowed (subject to project domains); private ranges need an explicit admin allowlist;
loopback, link-local, metadata and reserved ranges can never be allowed. Every resolved IP and every redirect hop
is validated (workers call `/internal/v1/network/check`), limiting DNS-rebinding and redirect-based SSRF. Workers
must also pin the validated address when connecting (Phase 3+ execution work).

**D25. Rate limiting in Redis, failing open.**
Fixed windows per IP (login) and per user+IP (API). Redis outages must not lock everyone out; account lockout in
MySQL still bounds password guessing.
**D26. Project events in MySQL with a per-project sequence; Redis only notifies.**
A counter row per project (upsert + `LAST_INSERT_ID`) gives gap-free, commit-ordered sequence numbers that clients
use for ordering, de-duplication and `Last-Event-ID` resume. Redis pub/sub (`qai:events:live`) only wakes stream
hubs on other instances; a 2 s poll covers lost notifications.

**D27. SSE over fetch instead of EventSource or WebSocket.**
fetch can send the bearer header (no tokens in URLs or tickets), SSE resumes natively by id, and no new frontend
dependency is needed. WebSocket is unnecessary because clients never push over the stream.

**D28. Analytics reads other modules' tables directly (read model).**
`analytics` and `agents` aggregate with read-only SQL across tables owned by other modules instead of calling a
service per module (which would mean N+1 queries for the dashboard). They never write those tables. ArchUnit cannot see SQL-level reads, so this exception is
recorded here and limited to the read services (`DashboardService`, `ExplorerReadService`, `AgentMonitorService`
and the per-module `*QueryService`s).

**D29. Capability-aware dispatch; never fake work.**
Workers advertise the job types they handle. A job that no active worker handles stays QUEUED (with a
`job.awaiting_worker` event) and is re-checked by the redispatch sweep, so Studio requests are real, durable
requests that start once a capable worker exists. The UI shows unavailable metrics as unavailable.

**D30. Discovery depends on `projects` and `ai`.**
The Studio preflight needs project policies and AI usage/limits; both are public module APIs.

**D31. The orchestrator runs in the ai-engine; the backend owns policy, budgets and persistence.**
Studio requests (`exploration.run`) go to the `ai` queue. The engine reads its configuration, reserves budget,
persists tasks and evidence only through lease-bound internal endpoints, so a worker cannot act on a job it does not
hold and every limit is enforced in MySQL, not in worker memory. Browsing stays in the automation-engine as a child
`exploration.crawl` job.

**D32. Official provider SDKs behind one adapter interface; SDK retries off.**
Anthropic, OpenAI and Gemini use their official SDKs (exact versions) with `maxRetries: 0`, so retries, backoff,
rate limits, circuit breaking and fallback are one consistent policy in the gateway. Models and prices are catalogue
data; tiers (FAST/BALANCED/DEEP) let agents ask for capability instead of a model name.

**D33. Reserve-then-settle budgets.**
Before each request the worst case (estimated prompt + max output tokens, priced from the catalogue) is reserved
under a project row lock (read-committed, lock first); afterwards the provider's reported usage is settled once and
priced by the server. Parallel agents therefore cannot overshoot a limit, and a crashed worker's reservations expire.

**D34. Bounded, declarative agents; plans are data.**
Agents are definitions (schemas, context slices, tools, limits), not free-running loops. The orchestrator plans once
(deterministically, or with an AI plan validated as a DAG of ≤ 24 tasks that cannot contain the orchestrator), and
agents exchange only validated outputs along graph edges. No agent-to-agent chat, no recursive planning.

**D35. Fallback requires the same approvals as the primary provider.**
A fallback candidate must be enabled, approved for data sharing by an administrator, allowed by the project, and have
the project's key; fallback happens only for provider-side failures (rate limit, overload, timeout, outage, auth,
refusal), never for request errors or budget exhaustion.

## Phase 5

**D36. Discovery is read-only by classification, not by trust.**
Links, requests and controls are classified by URL words, labels and ARIA/HTML semantics. Only reveal controls
(tabs, disclosures, menus, dialog openers) are clicked; GETs naming a state change are blocked like non-GET
requests; anything unclassified is skipped and reported. Mutation approval lets non-GET requests through but does not
make discovery submit forms.

**D37. Module identity from navigation evidence, with strength-ranked placement.**
Modules have canonical ids and slug paths; URLs are aliases and evidence. Breadcrumbs outrank navigation, which
outranks the requested module name and route prefixes; weaker evidence never moves a module placed by stronger
evidence, a duplicate sibling is merged into the older module, and all writes run under a project row lock.

**D38. Shared browser processes, isolated contexts.**
Launching browsers is slow, so processes are shared per engine; each job gets a fresh BrowserContext (cookies,
storage, cache, credentials) and closes it on every exit path. Visible browsers are never shared.

**D39. People sign in; the platform keeps the session.**
MFA and CAPTCHA are never automated. A manual profile opens a visible browser on a worker that allows it; the person
confirms in the UI; the captured storage state is encrypted into the vault and reused until it expires.

## Phase 6

**D40. Evidence basis decides what may be asserted.**
Every step expectation and expected result carries a basis: OBSERVED (cites an observation the project holds),
DOCUMENTED (cites an approved requirement), INFERRED or UNKNOWN. The backend re-checks every draft: refs that do
not exist or point to unapproved requirements are removed, OBSERVED/DOCUMENTED without a matching ref is downgraded
to INFERRED, and only OBSERVED/DOCUMENTED results are executable assertions. INFERRED/UNKNOWN become assumptions,
and a case with nothing verified gets LOW confidence. Generation never invents behaviour; the UI shows the basis
next to each line.

**D41. One scenario, one case: fingerprints, stable ids, flagged near-duplicates.**
A case's identity is the fingerprint of its normalized scenario (module, category, scenario type, role, sorted
evidence refs, normalized title). Regenerating a known scenario updates that case as a new version (same id and
key) or, when the content hash is equal, changes nothing. Similar but not identical cases (deterministic token
similarity ≥ 0.9) are flagged for review and never merged automatically. Rerunning generation on unchanged
evidence therefore creates no case and no version.

**D42. Deterministic rules first; AI design agents are optional and reusable.**
Evidence rules (page renders, required/boundary fields, revealed content, permissions, endpoints, acceptance
criteria, API operations) produce byte-identical drafts for the same input. Nine design agents add scenarios when
the project has an approved provider; their outputs are reused by input hash, pass the same validation and
evidence checks, and an agent failure leaves the run PARTIALLY_SUCCEEDED rather than discarding rule output.
Without a provider, generation still runs (rules only) and says so in Live Logs.

**D43. Automatic by default, held when risky; never silently automated.**
The project policy accepts validated drafts automatically and holds high-risk/destructive, low-confidence, near-
duplicate and (optionally) unverified drafts, plus any change to a case a person already validated, for approval
(`script.edit`). Generated and edited cases are DRAFT. AUTOMATED requires a linked script, evidence-backed
expectations, no LOW confidence and not MANUAL_ONLY; the server enforces it.

**D44. Import is previewed, version-checked and all-or-nothing.**
Excel/CSV/JSON imports are parsed with built-in readers (no new dependency), limited to 5 MB and 2000 rows, previewed
row by row (create, update, unchanged, duplicate, error), rejected entirely when any row is invalid or was exported
from an older version than the live one, and applied in one transaction. Exports neutralize spreadsheet formulas.

**D45. Coverage is three separate measures and never "complete".**
Discovered coverage (modules, pages, elements, endpoints with cases), requirements coverage (approved requirements
with cases; proposed ones are listed but not counted) and automation coverage (status mix, cases with scripts) are
reported side by side with their gaps and a statement that they describe recorded evidence only. Uploaded
requirements are untrusted text; business rules feed generation only after a project administrator approves them.

**D46. Scripts are rendered deterministically first; AI only writes test bodies.**
The automation engine renders `@playwright/test` TypeScript from approved cases' executable (OBSERVED / DOCUMENTED)
expectations and the knowledge graph's semantic locators: fixed framework files (config, fixtures, helpers, env
config, role storage states), a category layout (`ui/{module}/rendering|functionality.spec.ts`, `api`, `security`,
...) and per-spec test data. Cases without a rendering go to the `script-authoring` agent, which returns only a test
body; the body is parsed and must stay inside its function. Precedence: new authored body > deterministic rendering
> body carried forward from the published spec. Every test is tagged `@TC-n` with a `testCaseId` annotation.

**D47. Generated code is untrusted: static pipeline, then a sandboxed `--list`, never execution.**
Validation runs path policy, secret scan, AST policy (no fixed waits, XPath, absolute URLs, `process.env` outside
the environment fixture, focused tests, swallowed errors, assertion-free tests, ...), import resolution, environment
config, `tsc`, ESLint (type-checked), identity and traceability checks in process; only when all pass does
`playwright test --list` run in a temporary sandbox under Node's permission model (read-only filesystem except its
caches, no code generation from strings, stripped environment, 90 s timeout). Tests are never run in Phase 7.

**D48. Bounded repair, quarantine, and never publish an invalid file.**
Errors are attributed to cases (by test, line range or whole file); those cases are excluded and re-rendered, up
to four rounds per build and two authoring rounds per run. What stays invalid is quarantined with its diagnostics;
errors that cannot be attributed (framework or preserved files) fail the run with nothing published. Manual edits
run the same pipeline and are published only when valid.

**D49. Publication is atomic, versioned and recoverable.**
A publication is journaled (PREPARED) under the head row lock with its expected base (a newer head is a conflict),
the new tree is built in staging and swapped in with one rename, then committed. Unchanged files keep their version
and source (MANUAL edits survive regeneration unless `overwriteManual`); an identical tree is NO_CHANGES. Rollback
publishes an old tree as a new version. Recovery (a scheduled sweep every minute and before each publication) rolls an interrupted publication forward or aborts it from
the on-disk manifest, and a tree whose manifest differs from the database is rebuilt from immutable blobs.

## Phase 8

**D50. A run is its own record; shards are jobs.**
`execution_runs` has its own state machine (QUEUED → PREPARING → RUNNING → CANCELLING → COMPLETED / PARTIALLY_COMPLETED
/ FAILED / CANCELLED), independent of any job. Each shard is an `execution.run` job (queue `automation`, idempotency key
`execution:{run}:shard:{i}`, 2 attempts) and a finished run with blob reports queues one `execution.report` job. Durable
job machinery (lease, heartbeat, retry, dead-letter) is reused instead of a second scheduler; the run aggregates the
shards (D14 cancellation latency applies).

**D51. Tests are resolved on the server from the published repository, then confirmed by Playwright.**
The backend turns a selection (cases, scripts, modules, category, tags, smoke, regression, project, failed re-run) into
spec files and `@TC-n` greps from the publication plan and case metadata; a run records its publication number and
manifest hash so it is reproducible. The worker lists the tests with `playwright test --list` on the hash-verified
snapshot and only those run; nothing outside the published version executes.

**D52. Final outcomes and retries are separate facts.**
`execution_tests` holds one final outcome per test and browser target (PASSED, FAILED, FLAKY = failed then passed,
TIMED_OUT, INTERRUPTED, SKIPPED, NOT_RUN); `execution_results` holds every attempt. Counts, pass rates, dashboards and
trends use final outcomes; `retries` is reported next to them and never changes them. Pass rate = (passed + flaky) /
executed.

**D53. Deterministic, duration-weighted sharding by whole files; waves bound cancellation latency.**
Every shard computes the same split (longest-processing-time over `project|file` units weighted by the 30 days of
durations before the run was created), so shards never overlap and need no coordination. A shard runs its files in
waves of `workers × 3` files; cancellation and the failure limit are checked between waves, and a cancel gives running
tests a grace period (default 30 s) before the browsers are stopped.

**D54. Mutations never run in parallel or unapproved.**
Create/update/delete cases (any mutation risk other than NONE) run only when requested, in an environment approved
for mutation, with a test data profile; they run in a serial phase (`--workers=1`) on one shard, and at most one run
with mutations is active per environment. Otherwise they are reported as not run with the reason. Cases that declare
dependencies also run in the serial phase.

**D55. Two isolation modes; container is the real boundary.**
Container mode (Docker: non-root `pwuser`, read-only root, `--cap-drop ALL`, `no-new-privileges`, CPU/memory/PID
limits, read-only snapshot mounts, an `--internal` network whose only exit is the egress proxy sidecar, no Docker
socket) is the isolation the platform relies on. Process mode (Node permission model: file reads limited to the
workspace, dependencies and browsers; writes to the output and temp folders; stripped environment; egress proxy for
browsers and API requests) is defence in depth for hosts without Docker: test code can still open sockets directly.
Administrators choose the mode in the execution limits.

**D56. Reports are merged once, from blobs.**
Each shard uploads Playwright blob reports; the `execution.report` job merges them into one HTML report, JSON and JUnit,
then the blobs are deleted. A failed merge marks the report FAILED without changing the run's outcome.

**D57. CI uses project tokens, not user credentials.**
`qci_` tokens are random (256 bits), stored as SHA-256, scoped to one project's execution start/read endpoints,
expirable and revocable; they are not accepted by any other API. Runs they start are attributed to `ci:{tokenId}`.

**D58. A case becomes AUTOMATED when its script passes.**
After a run finalizes, READY_FOR_AUTOMATION cases whose tests passed on every browser of that run (PASSED or FLAKY,
none failed) become AUTOMATED through the normal lifecycle rules (audited as `execution:{run}`); modules record their
last execution status. Failures never demote a case automatically (that is Phase 9's failure analysis).

**D59. Change detection compares per-exploration snapshots, never the live graph.**
The knowledge graph is upserted in place, so every completed exploration writes a snapshot (`graph_snapshots` /
`graph_snapshot_items`: modules, pages, elements, endpoints, role access, navigation; at most 20 000 items) when the
worker reports its final statistics. Once the exploration's job is terminal, the snapshot is compared with the previous
successful snapshot of the same environment and role. Dynamic values (UUIDs, dates, long hex, numbers) are normalized
before hashing, so a count or an id in a title is not a change.

**D60. Missing evidence is never a removal.**
Something not observed again is UNCERTAIN (informational, affects no script). REMOVED needs verification: a page that
answered 404/410, or an element absent from a visible page observed in a fully SUCCEEDED exploration with no
equivalent element. Removals, permission and business-rule changes are proposed to a person as a change set; nothing
is archived or deleted automatically.

**D61. Regeneration is selective and deterministic.**
Impacted cases come from the traceability links (`test_case_links`); only their modules are regenerated, through the
deterministic builder (no AI), with manual files preserved. Publication content-hash deduplication keeps every
unchanged file at its version, so an API spec is untouched when only the UI changed and an unchanged re-exploration
creates no run at all (SKIPPED). A generated file whose cases all moved to another module directory (parent
discovered later, rename, merge) is replaced by the new file instead of being kept beside it; case ids and keys never
change.

**D62. A locator repair re-points evidence; it never edits the test.**
A repair moves one `UI_ELEMENT` reference of a case to an equivalent element (same page, kind, role, normalized name
and rules) and writes a new case version (source MAINTENANCE, status kept) after checking that nothing else changed.
The original element row and earlier versions stay. The module is then regenerated and must pass the normal
validation before publication; a rejected or failed run restores the evidence. Repairs are proposed by default;
`autoPublishRepairs` applies only HIGH-confidence ones, still validated.

**D63. Failure analysis labels inferences.**
Rules classify every failed, timed-out or flaky final outcome into nine categories. Only platform observations (FLAKY =
failed then passed in one run) are SIGNALs; everything else is an INFERENCE with a confidence, shown as unconfirmed
until a person confirms or rejects it. AI analysis is optional (an `ai.orchestrate` job with the `failure-analysis`
agent, project budget and provider rules apply) and is stored as a separate AI-sourced inference.

**D64. Flaky tests are managed by people.**
History (`flaky_tests`) is folded once per finished run (claimed in `maintenance_processed_runs`): STABLE → SUSPECTED →
FLAKY when flaky runs in the window reach the threshold. QUARANTINED (reason required), INVESTIGATING and RESTORED are
decisions by a person; quarantined tests keep running and reporting. A controlled rerun runs one test with 0-3 retries
and traces on.

**D65. Reconciliation quarantines, it never deletes.**
CHECK compares the tree, the database rows, the manifest and the blobs of the head version. REPAIR moves changed and
unknown files to quarantine, recovers a missing blob only from a file whose hash matches, then rebuilds the tree from
the head's committed publication; database differences are CONFLICTs for a person. Every repair is audited.
Scheduled checks (every 6 h) never repair.

**D66. Git export is local and conservative.**
Optional per project: Q-AI commits each validated version to an unprotected branch of a local working repository
(hooks disabled, isolated Git configuration) and never pushes. It refuses when the branch is protected
(`main`, `master`, `develop`, `release/*` by default), checked out elsewhere, dirty, or moved since Q-AI's last commit
(manual work is never overwritten). Rollback in Q-AI is a new version, so the next export commits it.


**D67. Notifications follow the project event log.**
A per-project cursor (`notification_cursors`) reads `event_log` in sequence order. Notable events map to topics
(`NotificationTopics`, pure) and become one in-app notification each, plus one delivery for each subscribed enabled
channel. All of these commit together with the cursor, so a restart neither loses nor repeats a notification, and
several backend instances are safe (cursor row lock; deliveries are unique per target and event). No new events
were added: every topic is derived from an existing event (`execution.finished` now also carries `trigger` and
`scheduleId`). A project's first ingestion starts at its newest event, so history is not replayed.

**D68. Webhooks are signed, policy-checked and bounded.**
The server generates the signing secret, shows it once and stores it envelope-encrypted (`SecretSealer`, with AAD
binding it to the channel). Requests carry `X-Qai-Timestamp` and `X-Qai-Signature = sha256=HMAC(secret,
timestamp.body)`. URLs pass the project network policy when saved and again before every delivery (DNS can change).
Each delivery has a 5 s connect and 10 s request timeout and follows no redirects. A failure is retried with backoff
(30 s doubling, capped at 1 h, 6 attempts). 4xx responses other than 408 and 429 are final. Exhausted deliveries are
DEAD, visible in the UI, and a person can replay them. Deliveries are claimed with `FOR UPDATE SKIP LOCKED` and a
2-minute lease; a crash during a send can repeat that one delivery, so receivers deduplicate on `X-Qai-Delivery`.

**D69. CI gates are evaluated by the server; callbacks are keyed by the CI token.**
`/gate` computes the measured pass rate ((passed + flaky) / executed, or with flaky counted as a failure when the
pipeline asks for that) and checks it against thresholds. Tests that did not run fail the gate unless the pipeline
allows them, and an unfinished run never passes. Callback URLs are validated before the run starts. Callbacks are
signed with the SHA-256 (hex) of the CI token, so a pipeline can verify them without a second secret, and the token
itself is never stored. The key is stored envelope-encrypted per run.

**D70. Schedules: kinds, one-time runs, missed occurrences.**
A schedule is EXECUTION (Phase 8) or EXPLORATION (re-exploration through `DiscoveryService.submitScheduled`, with the
same validation and the network policy at run time). It is recurring (cron in an IANA zone, at least 5 minutes
apart) or one-time (`runAt`, in the future, within a year). Duplicate prevention: due rows are claimed with
`FOR UPDATE SKIP LOCKED` (a database lock, safe across instances), and the occurrence time is the run or job
idempotency key. An occurrence found more than 15 minutes late is missed. RUN_ONCE starts one run for all missed
occurrences (the next occurrence is computed from now); SKIP starts none. Both count the miss. Pausing stops
starts; resuming continues from the next future occurrence, so paused time is never counted as missed.

**D71. Analytics state their basis.**
Every insights section is labelled MEASURED (recorded timestamps, outcomes, provider token counts) or ESTIMATED
(AI cost from the price table). Percentiles are nearest-rank over at most 20,000 newest values, and responses say
when that bound was reached. Worker utilization is a heartbeat snapshot without host names or worker ids. Nothing
is extrapolated, and absent data shows as "no data", never 0.

**D72. No placeholder integrations.**
E-mail delivery, Prometheus/Grafana and S3 need new dependencies (`spring-boot-starter-mail`,
`micrometer-registry-prometheus`, an S3 client), which need the owner's approval. They are documented as pending in
`OPERATIONS.md` §7 and not stubbed. The topic model and delivery outbox are channel-neutral, so e-mail can be added
as a channel kind without a schema break (`notification_channels.kind` check to be widened by a later migration).
*Update:* all three were approved and added after Phase 10 (D75–D78, V18).

**D73. The Phase 3 `notifications` table is left alone.**
V3 created a per-recipient `notifications` table that no code uses. Following expand-only migrations, V17 adds
`project_notifications` (one row per notable project event, read markers per user in `notification_reads`) instead
of altering or dropping it. Removing V3's table is a later contract step.

**D74. Operations: verified backups, segmented compose.**
Backups (`scripts/backup.*`) dump MySQL with the Flyway version and archive storage, repositories and Git exports.
A manifest records the SHA-256 of every file. Each backup is verified by restoring it into a scratch database
(`qai_restore_check`) and comparing row counts. Restore always verifies hashes and keeps a safety dump of the
current database. The compose `app` profile separates `edge`, `app` and `data` networks, publishes only the Nginx
frontend (bound to 127.0.0.1 by default), and gives every service a health check, restart policy, resource limits
and log rotation. Workers scale with `--scale`. Abandoned execution workspaces are removed by the automation engine
after 25 h (longer than the longest allowed run). Notification rows expire after 30 days (finished deliveries,
queued CI callbacks) or 90 days (in-app notifications).

**D75. E-mail is one more outbox channel, plus account mail.**
`spring-boot-starter-mail` (Angus Mail) with a `JavaMailSender` built only when `QAI_MAIL_HOST` is set, so an
unconfigured server has no mail health check and every e-mail action answers 503. EMAIL channels store their
recipients as a `mailto:` URI in `notification_channels.url` and have no signing secret (V18 makes the secret columns
NULL-able, with a check that WEBHOOK rows still have one). They reuse the topics, outbox, retries, DEAD and replay of
webhooks. Recipients: 1–10 addresses, optionally restricted to `QAI_MAIL_ALLOWED_DOMAINS`; the subject is stripped
of line breaks. Activation links (new users) and password-reset links go through the `users` module's delivery
interfaces, which `notifications` implements. They are sent after the transaction commits on a bounded background
pool, so the response time does not reveal whether an account exists.

**D76. Metrics: Prometheus with a bearer token, gauges from MySQL.**
`micrometer-registry-prometheus` exposes `/actuator/prometheus` through its own security chain, which needs
`Authorization: Bearer <QAI_METRICS_TOKEN>` (constant-time compare; blank token = always 401). Platform gauges (open
jobs by queue and state, notification deliveries by state, workers by service and status) are refreshed from MySQL
every 30 s instead of being computed per scrape. The compose `monitoring` profile adds Prometheus (token as a compose
secret, alert rules, no published port) and Grafana (admin password required, anonymous access off, provisioned
read-only dashboard). No Alertmanager is bundled.

**D77. S3 storage is hybrid.**
With `QAI_STORAGE_BACKEND=s3` (AWS SDK v2 with its default Apache HTTP client; the Netty async client is excluded), immutable areas (evidence,
execution artifacts, reports, manifests) are stored in the bucket with conditional puts (`If-None-Match: *`) so a
key is never overwritten. Repositories, generation trees and quarantine stay local, because publishing them relies
on atomic directory renames that S3 does not have. Checksums are calculated only when required, which keeps
S3-compatible servers working. Off-host backups copy each verified backup with the `amazon/aws-cli` image
(`QAI_BACKUP_S3_URI`), so nothing is installed on the host.

**D78. Development stand-ins are compose profiles, never defaults.**
`mail-dev` (Mailpit) and `s3-dev` (SeaweedFS, because the MinIO image is no longer published on Docker Hub) exist for
local testing and the integration tests (`IntegrationsIT`, `S3StorageIT`, skipped when they are not running). They
are opt-in profiles and documented as never for production.

**D79. Budget exhaustion and scheduled explorations are notified from their own facts.**
The budget service records `budget.exhausted` on a job's first refused reservation (once per job, checked under
the project lock that already serializes reservations; the refusal commits that event). Workers that carry on
without AI are therefore covered, and a job that also fails is only JOB_FAILED. Jobs submitted by a schedule
(idempotency key prefix `schedule:`, `JobService.SCHEDULED_KEY_PREFIX`) carry `trigger: SCHEDULE` in their
lifecycle events, so a scheduled exploration's terminal state is a SCHEDULED_RESULT even when it failed and has no
change report.

**D80. Phase completion is decided by a fail-closed gate over traced requirements (2026-12-11).**
The owner's mandatory protocol (AGENTS.md) replaces "implemented with listed evidence" as the completion criterion.
Every requirement of the owner's phase prompts is a manifest entry (`docs/verification/manifest.json`) with files,
endpoints, tables, tests, runtime records and a status. `scripts\verify.ps1 -Evidence` records one full run (JUnit
from every suite, the smoke results, command gates and a fingerprint of the non-doc tree);
`scripts/verification/gate.mjs` accepts a VERIFIED claim only if each cited test passed in that run and the code has
not changed since. Skips need an owner-authorized entry, placeholders in production code fail the gate, and missing
evidence fails it. The agent may change statuses only with new evidence and may not authorize skips itself.
Phases 9 and 10 are traced from a reconstructed summary because their prompts were not stored verbatim.
