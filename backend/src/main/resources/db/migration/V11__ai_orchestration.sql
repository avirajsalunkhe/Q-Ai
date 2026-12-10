-- Phase 4: multi-agent AI orchestration.
-- Additive only (expand step): new tables plus nullable/defaulted columns on agent_tasks.

-- Global AI provider catalogue, managed by administrators. Provider keys match the `provider` field of a
-- project's API_KEY credentials. A provider is only used when enabled AND approved for data sharing.
CREATE TABLE ai_providers (
  provider_key VARCHAR(64) NOT NULL,
  display_name VARCHAR(120) NOT NULL,
  adapter VARCHAR(16) NOT NULL COMMENT 'Wire protocol implemented by the AI engine',
  enabled BOOLEAN NOT NULL DEFAULT FALSE,
  data_sharing_approved BOOLEAN NOT NULL DEFAULT FALSE COMMENT 'Administrator approved sending project data to this provider',
  approved_by CHAR(36) NULL,
  approved_at DATETIME (6) NULL,
  max_concurrency INT NOT NULL DEFAULT 4,
  requests_per_minute INT NOT NULL DEFAULT 60,
  request_timeout_ms INT NOT NULL DEFAULT 120000,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (provider_key),
  CONSTRAINT ck_ai_providers_adapter CHECK (
    adapter IN ('ANTHROPIC', 'OPENAI', 'GEMINI')
  ),
  CONSTRAINT ck_ai_providers_limits CHECK (
    max_concurrency BETWEEN 1 AND 64
    AND requests_per_minute BETWEEN 1 AND 10000
    AND request_timeout_ms BETWEEN 1000 AND 900000
  ),
  CONSTRAINT ck_ai_providers_approval CHECK (
    data_sharing_approved = FALSE
    OR (
      approved_by IS NOT NULL
      AND approved_at IS NOT NULL
    )
  )
);

-- Models per provider with administrator-maintained prices (USD per million tokens). Nothing is hard-coded.
CREATE TABLE ai_models (
  id CHAR(36) NOT NULL,
  provider_key VARCHAR(64) NOT NULL,
  model_id VARCHAR(100) NOT NULL,
  tier VARCHAR(16) NOT NULL COMMENT 'FAST, BALANCED or DEEP: agents route by tier',
  input_usd_per_mtok DECIMAL(12, 6) NOT NULL,
  output_usd_per_mtok DECIMAL(12, 6) NOT NULL,
  cache_read_usd_per_mtok DECIMAL(12, 6) NULL,
  cache_write_usd_per_mtok DECIMAL(12, 6) NULL,
  max_output_tokens INT NOT NULL,
  context_window_tokens INT NOT NULL,
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ai_models_provider_model (provider_key, model_id),
  CONSTRAINT ck_ai_models_tier CHECK (tier IN ('FAST', 'BALANCED', 'DEEP')),
  CONSTRAINT ck_ai_models_prices CHECK (
    input_usd_per_mtok >= 0
    AND output_usd_per_mtok >= 0
    AND (
      cache_read_usd_per_mtok IS NULL
      OR cache_read_usd_per_mtok >= 0
    )
    AND (
      cache_write_usd_per_mtok IS NULL
      OR cache_write_usd_per_mtok >= 0
    )
  ),
  CONSTRAINT ck_ai_models_limits CHECK (
    max_output_tokens BETWEEN 1 AND 1000000
    AND context_window_tokens BETWEEN 1 AND 10000000
  ),
  CONSTRAINT fk_ai_models_provider FOREIGN KEY (provider_key) REFERENCES ai_providers (provider_key) ON DELETE CASCADE
);

-- Per-project AI policy. allowed_providers is ordered: the first is preferred, the rest are fallbacks
-- (only used when fallback_enabled and the provider is approved for data sharing).
CREATE TABLE project_ai_policies (
  project_id CHAR(36) NOT NULL,
  allowed_providers JSON NOT NULL,
  fallback_enabled BOOLEAN NOT NULL DEFAULT FALSE,
  job_token_budget BIGINT NULL,
  job_cost_budget_micros BIGINT NULL,
  max_parallel_agents INT NOT NULL DEFAULT 4,
  agent_overrides JSON NULL COMMENT 'Per agent type: enabled, tier, maxOutputTokens',
  updated_by CHAR(36) NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (project_id),
  CONSTRAINT ck_project_ai_policies_budgets CHECK (
    (
      job_token_budget IS NULL
      OR job_token_budget >= 0
    )
    AND (
      job_cost_budget_micros IS NULL
      OR job_cost_budget_micros >= 0
    )
    AND max_parallel_agents BETWEEN 1 AND 16
  ),
  CONSTRAINT fk_project_ai_policies_project FOREIGN KEY (project_id) REFERENCES projects (id) ON DELETE CASCADE
);

-- Budget reservations: a request reserves its worst-case cost before calling a provider and settles the
-- actual usage afterwards. Unsettled reservations older than the reservation TTL no longer count.
CREATE TABLE ai_budget_reservations (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  job_id CHAR(36) NOT NULL,
  provider VARCHAR(64) NOT NULL,
  model VARCHAR(100) NOT NULL,
  tokens BIGINT NOT NULL,
  cost_micros BIGINT NOT NULL,
  state VARCHAR(16) NOT NULL,
  created_at DATETIME (6) NOT NULL,
  settled_at DATETIME (6) NULL,
  PRIMARY KEY (id),
  KEY ix_ai_budget_reservations_project (project_id, state, created_at),
  KEY ix_ai_budget_reservations_job (job_id, state),
  CONSTRAINT ck_ai_budget_reservations_state CHECK (
    state IN ('RESERVED', 'SETTLED', 'RELEASED')
  ),
  CONSTRAINT ck_ai_budget_reservations_amounts CHECK (
    tokens >= 0
    AND cost_micros >= 0
  ),
  CONSTRAINT fk_ai_budget_reservations_project FOREIGN KEY (project_id) REFERENCES projects (id) ON DELETE CASCADE,
  CONSTRAINT fk_ai_budget_reservations_job FOREIGN KEY (job_id) REFERENCES jobs (id) ON DELETE CASCADE
);

-- Project-scoped cache of validated structured AI outputs, keyed by a SHA-256 of provider, model, prompt and
-- schema. Never shared across projects.
CREATE TABLE ai_response_cache (
  project_id CHAR(36) NOT NULL,
  cache_key CHAR(64) NOT NULL,
  provider VARCHAR(64) NOT NULL,
  model VARCHAR(100) NOT NULL,
  response JSON NOT NULL,
  input_tokens BIGINT NOT NULL DEFAULT 0,
  output_tokens BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME (6) NOT NULL,
  expires_at DATETIME (6) NOT NULL,
  PRIMARY KEY (project_id, cache_key),
  KEY ix_ai_response_cache_expiry (expires_at),
  CONSTRAINT fk_ai_response_cache_project FOREIGN KEY (project_id) REFERENCES projects (id) ON DELETE CASCADE
);

-- Task graph of an orchestration job (one row per node). task_key is the node id within the job.
ALTER TABLE agent_tasks
ADD COLUMN task_key VARCHAR(64) NULL AFTER job_id,
ADD COLUMN depends_on JSON NULL AFTER kind,
ADD COLUMN input_hash CHAR(64) NULL AFTER depends_on,
ADD COLUMN provider VARCHAR(64) NULL AFTER max_attempts,
ADD COLUMN model VARCHAR(100) NULL AFTER provider,
ADD COLUMN input_tokens BIGINT NOT NULL DEFAULT 0 AFTER model,
ADD COLUMN output_tokens BIGINT NOT NULL DEFAULT 0 AFTER input_tokens,
ADD COLUMN cost_micros BIGINT NOT NULL DEFAULT 0 AFTER output_tokens,
ADD COLUMN started_at DATETIME (6) NULL AFTER cost_micros,
ADD COLUMN finished_at DATETIME (6) NULL AFTER started_at,
ADD UNIQUE KEY uk_agent_tasks_job_key (job_id, task_key),
ADD KEY ix_agent_tasks_reuse (project_id, agent_type, input_hash, state);

ALTER TABLE agent_attempts
ADD COLUMN provider VARCHAR(64) NULL AFTER attempt_number;
