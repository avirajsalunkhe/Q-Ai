-- Q-AI V2: projects (the isolation boundary), membership, environments, credentials, application model.
-- Project isolation: every project-scoped table has project_id NOT NULL. Child rows reference parents through
-- composite (project_id, id) foreign keys, so a row can never point at another project's data.
CREATE TABLE projects (
  id CHAR(36) NOT NULL,
  project_key VARCHAR(63) NOT NULL COMMENT 'URL-safe key, ^[a-z0-9][a-z0-9-]{1,62}$',
  name VARCHAR(200) NOT NULL,
  description TEXT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  created_by CHAR(36) NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_projects_key (project_key),
  CONSTRAINT ck_projects_status CHECK (status IN ('ACTIVE', 'ARCHIVED')),
  CONSTRAINT fk_projects_created_by FOREIGN KEY (created_by) REFERENCES users (id) ON DELETE SET NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE project_members (
  project_id CHAR(36) NOT NULL,
  user_id CHAR(36) NOT NULL,
  role_id CHAR(36) NOT NULL COMMENT 'Must be a PROJECT-scoped role (enforced by the application)',
  added_at DATETIME (6) NOT NULL,
  added_by CHAR(36) NULL,
  PRIMARY KEY (project_id, user_id),
  KEY ix_project_members_user (user_id),
  KEY ix_project_members_role (role_id),
  CONSTRAINT fk_project_members_project FOREIGN KEY (project_id) REFERENCES projects (id) ON DELETE CASCADE,
  CONSTRAINT fk_project_members_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT fk_project_members_role FOREIGN KEY (role_id) REFERENCES roles (id),
  CONSTRAINT fk_project_members_added_by FOREIGN KEY (added_by) REFERENCES users (id) ON DELETE SET NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE environments (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  env_key VARCHAR(63) NOT NULL,
  name VARCHAR(200) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  base_url VARCHAR(2048) NOT NULL,
  is_default BOOLEAN NOT NULL DEFAULT FALSE,
  -- At most one default environment per project: NULL rows are ignored by the unique index.
  default_project_id CHAR(36) GENERATED ALWAYS AS (IF (is_default, project_id, NULL)) STORED,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_environments_project_id (project_id, id),
  UNIQUE KEY uk_environments_key (project_id, env_key),
  UNIQUE KEY uk_environments_one_default (default_project_id),
  CONSTRAINT ck_environments_kind CHECK (kind IN ('DEV', 'QA', 'STAGING', 'PROD', 'OTHER')),
  CONSTRAINT fk_environments_project FOREIGN KEY (project_id) REFERENCES projects (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE credentials (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  environment_id CHAR(36) NULL COMMENT 'NULL = usable in every environment of the project',
  name VARCHAR(200) NOT NULL,
  kind VARCHAR(32) NOT NULL,
  username VARCHAR(320) NULL COMMENT 'Non-secret identifier only',
  secret_ciphertext VARBINARY(16384) NOT NULL COMMENT 'Envelope-encrypted secret (AES-GCM). Plaintext is never stored or logged.',
  encryption_key_id VARCHAR(64) NOT NULL COMMENT 'Identifies the key-encryption key, for rotation',
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  rotated_at DATETIME (6) NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_credentials_name (project_id, name),
  KEY ix_credentials_environment (project_id, environment_id),
  CONSTRAINT ck_credentials_kind CHECK (
    kind IN (
      'USERNAME_PASSWORD',
      'API_KEY',
      'OAUTH_CLIENT',
      'STORAGE_STATE',
      'TOTP_SEED'
    )
  ),
  CONSTRAINT fk_credentials_project FOREIGN KEY (project_id) REFERENCES projects (id),
  CONSTRAINT fk_credentials_environment FOREIGN KEY (project_id, environment_id) REFERENCES environments (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE application_modules (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  parent_module_id CHAR(36) NULL,
  module_key VARCHAR(63) NOT NULL,
  name VARCHAR(200) NOT NULL,
  description TEXT NULL,
  source VARCHAR(16) NOT NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_application_modules_project_id (project_id, id),
  UNIQUE KEY uk_application_modules_key (project_id, module_key),
  KEY ix_application_modules_parent (project_id, parent_module_id),
  CONSTRAINT ck_application_modules_source CHECK (source IN ('DISCOVERED', 'MANUAL')),
  CONSTRAINT fk_application_modules_project FOREIGN KEY (project_id) REFERENCES projects (id),
  CONSTRAINT fk_application_modules_parent FOREIGN KEY (project_id, parent_module_id) REFERENCES application_modules (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE application_pages (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  environment_id CHAR(36) NOT NULL,
  module_id CHAR(36) NULL,
  url VARCHAR(2048) NOT NULL,
  url_sha256 CHAR(64) CHARACTER
  SET
    ascii NOT NULL COMMENT 'SHA-256 of the normalized URL; long URLs cannot be indexed directly',
    title VARCHAR(500) NULL,
    first_seen_at DATETIME (6) NOT NULL,
    last_seen_at DATETIME (6) NOT NULL,
    created_at DATETIME (6) NOT NULL,
    updated_at DATETIME (6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_application_pages_project_id (project_id, id),
    UNIQUE KEY uk_application_pages_url (project_id, environment_id, url_sha256),
    KEY ix_application_pages_module (project_id, module_id),
    CONSTRAINT fk_application_pages_project FOREIGN KEY (project_id) REFERENCES projects (id),
    CONSTRAINT fk_application_pages_environment FOREIGN KEY (project_id, environment_id) REFERENCES environments (project_id, id),
    CONSTRAINT fk_application_pages_module FOREIGN KEY (project_id, module_id) REFERENCES application_modules (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
