package com.qai.authentication.web;

import com.qai.authentication.AuthProperties;
import com.qai.authentication.AuthService;
import com.qai.authentication.AuthService.ClientInfo;
import com.qai.authentication.AuthService.SessionInfo;
import com.qai.authentication.AuthService.Tokens;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.security.CurrentUser;
import com.qai.common.security.QaiPrincipal;
import com.qai.common.security.SecureTokens;
import com.qai.users.UserViews.UserView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Platform sign-in. The access token is returned in the body (clients keep it in memory and send it as
 * {@code Authorization: Bearer}); the refresh token is only ever an HttpOnly, Secure, SameSite=Strict cookie
 * scoped to {@code /api/v1/auth}. Refresh and logout additionally require the double-submit CSRF token: the value
 * of the readable {@code qai_csrf} cookie echoed in the {@code X-CSRF-Token} header.
 */
@RestController
@RequestMapping("/api/v1/auth")
@Tag(name = "Authentication")
public class AuthController {

    public static final String REFRESH_COOKIE = "qai_refresh";
    public static final String CSRF_COOKIE = "qai_csrf";
    public static final String CSRF_HEADER = "X-CSRF-Token";
    private static final String REFRESH_PATH = "/api/v1/auth";

    public record LoginRequest(
        @NotBlank @Email @Size(max = 320) String email,
        @NotBlank @Size(max = 128) String password
    ) {
        @Override
        public String toString() {
            return "LoginRequest[email=" + email + "]";
        }
    }

    /** contract: auth-token.schema.json */
    public record TokenResponse(
        String accessToken,
        String tokenType,
        long expiresIn,
        Instant accessTokenExpiresAt,
        Instant sessionExpiresAt,
        UUID sessionId,
        UserView user,
        Set<String> globalRoles
    ) {}

    private final AuthService auth;
    private final AuthProperties properties;

    public AuthController(AuthService auth, AuthProperties properties) {
        this.auth = auth;
        this.properties = properties;
    }

    @PostMapping("/login")
    @Operation(summary = "Sign in with e-mail and password")
    public ResponseEntity<TokenResponse> login(
        @Valid @RequestBody LoginRequest request,
        HttpServletRequest http,
        HttpServletResponse response
    ) {
        Tokens tokens = auth.login(
            request.email(),
            request.password(),
            client(http)
        );
        return withCookies(tokens, response);
    }

    @PostMapping("/refresh")
    @Operation(
        summary = "Rotate the refresh-token cookie and get a new access token (requires X-CSRF-Token)"
    )
    public ResponseEntity<TokenResponse> refresh(
        @CookieValue(
            name = REFRESH_COOKIE,
            required = false
        ) String refreshToken,
        @CookieValue(name = CSRF_COOKIE, required = false) String csrfCookie,
        @RequestHeader(name = CSRF_HEADER, required = false) String csrfHeader,
        HttpServletRequest http,
        HttpServletResponse response
    ) {
        requireCsrf(csrfCookie, csrfHeader);
        try {
            return withCookies(
                auth.refresh(refreshToken, client(http)),
                response
            );
        } catch (QaiException e) {
            clearCookies(response);
            throw e;
        }
    }

    @PostMapping("/logout")
    @Operation(summary = "End the current session (requires X-CSRF-Token)")
    public ResponseEntity<Void> logout(
        @CookieValue(
            name = REFRESH_COOKIE,
            required = false
        ) String refreshToken,
        @CookieValue(name = CSRF_COOKIE, required = false) String csrfCookie,
        @RequestHeader(name = CSRF_HEADER, required = false) String csrfHeader,
        HttpServletResponse response
    ) {
        requireCsrf(csrfCookie, csrfHeader);
        auth.logout(
            refreshToken,
            CurrentUser.get().map(QaiPrincipal::sessionId).orElse(null)
        );
        clearCookies(response);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/sessions")
    @SecurityRequirement(name = "bearer")
    @Operation(summary = "Active sessions of the signed-in user")
    public List<SessionInfo> sessions() {
        QaiPrincipal me = CurrentUser.require();
        return auth.sessionsOf(me.userId(), me.sessionId());
    }

    @DeleteMapping("/sessions/{sessionId}")
    @SecurityRequirement(name = "bearer")
    @Operation(summary = "Revoke one of the signed-in user's sessions")
    public ResponseEntity<Void> revoke(@PathVariable UUID sessionId) {
        auth.revokeOwnSession(CurrentUser.require().userId(), sessionId);
        return ResponseEntity.noContent().build();
    }

    private static void requireCsrf(String cookie, String header) {
        if (
            cookie == null ||
            header == null ||
            !SecureTokens.constantTimeEquals(cookie, header)
        ) {
            throw new QaiException(
                ErrorCode.CSRF_REJECTED,
                "CSRF token missing or invalid"
            );
        }
    }

    private ResponseEntity<TokenResponse> withCookies(
        Tokens tokens,
        HttpServletResponse response
    ) {
        response.addHeader(
            HttpHeaders.SET_COOKIE,
            ResponseCookie.from(REFRESH_COOKIE, tokens.refreshToken())
                .httpOnly(true)
                .secure(properties.cookieSecure())
                .sameSite("Strict")
                .path(REFRESH_PATH)
                .maxAge(properties.sessionAbsoluteTimeout())
                .build()
                .toString()
        );
        response.addHeader(
            HttpHeaders.SET_COOKIE,
            ResponseCookie.from(CSRF_COOKIE, SecureTokens.generate())
                .httpOnly(false)
                .secure(properties.cookieSecure())
                .sameSite("Strict")
                .path("/")
                .maxAge(properties.sessionAbsoluteTimeout())
                .build()
                .toString()
        );
        long expiresIn = Math.max(
            0,
            Duration.between(
                Instant.now(),
                tokens.accessTokenExpiresAt()
            ).toSeconds()
        );
        return ResponseEntity.ok()
            .header(HttpHeaders.CACHE_CONTROL, "no-store")
            .body(
                new TokenResponse(
                    tokens.accessToken(),
                    "Bearer",
                    expiresIn,
                    tokens.accessTokenExpiresAt(),
                    tokens.sessionExpiresAt(),
                    tokens.sessionId(),
                    tokens.user(),
                    tokens.globalRoles()
                )
            );
    }

    private void clearCookies(HttpServletResponse response) {
        response.addHeader(
            HttpHeaders.SET_COOKIE,
            expired(REFRESH_COOKIE, REFRESH_PATH, true)
        );
        response.addHeader(
            HttpHeaders.SET_COOKIE,
            expired(CSRF_COOKIE, "/", false)
        );
    }

    private String expired(String name, String path, boolean httpOnly) {
        return ResponseCookie.from(name, "")
            .httpOnly(httpOnly)
            .secure(properties.cookieSecure())
            .sameSite("Strict")
            .path(path)
            .maxAge(0)
            .build()
            .toString();
    }

    private static ClientInfo client(HttpServletRequest request) {
        return new ClientInfo(
            request.getRemoteAddr(),
            request.getHeader(HttpHeaders.USER_AGENT)
        );
    }
}
