package com.qai.authentication;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Platform authentication settings ({@code qai.auth.*}).
 *
 * @param jwtSecret HMAC key for access tokens, at least 32 bytes (QAI_JWT_SECRET). Never logged.
 * @param accessTokenTtl lifetime of an access token (short; they cannot be revoked individually, but every request
 *     also checks that the session is still active)
 * @param sessionIdleTimeout a session ends if it is not refreshed within this time
 * @param sessionAbsoluteTimeout a session ends this long after login, whatever the activity
 * @param maxSessionsPerUser oldest sessions are revoked beyond this number
 * @param refreshReuseGrace a refresh token presented again within this window (parallel tabs) is rejected without
 *     treating it as theft
 * @param cookieSecure Secure flag of auth cookies; only disable for plain-http local development
 */
@Validated
@ConfigurationProperties("qai.auth")
public record AuthProperties(
    @NotBlank
    @Size(min = 32, message = "must be at least 32 characters")
    String jwtSecret,
    @NotBlank String issuer,
    @NotNull Duration accessTokenTtl,
    @NotNull Duration sessionIdleTimeout,
    @NotNull Duration sessionAbsoluteTimeout,
    @Min(1) @Max(100) int maxSessionsPerUser,
    @NotNull Duration refreshReuseGrace,
    @Min(1) @Max(100) int lockAfterFailures,
    @NotNull Duration lockDuration,
    @Min(1) int loginAttemptsPerIpPerMinute,
    boolean cookieSecure,
    Bootstrap bootstrap
) {
    /** Optional first administrator, created at startup only when no user with this e-mail exists. */
    public record Bootstrap(String email, String password, String displayName) {
        public boolean configured() {
            return (
                email != null &&
                !email.isBlank() &&
                password != null &&
                !password.isBlank()
            );
        }
    }

    public AuthProperties {
        if (bootstrap == null) {
            bootstrap = new Bootstrap(null, null, null);
        }
    }
}
