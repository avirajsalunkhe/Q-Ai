package com.qai.users;

import java.util.UUID;

/**
 * In-process events published inside the user-changing transaction. The authentication module listens and revokes
 * sessions, so deactivation and password resets take effect immediately.
 */
public final class UserEvents {

    private UserEvents() {}

    /** All sessions of the user must end. */
    public record UserDeactivated(UUID userId) {}

    /** The password changed; every session except {@code keepSessionId} (nullable) must end. */
    public record PasswordChanged(UUID userId, UUID keepSessionId) {}
}
