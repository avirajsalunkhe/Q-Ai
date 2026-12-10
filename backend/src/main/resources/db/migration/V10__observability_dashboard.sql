-- Phase 3: central event log (project-scoped, ordered, replayable), worker capabilities, and the fields the
-- dashboard and module explorer need. Additive only: new tables, new nullable/defaulted columns.

-- Per-project event sequence. The row is locked by every append until commit, so per-project sequence numbers
-- are gap-free and become visible in order (a reader that saw N never later misses a row < N).
CREATE TABLE project_event_sequences (
  project_id CHAR(36) NOT NULL,
  last_sequence BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (project_id),
  CONSTRAINT fk_project_event_sequences_project FOREIGN KEY (project_id) REFERENCES projects (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Significant lifecycle events (contract: platform-event.schema.json). Metadata is sanitized before insert.
CREATE TABLE event_log (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  sequence_number BIGINT NOT NULL,
  event_type VARCHAR(100) NOT NULL,
  occurred_at DATETIME(6) NOT NULL,
  job_id CHAR(36) NULL,
  run_id CHAR(36) NULL COMMENT 'Execution run (shares the job id) or another run-like grouping',
  correlation_id VARCHAR(128) NULL,
  agent_id VARCHAR(100) NULL,
  module_name VARCHAR(200) NULL,
  stage VARCHAR(24) NOT NULL,
  severity VARCHAR(8) NOT NULL,
  message VARCHAR(2000) NOT NULL,
  metadata JSON NULL,
  progress_percent SMALLINT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_event_log_sequence (project_id, sequence_number),
  KEY ix_event_log_job (project_id, job_id, sequence_number),
  KEY ix_event_log_run (project_id, run_id, sequence_number),
  KEY ix_event_log_time (project_id, occurred_at),
  CONSTRAINT ck_event_log_severity CHECK (severity IN ('DEBUG', 'INFO', 'WARN', 'ERROR')),
  CONSTRAINT ck_event_log_stage CHECK (
    stage IN (
      'SYSTEM',
      'EXPLORATION',
      'AGENT_TASK',
      'AI_REQUEST',
      'TEST_DESIGN',
      'SCRIPT_GENERATION',
      'VALIDATION',
      'PUBLICATION',
      'EXECUTION'
    )
  ),
  CONSTRAINT ck_event_log_progress CHECK (progress_percent IS NULL OR progress_percent BETWEEN 0 AND 100),
  CONSTRAINT fk_event_log_project FOREIGN KEY (project_id) REFERENCES projects (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Job types a worker can handle (from its registry heartbeat). NULL = not advertised (older worker build).
ALTER TABLE workers
  ADD COLUMN job_types JSON NULL AFTER queues;

-- Test categories for dashboard grouping and generation targeting.
ALTER TABLE test_cases
  ADD COLUMN category VARCHAR(24) NULL AFTER priority,
  ADD KEY ix_test_cases_category (project_id, category),
  ADD CONSTRAINT ck_test_cases_category CHECK (
    category IS NULL
    OR category IN (
      'FUNCTIONAL',
      'SMOKE',
      'REGRESSION',
      'UI',
      'API',
      'ACCESSIBILITY',
      'PERFORMANCE',
      'SECURITY',
      'NEGATIVE',
      'BOUNDARY',
      'END_TO_END'
    )
  );

-- Browser of each result (browser-wise reporting).
ALTER TABLE execution_results
  ADD COLUMN browser VARCHAR(16) NULL AFTER status,
  ADD KEY ix_execution_results_browser (project_id, browser, status),
  ADD CONSTRAINT ck_execution_results_browser CHECK (browser IS NULL OR browser IN ('CHROMIUM', 'FIREFOX', 'WEBKIT'));

-- Module explorer: lifecycle, change detection and denormalized "last activity" stamps written by the engines.
ALTER TABLE application_modules
  ADD COLUMN status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' AFTER source,
  ADD COLUMN change_status VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN' AFTER status,
  ADD COLUMN last_explored_at DATETIME(6) NULL AFTER change_status,
  ADD COLUMN last_generated_at DATETIME(6) NULL AFTER last_explored_at,
  ADD COLUMN last_executed_at DATETIME(6) NULL AFTER last_generated_at,
  ADD COLUMN last_execution_status VARCHAR(16) NULL AFTER last_executed_at,
  ADD CONSTRAINT ck_application_modules_status CHECK (status IN ('ACTIVE', 'DEPRECATED', 'REMOVED')),
  ADD CONSTRAINT ck_application_modules_change CHECK (change_status IN ('UNKNOWN', 'UNCHANGED', 'CHANGED', 'NEW', 'REMOVED')),
  ADD CONSTRAINT ck_application_modules_last_exec CHECK (
    last_execution_status IS NULL
    OR last_execution_status IN ('PASSED', 'FAILED', 'SKIPPED', 'FLAKY', 'ERROR', 'TIMED_OUT')
  );
