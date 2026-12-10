package com.qai.environments;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.environments.EnvironmentViews.EnvironmentView;
import com.qai.environments.EnvironmentViews.ExecutionRestrictions;
import com.qai.environments.domain.EnvironmentEntity;
import com.qai.environments.domain.EnvironmentRepository;
import com.qai.projects.ProjectService;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Environments of a project. Every URL is checked against the project's allowed domains and the SSRF policy when
 * saved. Production environments never allow automated mutation testing unless a holder of
 * {@code environment.production_mutation} explicitly enables it (audited).
 */
@Service
public class EnvironmentService {

    public static final Set<String> KINDS = Set.of(
        "DEV",
        "QA",
        "STAGING",
        "PROD",
        "OTHER"
    );
    private static final Pattern KEY = Pattern.compile(
        "^[a-z0-9][a-z0-9-]{1,62}$"
    );
    private static final Pattern VARIABLE_NAME = Pattern.compile(
        "^[A-Za-z_][A-Za-z0-9_]{0,63}$"
    );
    private static final Pattern SECRET_LIKE = Pattern.compile(
        "(?i).*(password|passwd|secret|token|api_?key|private_?key).*"
    );
    private static final int MAX_VARIABLES = 100;
    private static final int MAX_ORIGINS = 20;

    /** Create/update input; on update null fields stay unchanged. */
    public record EnvironmentInput(
        String key,
        String name,
        String kind,
        String baseUrl,
        String apiBaseUrl,
        List<String> allowedOrigins,
        Map<String, String> variables,
        ExecutionRestrictions executionRestrictions,
        Boolean allowMutation,
        Boolean isDefault
    ) {}

    private final EnvironmentRepository environments;
    private final ProjectService projects;
    private final NetworkPolicyService network;
    private final AuditService audit;
    private final Clock clock;

    public EnvironmentService(
        EnvironmentRepository environments,
        ProjectService projects,
        NetworkPolicyService network,
        AuditService audit,
        Clock clock
    ) {
        this.environments = environments;
        this.projects = projects;
        this.network = network;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<EnvironmentView> list(UUID projectId) {
        return environments
            .findTop200ByProjectIdOrderByName(projectId)
            .stream()
            .map(EnvironmentService::view)
            .toList();
    }

    @Transactional(readOnly = true)
    public EnvironmentView get(UUID projectId, UUID environmentId) {
        return view(load(projectId, environmentId));
    }

    /** True if the environment exists in the project (for other modules' validation). */
    @Transactional(readOnly = true)
    public boolean exists(UUID projectId, UUID environmentId) {
        return environments
            .findByIdAndProjectId(environmentId, projectId)
            .isPresent();
    }

    @Transactional
    public EnvironmentView create(
        UUID projectId,
        EnvironmentInput in,
        UUID actor,
        boolean mayApproveProductionMutation
    ) {
        projects.requireActive(projectId);
        if (
            in.key() == null ||
            in.name() == null ||
            in.kind() == null ||
            in.baseUrl() == null
        ) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "key, name, kind and baseUrl are required"
            );
        }
        String key = in.key().trim().toLowerCase(Locale.ROOT);
        if (!KEY.matcher(key).matches()) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Environment key must match " + KEY.pattern()
            );
        }
        if (environments.existsByProjectIdAndKey(projectId, key)) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Environment key '" + key + "' already exists in this project"
            );
        }
        Instant now = now();
        EnvironmentEntity env = new EnvironmentEntity(
            Ids.newId(),
            projectId,
            key,
            now
        );
        String kind = kind(in.kind());
        env.setKind(kind);
        // Default: mutation allowed outside production, blocked in production.
        env.setAllowMutation(!env.isProduction());
        apply(env, in, actor, mayApproveProductionMutation);
        environments.saveAndFlush(env);
        audit.record(
            Actor.user(actor),
            "environment.create",
            "ENVIRONMENT",
            env.getId().toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of("kind", kind)
        );
        return view(env);
    }

    @Transactional
    public EnvironmentView update(
        UUID projectId,
        UUID environmentId,
        EnvironmentInput in,
        UUID actor,
        boolean mayApproveProductionMutation
    ) {
        projects.requireActive(projectId);
        EnvironmentEntity env = load(projectId, environmentId);
        if (
            in.key() != null &&
            !in.key().trim().toLowerCase(Locale.ROOT).equals(env.getKey())
        ) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "The environment key cannot be changed"
            );
        }
        if (in.kind() != null) {
            env.setKind(kind(in.kind()));
        }
        apply(env, in, actor, mayApproveProductionMutation);
        env.touch(now());
        environments.flush();
        audit.record(
            Actor.user(actor),
            "environment.update",
            "ENVIRONMENT",
            environmentId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of()
        );
        return view(env);
    }

    /**
     * Whether automated runs may perform state-changing actions in this environment: the environment must allow it,
     * must not be read-only, and the project execution policy must allow mutation testing.
     */
    @Transactional(readOnly = true)
    public boolean mutationAllowed(UUID projectId, UUID environmentId) {
        EnvironmentEntity env = load(projectId, environmentId);
        return (
            env.isAllowMutation() &&
            !Boolean.TRUE.equals(env.getExecutionRestrictions().readOnly()) &&
            Boolean.TRUE.equals(
                projects.executionPolicy(projectId).allowMutationTesting()
            )
        );
    }

    private void apply(
        EnvironmentEntity env,
        EnvironmentInput in,
        UUID actor,
        boolean mayApproveProductionMutation
    ) {
        UUID projectId = env.getProjectId();
        if (in.name() != null) {
            String name = in.name().trim();
            if (name.isEmpty() || name.length() > 200) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "name must be 1-200 characters"
                );
            }
            env.setName(name);
        }
        if (in.baseUrl() != null) {
            env.setBaseUrl(
                network.validate(projectId, in.baseUrl()).toString()
            );
        }
        if (in.apiBaseUrl() != null) {
            env.setApiBaseUrl(
                in.apiBaseUrl().isBlank()
                    ? null
                    : network.validate(projectId, in.apiBaseUrl()).toString()
            );
        }
        if (in.allowedOrigins() != null) {
            if (in.allowedOrigins().size() > MAX_ORIGINS) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "At most " + MAX_ORIGINS + " allowed origins"
                );
            }
            LinkedHashSet<String> origins = new LinkedHashSet<>();
            for (String origin : in.allowedOrigins()) {
                URI uri = network.validate(projectId, origin);
                if (
                    (uri.getRawPath() != null &&
                        !uri.getRawPath().isEmpty() &&
                        !"/".equals(uri.getRawPath())) ||
                    uri.getRawQuery() != null
                ) {
                    throw new QaiException(
                        ErrorCode.VALIDATION_FAILED,
                        "An origin is scheme://host[:port] without a path: " +
                            origin
                    );
                }
                origins.add(uri.getScheme() + "://" + uri.getRawAuthority());
            }
            env.setAllowedOrigins(List.copyOf(origins));
        }
        if (in.variables() != null) {
            env.setVariables(validateVariables(in.variables()));
        }
        if (in.executionRestrictions() != null) {
            ExecutionRestrictions r = in.executionRestrictions();
            env.setExecutionRestrictions(
                new ExecutionRestrictions(
                    Boolean.TRUE.equals(r.readOnly()),
                    r.maxParallelRuns(),
                    r.blockedPaths() == null
                        ? List.of()
                        : List.copyOf(r.blockedPaths()),
                    Boolean.TRUE.equals(r.requireApproval())
                )
            );
        }
        if (
            in.allowMutation() != null &&
            in.allowMutation() != env.isAllowMutation()
        ) {
            if (env.isProduction() && in.allowMutation()) {
                if (!mayApproveProductionMutation) {
                    audit.recordIndependently(
                        Actor.user(actor),
                        "environment.production_mutation_enable",
                        "ENVIRONMENT",
                        env.getId().toString(),
                        projectId,
                        Outcome.DENIED,
                        Map.of()
                    );
                    throw new QaiException(
                        ErrorCode.FORBIDDEN,
                        "Mutation testing in production requires the environment.production_mutation permission"
                    );
                }
                audit.record(
                    Actor.user(actor),
                    "environment.production_mutation_enable",
                    "ENVIRONMENT",
                    env.getId().toString(),
                    projectId,
                    Outcome.SUCCESS,
                    Map.of()
                );
            }
            env.setAllowMutation(in.allowMutation());
        }
        if (Boolean.TRUE.equals(in.isDefault()) && !env.isDefault()) {
            environments.clearDefault(projectId);
            env.setDefault(true);
        } else if (Boolean.FALSE.equals(in.isDefault())) {
            env.setDefault(false);
        }
    }

    private static Map<String, String> validateVariables(
        Map<String, String> variables
    ) {
        if (variables.size() > MAX_VARIABLES) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "At most " + MAX_VARIABLES + " variables"
            );
        }
        Map<String, String> result = new LinkedHashMap<>();
        variables.forEach((name, value) -> {
            if (name == null || !VARIABLE_NAME.matcher(name).matches()) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "Invalid variable name '" + name + "'"
                );
            }
            if (SECRET_LIKE.matcher(name).matches()) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "Variable '" +
                        name +
                        "' looks like a secret; store secrets in the credential vault"
                );
            }
            if (value == null || value.length() > 2000) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "Variable '" + name + "' must be at most 2000 characters"
                );
            }
            result.put(name, value);
        });
        return result;
    }

    private static String kind(String kind) {
        String k = kind.trim().toUpperCase(Locale.ROOT);
        if ("CUSTOM".equals(k)) {
            k = "OTHER";
        }
        if (!KINDS.contains(k)) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "kind must be one of DEV, QA, STAGING, PROD, OTHER (custom)"
            );
        }
        return k;
    }

    private EnvironmentEntity load(UUID projectId, UUID environmentId) {
        return environments
            .findByIdAndProjectId(environmentId, projectId)
            .orElseThrow(() ->
                QaiException.notFound("Environment", environmentId)
            );
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static EnvironmentView view(EnvironmentEntity e) {
        return new EnvironmentView(
            e.getId(),
            e.getProjectId(),
            e.getKey(),
            e.getName(),
            e.getKind(),
            e.getBaseUrl(),
            e.getApiBaseUrl(),
            e.getAllowedOrigins(),
            e.getVariables(),
            e.getExecutionRestrictions(),
            e.isAllowMutation(),
            e.isDefault(),
            e.getCreatedAt(),
            e.getUpdatedAt(),
            e.getVersion() == null ? 0 : e.getVersion()
        );
    }
}
