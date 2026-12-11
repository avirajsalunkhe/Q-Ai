<!-- Requirement source for Phase 8: the phase prompt exactly as the owner gave it (session transcript). -->

# Q-AI — Phase 8: Test Execution Engine and Reporting

Continue the existing Q-AI project.

Implement a secure, scalable Playwright execution system integrated with the published test repository, dashboard, asynchronous workers and live event infrastructure.

## 1. Execution modes

Support:

- Single test case.
- Single test script.
- Selected module.
- Multiple modules.
- Selected category.
- Entire project.
- Smoke suite.
- Regression suite.
- Tag-based execution.
- Failed-test rerun.
- Scheduled execution.
- CI/CD-triggered execution.

Resolve tests dynamically from published repository manifests and Playwright discovery.

Do not maintain a manually hard-coded module list.

## 2. Browser support

Support:

- Chromium.
- Firefox.
- WebKit.
- Chrome and Edge browser channels where installed and supported.
- Desktop viewport configurations.
- Mobile and tablet emulation.

Do not claim that WebKit execution is identical to testing on native Safari.

Design an adapter for future real-device and remote-browser providers.

## 3. Execution configuration

Allow users to configure:

- Environment.
- Browser projects.
- Test categories.
- Modules.
- Application role.
- Worker count.
- Retry count.
- Timeouts.
- Headless or headed mode.
- Screenshots.
- Video recording.
- Trace recording.
- Failure behavior.
- Test data profile.

Enforce administrator-defined resource limits.

## 4. Execution isolation

Run generated code in restricted execution workers or ephemeral containers.

Implement:

- Non-root execution.
- Restricted filesystem mounts.
- Project-specific workspaces.
- Read-only published script snapshots.
- CPU and memory limits.
- Process timeouts.
- Network allowlists.
- Secret injection limited to required credentials.
- Browser context isolation.
- Process cleanup.

Do not expose the Docker socket or host filesystem to generated tests.

## 5. Parallel execution

Implement bounded parallelism across independent tests, browsers and workers.

Respect explicit test dependencies and shared test data restrictions.

Support sharding and workload balancing.

Do not parallelize conflicting mutation scenarios.

## 6. Execution lifecycle

Support:

- Queued.
- Preparing.
- Running.
- Cancelling.
- Cancelled.
- Completed.
- Partially completed.
- Failed.

Persist execution state, heartbeat, worker identity, repository version and configuration snapshot.

Support graceful cancellation and recovery from worker crashes.

Only expose pause/resume where technically supported. Otherwise stop scheduling new tests and allow running tests to finish.

## 7. Real-time execution logs

Stream:

- Run initialization.
- Selected test inventory.
- Browser startup.
- Test start.
- Test step progress.
- Assertions.
- Sanitized errors.
- Retry events.
- Test completion.
- Artifact generation.
- Final summary.

Use a custom Playwright reporter to emit structured lifecycle events.

## 8. Reports and artifacts

Generate:

- Playwright HTML reports.
- JSON reports.
- JUnit XML reports.
- Screenshots.
- Videos.
- Trace files.
- Execution logs.
- Browser-wise summaries.
- Module-wise summaries.
- Category-wise summaries.

Store artifacts under the execution run ID.

Protect artifacts with project-scoped authorization and retention policies.

## 9. Results dashboard

Display:

- Total selected tests.
- Executed tests.
- Passed.
- Failed.
- Skipped.
- Timed out.
- Interrupted.
- Flaky.
- Duration.
- Retry count.
- Browser-specific results.
- Historical trends.

Keep retry attempts distinct from final test outcomes.

## 10. Mutation safety

Allow create, update and delete test scenarios only in explicitly approved environments.

Require isolated test data, approved operations and cleanup strategies.

Block unauthorized production mutations.

## 11. Acceptance criteria

Verify actual execution across Chromium, Firefox and WebKit using a controlled sample application.

Verify parallel execution, failed-test reruns, cancellation, worker recovery, artifact access control and accurate result aggregation.

Do not claim browser support without verifying the installed browser configuration.

Update documentation and handoff for Phase 9.
