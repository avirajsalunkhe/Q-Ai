package com.qai.authentication.internal;

import com.qai.authentication.AuthService;
import com.qai.users.UserEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Ends sessions when an account changes. Runs synchronously inside the user-changing transaction, so the account
 * change and the revocation commit (or roll back) together.
 */
@Component
public class SessionRevocationListener {

    private static final Logger log = LoggerFactory.getLogger(
        SessionRevocationListener.class
    );

    private final AuthService auth;

    public SessionRevocationListener(AuthService auth) {
        this.auth = auth;
    }

    @EventListener
    public void onDeactivated(UserEvents.UserDeactivated event) {
        int n = auth.revokeAllSessions(
            event.userId(),
            null,
            "USER_DEACTIVATED"
        );
        log.info(
            "User deactivated: revoked {} session(s) of user={}",
            n,
            event.userId()
        );
    }

    @EventListener
    public void onPasswordChanged(UserEvents.PasswordChanged event) {
        int n = auth.revokeAllSessions(
            event.userId(),
            event.keepSessionId(),
            "PASSWORD_CHANGED"
        );
        log.info(
            "Password changed: revoked {} other session(s) of user={}",
            n,
            event.userId()
        );
    }
}
