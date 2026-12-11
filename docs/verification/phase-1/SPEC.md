<!-- Requirement source for Phase 1: the phase prompt exactly as the owner gave it (session transcript). -->

# Q-AI — Phase 1: Core Architecture and Infrastructure

Act as a senior enterprise software architect, full-stack developer and DevOps engineer. Build the foundation of a completely new enterprise-grade AI-powered QA automation platform named **Q-AI**.

This is Phase 1 of a 10-phase implementation. Every subsequent phase must integrate into this architecture. Do not copy code or implementation from any existing QA automation project.

## 1. Technology stack

Use:

- React, TypeScript, Vite, Tailwind CSS and shadcn/ui.
- Java 21, Spring Boot 3.x, Maven and Spring Data JPA.
- MySQL 8 with Flyway migrations.
- Redis and Redis Streams for asynchronous processing.
- Node.js LTS, TypeScript and Playwright.
- REST APIs, WebSocket and Server-Sent Events.
- Docker Compose, Nginx and environment-based configuration.
- OpenAPI documentation.
- Local filesystem storage with an abstraction for future S3-compatible storage.

Use compatible, supported dependency versions and commit dependency lock files.

## 2. Root architecture

Create the following root directories:

- frontend/
- backend/
- ai-engine/
- automation-engine/
- packages/
- workspace/
- infrastructure/
- scripts/
- docs/

Create a modular monolith Spring Boot backend with clearly separated modules:

- common
- configuration
- authentication
- authorization
- users
- projects
- environments
- credentials
- ai
- agents
- orchestration
- discovery
- testcases
- testrepository
- generation
- execution
- reporting
- artifacts
- events
- audit
- scheduling
- notifications
- analytics
- maintenance

Use feature-based packaging with controllers, services, repositories, entities, DTOs and validators where appropriate.

Prevent circular dependencies between modules.

## 3. Shared contracts

Define versioned contracts for:

- Project
- Environment
- ApplicationModule
- ExplorationJob
- AgentTask
- Evidence
- TestCase
- TestScript
- GenerationJob
- ExecutionRun
- ExecutionResult
- Artifact
- ApplicationEvent
- AuditEvent
- ChangeSet

Use OpenAPI and JSON Schema to maintain consistent contracts between Java and TypeScript services.

Every entity must have a stable identifier. Use UTC timestamps, correlation IDs, project IDs and job IDs throughout the system.

Define explicit job states:

QUEUED, RUNNING, PAUSED, CANCELLING, CANCELLED, SUCCEEDED, PARTIALLY_SUCCEEDED, FAILED.

Define valid state transitions and prevent invalid transitions.

## 4. Database foundation

Create version-controlled Flyway migrations for foundational tables and extend them in subsequent phases.

Plan tables for:

- users, roles, permissions, user_roles, role_permissions
- projects, project_members, environments, credentials
- application_modules, application_pages
- exploration_jobs, exploration_evidence
- agent_tasks, agent_attempts, ai_usage
- test_cases, test_case_versions
- test_scripts, test_script_versions
- generation_jobs, generation_results
- execution_runs, execution_results
- artifacts, application_events, audit_logs
- change_sets, schedules, notifications
- repository_manifests, outbox_events

Add foreign keys, appropriate indexes, uniqueness constraints and project-level isolation.

Do not create duplicate tables for the same responsibility. Future phases must extend the existing schema using new migrations.

## 5. Asynchronous infrastructure

Implement a durable job abstraction using Redis Streams and MySQL-backed job records.

Support:

- Job submission and acknowledgement.
- Idempotency keys.
- Retry policies.
- Dead-letter handling.
- Worker heartbeat.
- Job leases and lease expiration.
- Cancellation tokens.
- Recovery after worker restart.
- Configurable concurrency.
- Transactional outbox for reliable event publishing.

MySQL must retain authoritative job state. Redis must not be the only source of job history.

## 6. Storage architecture

Implement a storage abstraction for:

- Temporary generation files.
- Active test repositories.
- Exploration evidence.
- Execution artifacts.
- Reports.
- Quarantined files.
- Version manifests.

Use atomic publication, path validation and project isolation. Never allow arbitrary user-provided filesystem paths.

Generated files must not be committed accidentally into the Q-AI application source repository.

## 7. Development infrastructure

Provide:

- docker-compose.yml
- .env.example
- Development and production configuration profiles.
- Health and readiness endpoints.
- Structured JSON logging.
- Central exception handling.
- Standard API error responses.
- Database migration startup.
- Service startup and shutdown scripts.
- Windows PowerShell and Linux setup instructions.

Never commit real API keys, passwords or authentication sessions.

## 8. Persistent architecture documentation

Create:

- AGENTS.md
- docs/ARCHITECTURE.md
- docs/PROJECT_STRUCTURE.md
- docs/DATABASE_SCHEMA.md
- docs/API_CONTRACTS.md
- docs/EVENT_CONTRACTS.md
- docs/SECURITY_MODEL.md
- docs/IMPLEMENTATION_STATUS.md
- docs/DECISIONS.md
- docs/PHASE_HANDOFF.md

These documents are mandatory sources of truth for subsequent phases.

## 9. Acceptance criteria

- Frontend, backend, MySQL and Redis start successfully.
- Flyway migrations execute successfully.
- Node.js worker services can communicate through defined contracts.
- Health endpoints work.
- Shared contracts compile and validate.
- No secrets are present in source code.
- Setup instructions are reproducible.

Do not implement future business modules prematurely. Create their boundaries and contracts only.

At completion, provide actual files created, architecture decisions, database migrations, commands executed, test results, unresolved issues and the exact handoff requirements for Phase 2.

Do not claim successful implementation without running the available verification commands.
