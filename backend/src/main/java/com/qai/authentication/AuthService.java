package com.qai.authentication;

import com.qai.common.security.SessionGuard;
import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.authentication.domain.SessionRepository;
import com.qai.authentication.domain.SessionRepository.SessionRow;
import com.qai.authentication.internal.AccessTokenService;
import com.qai.authentication.internal.AccessTokenService.IssuedToken;
import com.qai.authentication.internal.RateLimiter;
import com.qai.authorization.AuthorizationService;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.error.RateLimitedException;
import com.qai.common.ids.Ids;
import com.qai.common.security.SecureTokens;
import com.qai.users.UserService;
import com.qai.users.UserViews.LoginAccount;
import com.qai.users.UserViews.UserView;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Login, refresh-token rotation, logout and session management.
 *
 * <p>Refresh tokens are single-use. Presenting a token that was already used (outside a short grace window for
 * parallel tabs) is treated as theft and ends the whole session. Every failed or refused login is audited; the
 * response never says which part of the credentials was wrong.
 */
@Service
public class AuthService implements SessionGuard {

    private static final Logger log = LoggerFactory.getLogger(
        AuthService.class
    );
    private static final String GENERIC_FAILURE = "Invalid e-mail or password";

    public record Tokens(
        String accessToken,
        Instant accessTokenExpiresAt,
        String refreshToken,
        Instant sessionExpiresAt,
        UUID sessionId,
        UserView user,
        Set<String> globalRoles
    ) {
        @Override
        public String toString() {
            return "Tokens[sessionId=" + sessionId + "]"; // never print token values
        }
    }

    public record SessionInfo(
        UUID id,
        Instant createdAt,
        Instant lastRefreshedAt,
        Instant expiresAt,
        String clientIp,
        String userAgent,
        boolean current
    ) {}

    public record ClientInfo(String ip, String userAgent) {
        public ClientInfo {
            userAgent =
                userAgent == null
                    ? null
                    : userAgent.substring(0, Math.min(userAgent.length(), 255));
        }
    }

    private final UserService users;
    private final AuthorizationService authorization;
    private final SessionRepository sessions;
    private final AccessTokenService accessTokens;
    private final RateLimiter rateLimiter;
    private final PasswordEncoder passwordEncoder;
    private final AuditService audit;
    private final AuthProperties properties;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final String dummyHash;

    public AuthService(
        UserService users,
        AuthorizationService authorization,
        SessionRepository sessions,
        AccessTokenService accessTokens,
        RateLimiter rateLimiter,
        PasswordEncoder passwordEncoder,
        AuditService audit,
        AuthProperties properties,
        TransactionTemplate tx,
        Clock clock
    ) {
        this.users = users;
        this.authorization = authorization;
        this.sessions = sessions;
        this.accessTokens = accessTokens;
        this.rateLimiter = rateLimiter;
        this.passwordEncoder = passwordEncoder;
        this.audit = audit;
        this.properties = properties;
        this.tx = tx;
        this.clock = clock;
        // Compared against when the account does not exist, so response time does not reveal valid e-mails.
        this.dummyHash = passwordEncoder.encode(SecureTokens.generate());
    }

    public Tokens login(String email, String password, ClientInfo client) {
        RateLimiter.Decision ipDecision = rateLimiter.tryAcquire(
            "login-ip:" + client.ip(),
            properties.loginAttemptsPerIpPerMinute(),
            Duration.ofMinutes(1)
        );
        if (!ipDecision.allowed()) {
            auditLogin(null, Outcome.DENIED, "rate_limited", client);
            throw new RateLimitedException(ipDecision.retryAfterSeconds());
        }
        Instant now = now();
        Optional<LoginAccount> found = users.findLoginAccount(email);
        if (found.isEmpty() || found.get().passwordHash() == null) {
            passwordEncoder.matches(password, dummyHash);
            auditLogin(
                found.map(LoginAccount::id).orElse(null),
                Outcome.DENIED,
                "unknown_or_not_activated",
                client
            );
            throw new QaiException(
                ErrorCode.INVALID_CREDENTIALS,
                GENERIC_FAILURE
            );
        }
        LoginAccount account = found.get();
        boolean passwordOk = passwordEncoder.matches(
            password,
            account.passwordHash()
        );
        if (
            account.lockedUntil() != null && account.lockedUntil().isAfter(now)
        ) {
            auditLogin(account.id(), Outcome.DENIED, "locked", client);
            throw new QaiException(
                ErrorCode.INVALID_CREDENTIALS,
                GENERIC_FAILURE
            );
        }
        if (!passwordOk) {
            tx.executeWithoutResult(s -> {
                users.recordLoginFailure(
                    account.id(),
                    properties.lockAfterFailures(),
                    properties.lockDuration()
                );
                auditLogin(
                    account.id(),
                    Outcome.DENIED,
                    "bad_password",
                    client
                );
            });
            throw new QaiException(
                ErrorCode.INVALID_CREDENTIALS,
                GENERIC_FAILURE
            );
        }
        if (!"ACTIVE".equals(account.status())) {
            auditLogin(
                account.id(),
                Outcome.DENIED,
                "status_" + account.status().toLowerCase(),
                client
            );
            throw new QaiException(
                ErrorCode.INVALID_CREDENTIALS,
                GENERIC_FAILURE
            );
        }
        if (account.mfaEnabled()) {
            // MFA-ready: a second-factor step plugs in here (challenge token + verify endpoint). No factor exists
            // in Phase 2, so an account flagged for MFA cannot sign in with a password alone.
            auditLogin(account.id(), Outcome.DENIED, "mfa_required", client);
            throw new QaiException(
                ErrorCode.UNAUTHENTICATED,
                "A second factor is required for this account"
            );
        }
        return tx.execute(s -> {
            users.recordLoginSuccess(account.id());
            Tokens tokens = openSession(account.id(), client, now);
            auditLogin(account.id(), Outcome.SUCCESS, null, client);
            return tokens;
        });
    }

    /** Rotates the refresh token. Throws 401 if it is unknown, expired, reused or its session has ended. */
    public Tokens refresh(String refreshToken, ClientInfo client) {
        if (refreshToken == null || refreshToken.length() != 43) {
            throw sessionEnded();
        }
        Instant now = now();
        RefreshOutcome outcome = tx.execute(s ->
            rotate(SecureTokens.sha256Hex(refreshToken), client, now)
        );
        if (outcome.tokens() == null) {
            throw sessionEnded();
        }
        return outcome.tokens();
    }

    private record RefreshOutcome(Tokens tokens) {}

    private RefreshOutcome rotate(
        String tokenHash,
        ClientInfo client,
        Instant now
    ) {
        var token = sessions.findRefreshForUpdate(tokenHash).orElse(null);
        if (token == null) {
            return new RefreshOutcome(null);
        }
        SessionRow session = sessions
            .findSessionForUpdate(token.sessionId())
            .orElse(null);
        if (session == null || !session.activeAt(now)) {
            return new RefreshOutcome(null);
        }
        if (token.usedAt() != null) {
            if (
                token.usedAt().plus(properties.refreshReuseGrace()).isAfter(now)
            ) {
                return new RefreshOutcome(null); // concurrent refresh from another tab: reject quietly
            }
            sessions.revoke(session.id(), "REFRESH_REUSE", now);
            log.warn(
                "Refresh token reuse detected; session revoked: user={} session={}",
                session.userId(),
                session.id()
            );
            audit.record(
                Actor.user(session.userId()),
                "auth.refresh_reuse",
                "SESSION",
                session.id().toString(),
                null,
                Outcome.DENIED,
                Map.of("ip", String.valueOf(client.ip()))
            );
            return new RefreshOutcome(null);
        }
        if (!token.expiresAt().isAfter(now)) {
            return new RefreshOutcome(null);
        }
        Optional<LoginAccount> account = users.findLoginAccount(
            session.userId()
        );
        if (account.isEmpty() || !"ACTIVE".equals(account.get().status())) {
            sessions.revoke(session.id(), "USER_INACTIVE", now);
            return new RefreshOutcome(null);
        }
        Instant idle = min(
            now.plus(properties.sessionIdleTimeout()),
            session.absoluteExpiresAt()
        );
        sessions.touch(session.id(), now, idle);
        String next = SecureTokens.generate();
        UUID nextId = Ids.newId();
        sessions.insertRefreshToken(
            nextId,
            session.id(),
            SecureTokens.sha256Hex(next),
            now,
            session.absoluteExpiresAt()
        );
        sessions.markRefreshUsed(token.id(), nextId, now);
        IssuedToken access = accessTokens.issue(
            session.userId(),
            session.id(),
            now
        );
        return new RefreshOutcome(
            new Tokens(
                access.value(),
                access.expiresAt(),
                next,
                idle,
                session.id(),
                users.get(session.userId()),
                authorization.globalRoles(session.userId())
            )
        );
    }

    /** Ends the session identified by a refresh token (logout). Unknown tokens are ignored (idempotent). */
    public void logout(String refreshToken, UUID sessionIdFromAccessToken) {
        Instant now = now();
        tx.executeWithoutResult(s -> {
            UUID sessionId = sessionIdFromAccessToken;
            if (
                sessionId == null &&
                refreshToken != null &&
                refreshToken.length() == 43
            ) {
                sessionId = sessions
                    .findRefreshForUpdate(SecureTokens.sha256Hex(refreshToken))
                    .map(SessionRepository.RefreshRow::sessionId)
                    .orElse(null);
            }
            if (sessionId != null) {
                Optional<SessionRow> session = sessions.findSessionForUpdate(
                    sessionId
                );
                if (
                    session.isPresent() &&
                    sessions.revoke(sessionId, "LOGOUT", now) > 0
                ) {
                    audit.record(
                        Actor.user(session.get().userId()),
                        "auth.logout",
                        "SESSION",
                        sessionId.toString(),
                        null,
                        Outcome.SUCCESS,
                        Map.of()
                    );
                }
            }
        });
    }

    @Override
    public boolean isActive(UUID sessionId, UUID userId) {
        return isSessionActive(sessionId, userId);
    }

    public boolean isSessionActive(UUID sessionId, UUID userId) {
        return sessions.isActive(sessionId, userId, now());
    }

    public List<SessionInfo> sessionsOf(UUID userId, UUID currentSessionId) {
        return sessions
            .activeSessions(userId, now())
            .stream()
            .map(s ->
                new SessionInfo(
                    s.id(),
                    s.createdAt(),
                    s.lastRefreshedAt(),
                    min(s.idleExpiresAt(), s.absoluteExpiresAt()),
                    s.clientIp(),
                    s.userAgent(),
                    s.id().equals(currentSessionId)
                )
            )
            .toList();
    }

    /** Revokes one of the user's own sessions; 404 if it is not theirs. */
    public void revokeOwnSession(UUID userId, UUID sessionId) {
        Instant now = now();
        tx.executeWithoutResult(s -> {
            SessionRow session = sessions
                .findSessionForUpdate(sessionId)
                .filter(x -> x.userId().equals(userId))
                .orElseThrow(() -> QaiException.notFound("Session", sessionId));
            sessions.revoke(session.id(), "USER_REVOKED", now);
            audit.record(
                Actor.user(userId),
                "auth.session_revoke",
                "SESSION",
                sessionId.toString(),
                null,
                Outcome.SUCCESS,
                Map.of()
            );
        });
    }

    /** Called inside the user-changing transaction (deactivation, password change). */
    public int revokeAllSessions(
        UUID userId,
        UUID keepSessionId,
        String reason
    ) {
        return sessions.revokeAllForUser(userId, keepSessionId, reason, now());
    }

    private Tokens openSession(UUID userId, ClientInfo client, Instant now) {
        List<SessionRow> active = sessions.activeSessions(userId, now);
        int excess = active.size() - properties.maxSessionsPerUser() + 1;
        if (excess > 0) {
            active
                .stream()
                .sorted(Comparator.comparing(SessionRow::lastRefreshedAt))
                .limit(excess)
                .forEach(old ->
                    sessions.revoke(old.id(), "SESSION_LIMIT", now)
                );
        }
        UUID sessionId = Ids.newId();
        Instant absolute = now.plus(properties.sessionAbsoluteTimeout());
        Instant idle = min(now.plus(properties.sessionIdleTimeout()), absolute);
        sessions.insertSession(
            new SessionRow(
                sessionId,
                userId,
                now,
                now,
                idle,
                absolute,
                null,
                client.ip(),
                client.userAgent()
            )
        );
        String refresh = SecureTokens.generate();
        sessions.insertRefreshToken(
            Ids.newId(),
            sessionId,
            SecureTokens.sha256Hex(refresh),
            now,
            absolute
        );
        IssuedToken access = accessTokens.issue(userId, sessionId, now);
        return new Tokens(
            access.value(),
            access.expiresAt(),
            refresh,
            idle,
            sessionId,
            users.get(userId),
            authorization.globalRoles(userId)
        );
    }

    private void auditLogin(
        UUID userId,
        Outcome outcome,
        String reason,
        ClientInfo client
    ) {
        Map<String, Object> details =
            reason == null
                ? Map.of("ip", String.valueOf(client.ip()))
                : Map.of("ip", String.valueOf(client.ip()), "reason", reason);
        Runnable write = () ->
            audit.record(
                userId == null
                    ? Actor.system("authentication")
                    : Actor.user(userId),
                "auth.login",
                "USER",
                userId == null ? null : userId.toString(),
                null,
                outcome,
                details
            );
        if (
            org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
        ) {
            write.run();
        } else {
            tx.executeWithoutResult(s -> write.run());
        }
    }

    private static QaiException sessionEnded() {
        return new QaiException(
            ErrorCode.UNAUTHENTICATED,
            "Session expired or revoked; sign in again"
        );
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
