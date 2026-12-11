<!-- Requirement source for Phase 3: the phase prompt exactly as the owner gave it (session transcript). -->

# Q-AI — Phase 3: Frontend Dashboard and Observability

Continue the existing Q-AI repository. Read the architecture documents and Phase 2 handoff before making changes.

Build a professional, responsive enterprise QA dashboard using the existing React and TypeScript frontend.

## 1. Application navigation

Create the following navigation sections:

- Overview
- AI Studio
- Projects
- Application Explorer
- Test Cases
- Test Repository
- Test Execution
- Execution History
- Reports
- Live Logs
- AI Agents
- Schedules
- Analytics
- Integrations
- Settings
- Administration

Use permission-based navigation and project selection.

## 2. Overview dashboard

Display real backend metrics for:

- Total projects.
- Application modules.
- Test cases by category.
- Published scripts.
- Active exploration jobs.
- Active generation jobs.
- Active execution runs.
- Passed, failed, skipped and flaky tests.
- Browser-wise results.
- Test coverage indicators.
- AI token consumption and estimated cost.
- Recent activity.

Never display fabricated production statistics. Empty modules must display proper empty states.

## 3. AI Studio

Create the central AI test creation interface.

Inputs:

- Project.
- Environment.
- Application URL.
- Optional module name.
- Optional natural language prompt.
- Authentication profile.
- Test categories.
- Exploration depth.
- AI provider and model.
- Maximum token budget.
- Browser configuration.
- Execution policy.
- Read-only or explicitly approved mutation-testing mode.

Support URL-only automatic generation and detailed instruction-driven generation.

Create Start, Pause, Resume and Cancel controls, wired only to supported backend operations.

## 4. Module explorer

Create a hierarchical application module explorer.

Display:

- Parent and child modules.
- Discovered pages.
- Canonical URLs.
- Module status.
- Test counts.
- Script counts.
- Last exploration time.
- Last generation time.
- Last execution result.
- Available test categories.
- Change detection status.

Provide module-specific exploration, generation and execution actions.

## 5. Central event system

Implement a structured event envelope containing:

- eventId
- eventType
- timestamp
- projectId
- jobId
- runId
- correlationId
- agentId
- stage
- severity
- message
- sanitized metadata
- sequenceNumber

Persist significant lifecycle events in MySQL.

Stream events through WebSocket or SSE using authenticated and project-scoped subscriptions.

Support reconnection, event replay, pagination, deduplication and ordering.

## 6. Live logs interface

Build a real-time log viewer with:

- Timestamp.
- Severity.
- Agent name.
- Module name.
- Process stage.
- Event message.
- Progress indicators.
- Search.
- Filters.
- Auto-scroll toggle.
- Expandable sanitized metadata.
- Downloadable logs.
- Job and run selection.

Display events for exploration, agent tasks, AI requests, test design, script generation, validation, publication and execution.

Do not expose API keys, passwords, session cookies, sensitive request bodies or private model reasoning.

Show observable actions and concise decision summaries.

## 7. Agent monitoring screen

Display agent status, current task, duration, retry count, queue state, token usage and last activity.

Use real backend data and explicitly label unavailable metrics.

## 8. UI quality

Implement:

- Light and dark themes.
- Responsive layouts.
- Accessible controls.
- Loading and error states.
- Confirmation dialogs for destructive actions.
- Reusable data tables.
- Pagination.
- Toast notifications.
- Keyboard navigation.

## 9. Acceptance criteria

Verify authenticated navigation, project isolation, real-time event streaming, reconnect behavior, event ordering and secret redaction.

Do not implement fake AI agents or simulate completed jobs as real functionality.

Update documentation and handoff for Phase 4.
