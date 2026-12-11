# Known issues

Register of open defects, blockers and verification gaps, from the protocol audit of 2026-12-11 (AGENTS.md,
"Mandatory implementation, testing and phase completion protocol"). Requirement-level detail:
`docs/REQUIREMENT_TRACEABILITY.md`. Gate status: `docs/VERIFICATION_REPORT.md`.

Each entry: id, phases, what is wrong (with the place in the code), impact, and what resolves it.

## Blockers (need the owner)

| ID | Phases | Blocker | Resolution |
|---|---|---|---|
| B-01 | 3, 4, 6, 7, 9 | **No live AI provider has ever been configured**, so no AI feature has been verified against a real model: the 14 agents, the 9 design agents, script authoring, failure analysis, streaming, tool calling, instruction understanding, prompt-injection resistance and real token/cost accounting (49 requirements BLOCKED). The gateway, budgets, retries, fallback, DAG and persistence are verified with scripted adapters. | The owner approves a provider (Administration › AI providers: enable it and approve data sharing) and adds a project `API_KEY` credential for it, or sets the env-gated keys for `ai-engine/test/live-provider.test.ts`. Then rerun `scripts\verify.ps1 -Evidence` and the AI workflows. |
| B-02 | 1, 2, 3, 5, 6, 8, 10 | **No browser-driven end-to-end test of the React UI.** UI requirements (navigation, Studio, explorer, dashboards, forms, results views) are IMPLEMENTED, not VERIFIED: only typecheck, build and unit tests of `frontend/src/lib` helpers cover them, so a non-functional control would not be caught. | Build a Playwright UI suite that signs in to the running stack and drives each page against the real API (the platform already ships Playwright). This is the largest remaining verification task. |
| B-03 | 10 | GitHub Actions and GitLab CI examples (`docs/CI.md`) were parsed, never run in GitHub or GitLab. | Run them in a pipeline: needs a push to a remote with CI (owner's approval) and a reachable Q-AI instance. |
| B-05 | 1, 6 | Two tests skip on this machine, which the gate refuses: `LocalFileSystemStorageServiceTest#rejectsSymbolicLinksInsideTheTree` (Windows refuses symlink creation without Developer Mode) and `ai-engine/test/live-provider.test.ts` (needs a live provider key, B-01). The agent may not authorize skips for itself. | Enable Windows Developer Mode (Settings › System › For developers) or run the backend tests on Linux; for the provider test resolve B-01. Alternatively the owner may list a skip with its reason in `manifest.json` `authorizedSkips`. |
| B-04 | 10 | Benchmarks cover a small development dataset only (`docs/BENCHMARKS.md`); the numbers in that file are not traceable to a committed run output. | Seed a production-sized dataset and rerun `scripts/benchmark.mjs`, committing its raw output under `docs/verification/phase-10/runtime/`. |

## Open defects

| ID | Phase | Where | Defect | Impact |
|---|---|---|---|---|
| D-01 | 1 | `docs/DECISIONS.md:116` (D27) | Phase 1 asked for "REST APIs, WebSocket and Server-Sent Events"; only REST and SSE exist (D27 replaced WebSocket with SSE without the owner's sign-off). | Requirement P01-R007 FAILED. Owner decides: accept SSE (record the approval) or add WebSocket. |
| D-02 | 1 | `V3__orchestration_events_platform.sql:222` | Table `notifications` is never used; Phase 10 created `project_notifications` for the same purpose. | Violates "no duplicate tables" (P01-R081). Drop it in a new migration (expand-and-contract) after confirming it is empty. |
| D-03 | 1 | `V15__test_execution.sql:121` | `execution_artifacts` parallels the Phase 1 `artifacts` table. | Same rule; needs a design decision (merge or document the split). |
| D-04 | 1 | `AiPolicyService.java:222`, `AiBudgetService.java:120`, `DashboardService.java:272`, `GenerationService.java:685`, `AgentRuntimeService.java:603` | Modules read other modules' tables with raw SQL, which ArchUnit cannot see. | Module boundaries are weaker than the architecture test suggests. |
| D-05 | 2 | `ProjectPolicies.java:52`, `SettingsTab.tsx:199-226` | Project generation policy (require human review, max tests per request, allow self-healing) is editable but never read; Phase 6 uses `test_generation_policies`. | **Non-functional controls** (protocol §1). Wire them to the Phase 6 policy or remove them from the UI. |
| D-06 | 2 | `EnvironmentService.java:289`, `EnvironmentsTab.tsx:213` | "Require approval before each run" is saved and shown but never checked before a run. | **Non-functional control**; runs proceed without approval. |
| D-07 | 3 | `ai-engine/src/orchestrator/job.ts:116` | With several Studio browsers selected, only the first is used and the user is not told. | Silent reduction of the request. |
| D-08 | 3 | `ExplorerPage.tsx:315` | The module explorer has no module-specific execution action (spec item). | P03 requirement FAILED. |
| D-09 | 3 | `frontend/test/navigation.test.ts:21`, `ai-config.test.ts:89` | Test titles state other counts than they assert. | Cosmetic; misleading reports. |
| D-10 | 4 | `ai-engine/src/orchestrator/job.ts:885` | Per-agent tool-permission enforcement (allowed tool, call limit, same origin) has no test. | Security claim without evidence. |
| D-11 | 5 | `V12__application_knowledge_graph.sql:131` | Relation `DEPENDS_ON` is declared but never written; third-party dependencies exist only in the job report. | Knowledge graph incomplete. |
| D-12 | 5 | `automation-engine/src/discovery/explorer.ts:108` | Blocked actions and evidence collection are not live events, only counts. | Live log less detailed than specified. |
| D-13 | 7 | `automation-engine/src/scripts/render.ts:483` | Cases with an "expired session" precondition render as anonymous navigation. | Script does not test what its case says. |
| D-14 | 7 | `ScriptRunService.java:1402` | Folder-collision suffix applies to the colliding module only; its children keep the unsuffixed parent path. | Repository hierarchy can mix modules. |
| D-15 | 7 | — | Page objects are not generated (spec item; NOT_STARTED). | Requirement open. |
| D-16 | 8 | `ExecutionPages.tsx:786`, `components/charts.tsx:51` | Results dashboard folds timed-out and interrupted into Failed, has no executed count, merges skipped with not-run. | Results presentation differs from the spec (FAILED requirements). |
| D-17 | 8 | `ExecutionSelector.java:293` | Mutation runs need an approved environment and a test-data profile, but there is no approved-operations list or cleanup strategy. | Spec §10 only partly met. |
| D-18 | 8 | `ExecutionSelector.java:234` | REGRESSION with no case tagged `regression` runs the whole repository. Documented in the contract (`execution.schema.json:55`), not reported on the run. | Behaviour is documented; make it visible on the run. |
| D-19 | 8 | `automation-engine/src/execution/executor.ts:74` | Comment says choosing a remote-browser provider fails clearly; nothing can select one (interface unused). | Misleading comment. |
| D-20 | 8 | `automation-engine/src/execution/run.ts:313`, `run.ts:891-892`, `executor.ts:566-585` | Heartbeat and cleanup failures are swallowed without a log line. | Leftover containers or networks go unnoticed. |
| D-21 | 9 | `TestHealthService.java:596`, `ai-engine/src/agents/definitions.ts:305` | AI failure analysis can return only 5 of the 9 required categories. | P09 requirement partly met (and untested, B-01). |
| D-22 | 9 | `MaintenanceIT.java:444` | Git export assertions are skipped silently when Git is missing; the test still passes. | Possible silent skip (Git is installed here, so they ran). |
| D-23 | 10 | `CiExecutionController.java:55` | No pipeline metadata (commit, branch, pipeline id/URL) is accepted or stored. | P10 CI requirement partly met. |
| D-24 | 10 | `NotificationDispatcher.java:186` | Events recorded before a project's first notification sweep are never notified (accepted risk in docs). | First events of a new project can be missed. |

## Fixed in the 2026-12-11 protocol audit

| Defect | Fix | Evidence |
|---|---|---|
| A SIGKILLed automation worker on Linux left its `playwright test` runner, test worker and 6 browsers running (runner started detached, nothing tied it to the worker). | Parent watch: stdin pipe + preloaded module kills the runner's process group on EOF (`executor.ts`). | `execution-orphans.test.ts`; `docs/verification/phase-10/runtime/orphan-cleanup.md` (Linux 8 → 0 processes) |
| Backups: a manifest listing volume archives that were never written still passed `--verify` (bash and PowerShell); the bash container mode recorded archives the helper had written elsewhere. | Every archive must exist, be non-empty and be hash-listed; verification refuses an unhashed archive. | `docs/verification/phase-10/runtime/backup-restore.md` |
| Generation run history labelled rule-only runs "Rules + agents" when no AI provider was usable (rule output presented as AI output). | `GenerationRun.ai` reports what really ran; UI label from it. | `testcases.test.ts`, smoke generation step, `GenerationContractConformanceTest` |
| Studio "maximum token budget" was shown as a run cap but only limited each request's output. | Enforced as the run's token budget in `AiBudgetService`. | `AiOrchestrationIT#studioMaximumTokenBudgetCapsTheRunWithoutAPolicyBudget` |
| Pages answering 5xx/429 were classified MODIFIED and could trigger regeneration. | Classified UNCERTAIN, not verified, no script impact. | `ChangeClassifierTest#unavailablePagesAreUncertainAndNeverRegenerated` |
| A merged report without JSON or JUnit was announced as "HTML, JSON and JUnit"; oversized HTML files were dropped silently. | Missing parts are named in the event (WARN) and the job ends PARTIALLY_SUCCEEDED. | Code review; no failing merge is reproduced by a test yet |
| Integrations page showed CI/CD and e-mail as "Not available yet". | Listed as available with links to CI tokens and Notifications. | typecheck; UI not browser-tested (B-02) |
| Smoke test skipped sign-in and full-lifecycle checks with only a console line. | Recorded as failed checks in the results. | `scripts/smoke-test.mjs` |
| `/api/v1/system/info` reported `phase: 5` from a hard-coded literal. | Corrected to 10; the smoke test asserts it. | `phase-10/runtime/container-stack.md`, smoke "public system info" |
| Stale or false documentation (e-mail, container stack, AI failure-analysis coverage, similarity threshold, migration and decision ranges). | Corrected. | This audit |
