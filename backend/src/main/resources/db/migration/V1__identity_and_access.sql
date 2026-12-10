-- Q-AI V1: identity and access control foundation.
-- Conventions (all migrations): InnoDB, utf8mb4, CHAR(36) lower-case UUID ids (UUIDv7 issued by the app),
-- DATETIME(6) columns hold UTC instants, optimistic-lock "version" columns on mutable aggregates.
-- Authentication/authorization behaviour is implemented in Phase 2; this migration only defines the tables.
CREATE TABLE users (
  id CHAR(36) NOT NULL,
  email VARCHAR(320) NOT NULL,
  display_name VARCHAR(200) NOT NULL,
  password_hash VARCHAR(255) NULL COMMENT 'Adaptive hash (e.g. bcrypt/argon2). NULL for SSO-only users. Never plaintext.',
  status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  last_login_at DATETIME (6) NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_users_email (email),
  CONSTRAINT ck_users_status CHECK (status IN ('ACTIVE', 'DISABLED', 'LOCKED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE roles (
  id CHAR(36) NOT NULL,
  code VARCHAR(64) NOT NULL COMMENT 'Stable code, e.g. PLATFORM_ADMIN, PROJECT_OWNER',
  name VARCHAR(200) NOT NULL,
  description VARCHAR(1000) NULL,
  scope VARCHAR(16) NOT NULL COMMENT 'GLOBAL roles go in user_roles; PROJECT roles go in project_members',
  is_system BOOLEAN NOT NULL DEFAULT FALSE,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_roles_code (code),
  CONSTRAINT ck_roles_scope CHECK (scope IN ('GLOBAL', 'PROJECT'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE permissions (
  id CHAR(36) NOT NULL,
  code VARCHAR(100) NOT NULL COMMENT 'Dotted permission, e.g. project.read, execution.run',
  description VARCHAR(1000) NULL,
  created_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_permissions_code (code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE user_roles (
  user_id CHAR(36) NOT NULL,
  role_id CHAR(36) NOT NULL,
  granted_at DATETIME (6) NOT NULL,
  granted_by CHAR(36) NULL,
  PRIMARY KEY (user_id, role_id),
  KEY ix_user_roles_role (role_id),
  CONSTRAINT fk_user_roles_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT fk_user_roles_role FOREIGN KEY (role_id) REFERENCES roles (id),
  CONSTRAINT fk_user_roles_granted_by FOREIGN KEY (granted_by) REFERENCES users (id) ON DELETE SET NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE role_permissions (
  role_id CHAR(36) NOT NULL,
  permission_id CHAR(36) NOT NULL,
  PRIMARY KEY (role_id, permission_id),
  KEY ix_role_permissions_permission (permission_id),
  CONSTRAINT fk_role_permissions_role FOREIGN KEY (role_id) REFERENCES roles (id) ON DELETE CASCADE,
  CONSTRAINT fk_role_permissions_permission FOREIGN KEY (permission_id) REFERENCES permissions (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
