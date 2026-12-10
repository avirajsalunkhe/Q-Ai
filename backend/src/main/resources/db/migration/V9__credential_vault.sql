-- Q-AI V9 (Phase 2): credential vault. Envelope encryption: each secret is encrypted with its own data key
-- (AES-256-GCM); the data key is encrypted with the master key identified by encryption_key_id.
-- Credentials are never deleted while referenced; they are revoked. Access is recorded in audit_logs.
ALTER TABLE credentials
DROP CHECK ck_credentials_kind;

ALTER TABLE credentials
ADD COLUMN provider VARCHAR(64) NULL COMMENT 'e.g. AI provider name for API keys' AFTER kind,
ADD COLUMN data_key_ciphertext VARBINARY(512) NULL COMMENT 'Per-secret data key, encrypted with the master key' AFTER secret_ciphertext,
ADD COLUMN secret_hint VARCHAR(16) NULL COMMENT 'Masked hint (last 4 chars) for token-like secrets only' AFTER data_key_ciphertext,
ADD COLUMN secret_version INT NOT NULL DEFAULT 1 AFTER secret_hint,
ADD COLUMN status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' AFTER secret_version,
ADD COLUMN revoked_at DATETIME (6) NULL AFTER rotated_at,
ADD COLUMN created_by CHAR(36) NULL AFTER revoked_at,
ADD CONSTRAINT ck_credentials_kind CHECK (
  kind IN (
    'USERNAME_PASSWORD',
    'API_KEY',
    'API_TOKEN',
    'OAUTH_CLIENT',
    'STORAGE_STATE',
    'SERVICE_CREDENTIAL',
    'TOTP_SEED'
  )
),
ADD CONSTRAINT ck_credentials_status CHECK (status IN ('ACTIVE', 'REVOKED')),
ADD CONSTRAINT fk_credentials_created_by FOREIGN KEY (created_by) REFERENCES users (id) ON DELETE SET NULL;
