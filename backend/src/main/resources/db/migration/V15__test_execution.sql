-- Phase 8: test execution engine and reporting.
-- Additive except for one constraint change: execution_runs.id no longer equals a job id (a run owns one job per
-- shard plus a report job), so fk_execution_runs_job is dropped. No earlier phase wrote execution rows.

ALTER TABLE execution_runs
  DROP FOREIGN KEY fk_execution_runs_job;

ALTER TABLE execution_runs
  ADD COLUMN state VARCHAR(24) NOT NULL DEFAULT 'QUEUED' AFTER trigger_type,
  ADD COLUMN mode VARCHAR(16) NOT NULL DEFAULT 'PROJECT' AFTER state,
  ADD COLUMN selection JSON NULL COMMENT 'ExecutionSelection as requested' AFTER mode,
  ADD COLUMN config JSON NULL COMMENT 'Resolved ExecutionConfig snapshot (immutable)' AFTER selection,
  ADD COLUMN isolation VARCHAR(16) NULL AFTER config,
  ADD COLUMN publication_number INT NOT NULL DEFAULT 0 COMMENT 'Repository version that runs' AFTER isolation,
  ADD COLUMN manifest_sha256 CHAR(64) CHARACTER SET ascii NULL AFTER publication_number,
  ADD COLUMN rerun_of CHAR(36) NULL AFTER manifest_sha256,
  ADD COLUMN shard_count INT NOT NULL DEFAULT 1 AFTER rerun_of,
  ADD COLUMN resolved JSON NULL COMMENT 'Server-side selection: files, tags, serial tags, roles' AFTER shard_count,
  ADD COLUMN counts JSON NULL COMMENT 'RunCounts (final outcomes)' AFTER flaky_count,
  ADD COLUMN browsers JSON NULL COMMENT 'BrowserCheck list reported by the shards' AFTER counts,
  ADD COLUMN blocked JSON NULL AFTER browsers,
  ADD COLUMN has_mutations BOOLEAN NOT NULL DEFAULT FALSE AFTER blocked,
  ADD COLUMN report_state VARCHAR(16) NOT NULL DEFAULT 'NONE' AFTER has_mutations,
  ADD COLUMN report_job_id CHAR(36) NULL AFTER report_state,
  ADD COLUMN error VARCHAR(2000) NULL AFTER report_job_id,
  ADD COLUMN requested_by VARCHAR(128) NULL AFTER error,
  ADD COLUMN idempotency_key VARCHAR(128) NULL AFTER requested_by,
  ADD COLUMN deadline_at DATETIME (6) NULL AFTER idempotency_key,
  ADD COLUMN started_at DATETIME (6) NULL AFTER deadline_at,
  ADD COLUMN finished_at DATETIME (6) NULL AFTER started_at,
  ADD COLUMN cancel_requested_at DATETIME (6) NULL AFTER finished_at,
  ADD COLUMN duration_ms BIGINT NULL AFTER cancel_requested_at,
  ADD COLUMN version BIGINT NOT NULL DEFAULT 0 AFTER updated_at,
  ADD UNIQUE KEY uk_execution_runs_idempotency (project_id, idempotency_key),
  ADD KEY ix_execution_runs_state (state, updated_at),
  ADD KEY ix_execution_runs_project_state (project_id, state),
  ADD CONSTRAINT ck_execution_runs_state CHECK (
    state IN ('QUEUED', 'PREPARING', 'RUNNING', 'CANCELLING', 'CANCELLED', 'COMPLETED', 'PARTIALLY_COMPLETED', 'FAILED')
  ),
  ADD CONSTRAINT ck_execution_runs_mode CHECK (
    mode IN ('CASES', 'SCRIPTS', 'MODULES', 'CATEGORY', 'PROJECT', 'SMOKE', 'REGRESSION', 'TAGS', 'RERUN_FAILED')
  ),
  ADD CONSTRAINT ck_execution_runs_report CHECK (report_state IN ('NONE', 'PENDING', 'READY', 'FAILED'));

CREATE TABLE execution_shards (
  run_id CHAR(36) NOT NULL,
  shard_index INT NOT NULL,
  project_id CHAR(36) NOT NULL,
  job_id CHAR(36) NULL,
  state VARCHAR(16) NOT NULL,
  attempt INT NOT NULL DEFAULT 0 COMMENT 'Job attempts that reached the context endpoint',
  worker_id VARCHAR(128) NULL,
  heartbeat_at DATETIME (6) NULL,
  tests INT NOT NULL DEFAULT 0,
  stopped_early BOOLEAN NOT NULL DEFAULT FALSE,
  error VARCHAR(2000) NULL,
  started_at DATETIME (6) NULL,
  finished_at DATETIME (6) NULL,
  updated_at DATETIME (6) NOT NULL,
  PRIMARY KEY (run_id, shard_index),
  KEY ix_execution_shards_job (job_id),
  KEY ix_execution_shards_state (state, updated_at),
  CONSTRAINT ck_execution_shards_state CHECK (
    state IN ('QUEUED', 'PREPARING', 'RUNNING', 'CANCELLING', 'CANCELLED', 'COMPLETED', 'FAILED')
  ),
  CONSTRAINT fk_execution_shards_run FOREIGN KEY (project_id, run_id) REFERENCES execution_runs (project_id, id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Final outcome of one test on one browser target (retries are rows of execution_results).
CREATE TABLE execution_tests (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  run_id CHAR(36) NOT NULL,
  test_key CHAR(64) CHARACTER SET ascii NOT NULL COMMENT 'SHA-256 of project + path + title path',
  shard_index INT NOT NULL DEFAULT 0,
  test_script_id CHAR(36) NULL,
  test_case_id CHAR(36) NULL,
  path VARCHAR(300) NOT NULL,
  title VARCHAR(1000) NOT NULL,
  project_name VARCHAR(64) NOT NULL,
  engine VARCHAR(16) NULL,
  device VARCHAR(16) NULL,
  module VARCHAR(300) NULL,
  category VARCHAR(24) NULL,
  outcome VARCHAR(16) NOT NULL,
  attempts INT NOT NULL DEFAULT 0,
  duration_ms BIGINT NULL,
  error JSON NULL,
  started_at DATETIME (6) NULL,
  finished_at DATETIME (6) NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_execution_tests_project_id (project_id, id),
  UNIQUE KEY uk_execution_tests_key (run_id, test_key),
  KEY ix_execution_tests_run (project_id, run_id, outcome),
  KEY ix_execution_tests_case (project_id, test_case_id, created_at),
  KEY ix_execution_tests_duration (project_id, path, project_name, created_at),
  KEY ix_execution_tests_created (project_id, created_at, outcome),
  CONSTRAINT ck_execution_tests_outcome CHECK (
    outcome IN ('PASSED', 'FAILED', 'SKIPPED', 'TIMED_OUT', 'INTERRUPTED', 'FLAKY', 'NOT_RUN')
  ),
  CONSTRAINT fk_execution_tests_run FOREIGN KEY (project_id, run_id) REFERENCES execution_runs (project_id, id) ON DELETE CASCADE,
  CONSTRAINT fk_execution_tests_script FOREIGN KEY (project_id, test_script_id) REFERENCES test_scripts (project_id, id),
  CONSTRAINT fk_execution_tests_case FOREIGN KEY (project_id, test_case_id) REFERENCES test_cases (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- execution_results now holds every attempt (retry) of an execution_tests row.
ALTER TABLE execution_results
  DROP INDEX uk_execution_results_attempt,
  DROP CHECK ck_execution_results_status;

ALTER TABLE execution_results
  ADD COLUMN execution_test_id CHAR(36) NULL AFTER execution_run_id,
  ADD UNIQUE KEY uk_execution_results_test_attempt (execution_test_id, attempt),
  ADD CONSTRAINT ck_execution_results_status CHECK (
    status IN ('PASSED', 'FAILED', 'SKIPPED', 'FLAKY', 'ERROR', 'TIMED_OUT', 'INTERRUPTED')
  ),
  ADD CONSTRAINT fk_execution_results_test FOREIGN KEY (project_id, execution_test_id) REFERENCES execution_tests (project_id, id) ON DELETE CASCADE;

CREATE TABLE execution_artifacts (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  run_id CHAR(36) NOT NULL,
  test_id CHAR(36) NULL,
  attempt_id CHAR(36) NULL,
  kind VARCHAR(16) NOT NULL,
  name VARCHAR(300) NOT NULL,
  storage_area VARCHAR(32) NOT NULL,
  storage_key VARCHAR(512) CHARACTER SET ascii NOT NULL,
  content_type VARCHAR(127) NOT NULL,
  size_bytes BIGINT NOT NULL,
  sha256 CHAR(64) CHARACTER SET ascii NOT NULL,
  created_at DATETIME (6) NOT NULL,
  expires_at DATETIME (6) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_execution_artifacts_project_id (project_id, id),
  UNIQUE KEY uk_execution_artifacts_location (project_id, storage_area, storage_key),
  KEY ix_execution_artifacts_run (project_id, run_id, kind),
  KEY ix_execution_artifacts_test (project_id, test_id),
  KEY ix_execution_artifacts_expiry (expires_at),
  CONSTRAINT ck_execution_artifacts_kind CHECK (
    kind IN ('SCREENSHOT', 'VIDEO', 'TRACE', 'LOG', 'REPORT_HTML', 'REPORT_JSON', 'REPORT_JUNIT', 'BLOB', 'OTHER')
  ),
  CONSTRAINT ck_execution_artifacts_area CHECK (storage_area IN ('EXECUTION_ARTIFACTS', 'REPORTS')),
  CONSTRAINT fk_execution_artifacts_run FOREIGN KEY (project_id, run_id) REFERENCES execution_runs (project_id, id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Administrator-defined resource limits; a single row (id = 1), defaults when absent.
CREATE TABLE execution_limits (
  id TINYINT NOT NULL,
  limits JSON NOT NULL,
  updated_by VARCHAR(128) NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  CONSTRAINT ck_execution_limits_single CHECK (id = 1)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Project-scoped CI/CD tokens: stored as SHA-256 only, allowed to start and read executions of their project.
CREATE TABLE ci_tokens (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  name VARCHAR(100) NOT NULL,
  prefix VARCHAR(16) CHARACTER SET ascii NOT NULL,
  token_sha256 CHAR(64) CHARACTER SET ascii NOT NULL,
  created_by VARCHAR(128) NULL,
  created_at DATETIME (6) NOT NULL,
  last_used_at DATETIME (6) NULL,
  expires_at DATETIME (6) NULL,
  revoked_at DATETIME (6) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ci_tokens_hash (token_sha256),
  UNIQUE KEY uk_ci_tokens_name (project_id, name),
  CONSTRAINT fk_ci_tokens_project FOREIGN KEY (project_id) REFERENCES projects (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

ALTER TABLE schedules
  ADD COLUMN config JSON NULL COMMENT 'ExecutionConfig for the runs it starts' AFTER target,
  ADD COLUMN created_by VARCHAR(128) NULL AFTER last_run_at,
  ADD COLUMN last_run_id CHAR(36) NULL AFTER created_by,
  ADD COLUMN last_error VARCHAR(500) NULL AFTER last_run_id;
