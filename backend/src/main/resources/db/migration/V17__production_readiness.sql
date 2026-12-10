-- Phase 10: production readiness. Additive (expand only): schedules gain kinds, one-time runs and a missed-occurrence
-- policy; notifications (in-app + signed webhooks) with a durable delivery outbox; CI run callbacks.

-- Schedules: EXECUTION (Phase 8) or EXPLORATION (re-exploration of an environment); recurring (cron) or one-time.
ALTER TABLE schedules
  MODIFY cron_expression VARCHAR(120) NULL COMMENT 'Recurring schedules; NULL for a one-time schedule',
  ADD COLUMN kind VARCHAR(16) NOT NULL DEFAULT 'EXECUTION' AFTER name,
  ADD COLUMN run_at DATETIME (6) NULL COMMENT 'One-time schedules: the single occurrence (UTC)' AFTER timezone,
  ADD COLUMN missed_policy VARCHAR(16) NOT NULL DEFAULT 'RUN_ONCE' AFTER run_at,
  ADD COLUMN missed_count INT NOT NULL DEFAULT 0 AFTER last_error,
  ADD COLUMN last_missed_at DATETIME (6) NULL AFTER missed_count,
  ADD CONSTRAINT ck_schedules_kind CHECK (kind IN ('EXECUTION', 'EXPLORATION')),
  ADD CONSTRAINT ck_schedules_missed CHECK (missed_policy IN ('RUN_ONCE', 'SKIP')),
  ADD CONSTRAINT ck_schedules_when CHECK (cron_expression IS NOT NULL OR run_at IS NOT NULL);

-- Notification channels: where project events are delivered (webhooks; in-app notifications need no channel).
CREATE TABLE notification_channels (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  name VARCHAR(100) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  url VARCHAR(2048) NOT NULL,
  topics JSON NOT NULL COMMENT 'Subscribed topics (NotificationTopic values)',
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  secret_ciphertext VARBINARY(256) NOT NULL COMMENT 'HMAC signing secret, envelope-encrypted (vault keys)',
  secret_wrapped_key VARBINARY(256) NOT NULL,
  secret_key_id VARCHAR(64) NOT NULL,
  last_delivery_at DATETIME (6) NULL,
  last_error VARCHAR(500) NULL,
  created_by VARCHAR(128) NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_notification_channels_project_id (project_id, id),
  UNIQUE KEY uk_notification_channels_name (project_id, name),
  CONSTRAINT ck_notification_channels_kind CHECK (kind IN ('WEBHOOK')),
  CONSTRAINT fk_notification_channels_project FOREIGN KEY (project_id) REFERENCES projects (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Durable outbox of deliveries (channel webhooks and CI callbacks). One delivery per target and event.
CREATE TABLE notification_deliveries (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  channel_id CHAR(36) NULL,
  callback_run_id CHAR(36) NULL COMMENT 'CI callback: the execution run it reports',
  target_key VARCHAR(80) NOT NULL COMMENT 'channel:{id} or callback:{runId}; with event_id the idempotency key',
  event_id CHAR(36) NOT NULL,
  topic VARCHAR(40) NOT NULL,
  url VARCHAR(2048) NOT NULL,
  payload JSON NOT NULL,
  state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  attempts INT NOT NULL DEFAULT 0,
  max_attempts INT NOT NULL DEFAULT 6,
  next_attempt_at DATETIME (6) NOT NULL,
  last_status INT NULL,
  last_error VARCHAR(500) NULL,
  created_at DATETIME (6) NOT NULL,
  delivered_at DATETIME (6) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_notification_deliveries_target_event (target_key, event_id),
  KEY ix_notification_deliveries_due (state, next_attempt_at),
  KEY ix_notification_deliveries_project (project_id, created_at),
  CONSTRAINT ck_notification_deliveries_state CHECK (state IN ('PENDING', 'RETRYING', 'DELIVERED', 'DEAD')),
  CONSTRAINT fk_notification_deliveries_channel FOREIGN KEY (project_id, channel_id) REFERENCES notification_channels (project_id, id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- In-app notifications (one per notable project event) and per-user read markers.
CREATE TABLE project_notifications (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  event_id CHAR(36) NOT NULL,
  sequence_number BIGINT NOT NULL,
  topic VARCHAR(40) NOT NULL,
  severity VARCHAR(8) NOT NULL,
  title VARCHAR(200) NOT NULL,
  body VARCHAR(2000) NOT NULL,
  link VARCHAR(500) NULL,
  created_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_project_notifications_event (project_id, event_id),
  KEY ix_project_notifications_seq (project_id, sequence_number),
  CONSTRAINT fk_project_notifications_project FOREIGN KEY (project_id) REFERENCES projects (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE notification_reads (
  project_id CHAR(36) NOT NULL,
  user_id CHAR(36) NOT NULL,
  last_read_sequence BIGINT NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  PRIMARY KEY (project_id, user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Per-project position in the event log already turned into notifications.
CREATE TABLE notification_cursors (
  project_id CHAR(36) NOT NULL,
  last_sequence BIGINT NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  PRIMARY KEY (project_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- CI callbacks requested when a run was started with a CI token (delivered when the run finishes).
CREATE TABLE ci_callbacks (
  run_id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  token_id CHAR(36) NOT NULL,
  url VARCHAR(2048) NOT NULL,
  secret_ciphertext VARBINARY(256) NOT NULL COMMENT 'HMAC key = SHA-256 (hex) of the CI token, envelope-encrypted',
  secret_wrapped_key VARBINARY(256) NOT NULL,
  secret_key_id VARCHAR(64) NOT NULL,
  created_at DATETIME (6) NOT NULL,
  queued_at DATETIME (6) NULL,
  PRIMARY KEY (run_id),
  KEY ix_ci_callbacks_pending (queued_at, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
