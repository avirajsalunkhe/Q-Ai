<!-- Requirement source for Phase 4: the phase prompt exactly as the owner gave it (session transcript). -->

# Q-AI — Phase 4: Multi-Agent AI Orchestration Engine

Continue the existing Q-AI implementation. Preserve all infrastructure, security, frontend and event contracts.

Implement a provider-independent multi-agent AI engine inside ai-engine/, coordinated through the Spring Boot backend and existing asynchronous job infrastructure.

## 1. Unified AI gateway

Implement provider adapters for:

- Anthropic
- OpenAI
- Google Gemini

Allow future providers without changing agent business logic.

Support:

- Encrypted API key retrieval.
- Configurable model selection.
- Structured JSON outputs.
- Streaming where appropriate.
- Tool calling.
- Request timeouts.
- Rate-limit handling.
- Exponential backoff with jitter.
- Circuit breakers.
- Configurable fallback providers.
- Token accounting.
- Estimated cost accounting.
- Request deduplication.
- Response caching.
- Per-project and per-job budgets.

Fallback must respect administrator-approved data-sharing policies.

Do not hard-code model identifiers or provider prices. Make them configurable.

## 2. Specialized agents

Implement independently configurable agents:

1. Orchestrator Agent
2. Discovery Agent
3. UI Rendering Agent
4. UI Functionality Agent
5. API Analysis Agent
6. Integration Agent
7. Security Analysis Agent
8. Test Design Agent
9. Script Generation Agent
10. Validation Agent
11. Change Detection Agent
12. Failure Analysis Agent
13. Optimization Agent
14. Maintenance Agent

Each agent must have a defined input schema, output schema, allowed tools, responsibilities, resource limits and failure behavior.

Agents must not require individual API keys. Multiple agents may use the same configured AI provider.

## 3. Orchestration

Implement a directed acyclic task graph.

The orchestrator must:

- Understand user instructions.
- Identify requested test categories.
- Determine required agents.
- Create task dependencies.
- Schedule independent tasks concurrently.
- Pass validated outputs to dependent tasks.
- Avoid redundant agent calls.
- Handle partial failures.
- Support cancellation and recovery.
- Track task attempts.
- Produce a consolidated job result.

Do not allow unrestricted agent-to-agent conversations or infinite recursive planning.

## 4. Shared context

Create a shared evidence and context service.

Agents must reuse:

- Application maps.
- Page snapshots.
- Observed API metadata.
- Existing test cases.
- Module manifests.
- Previous generation results.
- Relevant change sets.

Provide only task-relevant context instead of sending the complete application evidence to every agent.

## 5. Performance optimization

Implement:

- Bounded parallelism.
- Provider-specific concurrency limits.
- Incremental evidence processing.
- Content-hash-based caching.
- Batched structured requests.
- Context compression.
- Deterministic preprocessing.
- Selective model routing.
- Reuse of unchanged outputs.

Prefer deterministic code for operations that do not require AI.

## 6. Agent security

Treat application content, DOM text, API responses and uploaded documents as untrusted data.

Prevent application content from overriding system instructions.

Agents must not:

- Access unauthorized projects.
- Execute arbitrary shell commands.
- Read unrelated files.
- Reveal credentials.
- Modify application source code.
- Perform unauthorized browser actions.
- Access unapproved external domains.
- Generate unbounded recursive tasks.

Validate every tool call against explicit permissions.

## 7. Monitoring

Integrate all agent lifecycle events with the existing live logs.

Record agent status, attempts, duration, provider, model, sanitized errors, token consumption and estimated cost.

Do not store or expose hidden model reasoning.

## 8. Acceptance criteria

Verify:

- Multiple agents can share one configured API key.
- Independent tasks execute concurrently.
- Dependent tasks wait for required outputs.
- Invalid AI outputs are rejected.
- Rate limits are respected.
- Budget exhaustion stops further AI requests safely.
- Worker restarts recover eligible jobs.
- Cancellation propagates to active tasks.
- No secrets appear in logs.

Use mocked provider tests and an optional explicitly configured live-provider smoke test.

Update documentation and handoff for Phase 5.
