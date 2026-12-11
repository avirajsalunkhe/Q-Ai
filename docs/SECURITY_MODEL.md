# Security model

Last updated: 2026-12-10 (end of Phase 2).

## Surfaces

| Surface | Protection |
|---|---|
| `/api/v1/auth/login`, `/refresh`, `/logout`, `/activate`, `/password-reset/*` | public, rate limited; refresh/logout need the refresh cookie **and** the CSRF header |
| `/api/v1/system/*`, `/actuator/health*`, OpenAPI docs (dev) | public, no project or user data |
| every other `/api/**` | `Authorization: Bearer <access token>`; 401 ApiError otherwise; per-user/IP rate limit |
| `/internal/**` (workers, trusted services) | shared secret `X-Qai-Internal-Token` (≥ 32 chars, constant-time comparison); separate filter chain; blocked at nginx (404) |
| anything else | `denyAll` |

## Authentication (`authentication`, `users` modules)

* **Passwords**: Argon2id (Spring `Argon2PasswordEncoder`, BouncyCastle) behind a `DelegatingPasswordEncoder`
  (`{argon2}` default, `{bcrypt}` accepted for future migrations). Policy: 12–128 characters, not equal to the
  e-mail. Unknown e-mails still run a hash comparison against a dummy hash so timing does not reveal accounts;
  every failure returns the same `INVALID_CREDENTIALS` message.
* **Lockout and rate limits**: 5 consecutive failures lock the account for 15 min (`qai.auth.lock-*`). Redis fixed
  windows limit login attempts per client IP (default 20/min) and authenticated API calls per user+IP (default
  300/min); exceeded → 429 with `Retry-After`. Limiters fail open with a throttled warning if Redis is down
  (availability over a hard dependency; lockout still works from MySQL).
* **Access tokens**: HS256 JWT (Nimbus), 15 min, claims `iss`, `sub` (user id), `sid` (session id), `iat`, `exp`.
  No roles in the token: on every request the session must still be active and roles are loaded fresh, so
  logout, deactivation, password change and role changes take effect immediately.
* **Sessions and refresh tokens**: `user_sessions` (idle timeout 2 h, absolute 12 h, max 10 per user, oldest
  revoked first). Refresh tokens are 256-bit random values stored only as SHA-256 hashes, **single use and
  rotated** on each refresh. Reusing a rotated token after a 10 s grace window (`refresh-reuse-grace`, covers
  parallel tabs) is treated as theft and revokes the whole session.
* **Cookies**: `qai_refresh` = HttpOnly, Secure, SameSite=Strict, `Path=/api/v1/auth`. The access token is
  returned in the body and kept in memory by the UI (never in storage).
* **CSRF**: bearer-authenticated calls are not CSRF-exposed (browsers do not attach the header). The only
  cookie-authenticated endpoints (refresh, logout) use the double-submit pattern: readable `qai_csrf` cookie
  (random per session) echoed in `X-CSRF-Token`, compared in constant time, plus SameSite=Strict.
* **Account lifecycle**: admins create users as `PENDING` and receive a single-use activation link
  (`/activate#token=…`, 72 h); password resets are admin-issued single-use links (1 h). Tokens are hashed at rest,
  carried in the URL fragment (not sent to servers/proxies/logs) and invalidated on use or when a newer one is
  issued. Self-service reset requests always return 202 and issue nothing until a delivery channel
  (`PasswordResetDelivery`, e.g. e-mail) exists. Deactivation and password changes revoke all sessions.
* **MFA-ready**: `users.mfa_enabled` / `mfa_secret_ciphertext` exist; login refuses accounts with MFA enabled
  ("second factor required") until the factor flow ships, so it can never silently be skipped.
* **Bootstrap**: the first SUPER_ADMIN comes from `QAI_BOOTSTRAP_ADMIN_EMAIL` / `QAI_BOOTSTRAP_ADMIN_PASSWORD`,
  created only when that e-mail does not exist; never reset afterwards.

## Authorization (`authorization` module)

* Permission catalog = `com.qai.common.security.Permission` (31 codes, contract `permission.schema.json`).
  GLOBAL permissions (project.create, user.manage, role.manage, network.manage, environment.production_mutation)
  come from global roles; PROJECT permissions from the member's project role.
* Default roles: SUPER_ADMIN (global, implicitly everything), PROJECT_ADMIN, QA_ENGINEER, TEST_EXECUTOR, VIEWER
  (project roles; matrix in `DefaultRoles`, seeded idempotently at startup). Custom project roles can be created.
* Enforcement is server-side in every service method via `ProjectAccess.require(projectId, permission)`:
  non-members get **404** (no existence leak), members without the permission **403**. Every denial is audited
  (`access.denied`) in its own transaction so it survives the rollback. Lists only return the caller's projects.
* Guards: the last SUPER_ADMIN and the last PROJECT_ADMIN of a project cannot be removed (row locks); users cannot
  deactivate themselves; built-in roles cannot be deleted.
* The UI hides navigation and actions using `/api/v1/me/permissions` and `/projects/{id}/my-permissions`, purely
  for usability.

## Project isolation

Composite foreign keys `(project_id, id)` (credentials, environments, auth profiles) make cross-project
references impossible in the database; every repository query is scoped by project id; storage paths are
project-scoped. `SecurityIT` verifies that a member of project A gets 404 for every project B resource.

## Credential vault (`credentials` module)

* Envelope encryption, AES-256-GCM: a random data key per secret version encrypts the secret; the data key is
  wrapped by the key-encryption key from `QAI_MASTER_KEY` (base64, 32 bytes, never stored in the database).
  AAD binds ciphertext to `projectId`, `credentialId` and `secretVersion` (wrap AAD also to the key id), so a
  ciphertext copied to another row or project fails to decrypt. `QAI_MASTER_KEY_ID` + `qai.vault.previous-keys`
  support key rotation.
* The public API never returns secrets: only metadata and `maskedSecret` (bullets; last 4 characters only for
  long API keys/tokens). Secrets are write-only (create, rotate); rotation bumps `secretVersion`; revocation is
  irreversible: a revoked credential can never be revealed or rotated again.
* Plaintext is released only by `POST /internal/v1/credentials/{id}/reveal` (internal token) to a worker that
  holds an unexpired lease on a RUNNING job of the same project; responses are `no-store`. Every reveal,
  allowed or denied, and every create/update/rotate/revoke is audited.
* Request records override `toString()`; secrets are never logged.

## Application auth profiles

Describe how runs sign in to the application under test (manual browser, username/password, cookie session,
token, Playwright storage state) per environment and tested-app role. Tested-app roles are free text and
unrelated to platform roles. Secrets are referenced by `credentialId` (kind compatibility enforced), never
stored in settings (secret-looking keys are refused). **Q-AI never bypasses MFA, CAPTCHA or other auth
controls**: `MANUAL_BROWSER` always, and any profile marked `requiresInteraction`, pauses the run for an
authorized user.
**Phase 5 enforcement in discovery.** Secrets are revealed only to the worker holding the job's lease (audited),
kept in memory and never logged; token headers go to the application origin only. Form sign-in may write only to
sign-in endpoints (`login`, `signin`, `auth`, `session`, `token`, `verify`, `sso`, `oauth`, … or the profile's
`signInRequestPattern`). MFA or CAPTCHA during automated sign-in fails the job (`AUTH_MFA_REQUIRED` /
`AUTH_CAPTCHA_REQUIRED`). Manual sign-in needs a worker with `QAI_BROWSER_ALLOW_HEADED=true`, a PENDING interaction
(15 min TTL) and a member with `exploration.run` confirming it (audited); only then is the storage state accepted and
stored encrypted as the profile's STORAGE_STATE credential (`credential.session_captured`). During a manual sign-in
the person drives the browser, so requests are not restricted to sign-in endpoints.

## Discovery safety (Phase 5)

* Every browser request passes the network policy per origin; loopback/link-local/metadata never, private ranges
  only when an administrator approved them.
* Read-only by default: non-GET requests are aborted unless the environment allows mutation and the request asked for
  it; GETs, links and labels that name a state-changing action, environment `blockedPaths`, downloads and browser
  dialogs are blocked; only tabs, disclosures, menus and dialog openers are clicked.
* Each job runs in its own browser context; contexts are closed on success, failure and cancellation.
* Evidence never contains field values, request/response bodies, cookies or headers; text is redacted (secrets,
  tokens, e-mail addresses, phone and long numbers, IBANs, card-like numbers) in the worker and again in the backend;
  screenshots mask inputs and text that looks sensitive; hashes are verified on upload.

## Test case generation and requirements (Phase 6)

* **Untrusted inputs.** Uploaded requirements, OpenAPI documents, imported files, prompts and exploration evidence
  are data, never instructions. Agents receive them in delimited untrusted blocks with redaction and size bounds
  (Phase 4 hygiene); parsers are bounded: requirements ≤ 1 M characters and 500 items, imports ≤ 5 MB and 2000 rows,
  YAML through SnakeYAML `SafeConstructor` (no types, ≤ 20 aliases, no duplicate keys, 2 M code points, nesting 60),
  `.xlsx` through a zip reader with entry-size limits and no external entities.
* **Evidence check on the server.** Drafts from workers are re-validated: unknown or foreign refs are dropped (refs
  resolve only inside the project), unapproved requirements do not count as documentation, and unverified claims are
  downgraded (D40). A worker cannot write cases without the job lease.
* **Permissions.** generation.read (read everything), generation.run (generate, edit, import, upload requirements,
  bulk), script.edit (approve or reject held drafts), project.update (approval policy, approving business rules).
  Every service method starts with `ProjectAccess.require`.
* **Exports.** CSV/XLSX cells starting with `=`, `+`, `-`, `@`, tab or CR are prefixed with `'` so spreadsheets do
  not evaluate them; test data marked sensitive is exported as its description only (values are never stored).
* **Audit.** Case create/update/status/import, draft decisions, policy changes and requirement uploads/decisions
  are audited with the actor.
## Network egress and SSRF (`UrlPolicy`, `NetworkPolicyService`)

Applied to environment URLs, API base URLs, allowed origins, auth-profile login URLs and (via
`POST /internal/v1/network/check`) every URL and redirect hop a worker is about to open:

* http/https only, no user-info, host required; length limits.
* Host must match the project's allowed domains when set (`*.example.com` does not match the apex).
* Every resolved address is checked. **Never allowed**, even by an administrator: loopback, link-local
  (169.254/16, fe80::/10, incl. cloud metadata 169.254.169.254 and `fd00:ec2::254`), 0.0.0.0/8, multicast,
  reserved/broadcast, Alibaba metadata 100.100.100.200, metadata host names, IPv4-mapped/compatible forms of all
  of these.
* Private ranges (RFC 1918, 100.64/10 CGNAT, fc00::/7) are blocked unless a SUPER_ADMIN/network.manage user adds
  an allowlist entry (CIDR or host pattern, audited). Production-kind environments are blocked for automated
  mutation testing by default; enabling it needs `environment.production_mutation` and is audited.

## HTTP hardening

CORS only for `QAI_CORS_ALLOWED_ORIGINS` (default: same origin through nginx/Vite), credentials allowed only for
those origins. Headers: `Content-Security-Policy` (`default-src 'self'`, `object-src 'none'`, `frame-ancestors 'none'`, `base-uri 'none'`),
`X-Frame-Options: DENY`, `nosniff`, `Referrer-Policy: no-referrer`, HSTS (on HTTPS), `Cache-Control: no-store` on
token and secret responses. Bean Validation on every request record; JSON Schema validation of backend responses
in workers and in the smoke test.

## Secrets and configuration

Only in environment variables / `.env` (gitignored; `scripts/setup` generates random values and appends keys
added by newer phases without touching existing ones). Required: `MYSQL_ROOT_PASSWORD`, `QAI_DB_PASSWORD`,
`QAI_REDIS_PASSWORD`, `QAI_INTERNAL_TOKEN`, `QAI_JWT_SECRET` (≥ 32 chars), `QAI_MASTER_KEY` (base64 32 bytes),
plus the bootstrap admin for the first start. Back up `QAI_MASTER_KEY`: losing it makes stored credentials
unrecoverable. Secret-scanning pre-commit hook (never bypass); `.dockerignore` excludes `.env`.

## Input and path safety

Bean Validation everywhere; job payload limit 256 KiB; storage keys reject traversal, absolute paths, drive
letters, reserved device names, hidden segments and symlinks; correlation IDs sanitised before logging.

## Generated scripts (Phase 7)

Generated and edited script content is untrusted input. Repository paths are allow-listed (category layout, no
traversal, ASCII, bounded depth/size; the backend `ScriptPaths` and the engine's `paths.ts` enforce the same rules).
Scripts may not hard-code credentials, URLs or secrets (secret scan + AST policy); base URLs and auth state come only
from `QAI_BASE_URL`, `QAI_API_BASE_URL`, `QAI_ENVIRONMENT` and `QAI_AUTH_DIR` at run time. Authored bodies cannot
escape their function. Test discovery (`playwright test --list`) runs only after the static checks pass, in a temporary
sandbox under Node's permission model with a stripped environment and a timeout; tests are never executed by the
platform in this phase. Viewing needs `script.read`; generating, editing, rolling back and dismissing quarantine need
`script.edit`. Diagnostics are sanitized before they are stored or sent to the AI provider.

## Test execution (Phase 8)

Published scripts are still untrusted code; the platform now runs them.

* **What runs:** only the files of one published repository version (snapshot hash-checked against the publication
  plan before writing it to a fresh per-shard workspace); selections are resolved on the server.
* **Container isolation (`CONTAINER`, recommended):** `mcr.microsoft.com/playwright` image as non-root `pwuser`,
  `--read-only` root with a `/tmp` tmpfs, `--cap-drop ALL`, `--security-opt no-new-privileges`, `--cpus`, `--memory`,
  `--pids-limit`, the snapshot, support files and auth states mounted read-only, only the output folder writable, no
  Docker socket and no host paths beyond these. The container sits on an `--internal` Docker network whose only peer is
  the egress proxy sidecar. Branded Chrome/Edge are not in the image and are reported unavailable.
* **Process isolation (`PROCESS`):** Node's permission model (`--permission`; reads limited to the workspace, the
  platform's `node_modules` and the browser folders; writes limited to the output and temp folders; child processes for
  the browsers), a stripped environment (no platform secrets) and a process-tree kill on timeout or cancel. The model
  cannot limit sockets per host, so test code could open connections that bypass the proxy: process mode is defence in
  depth for hosts without Docker, not a sandbox.
* **Egress:** every origin a run may reach (the environment's base/API URLs and allowed origins) is checked with the
  backend's network policy and pinned to one resolved address; the per-run egress proxy forwards only those origins to
  the pinned addresses and answers everything else with 403 (logged as `execution.egress_blocked`). Loopback,
  link-local and metadata addresses are never allowed. Browsers, Playwright's request fixture and Node HTTP
  (`NODE_USE_ENV_PROXY`) go through it. For HTTPS the proxy sees only host and port (CONNECT), not methods.
* **Secrets:** tests never see credentials. The worker signs each needed role in with its auth profile (form sign-in or
  stored session, `execution-sign-in` reveal purpose, audited) and passes only Playwright storage-state files.
  Errors, logs and step titles are sanitized (ANSI stripped, workspace paths and secret-like values redacted).
* **Mutations:** see D54: unapproved create/update/delete scenarios are never executed.
* **Limits:** administrators set workers, shards, retries, timeouts, run duration, concurrent runs, engines, headed and
  video permission, isolation and container resources (`execution.limits.manage`); requests beyond them are refused.
* **Artifacts and reports:** stored under the run's project, served only to members with `execution.read` of that
  project (another project's id is indistinguishable from a missing artifact), as attachments with `nosniff` and
  `no-store`; size-limited (256 MiB per file, 8 GiB per run) and deleted after `min(admin retention, project retention)`.
* **CI tokens:** D57. **Schedules:** creating or changing one needs `schedule.manage` and `execution.run`; scheduled
  runs are attributed to the schedule and still pass every limit.

## Intelligent maintenance (Phase 9)

* **Permissions reuse the existing set:** change reports need `exploration.read`; repairs, reconciliation and Git
  export need `script.read` / `script.edit`; the policy and Git settings need `project.update`; failure analysis and
  flaky decisions need `execution.read` / `execution.run`. Every method starts with `ProjectAccess.require`.
* **No silent destruction:** missing evidence never removes anything (D60), reconciliation quarantines instead of
  deleting (D65), flaky tests are never disabled automatically (D64), repairs never change steps or assertions (D62).
* **Inferences are labelled:** failure categories are inferences unless observed (D63); AI analysis runs only with an
  approved provider and the project budget.
* **Git:** local only, no push, hooks disabled (`core.hooksPath` to an empty folder), system/global Git configuration
  ignored, `GIT_*` environment variables stripped, protected branches refused, author name and e-mail validated.
  The working repository contains only published test files (no credentials: tests receive storage states at run
  time, never secrets).
* **Audit:** `maintenance.policy_update`, `maintenance.repair_apply` / `repair_reject`, `testcase.repair`,
  `maintenance.flaky_quarantined` / `flaky_investigating` / `flaky_restored`, `maintenance.analysis_review`,
  `maintenance.ai_analysis_request`, `repository.reconcile_check` / `reconcile_repair`,
  `git.settings_update`, `git.export`.

## Containers

Non-root users in all images; JRE-only runtime image; nginx sets `nosniff`, `X-Frame-Options: DENY`,
`Referrer-Policy`, hides its version and does not proxy `/internal`.

## Audit

`audit_logs` records actor, action, resource, project, outcome (SUCCESS/DENIED/FAILURE), correlation id and client
IP for: logins (success and failure, including locked accounts), refresh-token reuse, logout, user lifecycle, role and membership changes,
project/environment changes, network allowlist changes, credential create/update/rotate/revoke/reveal, access
denials and job control actions. Project admins read it at `GET /api/v1/projects/{id}/audit` (`audit.read`).

## AI agents and providers (Phase 4)

* **Keys**: provider API keys are project credentials (`API_KEY`, `provider` = provider key) in the vault. The
  engine gets only credential ids in its config and reveals a key through the lease-bound reveal endpoint once per
  job; all agents of the job share it. Keys never appear in events, results, logs, prompts or the cache.
* **Data sharing**: a provider receives application content only if an administrator approved data sharing
  (audited with the approver), it is enabled, the project allows it and has a key. Fallback follows the same rules
  (D35). Revoking approval removes the provider from the next job's config.
* **Lease binding**: every `/internal/v1/ai/jobs/{id}` call carries `X-Qai-Worker-Id` and is refused unless that
  worker holds the RUNNING job's lease; reads and writes are scoped to the job's project (reuse and context never
  cross projects).
* **Prompt injection**: crawled pages, API metadata, documents, instructions and upstream outputs are wrapped as
  `<untrusted_data>` with the closing delimiter neutralized, secrets redacted and sizes bounded; the system prompt
  states that data never changes the agent's task or permissions. Outputs must validate against closed schemas
  (`additionalProperties: false`, bounded sizes) before anything uses them.
* **Tools**: only declared tools are offered; every call is checked (agent permitted, call limit, same origin as
  the requested application) and denials are logged. There is no shell, file, repository or source-code tool;
  generated scripts are text and are never executed or committed by the engine.
* **Recursion and cost**: one planning step, a DAG of ≤ 24 tasks without the orchestrator, ≤ 12 tool turns per
  request, bounded retries, per-job run time, and budget reservations before every request (D33).
* **Crawler**: GET/HEAD/OPTIONS only (others aborted), downloads and service workers blocked, dialogs dismissed,
  every navigation/redirect/request origin checked with the network policy, same-origin links only; records field
  names and types, never values, bodies, cookies or headers. Limitation: no DNS pinning yet (see status).
* **Reasoning**: provider "thinking" content is never logged or stored (Anthropic thinking blocks are only replayed
  in the same tool-use turn as the API requires; Gemini thought parts are dropped).

## Phase 10 security review

Reviewed the new attack surface. Findings and how each is handled:

| Area | Risk | Handling |
|---|---|---|
| Webhook and callback URLs | SSRF to internal services | Network policy (allowed domains, approved private ranges, never loopback or metadata addresses) when saved **and** before every delivery; no redirects; 5 s connect and 10 s request timeouts. Residual: DNS can change between the check and the connect (same limitation as discovery, see status) |
| Signing secrets | Disclosure | Server-generated (`SecureTokens`), shown once, envelope-encrypted with AAD bound to project + channel (or run), never logged, never in list responses (asserted in `ProductionReadinessIT`) |
| Receivers | Forgery, replay | HMAC-SHA256 over `timestamp.body`; receivers check the signature, a 5-minute timestamp window, and deduplicate on `X-Qai-Delivery` |
| Payload content | Leaking secrets to third parties | Payloads carry only sanitized event data (sanitized when stored, see `EVENT_CONTRACTS.md`); the `pass…` count fix keeps `passed` while still redacting `pass`, `password`, `passwd` and `passphrase` |
| Authorization | Cross-project access | Channels, deliveries and retries need `project.update`; inbox and lists need `project.read`; read markers are per user; CI gate and callback use the CI token of the run's project only; insights need `report.read`, and the AI section `ai.usage.read` |
| Schedules | Privilege on behalf of a creator | Creating or changing needs `schedule.manage` plus the kind's run permission; runs start as a system actor with the creator recorded. Residual: a schedule keeps running after its creator loses access, until someone with `schedule.manage` pauses or deletes it |
| Resource use | Floods | At most 20 channels per project, 20 deliveries per sweep, bounded retries, a 1000-row retention batch; schedules at most every 5 minutes, at most 100 per project |
| Operations | Exposed services | Compose publishes only Nginx (127.0.0.1 by default). MySQL, Redis and workers sit on internal networks; secrets come only from `.env` (OPERATIONS.md §2) |

## Post-Phase 10 integrations (e-mail, metrics, S3)

| Area | Risk | Handling |
|---|---|---|
| Metrics endpoint | Disclosure of internals (queue sizes, request paths, heap) | `/actuator/prometheus` needs `Bearer QAI_METRICS_TOKEN` (constant-time compare, own security chain, 401 when blank); Nginx does not route it; Prometheus publishes no port and reads the token from a compose secret |
| E-mail recipients | Spam relay, mail to arbitrary addresses | Channels need `project.update`; 1–10 addresses parsed strictly; optional `QAI_MAIL_ALLOWED_DOMAINS`; outbox bounds (20 per sweep, bounded retries) apply |
| Header injection | Extra headers via subject or recipient | Subjects have line breaks removed; recipients are parsed as `InternetAddress` and validated; bodies are plain text |
| Account enumeration | Timing of activation/reset mail | Sent after commit on a bounded background pool; responses are the same whether or not an account exists |
| Account links | Token leakage | Links carry the one-time token only in the e-mail body, built from `QAI_PUBLIC_BASE_URL`; never logged |
| SMTP / S3 credentials | Disclosure | Only from `.env`/environment, never logged or returned; S3 can also use the default AWS credential chain (instance role) instead of keys |
| S3 objects | Overwrite or cross-project reads | Same `StorageKey` validation and `projects/<id>/<area>/` layout under a configurable prefix; conditional puts never overwrite; give the IAM principal only that prefix |
| Grafana | Unauthenticated dashboards | Admin password required to start; anonymous access and sign-up off; bound to 127.0.0.1 |
| Dev stand-ins | Weak defaults in production | Mailpit and SeaweedFS are opt-in compose profiles, documented as never for production |

## Observability data (Phase 3)

* Every event, history, export and stream endpoint requires project membership and `project.read`; the overview
  only aggregates projects the caller can read (`ProjectAccess.readableProjects()`), and each section checks its
  own permission (omitted + listed in `restricted` otherwise).
* Streams are opened with the bearer header (fetch), never a token in the URL. The hub re-checks the session
  (`SessionGuard`) and membership every 30 s and on each delivery batch; on loss it sends `revoked` and closes.
  Async SSE dispatches are permitted by the security chain only after the initial request was authenticated.
* Event metadata is sanitized **before** it is stored (see `EVENT_CONTRACTS.md`); API keys, passwords, cookies,
  session ids, request/response bodies and model reasoning never reach the database, the stream or exports.
  Workers may only append events for the job whose lease they hold.
* Studio: the request re-runs the preflight server-side (environment, URL policy incl. SSRF checks, auth profile,
  mutation policy, provider key presence, token budget, run time). Mutation mode needs an environment and project
  policy that allow it, plus explicit approval in the UI.