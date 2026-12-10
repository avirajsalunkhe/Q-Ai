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
