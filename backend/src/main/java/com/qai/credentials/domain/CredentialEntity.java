package com.qai.credentials.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;

/** A vault entry. The secret is only ever held encrypted; this entity never exposes it in toString. */
@Entity
@Table(name = "credentials")
public class CredentialEntity {

    public static final String ACTIVE = "ACTIVE";
    public static final String REVOKED = "REVOKED";

    @Id
    private UUID id;

    @Column(name = "project_id", nullable = false)
    private UUID projectId;

    @Column(name = "environment_id")
    private UUID environmentId;

    @Column(nullable = false, length = 200)
    private String name;

    @Column(nullable = false, length = 32)
    private String kind;

    @Column(length = 64)
    private String provider;

    @Column(length = 320)
    private String username;

    @Column(name = "secret_ciphertext", nullable = false, length = 300_000)
    private byte[] secretCiphertext;

    @Column(name = "data_key_ciphertext", length = 512)
    private byte[] dataKeyCiphertext;

    @Column(name = "secret_hint", length = 16)
    private String secretHint;

    @Column(name = "secret_version", nullable = false)
    private int secretVersion;

    @Column(nullable = false, length = 16)
    private String status;

    @Column(name = "encryption_key_id", nullable = false, length = 64)
    private String encryptionKeyId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "rotated_at")
    private Instant rotatedAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    @Column(name = "created_by")
    private UUID createdBy;

    @Version
    private Long version;

    protected CredentialEntity() {}

    public CredentialEntity(
        UUID id,
        UUID projectId,
        String kind,
        UUID createdBy,
        Instant now
    ) {
        this.id = id;
        this.projectId = projectId;
        this.kind = kind;
        this.status = ACTIVE;
        this.secretVersion = 0;
        this.createdBy = createdBy;
        this.createdAt = now;
        this.updatedAt = now;
    }

    /** Stores a newly sealed secret as the next secret version. */
    public void storeSecret(
        byte[] ciphertext,
        byte[] wrappedKey,
        String keyId,
        String hint,
        Instant now,
        boolean rotation
    ) {
        this.secretCiphertext = ciphertext;
        this.dataKeyCiphertext = wrappedKey;
        this.encryptionKeyId = keyId;
        this.secretHint = hint;
        this.updatedAt = now;
        if (rotation) {
            this.rotatedAt = now;
        }
    }

    public int nextSecretVersion() {
        return ++secretVersion;
    }

    public void revoke(Instant now) {
        this.status = REVOKED;
        this.revokedAt = now;
        this.updatedAt = now;
    }

    public boolean isActive() {
        return ACTIVE.equals(status);
    }

    public void setName(String name) {
        this.name = name;
    }

    public void setEnvironmentId(UUID environmentId) {
        this.environmentId = environmentId;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public void touch(Instant now) {
        this.updatedAt = now;
    }

    public UUID getId() {
        return id;
    }

    public UUID getProjectId() {
        return projectId;
    }

    public UUID getEnvironmentId() {
        return environmentId;
    }

    public String getName() {
        return name;
    }

    public String getKind() {
        return kind;
    }

    public String getProvider() {
        return provider;
    }

    public String getUsername() {
        return username;
    }

    public byte[] getSecretCiphertext() {
        return secretCiphertext;
    }

    public byte[] getDataKeyCiphertext() {
        return dataKeyCiphertext;
    }

    public String getSecretHint() {
        return secretHint;
    }

    public int getSecretVersion() {
        return secretVersion;
    }

    public String getStatus() {
        return status;
    }

    public String getEncryptionKeyId() {
        return encryptionKeyId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getRotatedAt() {
        return rotatedAt;
    }

    public Instant getRevokedAt() {
        return revokedAt;
    }

    public UUID getCreatedBy() {
        return createdBy;
    }

    public Long getVersion() {
        return version;
    }

    @Override
    public String toString() {
        return (
            "CredentialEntity[id=" +
            id +
            ", kind=" +
            kind +
            ", status=" +
            status +
            "]"
        );
    }
}
