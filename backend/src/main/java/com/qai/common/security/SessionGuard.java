package com.qai.common.security;

import java.util.UUID;

/**
 * Answers whether a platform session is still usable (not revoked, not expired, user still active). Implemented by
 * the authentication module; long-lived responses such as event streams re-check it periodically so that logout,
 * deactivation and password changes also end open streams.
 */
public interface SessionGuard {
    boolean isActive(UUID sessionId, UUID userId);
}
