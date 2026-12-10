package com.qai.users;

/**
 * Delivers self-service password-reset links (e-mail arrives with the notifications phase). When no delivery channel
 * is available, self-service requests are accepted (to avoid account enumeration) but no token is created; an
 * administrator issues a one-time link instead.
 */
public interface PasswordResetDelivery {
    boolean available();

    void deliver(String email, String link);
}
