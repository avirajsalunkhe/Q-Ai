-- Q-AI V6: schedules, execution runs and per-script results.
CREATE TABLE schedules (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  environment_id CHAR(36) NOT NULL,
  name VARCHAR(200) NOT NULL,
  cron_expression VARCHAR(120) NOT NULL,
  timezone VARCHAR(64) NOT NULL COMMENT 'IANA zone used to evaluate the cron; next_run_at is stored in UTC',
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  target JSON NOT NULL COMMENT 'Selection of scripts/tags to execute',
  next_run_at DATETIME (6) NULL,
  last_run_at DATETIME (6) NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_schedules_project_id (project_id, id),
  UNIQUE KEY uk_schedules_name (project_id, name),
  KEY ix_schedules_due (enabled, next_run_at),
  CONSTRAINT fk_schedules_project FOREIGN KEY (project_id) REFERENCES projects (id),
  CONSTRAINT fk_schedules_environment FOREIGN KEY (project_id, environment_id) REFERENCES environments (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE execution_runs (
  id CHAR(36) NOT NULL COMMENT 'Shared primary key with jobs.id; state lives in jobs',
  project_id CHAR(36) NOT NULL,
  environment_id CHAR(36) NOT NULL,
  schedule_id CHAR(36) NULL,
  manifest_id CHAR(36) NULL,
  trigger_type VARCHAR(16) NOT NULL,
  total_count INT NOT NULL DEFAULT 0,
  passed_count INT NOT NULL DEFAULT 0,
  failed_count INT NOT NULL DEFAULT 0,
  skipped_count INT NOT NULL DEFAULT 0,
  flaky_count INT NOT NULL DEFAULT 0,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_execution_runs_project_id (project_id, id),
  KEY ix_execution_runs_environment (project_id, environment_id, created_at),
  KEY ix_execution_runs_schedule (project_id, schedule_id, created_at),
  CONSTRAINT ck_execution_runs_trigger CHECK (
    trigger_type IN ('MANUAL', 'SCHEDULE', 'API', 'CI')
  ),
  CONSTRAINT ck_execution_runs_counts CHECK (
    total_count >= 0
    AND passed_count >= 0
    AND failed_count >= 0
    AND skipped_count >= 0
    AND flaky_count >= 0
  ),
  CONSTRAINT fk_execution_runs_job FOREIGN KEY (project_id, id) REFERENCES jobs (project_id, id),
  CONSTRAINT fk_execution_runs_environment FOREIGN KEY (project_id, environment_id) REFERENCES environments (project_id, id),
  CONSTRAINT fk_execution_runs_schedule FOREIGN KEY (project_id, schedule_id) REFERENCES schedules (project_id, id),
  CONSTRAINT fk_execution_runs_manifest FOREIGN KEY (project_id, manifest_id) REFERENCES repository_manifests (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE execution_results (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  execution_run_id CHAR(36) NOT NULL,
  test_script_id CHAR(36) NOT NULL,
  test_script_version INT NULL,
  test_case_id CHAR(36) NULL,
  status VARCHAR(16) NOT NULL,
  attempt INT NOT NULL,
  duration_ms BIGINT NULL,
  error JSON NULL,
  artifact_ids JSON NULL,
  started_at DATETIME (6) NOT NULL,
  finished_at DATETIME (6) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_execution_results_attempt (execution_run_id, test_script_id, attempt),
  KEY ix_execution_results_run (project_id, execution_run_id, status),
  KEY ix_execution_results_script_history (project_id, test_script_id, started_at),
  CONSTRAINT ck_execution_results_status CHECK (
    status IN (
      'PASSED',
      'FAILED',
      'SKIPPED',
      'FLAKY',
      'ERROR',
      'TIMED_OUT'
    )
  ),
  CONSTRAINT ck_execution_results_attempt CHECK (attempt >= 1),
  CONSTRAINT fk_execution_results_run FOREIGN KEY (project_id, execution_run_id) REFERENCES execution_runs (project_id, id) ON DELETE CASCADE,
  CONSTRAINT fk_execution_results_script FOREIGN KEY (project_id, test_script_id) REFERENCES test_scripts (project_id, id),
  CONSTRAINT fk_execution_results_case FOREIGN KEY (project_id, test_case_id) REFERENCES test_cases (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
