package com.qai.users;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.security.SecureTokens;
import com.qai.common.web.PageResponse;
import com.qai.users.UserViews.CreatedUser;
import com.qai.users.UserViews.LoginAccount;
import com.qai.users.UserViews.OneTimeLink;
import com.qai.users.UserViews.UserView;
import com.qai.users.domain.UserEntity;
import com.qai.users.domain.UserRepository;
import com.qai.users.domain.UserStatus;
import com.qai.users.domain.UserTokenEntity;
import com.qai.users.domain.UserTokenEntity.Purpose;
import com.qai.users.domain.UserTokenRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Sort;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** User accounts: lifecycle (pending → active ↔ disabled), passwords and one-time activation/reset tokens. */
@Service
public class UserService {

    private static final Logger log = LoggerFactory.getLogger(
        UserService.class
    );
    private static final String RESOURCE = "USER";

    private final UserRepository users;
    private final UserTokenRepository tokens;
    private final PasswordEncoder passwordEncoder;
    private final AuditService audit;
    private final ApplicationEventPublisher events;
    private final ObjectProvider<PasswordResetDelivery> resetDelivery;
    private final ObjectProvider<ActivationLinkDelivery> activationDelivery;
    private final UsersProperties properties;
    private final Clock clock;

    public UserService(
        UserRepository users,
        UserTokenRepository tokens,
        PasswordEncoder passwordEncoder,
        AuditService audit,
        ApplicationEventPublisher events,
        ObjectProvider<PasswordResetDelivery> resetDelivery,
        ObjectProvider<ActivationLinkDelivery> activationDelivery,
        UsersProperties properties,
        Clock clock
    ) {
        this.users = users;
        this.tokens = tokens;
        this.passwordEncoder = passwordEncoder;
        this.audit = audit;
        this.events = events;
        this.resetDelivery = resetDelivery;
        this.activationDelivery = activationDelivery;
        this.properties = properties;
        this.clock = clock;
    }

    public static String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    // --- administration --------------------------------------------------------------------------------------

    /** Creates a PENDING user and returns a one-time activation link (shown once). */
    @Transactional
    public CreatedUser create(String email, String displayName, UUID actorId) {
        String normalized = normalizeEmail(email);
        if (users.existsByEmail(normalized)) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "A user with this e-mail already exists"
            );
        }
        Instant now = now();
        UserEntity user = UserEntity.pending(
            Ids.newId(),
            normalized,
            displayName.trim(),
            now
        );
        users.save(user);
        OneTimeLink link = issueToken(
            user.getId(),
            Purpose.ACTIVATION,
            actorId,
            now
        );
        audit.record(
            actor(actorId),
            "user.create",
            RESOURCE,
            user.getId().toString(),
            null,
            Outcome.SUCCESS,
            Map.of()
        );
        ActivationLinkDelivery delivery = activationDelivery.getIfAvailable();
        if (delivery != null && delivery.available()) {
            delivery.deliver(normalized, link.url());
        }
        return new CreatedUser(view(user), link);
    }

    /** Creates an already ACTIVE user (bootstrap administrator). Idempotent on e-mail. */
    @Transactional
    public UUID ensureActiveUser(
        String email,
        String displayName,
        String rawPassword
    ) {
        String normalized = normalizeEmail(email);
        Optional<UserEntity> existing = users.findByEmail(normalized);
        if (existing.isPresent()) {
            return existing.get().getId();
        }
        validatePassword(rawPassword, normalized);
        Instant now = now();
        UserEntity user = UserEntity.pending(
            Ids.newId(),
            normalized,
            displayName,
            now
        );
        user.activate(passwordEncoder.encode(rawPassword), now);
        users.save(user);
        audit.record(
            Actor.system("bootstrap"),
            "user.bootstrap",
            RESOURCE,
            user.getId().toString(),
            null,
            Outcome.SUCCESS,
            Map.of()
        );
        return user.getId();
    }

    @Transactional(readOnly = true)
    public PageResponse<UserView> list(
        String query,
        Integer page,
        Integer size
    ) {
        var request = PageResponse.request(page, size, Sort.by("email"));
        String q = query == null ? "" : query.trim();
        return PageResponse.of(
            users.findByEmailContainingIgnoreCaseOrDisplayNameContainingIgnoreCase(
                q,
                q,
                request
            ),
            UserService::view
        );
    }

    @Transactional(readOnly = true)
    public UserView get(UUID userId) {
        return view(load(userId));
    }

    @Transactional(readOnly = true)
    public Optional<UserView> findByEmail(String email) {
        return users.findByEmail(normalizeEmail(email)).map(UserService::view);
    }

    /** Batch lookup (one query) for lists such as project members. */
    @Transactional(readOnly = true)
    public Map<UUID, UserView> getAll(java.util.Collection<UUID> userIds) {
        Map<UUID, UserView> result = new java.util.HashMap<>();
        users.findAllById(userIds).forEach(u -> result.put(u.getId(), view(u)));
        return result;
    }

    @Transactional(readOnly = true)
    public boolean exists(UUID userId) {
        return users.existsById(userId);
    }

    @Transactional
    public UserView rename(UUID userId, String displayName, UUID actorId) {
        UserEntity user = load(userId);
        user.rename(displayName.trim(), now());
        audit.record(
            actor(actorId),
            "user.update",
            RESOURCE,
            userId.toString(),
            null,
            Outcome.SUCCESS,
            Map.of()
        );
        return view(user);
    }

    @Transactional
    public UserView deactivate(UUID userId, UUID actorId) {
        if (userId.equals(actorId)) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "You cannot deactivate your own account"
            );
        }
        UserEntity user = load(userId);
        user.deactivate(now());
        events.publishEvent(new UserEvents.UserDeactivated(userId));
        audit.record(
            actor(actorId),
            "user.deactivate",
            RESOURCE,
            userId.toString(),
            null,
            Outcome.SUCCESS,
            Map.of()
        );
        return view(user);
    }

    @Transactional
    public UserView reactivate(UUID userId, UUID actorId) {
        UserEntity user = load(userId);
        user.reactivate(now());
        audit.record(
            actor(actorId),
            "user.reactivate",
            RESOURCE,
            userId.toString(),
            null,
            Outcome.SUCCESS,
            Map.of()
        );
        return view(user);
    }

    /** Issues a one-time password-reset link (or a new activation link for a PENDING user). */
    @Transactional
    public OneTimeLink issuePasswordResetLink(UUID userId, UUID actorId) {
        UserEntity user = load(userId);
        if (user.getStatus() == UserStatus.DISABLED) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Reactivate the account first"
            );
        }
        Purpose purpose =
            user.getStatus() == UserStatus.PENDING
                ? Purpose.ACTIVATION
                : Purpose.PASSWORD_RESET;
        OneTimeLink link = issueToken(userId, purpose, actorId, now());
        audit.record(
            actor(actorId),
            "user." + purpose.name().toLowerCase(Locale.ROOT) + "_link",
            RESOURCE,
            userId.toString(),
            null,
            Outcome.SUCCESS,
            Map.of()
        );
        return link;
    }

    // --- self-service (token holders and signed-in users) ------------------------------------------------------

    @Transactional
    public void activate(String token, String rawPassword) {
        UserTokenEntity t = consume(token, Purpose.ACTIVATION);
        UserEntity user = load(t.getUserId());
        validatePassword(rawPassword, user.getEmail());
        user.activate(passwordEncoder.encode(rawPassword), now());
        audit.record(
            Actor.user(user.getId()),
            "user.activate",
            RESOURCE,
            user.getId().toString(),
            null,
            Outcome.SUCCESS,
            Map.of()
        );
    }

    /** Always succeeds from the caller's point of view (no account enumeration). */
    @Transactional
    public void requestPasswordReset(String email) {
        PasswordResetDelivery delivery = resetDelivery.getIfAvailable();
        Optional<UserEntity> user = users.findByEmail(normalizeEmail(email));
        if (user.isEmpty() || user.get().getStatus() != UserStatus.ACTIVE) {
            return;
        }
        if (delivery == null || !delivery.available()) {
            log.info(
                "Self-service password reset requested for userId={} but no delivery channel is configured",
                user.get().getId()
            );
            return;
        }
        OneTimeLink link = issueToken(
            user.get().getId(),
            Purpose.PASSWORD_RESET,
            null,
            now()
        );
        delivery.deliver(user.get().getEmail(), link.url());
    }

    @Transactional
    public void resetPassword(String token, String rawPassword) {
        UserTokenEntity t = consume(token, Purpose.PASSWORD_RESET);
        UserEntity user = load(t.getUserId());
        if (user.getStatus() == UserStatus.DISABLED) {
            throw new QaiException(
                ErrorCode.INVALID_CREDENTIALS,
                "Link is invalid or expired"
            );
        }
        validatePassword(rawPassword, user.getEmail());
        user.changePassword(passwordEncoder.encode(rawPassword), now());
        events.publishEvent(new UserEvents.PasswordChanged(user.getId(), null));
        audit.record(
            Actor.user(user.getId()),
            "user.password_reset",
            RESOURCE,
            user.getId().toString(),
            null,
            Outcome.SUCCESS,
            Map.of()
        );
    }

    @Transactional
    public void changePassword(
        UUID userId,
        UUID currentSessionId,
        String currentPassword,
        String newPassword
    ) {
        UserEntity user = load(userId);
        if (
            user.getPasswordHash() == null ||
            !passwordEncoder.matches(currentPassword, user.getPasswordHash())
        ) {
            throw new QaiException(
                ErrorCode.INVALID_CREDENTIALS,
                "Current password is incorrect"
            );
        }
        validatePassword(newPassword, user.getEmail());
        user.changePassword(passwordEncoder.encode(newPassword), now());
        events.publishEvent(
            new UserEvents.PasswordChanged(userId, currentSessionId)
        );
        audit.record(
            Actor.user(userId),
            "user.password_change",
            RESOURCE,
            userId.toString(),
            null,
            Outcome.SUCCESS,
            Map.of()
        );
    }

    // --- authentication support ----------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public Optional<LoginAccount> findLoginAccount(String email) {
        return users
            .findByEmail(normalizeEmail(email))
            .map(u ->
                new LoginAccount(
                    u.getId(),
                    u.getEmail(),
                    u.getStatus().name(),
                    u.getPasswordHash(),
                    u.getLockedUntil(),
                    u.isMfaEnabled()
                )
            );
    }

    @Transactional(readOnly = true)
    public Optional<LoginAccount> findLoginAccount(UUID userId) {
        return users
            .findById(userId)
            .map(u ->
                new LoginAccount(
                    u.getId(),
                    u.getEmail(),
                    u.getStatus().name(),
                    null,
                    u.getLockedUntil(),
                    u.isMfaEnabled()
                )
            );
    }

    @Transactional
    public void recordLoginSuccess(UUID userId) {
        load(userId).recordLoginSuccess(now());
    }

    /** Counts a failed password; locks the account for {@code lockFor} after {@code lockAfter} failures. */
    @Transactional
    public void recordLoginFailure(
        UUID userId,
        int lockAfter,
        java.time.Duration lockFor
    ) {
        Instant now = now();
        load(userId).recordLoginFailure(lockAfter, now.plus(lockFor), now);
    }

    // --- helpers ----------------------------------------------------------------------------------------------------

    public void validatePassword(String rawPassword, String email) {
        if (
            rawPassword == null ||
            rawPassword.length() < properties.passwordMinLength() ||
            rawPassword.length() > 128
        ) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Password must be between " +
                    properties.passwordMinLength() +
                    " and 128 characters"
            );
        }
        if (rawPassword.isBlank() || rawPassword.equalsIgnoreCase(email)) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Password is too weak"
            );
        }
    }

    private OneTimeLink issueToken(
        UUID userId,
        Purpose purpose,
        UUID actorId,
        Instant now
    ) {
        tokens.invalidateOpen(userId, purpose, now);
        String token = SecureTokens.generate();
        Instant expires = now.plus(
            purpose == Purpose.ACTIVATION
                ? properties.activationTtl()
                : properties.passwordResetTtl()
        );
        tokens.save(
            new UserTokenEntity(
                Ids.newId(),
                userId,
                purpose,
                SecureTokens.sha256Hex(token),
                now,
                expires,
                actorId
            )
        );
        String path =
            purpose == Purpose.ACTIVATION ? "/activate" : "/reset-password";
        String base = properties.publicBaseUrl().replaceAll("/+$", "");
        return new OneTimeLink(base + path + "#token=" + token, expires);
    }

    private UserTokenEntity consume(String token, Purpose purpose) {
        if (token == null || token.length() != 43) {
            throw new QaiException(
                ErrorCode.INVALID_CREDENTIALS,
                "Link is invalid or expired"
            );
        }
        Instant now = now();
        UserTokenEntity t = tokens
            .findForUpdate(SecureTokens.sha256Hex(token))
            .filter(x -> x.getPurpose() == purpose && x.isUsableAt(now))
            .orElseThrow(() ->
                new QaiException(
                    ErrorCode.INVALID_CREDENTIALS,
                    "Link is invalid or expired"
                )
            );
        t.markUsed(now);
        return t;
    }

    private UserEntity load(UUID userId) {
        return users
            .findById(userId)
            .orElseThrow(() -> QaiException.notFound("User", userId));
    }

    private static Actor actor(UUID actorId) {
        return actorId == null ? Actor.system("users") : Actor.user(actorId);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static UserView view(UserEntity u) {
        return new UserView(
            u.getId(),
            u.getEmail(),
            u.getDisplayName(),
            u.getStatus().name(),
            u.isMfaEnabled(),
            u.getLastLoginAt(),
            u.getActivatedAt(),
            u.getCreatedAt(),
            u.getUpdatedAt()
        );
    }
}
