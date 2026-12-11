-- Phase 10 follow-up (approved dependency spring-boot-starter-mail): e-mail notification channels.
-- Additive: kind EMAIL stores its recipients as a mailto: URI in url and has no signing secret.
-- Rollback: redeploy the previous backend after deleting or disabling EMAIL channels (old code cannot send them).

ALTER TABLE notification_channels
  DROP CHECK ck_notification_channels_kind,
  MODIFY secret_ciphertext VARBINARY(256) NULL COMMENT 'Webhook HMAC signing secret, envelope-encrypted (vault keys); NULL for EMAIL',
  MODIFY secret_wrapped_key VARBINARY(256) NULL,
  MODIFY secret_key_id VARCHAR(64) NULL;

ALTER TABLE notification_channels
  ADD CONSTRAINT ck_notification_channels_kind CHECK (kind IN ('WEBHOOK', 'EMAIL')),
  ADD CONSTRAINT ck_notification_channels_secret CHECK (
    kind <> 'WEBHOOK' OR (secret_ciphertext IS NOT NULL AND secret_wrapped_key IS NOT NULL AND secret_key_id IS NOT NULL)
  );
