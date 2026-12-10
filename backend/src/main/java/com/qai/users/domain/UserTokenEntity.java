package com.qai.users.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/** Single-use activation / password-reset token. Only the SHA-256 hash of the token value is stored. */
@Entity
@Table(name = "user_tokens")
public class UserTokenEntity {

    public enum Purpose {
        ACTIVATION,
        PASSWORD_RESET,
    }

    @Id
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Purpose purpose;

    @Column(
        name = "token_hash",
        nullable = false,
        length = 64,
        columnDefinition = "char(64)"
    )
    private String tokenHash;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "used_at")
    private Instant usedAt;

    @Column(name = "created_by")
    private UUID createdBy;

    protected UserTokenEntity() {}

    public UserTokenEntity(
        UUID id,
        UUID userId,
        Purpose purpose,
        String tokenHash,
        Instant createdAt,
        Instant expiresAt,
        UUID createdBy
    ) {
        this.id = id;
        this.userId = userId;
        this.purpose = purpose;
        this.tokenHash = tokenHash;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
        this.createdBy = createdBy;
    }

    public boolean isUsableAt(Instant now) {
        return usedAt == null && expiresAt.isAfter(now);
    }

    public void markUsed(Instant now) {
        this.usedAt = now;
    }

    public UUID getUserId() {
        return userId;
    }

    public Purpose getPurpose() {
        return purpose;
    }
}
