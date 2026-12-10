package com.qai.users;

import java.time.Instant;
import java.util.UUID;

/** Public data shapes of the users module (contract: user.schema.json). Never contain password material. */
public final class UserViews {

    private UserViews() {}

    public record UserView(
        UUID id,
        String email,
        String displayName,
        String status,
        boolean mfaEnabled,
        Instant lastLoginAt,
        Instant activatedAt,
        Instant createdAt,
        Instant updatedAt
    ) {}

    /** A single-use link; the token inside is shown exactly once and only its hash is stored. */
    public record OneTimeLink(String url, Instant expiresAt) {}

    public record CreatedUser(UserView user, OneTimeLink activationLink) {}

    /** Login-relevant data for the authentication module. Contains the password hash: never serialise it. */
    public record LoginAccount(
        UUID id,
        String email,
        String status,
        String passwordHash,
        Instant lockedUntil,
        boolean mfaEnabled
    ) {
        @Override
        public String toString() {
            return "LoginAccount[id=" + id + ", status=" + status + "]";
        }
    }
}
