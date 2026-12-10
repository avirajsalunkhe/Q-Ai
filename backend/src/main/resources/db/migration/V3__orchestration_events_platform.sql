-- Q-AI V3: durable job control plane, worker registry, artifacts, events, transactional outbox, audit, notifications.
-- jobs is the single authoritative record of asynchronous work. Domain tables (exploration_jobs, generation_jobs,
-- execution_runs) share their primary key with jobs.id and hold only domain data; job state is never duplicated.
CREATE TABLE jobs (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NULL COMMENT 'NULL for system-scoped jobs',
  job_type VARCHAR(100) NOT NULL,
  queue VARCHAR(32) NOT NULL,
  state VARCHAR(24) NOT NULL,
  priority TINYINT NOT NULL DEFAULT 5,
  attempt INT NOT NULL DEFAULT 0 COMMENT 'Leases granted so far',
  max_attempts INT NOT NULL DEFAULT 3,
  idempotency_key VARCHAR(128) NULL,
  -- System jobs (project_id NULL) share one idempotency scope; NULL keys are not constrained.
  idempotency_scope CHAR(36) GENERATED ALWAYS AS (
    COALESCE(
      project_id,
      '00000000-0000-0000-0000-000000000000'
    )
  ) STORED,
  correlation_id VARCHAR(128) NOT NULL,
  payload JSON NOT NULL,
  result JSON NULL,
  checkpoint JSON NULL,
  progress JSON NULL,
  error JSON NULL,
  lease_owner VARCHAR(128) NULL,
  lease_expires_at DATETIME (6) NULL,
  cancel_requested BOOLEAN NOT NULL DEFAULT FALSE,
  pause_requested BOOLEAN NOT NULL DEFAULT FALSE,
  next_attempt_at DATETIME (6) NOT NULL COMMENT 'Earliest time the job may be dispatched/leased',
  last_dispatched_at DATETIME (6) NULL,
  dead_lettered_at DATETIME (6) NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  started_at DATETIME (6) NULL,
  finished_at DATETIME (6) NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_jobs_project_id (project_id, id),
  UNIQUE KEY uk_jobs_idempotency (idempotency_scope, job_type, idempotency_key),
  KEY ix_jobs_dispatch (state, next_attempt_at),
  KEY ix_jobs_lease (state, lease_expires_at),
  KEY ix_jobs_project_state (project_id, state, created_at),
  KEY ix_jobs_correlation (correlation_id),
  CONSTRAINT ck_jobs_state CHECK (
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
  CONSTRAINT ck_jobs_priority CHECK (priority BETWEEN 0 AND 9),
  CONSTRAINT ck_jobs_attempts CHECK (
    attempt >= 0
    AND max_attempts BETWEEN 1 AND 20
  ),
  CONSTRAINT fk_jobs_project FOREIGN KEY (project_id) REFERENCES projects (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE job_attempts (
  id CHAR(36) NOT NULL,
  job_id CHAR(36) NOT NULL,
  attempt_number INT NOT NULL,
  worker_id VARCHAR(128) NOT NULL,
  outcome VARCHAR(24) NOT NULL COMMENT 'RUNNING while the lease is held',
  error JSON NULL,
  started_at DATETIME (6) NOT NULL,
  finished_at DATETIME (6) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_job_attempts_number (job_id, attempt_number),
  KEY ix_job_attempts_worker (worker_id, started_at),
  CONSTRAINT ck_job_attempts_outcome CHECK (
    outcome IN (
      'RUNNING',
      'SUCCEEDED',
      'PARTIALLY_SUCCEEDED',
      'FAILED',
      'CANCELLED',
      'PAUSED',
      'LEASE_EXPIRED'
    )
  ),
  CONSTRAINT fk_job_attempts_job FOREIGN KEY (job_id) REFERENCES jobs (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE workers (
  id VARCHAR(128) NOT NULL COMMENT 'Worker-chosen id, ^[A-Za-z0-9._:-]{3,128}$',
  service VARCHAR(32) NOT NULL,
  queues JSON NOT NULL,
  concurrency INT NOT NULL,
  active_jobs INT NOT NULL DEFAULT 0,
  app_version VARCHAR(64) NOT NULL,
  hostname VARCHAR(255) NULL,
  status VARCHAR(16) NOT NULL,
  first_seen_at DATETIME (6) NOT NULL,
  last_heartbeat_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  KEY ix_workers_status (status, last_heartbeat_at),
  CONSTRAINT ck_workers_status CHECK (status IN ('ACTIVE', 'STALE'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE artifacts (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  job_id CHAR(36) NULL,
  kind VARCHAR(24) NOT NULL,
  storage_area VARCHAR(32) NOT NULL,
  storage_key VARCHAR(512) CHARACTER
  SET
    ascii NOT NULL COMMENT 'Validated relative key; physical path is derived by the storage service',
    content_type VARCHAR(127) NOT NULL,
    size_bytes BIGINT NOT NULL,
    sha256 CHAR(64) CHARACTER
  SET
    ascii NOT NULL,
    created_at DATETIME (6) NOT NULL,
    retention_until DATETIME (6) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_artifacts_project_id (project_id, id),
    UNIQUE KEY uk_artifacts_location (project_id, storage_area, storage_key),
    KEY ix_artifacts_job (project_id, job_id),
    KEY ix_artifacts_retention (retention_until),
    CONSTRAINT ck_artifacts_kind CHECK (
      kind IN (
        'SCREENSHOT',
        'VIDEO',
        'TRACE',
        'LOG',
        'DOM_SNAPSHOT',
        'REPORT',
        'SCRIPT',
        'MANIFEST',
        'OTHER'
      )
    ),
    CONSTRAINT ck_artifacts_area CHECK (
      storage_area IN (
        'TMP_GENERATION',
        'REPOSITORIES',
        'EVIDENCE',
        'EXECUTION_ARTIFACTS',
        'REPORTS',
        'QUARANTINE',
        'MANIFESTS'
      )
    ),
    CONSTRAINT ck_artifacts_size CHECK (size_bytes >= 0),
    CONSTRAINT fk_artifacts_project FOREIGN KEY (project_id) REFERENCES projects (id),
    CONSTRAINT fk_artifacts_job FOREIGN KEY (project_id, job_id) REFERENCES jobs (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE application_events (
  id CHAR(36) NOT NULL COMMENT 'eventId',
  event_type VARCHAR(100) NOT NULL,
  schema_version INT NOT NULL,
  project_id CHAR(36) NULL,
  job_id CHAR(36) NULL,
  source VARCHAR(64) NOT NULL,
  correlation_id VARCHAR(128) NOT NULL,
  payload JSON NOT NULL,
  occurred_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  KEY ix_application_events_project (project_id, occurred_at),
  KEY ix_application_events_type (event_type, occurred_at),
  KEY ix_application_events_job (job_id),
  KEY ix_application_events_correlation (correlation_id),
  CONSTRAINT fk_application_events_project FOREIGN KEY (project_id) REFERENCES projects (id),
  CONSTRAINT fk_application_events_job FOREIGN KEY (job_id) REFERENCES jobs (id) ON DELETE SET NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Transactional outbox: rows are written in the same transaction as the state change they announce and are
-- relayed to Redis Streams afterwards (at-least-once). Consumers de-duplicate on messageId/eventId.
CREATE TABLE outbox_events (
  id CHAR(36) NOT NULL COMMENT 'messageId',
  stream VARCHAR(128) NOT NULL,
  message_type VARCHAR(100) NOT NULL,
  aggregate_type VARCHAR(64) NOT NULL,
  aggregate_id VARCHAR(64) NOT NULL,
  payload JSON NOT NULL,
  correlation_id VARCHAR(128) NOT NULL,
  created_at DATETIME (6) NOT NULL,
  available_at DATETIME (6) NOT NULL COMMENT 'Next relay attempt (backoff after failures)',
  published_at DATETIME (6) NULL,
  attempts INT NOT NULL DEFAULT 0,
  last_error VARCHAR(1000) NULL,
  PRIMARY KEY (id),
  KEY ix_outbox_pending (published_at, available_at),
  KEY ix_outbox_aggregate (aggregate_type, aggregate_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Audit records outlive the resources they describe, so project_id/resource_id carry no foreign keys.
CREATE TABLE audit_logs (
  id CHAR(36) NOT NULL,
  occurred_at DATETIME (6) NOT NULL,
  actor_type VARCHAR(16) NOT NULL,
  actor_id VARCHAR(128) NOT NULL,
  action VARCHAR(100) NOT NULL,
  resource_type VARCHAR(64) NOT NULL,
  resource_id VARCHAR(64) NULL,
  project_id CHAR(36) NULL,
  outcome VARCHAR(16) NOT NULL,
  correlation_id VARCHAR(128) NOT NULL,
  client_ip VARCHAR(45) NULL,
  details JSON NULL,
  PRIMARY KEY (id),
  KEY ix_audit_logs_project (project_id, occurred_at),
  KEY ix_audit_logs_actor (actor_id, occurred_at),
  KEY ix_audit_logs_resource (resource_type, resource_id),
  KEY ix_audit_logs_occurred (occurred_at),
  CONSTRAINT ck_audit_logs_actor_type CHECK (
    actor_type IN ('USER', 'SYSTEM', 'WORKER', 'AGENT')
  ),
  CONSTRAINT ck_audit_logs_outcome CHECK (outcome IN ('SUCCESS', 'DENIED', 'FAILURE'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE notifications (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NULL,
  recipient_user_id CHAR(36) NOT NULL,
  channel VARCHAR(16) NOT NULL,
  category VARCHAR(64) NOT NULL,
  title VARCHAR(300) NOT NULL,
  body TEXT NULL,
  status VARCHAR(16) NOT NULL,
  correlation_id VARCHAR(128) NULL,
  created_at DATETIME (6) NOT NULL,
  sent_at DATETIME (6) NULL,
  read_at DATETIME (6) NULL,
  PRIMARY KEY (id),
  KEY ix_notifications_recipient (recipient_user_id, status, created_at),
  KEY ix_notifications_project (project_id, created_at),
  CONSTRAINT ck_notifications_channel CHECK (channel IN ('IN_APP', 'EMAIL', 'WEBHOOK')),
  CONSTRAINT ck_notifications_status CHECK (status IN ('PENDING', 'SENT', 'READ', 'FAILED')),
  CONSTRAINT fk_notifications_project FOREIGN KEY (project_id) REFERENCES projects (id) ON DELETE CASCADE,
  CONSTRAINT fk_notifications_recipient FOREIGN KEY (recipient_user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
