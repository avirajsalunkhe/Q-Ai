package com.qai.discovery;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.credentials.AuthProfileService;
import com.qai.credentials.AuthProfileService.AuthProfileView;
import com.qai.discovery.DiscoveryContracts.AuthInteraction;
import com.qai.environments.EnvironmentService;
import com.qai.environments.NetworkPolicyService;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.orchestration.JobService;
import com.qai.orchestration.ProjectJobService;
import com.qai.orchestration.ProjectJobService.ProjectJobView;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitResult;
import com.qai.projects.ProjectService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * User-facing discovery: starts an exploration.discover job directly (no AI agents involved) and lets an authorized
 * person complete or cancel a manual sign-in the running exploration asked for.
 */
@Service
public class DiscoveryService {

    public record Viewport(
        @Min(320) @Max(3840) int width,
        @Min(320) @Max(2160) int height
    ) {}

    /** contract: discovery.schema.json#/$defs/DiscoveryRequest (without the internal parentJobId). */
    public record DiscoveryInput(
        @NotNull UUID environmentId,
        @NotBlank
        @Size(max = 2048)
        @Pattern(regexp = "^https?://.+")
        String url,
        @Size(max = 200) String moduleName,
        UUID authProfileId,
        @Pattern(regexp = "^(CHROMIUM|FIREFOX|WEBKIT|CHROME|EDGE)$")
        String browser,
        @Pattern(regexp = "^(DESKTOP|MOBILE|TABLET)$") String device,
        @Valid Viewport viewport,
        Boolean headless,
        @Min(1) @Max(200) Integer maxPages,
        @Min(0) @Max(10) Integer maxDepth,
        @Min(1) @Max(60) Integer maxRunMinutes,
        @Min(1) @Max(4) Integer concurrency,
        Boolean captureScreenshots,
        @Pattern(regexp = "^(READ_ONLY|MUTATION)$") String mode
    ) {}

    private final ProjectAccess access;
    private final ProjectService projects;
    private final EnvironmentService environments;
    private final NetworkPolicyService networkPolicy;
    private final AuthProfileService authProfiles;
    private final JobService jobs;
    private final ProjectJobService projectJobs;
    private final DiscoveryRuntimeService runtime;
    private final ProjectEventLog events;
    private final AuditService audit;
    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    public DiscoveryService(
        ProjectAccess access,
        ProjectService projects,
        EnvironmentService environments,
        NetworkPolicyService networkPolicy,
        AuthProfileService authProfiles,
        JobService jobs,
        ProjectJobService projectJobs,
        DiscoveryRuntimeService runtime,
        ProjectEventLog events,
        AuditService audit,
        NamedParameterJdbcTemplate jdbc,
        Clock clock
    ) {
        this.access = access;
        this.projects = projects;
        this.environments = environments;
        this.networkPolicy = networkPolicy;
        this.authProfiles = authProfiles;
        this.jobs = jobs;
        this.projectJobs = projectJobs;
        this.runtime = runtime;
        this.events = events;
        this.audit = audit;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional
    public ProjectJobView submit(
        UUID projectId,
        DiscoveryInput in,
        String idempotencyKey
    ) {
        QaiPrincipal principal = access.require(
            projectId,
            Permission.EXPLORATION_RUN
        );
        UUID jobId = start(
            projectId,
            in,
            idempotencyKey,
            Actor.user(principal.userId())
        );
        return projectJobs.get(projectId, jobId);
    }

    /**
     * Starts a scheduled re-exploration (system actor; the schedule's creator held schedule.manage and
     * exploration.run). The same validation as {@link #submit} applies; the occurrence is the idempotency key.
     */
    @Transactional
    public UUID submitScheduled(
        UUID projectId,
        DiscoveryInput in,
        String idempotencyKey,
        Actor actor
    ) {
        return start(projectId, in, idempotencyKey, actor);
    }

    private UUID start(
        UUID projectId,
        DiscoveryInput in,
        String idempotencyKey,
        Actor actor
    ) {
        projects.requireActive(projectId);
        if (!environments.exists(projectId, in.environmentId())) {
            throw QaiException.notFound("Environment", in.environmentId());
        }
        networkPolicy.validate(projectId, in.url()); // 400 URL_REJECTED with a safe reason
        if (in.authProfileId() != null) {
            AuthProfileView profile;
            try {
                profile = authProfiles.get(projectId, in.authProfileId());
            } catch (QaiException e) {
                throw QaiException.notFound("Auth profile", in.authProfileId());
            }
            if (
                profile.environmentId() != null &&
                !profile.environmentId().equals(in.environmentId())
            ) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "The auth profile belongs to another environment"
                );
            }
        }
        if (
            "MUTATION".equals(in.mode()) &&
            !environments.mutationAllowed(projectId, in.environmentId())
        ) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Mutation is not approved for this environment; discovery runs read-only"
            );
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("environmentId", in.environmentId().toString());
        payload.put("url", in.url().trim());
        if (in.moduleName() != null && !in.moduleName().isBlank()) payload.put(
            "moduleName",
            in.moduleName().trim()
        );
        if (in.authProfileId() != null) payload.put(
            "authProfileId",
            in.authProfileId().toString()
        );
        payload.put(
            "browser",
            in.browser() == null ? "CHROMIUM" : in.browser()
        );
        payload.put("device", in.device() == null ? "DESKTOP" : in.device());
        if (in.viewport() != null) {
            payload.put(
                "viewport",
                Map.of(
                    "width",
                    in.viewport().width(),
                    "height",
                    in.viewport().height()
                )
            );
        }
        payload.put("headless", in.headless() == null || in.headless());
        payload.put("maxPages", in.maxPages() == null ? 25 : in.maxPages());
        payload.put("maxDepth", in.maxDepth() == null ? 3 : in.maxDepth());
        payload.put(
            "maxRunSeconds",
            (in.maxRunMinutes() == null ? 10 : in.maxRunMinutes()) * 60
        );
        payload.put(
            "concurrency",
            in.concurrency() == null ? 2 : in.concurrency()
        );
        payload.put(
            "captureScreenshots",
            in.captureScreenshots() == null || in.captureScreenshots()
        );
        payload.put("mode", in.mode() == null ? "READ_ONLY" : in.mode());
        SubmitResult result = jobs.submit(
            new SubmitJobRequest(
                projectId,
                DiscoveryRuntimeService.JOB_TYPE,
                DiscoveryRuntimeService.QUEUE,
                payload,
                null,
                null,
                null
            ),
            idempotencyKey,
            actor
        );
        if (result.created()) {
            runtime.ensureExploration(result.job());
            events.append(
                EventDraft.of(
                    "discovery.requested",
                    projectId,
                    EventStage.EXPLORATION,
                    EventSeverity.INFO,
                    "Application discovery requested for " +
                        URI.create(in.url().trim()).getHost() +
                        ("MUTATION".equals(in.mode())
                            ? " (mutation approved by environment policy)"
                            : " (read-only)")
                )
                    .withJob(result.job().id())
                    .withModule(in.moduleName())
            );
        }
        return result.job().id();
    }

    /** Latest manual sign-in request of a job, or null. */
    @Transactional
    public AuthInteraction currentInteraction(UUID projectId, UUID jobId) {
        access.require(projectId, Permission.EXPLORATION_READ);
        requireJob(projectId, jobId);
        runtime.expireStale(projectId, jobId);
        List<AuthInteraction> all = runtime.interactions(
            projectId,
            jobId,
            null
        );
        return all.isEmpty() ? null : all.get(0);
    }

    /**
     * COMPLETE: the person confirms they signed in (MFA/CAPTCHA solved by them) in the browser the worker opened;
     * CANCEL: the exploration continues without the session (and fails if it requires one).
     */
    @Transactional
    public AuthInteraction decide(
        UUID projectId,
        UUID jobId,
        UUID interactionId,
        String action
    ) {
        QaiPrincipal principal = access.require(
            projectId,
            Permission.EXPLORATION_RUN
        );
        requireJob(projectId, jobId);
        runtime.expireStale(projectId, jobId);
        String status = "COMPLETE".equals(action) ? "COMPLETED" : "CANCELLED";
        int updated = jdbc.update(
            "UPDATE auth_interactions SET status = :status, completed_at = :now, completed_by = :user " +
                "WHERE project_id = :p AND job_id = :job AND id = :id AND status = 'PENDING'",
            new MapSqlParameterSource()
                .addValue("status", status)
                .addValue("now", Timestamp.from(clock.instant()))
                .addValue("user", principal.userId().toString())
                .addValue("p", projectId.toString())
                .addValue("job", jobId.toString())
                .addValue("id", interactionId.toString())
        );
        if (updated == 0) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "This sign-in request is no longer pending"
            );
        }
        audit.record(
            Actor.user(principal.userId()),
            "COMPLETED".equals(status)
                ? "auth.interaction_complete"
                : "auth.interaction_cancel",
            "auth_interaction",
            interactionId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of("jobId", jobId.toString())
        );
        events.append(
            EventDraft.of(
                "COMPLETED".equals(status)
                    ? "auth.interaction_completed"
                    : "auth.interaction_cancelled",
                projectId,
                EventStage.EXPLORATION,
                EventSeverity.INFO,
                "COMPLETED".equals(status)
                    ? "Manual sign-in confirmed; the exploration continues with the signed-in session"
                    : "Manual sign-in cancelled"
            ).withJob(jobId)
        );
        return runtime
            .interactions(projectId, jobId, null)
            .stream()
            .filter(i -> i.id().equals(interactionId))
            .findFirst()
            .orElseThrow();
    }

    private void requireJob(UUID projectId, UUID jobId) {
        ProjectJobView job = projectJobs.get(projectId, jobId); // 404 outside the project
        if (!DiscoveryRuntimeService.JOB_TYPE.equals(job.job().type())) {
            throw QaiException.notFound("Exploration", jobId);
        }
    }
}
