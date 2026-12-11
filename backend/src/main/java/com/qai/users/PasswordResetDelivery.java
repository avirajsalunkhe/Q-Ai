package com.qai.users;

/**
 * Delivers self-service password-reset links (e-mail, from the notifications module, when SMTP is configured). When
 * no delivery channel is available, self-service requests are accepted (to avoid account enumeration) but no token is created; an
 * administrator issues a one-time link instead.
 */
public interface PasswordResetDelivery {
    boolean available();

    /** Called inside the requesting transaction; implementations send only after it commits. */
    void deliver(String email, String link);
}
