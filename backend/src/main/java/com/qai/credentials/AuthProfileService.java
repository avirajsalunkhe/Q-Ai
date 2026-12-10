package com.qai.credentials;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.credentials.domain.AuthProfileEntity;
import com.qai.credentials.domain.AuthProfileRepository;
import com.qai.environments.EnvironmentService;
import com.qai.environments.NetworkPolicyService;
import com.qai.projects.ProjectService;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Application authentication profiles: how runs sign in to the application under test. {@code appRole} is a role
 * of the TESTED application (e.g. "customer", "back-office admin"), unrelated to Q-AI platform roles; one profile
 * per test account and role. Profiles never hold secrets themselves, they reference vault credentials.
 *
 * <p>Q-AI does not bypass MFA, CAPTCHA or other authentication controls: profiles that need them
 * ({@code requiresInteraction}, always true for MANUAL_BROWSER) make runs pause until an authorized user completes
 * the step.
 */
@Service
public class AuthProfileService {

    public static final Map<String, Set<String>> COMPATIBLE_CREDENTIALS =
        Map.of(
            "MANUAL_BROWSER",
            Set.of("STORAGE_STATE"),
            "USERNAME_PASSWORD",
            Set.of("USERNAME_PASSWORD"),
            "COOKIE_SESSION",
            Set.of("STORAGE_STATE", "SERVICE_CREDENTIAL"),
            "TOKEN",
            Set.of("API_TOKEN", "API_KEY", "OAUTH_CLIENT"),
            "STORAGE_STATE",
            Set.of("STORAGE_STATE")
        );
    /** Kinds that cannot work without a credential. */
    private static final Set<String> CREDENTIAL_REQUIRED = Set.of(
        "USERNAME_PASSWORD",
        "COOKIE_SESSION",
        "TOKEN",
        "STORAGE_STATE"
    );
    private static final Pattern SECRET_LIKE = Pattern.compile(
        "(?i).*(password|passwd|secret|token|api_?key|cookie_?value).*"
    );
    private static final int MAX_SETTINGS = 50;

    public record AuthProfileView(
        UUID id,
        UUID projectId,
        UUID environmentId,
        String name,
        String kind,
        String appRole,
        UUID credentialId,
        String loginUrl,
        Map<String, Object> settings,
        boolean requiresInteraction,
        Instant createdAt,
        Instant updatedAt,
        long version
    ) {}

    public record AuthProfileInput(
        UUID environmentId,
        String name,
        String kind,
        String appRole,
        UUID credentialId,
        String loginUrl,
        Map<String, Object> settings,
        Boolean requiresInteraction
    ) {}

    private final AuthProfileRepository profiles;
    private final CredentialService credentials;
    private final EnvironmentService environments;
    private final NetworkPolicyService network;
    private final ProjectService projects;
    private final AuditService audit;
    private final Clock clock;

    public AuthProfileService(
        AuthProfileRepository profiles,
        CredentialService credentials,
        EnvironmentService environments,
        NetworkPolicyService network,
        ProjectService projects,
        AuditService audit,
        Clock clock
    ) {
        this.profiles = profiles;
        this.credentials = credentials;
        this.environments = environments;
        this.network = network;
        this.projects = projects;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<AuthProfileView> list(UUID projectId, UUID environmentId) {
        var rows =
            environmentId == null
                ? profiles.findTop500ByProjectIdOrderByName(projectId)
                : profiles.findTop500ByProjectIdAndEnvironmentIdOrderByName(
                      projectId,
                      environmentId
                  );
        return rows.stream().map(AuthProfileService::view).toList();
    }

    @Transactional(readOnly = true)
    public AuthProfileView get(UUID projectId, UUID profileId) {
        return view(load(projectId, profileId));
    }

    @Transactional
    public AuthProfileView create(
        UUID projectId,
        AuthProfileInput in,
        UUID actor
    ) {
        projects.requireActive(projectId);
        if (
            in.environmentId() == null ||
            !environments.exists(projectId, in.environmentId())
        ) {
            throw QaiException.notFound("Environment", in.environmentId());
        }
        String kind = kind(in.kind());
        String name = requireName(in.name());
        if (
            profiles.existsByProjectIdAndEnvironmentIdAndName(
                projectId,
                in.environmentId(),
                name
            )
        ) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "A profile named '" +
                    name +
                    "' already exists in this environment"
            );
        }
        Instant now = now();
        AuthProfileEntity p = new AuthProfileEntity(
            Ids.newId(),
            projectId,
            in.environmentId(),
            kind,
            now
        );
        p.setName(name);
        apply(p, in);
        profiles.saveAndFlush(p);
        audit.record(
            Actor.user(actor),
            "auth_profile.create",
            "AUTH_PROFILE",
            p.getId().toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of("kind", kind)
        );
        return view(p);
    }

    @Transactional
    public AuthProfileView update(
        UUID projectId,
        UUID profileId,
        AuthProfileInput in,
        UUID actor
    ) {
        projects.requireActive(projectId);
        AuthProfileEntity p = load(projectId, profileId);
        if (in.kind() != null && !kind(in.kind()).equals(p.getKind())) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "The profile kind cannot be changed; create a new profile"
            );
        }
        if (
            in.environmentId() != null &&
            !in.environmentId().equals(p.getEnvironmentId())
        ) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "The environment of a profile cannot be changed"
            );
        }
        if (in.name() != null) {
            String name = requireName(in.name());
            if (
                !name.equals(p.getName()) &&
                profiles.existsByProjectIdAndEnvironmentIdAndName(
                    projectId,
                    p.getEnvironmentId(),
                    name
                )
            ) {
                throw new QaiException(
                    ErrorCode.CONFLICT,
                    "A profile named '" +
                        name +
                        "' already exists in this environment"
                );
            }
            p.setName(name);
        }
        apply(p, in);
        p.touch(now());
        profiles.flush();
        audit.record(
            Actor.user(actor),
            "auth_profile.update",
            "AUTH_PROFILE",
            profileId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of()
        );
        return view(p);
    }

    @Transactional
    public void delete(UUID projectId, UUID profileId, UUID actor) {
        projects.requireActive(projectId);
        AuthProfileEntity p = load(projectId, profileId);
        profiles.delete(p);
        audit.record(
            Actor.user(actor),
            "auth_profile.delete",
            "AUTH_PROFILE",
            profileId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of()
        );
    }

    private void apply(AuthProfileEntity p, AuthProfileInput in) {
        if (in.appRole() != null) {
            String role = in.appRole().trim();
            if (role.length() > 100) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "appRole must be at most 100 characters"
                );
            }
            p.setAppRole(role.isEmpty() ? null : role);
        }
        if (in.credentialId() != null) {
            String credentialKind = credentials.activeKind(
                p.getProjectId(),
                in.credentialId()
            );
            if (
                !COMPATIBLE_CREDENTIALS.get(p.getKind()).contains(
                    credentialKind
                )
            ) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "A " +
                        p.getKind() +
                        " profile needs a credential of kind " +
                        COMPATIBLE_CREDENTIALS.get(p.getKind())
                );
            }
            p.setCredentialId(in.credentialId());
        }
        if (
            p.getCredentialId() == null &&
            CREDENTIAL_REQUIRED.contains(p.getKind())
        ) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "A " + p.getKind() + " profile requires credentialId"
            );
        }
        if (in.loginUrl() != null) {
            p.setLoginUrl(
                in.loginUrl().isBlank()
                    ? null
                    : network
                          .validate(p.getProjectId(), in.loginUrl())
                          .toString()
            );
        }
        if (in.settings() != null) {
            if (in.settings().size() > MAX_SETTINGS) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "At most " + MAX_SETTINGS + " settings"
                );
            }
            in.settings().forEach((key, value) -> {
                if (SECRET_LIKE.matcher(key).matches()) {
                    throw new QaiException(
                        ErrorCode.VALIDATION_FAILED,
                        "Setting '" +
                            key +
                            "' looks like a secret; reference a vault credential instead"
                    );
                }
                if (value != null && String.valueOf(value).length() > 2000) {
                    throw new QaiException(
                        ErrorCode.VALIDATION_FAILED,
                        "Setting '" + key + "' is too long"
                    );
                }
            });
            p.setSettings(in.settings());
        }
        if (in.requiresInteraction() != null) {
            p.setRequiresInteraction(in.requiresInteraction());
        }
        if ("MANUAL_BROWSER".equals(p.getKind())) {
            p.setRequiresInteraction(true);
        }
    }

    private static String kind(String kind) {
        String k = kind == null ? "" : kind.trim().toUpperCase(Locale.ROOT);
        if (!COMPATIBLE_CREDENTIALS.containsKey(k)) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "kind must be one of " + COMPATIBLE_CREDENTIALS.keySet()
            );
        }
        return k;
    }

    private static String requireName(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty() || n.length() > 200) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "name must be 1-200 characters"
            );
        }
        return n;
    }

    private AuthProfileEntity load(UUID projectId, UUID profileId) {
        return profiles
            .findByIdAndProjectId(profileId, projectId)
            .orElseThrow(() ->
                QaiException.notFound("Auth profile", profileId)
            );
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static AuthProfileView view(AuthProfileEntity p) {
        return new AuthProfileView(
            p.getId(),
            p.getProjectId(),
            p.getEnvironmentId(),
            p.getName(),
            p.getKind(),
            p.getAppRole(),
            p.getCredentialId(),
            p.getLoginUrl(),
            p.getSettings(),
            p.isRequiresInteraction(),
            p.getCreatedAt(),
            p.getUpdatedAt(),
            p.getVersion() == null ? 0 : p.getVersion()
        );
    }
}
