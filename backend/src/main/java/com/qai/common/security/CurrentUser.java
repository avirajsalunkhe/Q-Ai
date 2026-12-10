package com.qai.common.security;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import java.util.Optional;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/** Access to the authenticated user of the current request. */
public final class CurrentUser {

    private CurrentUser() {}

    public static Optional<QaiPrincipal> get() {
        Authentication auth =
            SecurityContextHolder.getContext().getAuthentication();
        if (
            auth != null &&
            auth.getPrincipal() instanceof QaiPrincipal principal
        ) {
            return Optional.of(principal);
        }
        return Optional.empty();
    }

    /** The current user, or 401 UNAUTHENTICATED. */
    public static QaiPrincipal require() {
        return get().orElseThrow(() ->
            new QaiException(
                ErrorCode.UNAUTHENTICATED,
                "Authentication required"
            )
        );
    }
}
