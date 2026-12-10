package com.qai.users.domain;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "users")
public class UserEntity {

    @Id
    private UUID id;

    @Column(nullable = false, length = 320)
    private String email;

    @Column(name = "display_name", nullable = false, length = 200)
    private String displayName;

    /** Argon2id hash in Spring's {id}-prefixed format; null until activation. Never logged or returned. */
    @Column(name = "password_hash")
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private UserStatus status;

    @Column(name = "failed_login_attempts", nullable = false)
    private int failedLoginAttempts;

    @Column(name = "locked_until")
    private Instant lockedUntil;

    @Column(name = "password_changed_at")
    private Instant passwordChangedAt;

    @Column(name = "activated_at")
    private Instant activatedAt;

    @Column(name = "mfa_enabled", nullable = false)
    private boolean mfaEnabled;

    @Column(name = "last_login_at")
    private Instant lastLoginAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    private Long version;

    protected UserEntity() {}

    public static UserEntity pending(
        UUID id,
        String email,
        String displayName,
        Instant now
    ) {
        UserEntity u = new UserEntity();
        u.id = id;
        u.email = email;
        u.displayName = displayName;
        u.status = UserStatus.PENDING;
        u.createdAt = now;
        u.updatedAt = now;
        return u;
    }

    public void activate(String passwordHash, Instant now) {
        if (status != UserStatus.PENDING) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Account is already activated"
            );
        }
        this.passwordHash = passwordHash;
        this.passwordChangedAt = now;
        this.activatedAt = now;
        this.status = UserStatus.ACTIVE;
        this.updatedAt = now;
    }

    public void changePassword(String passwordHash, Instant now) {
        this.passwordHash = passwordHash;
        this.passwordChangedAt = now;
        this.failedLoginAttempts = 0;
        this.lockedUntil = null;
        this.updatedAt = now;
    }

    public void deactivate(Instant now) {
        this.status = UserStatus.DISABLED;
        this.updatedAt = now;
    }

    /** DISABLED -> ACTIVE (or PENDING if the user never set a password). */
    public void reactivate(Instant now) {
        if (status != UserStatus.DISABLED && status != UserStatus.LOCKED) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Account is not disabled"
            );
        }
        this.status =
            passwordHash == null ? UserStatus.PENDING : UserStatus.ACTIVE;
        this.failedLoginAttempts = 0;
        this.lockedUntil = null;
        this.updatedAt = now;
    }

    public void recordLoginSuccess(Instant now) {
        this.failedLoginAttempts = 0;
        this.lockedUntil = null;
        this.lastLoginAt = now;
        this.updatedAt = now;
    }

    public void recordLoginFailure(
        int lockAfter,
        Instant lockUntil,
        Instant now
    ) {
        this.failedLoginAttempts++;
        if (failedLoginAttempts >= lockAfter) {
            this.lockedUntil = lockUntil;
        }
        this.updatedAt = now;
    }

    public void rename(String displayName, Instant now) {
        this.displayName = displayName;
        this.updatedAt = now;
    }

    public boolean isLockedAt(Instant now) {
        return lockedUntil != null && lockedUntil.isAfter(now);
    }

    public UUID getId() {
        return id;
    }

    public String getEmail() {
        return email;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public UserStatus getStatus() {
        return status;
    }

    public int getFailedLoginAttempts() {
        return failedLoginAttempts;
    }

    public Instant getLockedUntil() {
        return lockedUntil;
    }

    public boolean isMfaEnabled() {
        return mfaEnabled;
    }

    public Instant getLastLoginAt() {
        return lastLoginAt;
    }

    public Instant getActivatedAt() {
        return activatedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
