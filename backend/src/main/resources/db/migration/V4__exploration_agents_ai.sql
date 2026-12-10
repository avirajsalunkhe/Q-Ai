-- Q-AI V4: exploration, agent tasks and AI usage accounting (behaviour arrives in later phases).
CREATE TABLE exploration_jobs (
  id CHAR(36) NOT NULL COMMENT 'Shared primary key with jobs.id; state lives in jobs',
  project_id CHAR(36) NOT NULL,
  environment_id CHAR(36) NOT NULL,
  start_url VARCHAR(2048) NOT NULL,
  scope JSON NOT NULL,
  stats JSON NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_exploration_jobs_project_id (project_id, id),
  KEY ix_exploration_jobs_environment (project_id, environment_id, created_at),
  CONSTRAINT fk_exploration_jobs_job FOREIGN KEY (project_id, id) REFERENCES jobs (project_id, id),
  CONSTRAINT fk_exploration_jobs_environment FOREIGN KEY (project_id, environment_id) REFERENCES environments (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE exploration_evidence (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  exploration_job_id CHAR(36) NOT NULL,
  page_id CHAR(36) NULL,
  artifact_id CHAR(36) NULL,
  kind VARCHAR(24) NOT NULL,
  summary TEXT NULL,
  captured_at DATETIME (6) NOT NULL,
  correlation_id VARCHAR(128) NOT NULL,
  PRIMARY KEY (id),
  KEY ix_exploration_evidence_job (project_id, exploration_job_id, captured_at),
  KEY ix_exploration_evidence_page (project_id, page_id),
  CONSTRAINT ck_exploration_evidence_kind CHECK (
    kind IN (
      'SCREENSHOT',
      'DOM_SNAPSHOT',
      'ACCESSIBILITY_TREE',
      'NETWORK_LOG',
      'CONSOLE_LOG',
      'TRACE',
      'NOTE'
    )
  ),
  CONSTRAINT fk_exploration_evidence_job FOREIGN KEY (project_id, exploration_job_id) REFERENCES exploration_jobs (project_id, id) ON DELETE CASCADE,
  CONSTRAINT fk_exploration_evidence_page FOREIGN KEY (project_id, page_id) REFERENCES application_pages (project_id, id),
  CONSTRAINT fk_exploration_evidence_artifact FOREIGN KEY (project_id, artifact_id) REFERENCES artifacts (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE agent_tasks (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  job_id CHAR(36) NOT NULL COMMENT 'Parent orchestration job',
  parent_task_id CHAR(36) NULL,
  agent_type VARCHAR(64) NOT NULL,
  kind VARCHAR(64) NOT NULL,
  state VARCHAR(24) NOT NULL,
  input JSON NULL,
  output JSON NULL,
  error JSON NULL,
  attempt INT NOT NULL DEFAULT 0,
  max_attempts INT NOT NULL DEFAULT 3,
  correlation_id VARCHAR(128) NOT NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_agent_tasks_project_id (project_id, id),
  KEY ix_agent_tasks_job (project_id, job_id, state),
  KEY ix_agent_tasks_parent (project_id, parent_task_id),
  CONSTRAINT ck_agent_tasks_state CHECK (
    state IN (
      'QUEUED',
      'RUNNING',
      'PAUSED',
      'CANCELLING',
      'CANCELLED',
      'SUCCEEDED',
      'PARTIALLY_SUCCEEDED',
      'FAILED'
    )
  ),
  CONSTRAINT ck_agent_tasks_attempts CHECK (
    attempt >= 0
    AND max_attempts BETWEEN 1 AND 20
  ),
  CONSTRAINT fk_agent_tasks_job FOREIGN KEY (project_id, job_id) REFERENCES jobs (project_id, id),
  CONSTRAINT fk_agent_tasks_parent FOREIGN KEY (project_id, parent_task_id) REFERENCES agent_tasks (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE agent_attempts (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  agent_task_id CHAR(36) NOT NULL,
  attempt_number INT NOT NULL,
  model VARCHAR(100) NULL,
  outcome VARCHAR(24) NOT NULL,
  error JSON NULL,
  prompt_artifact_id CHAR(36) NULL,
  response_artifact_id CHAR(36) NULL,
  started_at DATETIME (6) NOT NULL,
  finished_at DATETIME (6) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_agent_attempts_project_id (project_id, id),
  UNIQUE KEY uk_agent_attempts_number (agent_task_id, attempt_number),
  CONSTRAINT ck_agent_attempts_outcome CHECK (
    outcome IN (
      'RUNNING',
      'SUCCEEDED',
      'PARTIALLY_SUCCEEDED',
      'FAILED',
      'CANCELLED'
    )
  ),
  CONSTRAINT fk_agent_attempts_task FOREIGN KEY (project_id, agent_task_id) REFERENCES agent_tasks (project_id, id) ON DELETE CASCADE,
  CONSTRAINT fk_agent_attempts_prompt FOREIGN KEY (project_id, prompt_artifact_id) REFERENCES artifacts (project_id, id),
  CONSTRAINT fk_agent_attempts_response FOREIGN KEY (project_id, response_artifact_id) REFERENCES artifacts (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE ai_usage (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NULL,
  job_id CHAR(36) NULL,
  agent_attempt_id CHAR(36) NULL,
  provider VARCHAR(64) NOT NULL,
  model VARCHAR(100) NOT NULL,
  input_tokens BIGINT NOT NULL DEFAULT 0,
  output_tokens BIGINT NOT NULL DEFAULT 0,
  cache_read_tokens BIGINT NOT NULL DEFAULT 0,
  cache_write_tokens BIGINT NOT NULL DEFAULT 0,
  cost_micros BIGINT NULL COMMENT 'Estimated cost in millionths of USD',
  latency_ms INT NULL,
  correlation_id VARCHAR(128) NOT NULL,
  occurred_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  KEY ix_ai_usage_project (project_id, occurred_at),
  KEY ix_ai_usage_model (provider, model, occurred_at),
  KEY ix_ai_usage_job (job_id),
  CONSTRAINT ck_ai_usage_tokens CHECK (
    input_tokens >= 0
    AND output_tokens >= 0
    AND cache_read_tokens >= 0
    AND cache_write_tokens >= 0
  ),
  CONSTRAINT fk_ai_usage_project FOREIGN KEY (project_id) REFERENCES projects (id),
  CONSTRAINT fk_ai_usage_job FOREIGN KEY (job_id) REFERENCES jobs (id) ON DELETE SET NULL,
  CONSTRAINT fk_ai_usage_attempt FOREIGN KEY (agent_attempt_id) REFERENCES agent_attempts (id) ON DELETE SET NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
