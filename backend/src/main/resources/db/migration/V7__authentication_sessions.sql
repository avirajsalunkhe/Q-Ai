-- Q-AI V7 (Phase 2): authentication, sessions, refresh-token rotation, one-time user tokens.
-- Additive only: Phase 1 code keeps working against this schema.
-- Account lifecycle: PENDING until activated; lockout bookkeeping; MFA-ready columns (not enforced in Phase 2).
ALTER TABLE users
DROP CHECK ck_users_status;

ALTER TABLE users
ADD COLUMN failed_login_attempts INT NOT NULL DEFAULT 0 AFTER status,
ADD COLUMN locked_until DATETIME (6) NULL AFTER failed_login_attempts,
ADD COLUMN password_changed_at DATETIME (6) NULL AFTER locked_until,
ADD COLUMN activated_at DATETIME (6) NULL AFTER password_changed_at,
ADD COLUMN mfa_enabled BOOLEAN NOT NULL DEFAULT FALSE AFTER activated_at,
ADD COLUMN mfa_secret_ciphertext VARBINARY(1024) NULL COMMENT 'Reserved for a future second factor; encrypted by the credential vault' AFTER mfa_enabled,
ADD CONSTRAINT ck_users_status CHECK (
  status IN ('PENDING', 'ACTIVE', 'DISABLED', 'LOCKED')
),
ADD CONSTRAINT ck_users_failed_logins CHECK (failed_login_attempts >= 0);

-- One row per login. Access tokens carry the session id (sid) and are rejected once the session is revoked or
-- expired, so logout and deactivation take effect immediately.
CREATE TABLE user_sessions (
  id CHAR(36) NOT NULL,
  user_id CHAR(36) NOT NULL,
  created_at DATETIME (6) NOT NULL,
  last_refreshed_at DATETIME (6) NOT NULL,
  idle_expires_at DATETIME (6) NOT NULL COMMENT 'Session ends if not refreshed before this time',
  absolute_expires_at DATETIME (6) NOT NULL COMMENT 'Hard upper bound regardless of activity',
  revoked_at DATETIME (6) NULL,
  revoked_reason VARCHAR(32) NULL,
  client_ip VARCHAR(45) NULL,
  user_agent VARCHAR(255) NULL,
  PRIMARY KEY (id),
  KEY ix_user_sessions_user (user_id, revoked_at),
  CONSTRAINT fk_user_sessions_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Rotating refresh tokens. Only SHA-256 hashes are stored. A token is single-use: presenting a used token
-- (reuse) revokes the whole session (token family).
CREATE TABLE refresh_tokens (
  id CHAR(36) NOT NULL,
  session_id CHAR(36) NOT NULL,
  token_hash CHAR(64) CHARACTER
  SET
    ascii NOT NULL,
    created_at DATETIME (6) NOT NULL,
    expires_at DATETIME (6) NOT NULL,
    used_at DATETIME (6) NULL,
    replaced_by CHAR(36) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_refresh_tokens_hash (token_hash),
    KEY ix_refresh_tokens_session (session_id),
    CONSTRAINT fk_refresh_tokens_session FOREIGN KEY (session_id) REFERENCES user_sessions (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Single-use, expiring tokens for account activation and password reset (hash only).
CREATE TABLE user_tokens (
  id CHAR(36) NOT NULL,
  user_id CHAR(36) NOT NULL,
  purpose VARCHAR(16) NOT NULL,
  token_hash CHAR(64) CHARACTER
  SET
    ascii NOT NULL,
    created_at DATETIME (6) NOT NULL,
    expires_at DATETIME (6) NOT NULL,
    used_at DATETIME (6) NULL,
    created_by CHAR(36) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_tokens_hash (token_hash),
    KEY ix_user_tokens_user (user_id, purpose),
    CONSTRAINT ck_user_tokens_purpose CHECK (purpose IN ('ACTIVATION', 'PASSWORD_RESET')),
    CONSTRAINT fk_user_tokens_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT fk_user_tokens_created_by FOREIGN KEY (created_by) REFERENCES users (id) ON DELETE SET NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
