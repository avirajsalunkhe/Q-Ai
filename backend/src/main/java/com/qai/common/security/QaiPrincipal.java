package com.qai.common.security;

import java.util.Set;
import java.util.UUID;

/**
 * The authenticated platform user of the current request. Built by the authentication module from a verified
 * access token after checking that the session is still active.
 *
 * @param globalRoles codes of GLOBAL roles held (e.g. SUPER_ADMIN)
 */
public record QaiPrincipal(
    UUID userId,
    UUID sessionId,
    Set<String> globalRoles
) {
    public static final String SUPER_ADMIN = "SUPER_ADMIN";

    public QaiPrincipal {
        globalRoles = Set.copyOf(globalRoles);
    }

    public boolean isSuperAdmin() {
        return globalRoles.contains(SUPER_ADMIN);
    }
}
