-- Q-AI V8 (Phase 2): project settings and policies, environment configuration, application authentication
-- profiles, administrator-approved network allowlist. Additive only.
ALTER TABLE projects
ADD COLUMN application_name VARCHAR(200) NULL AFTER description,
ADD COLUMN application_description TEXT NULL AFTER application_name,
ADD COLUMN allowed_domains JSON NULL COMMENT 'Hostnames or *.suffix patterns that environments may target' AFTER application_description,
ADD COLUMN execution_policy JSON NULL AFTER allowed_domains,
ADD COLUMN generation_policy JSON NULL AFTER execution_policy,
ADD COLUMN artifact_retention_days INT NOT NULL DEFAULT 30 AFTER generation_policy,
ADD COLUMN ai_monthly_token_limit BIGINT NULL AFTER artifact_retention_days,
ADD COLUMN ai_monthly_cost_limit_usd DECIMAL(12, 2) NULL AFTER ai_monthly_token_limit,
ADD COLUMN archived_at DATETIME (6) NULL AFTER status,
ADD CONSTRAINT ck_projects_retention CHECK (artifact_retention_days BETWEEN 1 AND 3650),
ADD CONSTRAINT ck_projects_ai_tokens CHECK (
  ai_monthly_token_limit IS NULL
  OR ai_monthly_token_limit >= 0
),
ADD CONSTRAINT ck_projects_ai_cost CHECK (
  ai_monthly_cost_limit_usd IS NULL
  OR ai_monthly_cost_limit_usd >= 0
);

-- kind keeps the V2 codes: DEV, QA, STAGING, PROD, OTHER (shown as "Custom").
-- allow_mutation: automated mutation testing; the application forces FALSE for PROD unless a SUPER_ADMIN
-- explicitly enables it.
ALTER TABLE environments
ADD COLUMN api_base_url VARCHAR(2048) NULL AFTER base_url,
ADD COLUMN allowed_origins JSON NULL AFTER api_base_url,
ADD COLUMN variables JSON NULL COMMENT 'Non-secret variables only; secrets belong in credentials' AFTER allowed_origins,
ADD COLUMN execution_restrictions JSON NULL AFTER variables,
ADD COLUMN allow_mutation BOOLEAN NOT NULL DEFAULT FALSE AFTER execution_restrictions;

-- Composite key so project-scoped tables can reference a credential of the SAME project (FK below).
ALTER TABLE credentials
ADD UNIQUE KEY uk_credentials_project_id (project_id, id);

-- How a test run authenticates against the application under test. app_role is a role of the TESTED application
-- (e.g. "customer"), unrelated to Q-AI platform roles.
CREATE TABLE auth_profiles (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  environment_id CHAR(36) NOT NULL,
  name VARCHAR(200) NOT NULL,
  kind VARCHAR(32) NOT NULL,
  app_role VARCHAR(100) NULL,
  credential_id CHAR(36) NULL,
  login_url VARCHAR(2048) NULL,
  settings JSON NULL COMMENT 'Non-secret settings (selectors, header names)',
  requires_interaction BOOLEAN NOT NULL DEFAULT FALSE COMMENT 'MFA/CAPTCHA/manual login: runs pause for an authorized user',
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_auth_profiles_project_id (project_id, id),
  UNIQUE KEY uk_auth_profiles_name (project_id, environment_id, name),
  KEY ix_auth_profiles_credential (project_id, credential_id),
  CONSTRAINT ck_auth_profiles_kind CHECK (
    kind IN (
      'MANUAL_BROWSER',
      'USERNAME_PASSWORD',
      'COOKIE_SESSION',
      'TOKEN',
      'STORAGE_STATE'
    )
  ),
  CONSTRAINT fk_auth_profiles_project FOREIGN KEY (project_id) REFERENCES projects (id),
  CONSTRAINT fk_auth_profiles_environment FOREIGN KEY (project_id, environment_id) REFERENCES environments (project_id, id),
  CONSTRAINT fk_auth_profiles_credential FOREIGN KEY (project_id, credential_id) REFERENCES credentials (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Private/internal destinations are blocked by default (SSRF protection). An entry here, created by a
-- SUPER_ADMIN, explicitly approves a private CIDR range or hostname for QA environments.
CREATE TABLE network_allowlist (
  id CHAR(36) NOT NULL,
  kind VARCHAR(8) NOT NULL,
  value VARCHAR(255) NOT NULL,
  description VARCHAR(500) NULL,
  approved_by CHAR(36) NULL,
  created_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_network_allowlist_value (kind, value),
  CONSTRAINT ck_network_allowlist_kind CHECK (kind IN ('CIDR', 'HOST')),
  CONSTRAINT fk_network_allowlist_approved_by FOREIGN KEY (approved_by) REFERENCES users (id) ON DELETE SET NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
