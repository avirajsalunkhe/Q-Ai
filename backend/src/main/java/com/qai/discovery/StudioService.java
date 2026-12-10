package com.qai.discovery;

import com.qai.ai.AiUsageService;
import com.qai.audit.AuditService.Actor;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.credentials.AuthProfileService;
import com.qai.credentials.AuthProfileService.AuthProfileView;
import com.qai.credentials.CredentialService;
import com.qai.credentials.CredentialViews.CredentialView;
import com.qai.environments.EnvironmentService;
import com.qai.environments.EnvironmentViews.EnvironmentView;
import com.qai.environments.NetworkPolicyService;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.orchestration.JobService;
import com.qai.orchestration.ProjectJobService;
import com.qai.orchestration.ProjectJobService.ProjectJobView;
import com.qai.orchestration.WorkerRegistry;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitResult;
import com.qai.projects.ProjectPolicies.ExecutionPolicy;
import com.qai.projects.ProjectService;
import com.qai.projects.ProjectView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI Studio: validates an exploration/generation request against the real platform state (preflight) and records
 * it as a QUEUED {@value #JOB_TYPE} job on the {@value #QUEUE} queue plus its exploration_jobs row. Nothing here
 * explores or generates: the AI engine's orchestrator picks the job up (and dispatches the read-only crawler);
 * until a worker supporting {@value #JOB_TYPE} is registered the job waits and says so. Pause/resume/cancel go through the regular job API.
 */
@Service
public class StudioService {

    public static final String JOB_TYPE = "exploration.run";
    public static final String QUEUE = "ai";
    static final Set<String> CATEGORIES = Set.of(
        "FUNCTIONAL",
        "SMOKE",
        "REGRESSION",
        "UI",
        "API",
        "ACCESSIBILITY",
        "PERFORMANCE",
        "SECURITY",
        "NEGATIVE",
        "BOUNDARY",
        "END_TO_END"
    );
    static final Set<String> BROWSERS = Set.of("CHROMIUM", "FIREFOX", "WEBKIT");

    public enum Mode {
        READ_ONLY,
        MUTATION,
    }

    public enum CheckStatus {
        PASS,
        WARN,
        FAIL,
    }

    public record Viewport(
        @Min(320) @Max(3840) int width,
        @Min(320) @Max(2160) int height
    ) {}

    /** contract: studio.schema.json#/$defs/StudioRequest */
    public record StudioRequest(
        @NotNull UUID environmentId,
        @NotBlank
        @Size(max = 2048)
        @Pattern(regexp = "^https?://.+")
        String url,
        @Size(max = 200) String moduleName,
        @Size(max = 8000) String prompt,
        UUID authProfileId,
        @NotEmpty @Size(max = 11) List<@NotBlank String> categories,
        @Min(1) @Max(5) int explorationDepth,
        @NotBlank
        @Pattern(regexp = "^[a-z0-9][a-z0-9._-]{0,63}$")
        String provider,
        @NotBlank
        @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}$")
        String model,
        @Min(1000) @Max(50_000_000) long maxTokens,
        @NotEmpty @Size(max = 3) List<@NotBlank String> browsers,
        @Valid Viewport viewport,
        Boolean headless,
        @Min(1) @Max(1440) Integer maxRunMinutes,
        @NotNull Mode mode
    ) {}

    public record PreflightCheck(
        String id,
        CheckStatus status,
        String message
    ) {}

    public record PreflightResult(boolean ok, List<PreflightCheck> checks) {}

    public record StudioSubmission(
        ProjectJobView job,
        PreflightResult preflight
    ) {}

    public record EnvironmentOption(
        UUID id,
        String name,
        String kind,
        String baseUrl,
        boolean mutationAllowed,
        boolean isDefault
    ) {}

    public record AuthProfileOption(
        UUID id,
        UUID environmentId,
        String name,
        String kind,
        boolean requiresInteraction
    ) {}

    public record ExecutionPolicyView(
        int maxRunMinutes,
        boolean allowMutationTesting
    ) {}

    /** contract: studio.schema.json#/$defs/StudioOptions */
    public record StudioOptions(
        List<String> providers,
        List<EnvironmentOption> environments,
        List<AuthProfileOption> authProfiles,
        ExecutionPolicyView executionPolicy,
        long aiTokensUsedThisMonth,
        Long aiMonthlyTokenLimit,
        boolean explorationWorkerAvailable
    ) {}

    private final ProjectAccess access;
    private final ProjectService projects;
    private final EnvironmentService environments;
    private final NetworkPolicyService networkPolicy;
    private final CredentialService credentials;
    private final AuthProfileService authProfiles;
    private final AiUsageService aiUsage;
    private final WorkerRegistry workers;
    private final JobService jobs;
    private final ProjectJobService projectJobs;
    private final ProjectEventLog events;
    private final NamedParameterJdbcTemplate jdbc;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    private final Clock clock;

    public StudioService(
        ProjectAccess access,
        ProjectService projects,
        EnvironmentService environments,
        NetworkPolicyService networkPolicy,
        CredentialService credentials,
        AuthProfileService authProfiles,
        AiUsageService aiUsage,
        WorkerRegistry workers,
        JobService jobs,
        ProjectJobService projectJobs,
        ProjectEventLog events,
        NamedParameterJdbcTemplate jdbc,
        com.fasterxml.jackson.databind.ObjectMapper json,
        Clock clock
    ) {
        this.access = access;
        this.projects = projects;
        this.environments = environments;
        this.networkPolicy = networkPolicy;
        this.credentials = credentials;
        this.authProfiles = authProfiles;
        this.aiUsage = aiUsage;
        this.workers = workers;
        this.jobs = jobs;
        this.projectJobs = projectJobs;
        this.events = events;
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public StudioOptions options(UUID projectId) {
        access.require(projectId, Permission.EXPLORATION_RUN);
        ProjectView project = projects.get(projectId);
        ExecutionPolicy policy = project.executionPolicy().withDefaults();
        List<EnvironmentOption> envs = environments
            .list(projectId)
            .stream()
            .map(e ->
                new EnvironmentOption(
                    e.id(),
                    e.name(),
                    e.kind(),
                    e.baseUrl(),
                    environments.mutationAllowed(projectId, e.id()),
                    e.isDefault()
                )
            )
            .toList();
        List<AuthProfileOption> profiles = authProfiles
            .list(projectId, null)
            .stream()
            .map(p ->
                new AuthProfileOption(
                    p.id(),
                    p.environmentId(),
                    p.name(),
                    p.kind(),
                    p.requiresInteraction()
                )
            )
            .toList();
        return new StudioOptions(
            providers(projectId),
            envs,
            profiles,
            new ExecutionPolicyView(
                policy.maxRunMinutes(),
                policy.allowMutationTesting()
            ),
            aiUsage.monthToDate(projectId).totalTokens(),
            project.aiMonthlyTokenLimit(),
            workers.hasCapableWorker(QUEUE, JOB_TYPE)
        );
    }

    /** Runs every check and reports all results (never throws for a failed check). */
    @Transactional(readOnly = true)
    public PreflightResult preflight(UUID projectId, StudioRequest request) {
        access.require(projectId, Permission.EXPLORATION_RUN);
        return runChecks(projectId, request);
    }

    /** Re-runs the preflight; if nothing FAILs, records the QUEUED exploration job. 422 with the checks otherwise. */
    @Transactional
    public StudioSubmission submit(
        UUID projectId,
        StudioRequest request,
        String idempotencyKey
    ) {
        QaiPrincipal principal = access.require(
            projectId,
            Permission.EXPLORATION_RUN
        );
        PreflightResult preflight = runChecks(projectId, request);
        if (!preflight.ok()) {
            String failed = preflight
                .checks()
                .stream()
                .filter(c -> c.status() == CheckStatus.FAIL)
                .map(c -> c.id() + ": " + c.message())
                .reduce((a, b) -> a + "; " + b)
                .orElse("preflight failed");
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Preflight failed: " + failed
            );
        }
        SubmitResult result = jobs.submit(
            new SubmitJobRequest(
                projectId,
                JOB_TYPE,
                QUEUE,
                payload(request),
                null,
                null,
                null
            ),
            idempotencyKey,
            Actor.user(principal.userId())
        );
        UUID jobId = result.job().id();
        if (result.created()) {
            insertExplorationJob(projectId, jobId, request);
            events.append(
                EventDraft.of(
                    "studio.request_submitted",
                    projectId,
                    EventStage.EXPLORATION,
                    EventSeverity.INFO,
                    (request.prompt() == null || request.prompt().isBlank()
                        ? "URL-only"
                        : "Instruction-driven") +
                        " exploration requested for " +
                        URI.create(request.url()).getHost() +
                        (request.moduleName() == null
                            ? ""
                            : " (module " + request.moduleName() + ")")
                )
                    .withJob(jobId)
                    .withModule(request.moduleName())
                    .withMetadata(summary(request))
            );
        }
        return new StudioSubmission(
            projectJobs.get(projectId, jobId),
            preflight
        );
    }

    // --- checks ----------------------------------------------------------------------------------------------

    private PreflightResult runChecks(UUID projectId, StudioRequest r) {
        List<PreflightCheck> checks = new ArrayList<>();
        ProjectView project = projects.get(projectId);
        checks.add(
            "ACTIVE".equals(project.status())
                ? pass("project_active", "Project is active")
                : fail(
                      "project_active",
                      "Project is " + project.status().toLowerCase(Locale.ROOT)
                  )
        );

        EnvironmentView env = environments.exists(projectId, r.environmentId())
            ? environments.get(projectId, r.environmentId())
            : null;
        checks.add(
            env == null
                ? fail("environment", "Environment not found in this project")
                : pass("environment", "Environment " + env.name())
        );

        checks.add(urlPolicy(projectId, r.url()));
        if (env != null) {
            checks.add(urlMatchesEnvironment(r.url(), env));
        }
        checks.add(authProfile(projectId, r.authProfileId(), env));
        checks.add(mutation(projectId, r.mode(), env));
        checks.add(values(r));

        List<String> providers = providers(projectId);
        checks.add(
            providers.contains(r.provider())
                ? pass(
                      "ai_provider",
                      "Active API key credential found for " + r.provider()
                  )
                : fail(
                      "ai_provider",
                      "No active API key credential for provider '" +
                          r.provider() +
                          "' in this project"
                  )
        );
        checks.add(
            tokenBudget(projectId, project.aiMonthlyTokenLimit(), r.maxTokens())
        );

        ExecutionPolicy policy = project.executionPolicy().withDefaults();
        int minutes =
            r.maxRunMinutes() == null
                ? policy.maxRunMinutes()
                : r.maxRunMinutes();
        checks.add(
            minutes <= policy.maxRunMinutes()
                ? pass(
                      "run_time",
                      "Run limit " +
                          minutes +
                          " min (policy max " +
                          policy.maxRunMinutes() +
                          ")"
                  )
                : fail(
                      "run_time",
                      "Run limit " +
                          minutes +
                          " min exceeds the project policy (" +
                          policy.maxRunMinutes() +
                          " min)"
                  )
        );
        checks.add(
            workers.hasCapableWorker(QUEUE, JOB_TYPE)
                ? pass("worker", "An AI orchestration worker is available")
                : warn(
                      "worker",
                      "No worker supports " +
                          JOB_TYPE +
                          " yet; the request will wait in the queue until the AI engine is running"
                  )
        );
        boolean ok = checks
            .stream()
            .noneMatch(c -> c.status() == CheckStatus.FAIL);
        return new PreflightResult(ok, List.copyOf(checks));
    }

    private PreflightCheck urlPolicy(UUID projectId, String url) {
        try {
            URI uri = networkPolicy.validate(projectId, url);
            return pass(
                "url_policy",
                "URL allowed by the network policy (" + uri.getHost() + ")"
            );
        } catch (QaiException e) {
            return fail("url_policy", e.getMessage());
        }
    }

    private static PreflightCheck urlMatchesEnvironment(
        String url,
        EnvironmentView env
    ) {
        String host = hostOf(url);
        boolean matches =
            host != null &&
            (host.equalsIgnoreCase(hostOf(env.baseUrl())) ||
                (env.allowedOrigins() != null &&
                    env
                        .allowedOrigins()
                        .stream()
                        .anyMatch(o -> host.equalsIgnoreCase(hostOf(o)))));
        return matches
            ? pass(
                  "url_environment",
                  "URL belongs to environment " + env.name()
              )
            : warn(
                  "url_environment",
                  "URL host differs from the environment's base URL and allowed origins"
              );
    }

    private PreflightCheck authProfile(
        UUID projectId,
        UUID profileId,
        EnvironmentView env
    ) {
        if (profileId == null) {
            return pass(
                "auth_profile",
                "No authentication (public pages only)"
            );
        }
        AuthProfileView profile;
        try {
            profile = authProfiles.get(projectId, profileId);
        } catch (QaiException e) {
            return fail(
                "auth_profile",
                "Auth profile not found in this project"
            );
        }
        if (
            env != null &&
            profile.environmentId() != null &&
            !profile.environmentId().equals(env.id())
        ) {
            return fail(
                "auth_profile",
                "Auth profile belongs to another environment"
            );
        }
        if (profile.credentialId() != null) {
            try {
                credentials.activeKind(projectId, profile.credentialId());
            } catch (QaiException e) {
                return fail(
                    "auth_profile",
                    "The auth profile's credential is not usable: " +
                        e.getMessage()
                );
            }
        }
        return profile.requiresInteraction()
            ? warn(
                  "auth_profile",
                  "Profile '" +
                      profile.name() +
                      "' needs an interactive login (MFA/CAPTCHA); the run will wait for it"
              )
            : pass(
                  "auth_profile",
                  "Profile '" + profile.name() + "' (" + profile.kind() + ")"
              );
    }

    private PreflightCheck mutation(
        UUID projectId,
        Mode mode,
        EnvironmentView env
    ) {
        if (mode == Mode.READ_ONLY) {
            return pass("mutation", "Read-only: no data-changing actions");
        }
        if (env == null) {
            return fail("mutation", "Mutation mode needs a valid environment");
        }
        return environments.mutationAllowed(projectId, env.id())
            ? warn(
                  "mutation",
                  "Mutation mode approved for " +
                      env.name() +
                      ": the run may create, change or delete data"
              )
            : fail(
                  "mutation",
                  "Mutation is not allowed: the environment must allow mutation and the project policy must allow mutation testing"
              );
    }

    private static PreflightCheck values(StudioRequest r) {
        for (String c : r.categories()) {
            if (!CATEGORIES.contains(c)) {
                return fail("options", "Unknown test category " + c);
            }
        }
        for (String b : r.browsers()) {
            if (!BROWSERS.contains(b)) {
                return fail("options", "Unknown browser " + b);
            }
        }
        if (
            Set.copyOf(r.categories()).size() != r.categories().size() ||
            Set.copyOf(r.browsers()).size() != r.browsers().size()
        ) {
            return fail("options", "Categories and browsers must not repeat");
        }
        return pass(
            "options",
            r.categories().size() +
                " categories, " +
                r.browsers().size() +
                " browser(s), depth " +
                r.explorationDepth()
        );
    }

    private PreflightCheck tokenBudget(
        UUID projectId,
        Long limit,
        long maxTokens
    ) {
        long used = aiUsage.monthToDate(projectId).totalTokens();
        if (limit == null) {
            return pass(
                "token_budget",
                "No monthly token limit; this run is capped at " +
                    maxTokens +
                    " tokens"
            );
        }
        long remaining = Math.max(0, limit - used);
        if (maxTokens > remaining) {
            return fail(
                "token_budget",
                "Run budget " +
                    maxTokens +
                    " exceeds the remaining monthly tokens (" +
                    remaining +
                    " of " +
                    limit +
                    ")"
            );
        }
        return used + maxTokens > limit * 0.8
            ? warn(
                  "token_budget",
                  "This run may use most of the remaining monthly tokens (" +
                      remaining +
                      " left)"
              )
            : pass(
                  "token_budget",
                  remaining + " of " + limit + " monthly tokens remaining"
              );
    }

    // --- helpers ---------------------------------------------------------------------------------------------

    /** Providers with an ACTIVE API key credential in the project (names only). */
    private List<String> providers(UUID projectId) {
        return credentials
            .list(projectId)
            .stream()
            .filter(
                c ->
                    "API_KEY".equals(c.kind()) &&
                    "ACTIVE".equals(c.status()) &&
                    c.provider() != null
            )
            .map(CredentialView::provider)
            .distinct()
            .sorted()
            .toList();
    }

    private static Map<String, Object> payload(StudioRequest r) {
        Map<String, Object> p = new LinkedHashMap<>(summary(r));
        p.put("environmentId", r.environmentId().toString());
        p.put("url", r.url());
        if (r.moduleName() != null) p.put("moduleName", r.moduleName());
        if (r.prompt() != null && !r.prompt().isBlank()) p.put(
            "prompt",
            r.prompt()
        );
        if (r.authProfileId() != null) p.put(
            "authProfileId",
            r.authProfileId().toString()
        );
        if (r.viewport() != null) p.put(
            "viewport",
            Map.of(
                "width",
                r.viewport().width(),
                "height",
                r.viewport().height()
            )
        );
        p.put("headless", r.headless() == null || r.headless());
        if (r.maxRunMinutes() != null) p.put(
            "maxRunMinutes",
            r.maxRunMinutes()
        );
        return p;
    }

    /** Non-sensitive summary of a request (event metadata, job payload base). */
    private static Map<String, Object> summary(StudioRequest r) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("categories", r.categories());
        s.put("explorationDepth", r.explorationDepth());
        s.put("provider", r.provider());
        s.put("model", r.model());
        s.put("maxTokens", r.maxTokens());
        s.put("browsers", r.browsers());
        s.put("mode", r.mode().name());
        s.put("instructionDriven", r.prompt() != null && !r.prompt().isBlank());
        return s;
    }

    private void insertExplorationJob(
        UUID projectId,
        UUID jobId,
        StudioRequest r
    ) {
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("maxDepth", r.explorationDepth());
        if (r.moduleName() != null) scope.put("moduleName", r.moduleName());
        scope.put("mode", r.mode().name());
        scope.put(
            "instructionDriven",
            r.prompt() != null && !r.prompt().isBlank()
        );
        java.sql.Timestamp now = java.sql.Timestamp.from(clock.instant());
        jdbc.update(
            "INSERT INTO exploration_jobs (id, project_id, environment_id, start_url, scope, stats, created_at, updated_at) " +
                "VALUES (:id, :p, :env, :url, CAST(:scope AS JSON), NULL, :now, :now)",
            new MapSqlParameterSource()
                .addValue("id", jobId.toString())
                .addValue("p", projectId.toString())
                .addValue("env", r.environmentId().toString())
                .addValue("url", r.url())
                .addValue("scope", toJson(scope))
                .addValue("now", now)
        );
    }

    private String toJson(Map<String, Object> m) {
        try {
            return json.writeValueAsString(m);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize exploration scope", e);
        }
    }

    private static String hostOf(String url) {
        if (url == null) return null;
        try {
            return URI.create(url.trim()).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static PreflightCheck pass(String id, String message) {
        return new PreflightCheck(id, CheckStatus.PASS, message);
    }

    private static PreflightCheck warn(String id, String message) {
        return new PreflightCheck(id, CheckStatus.WARN, message);
    }

    private static PreflightCheck fail(String id, String message) {
        return new PreflightCheck(id, CheckStatus.FAIL, message);
    }
}
