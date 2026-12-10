package com.qai.execution;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.credentials.AuthProfileService;
import com.qai.credentials.AuthProfileService.AuthProfileView;
import com.qai.environments.EnvironmentService;
import com.qai.environments.EnvironmentViews.EnvironmentView;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.execution.ExecutionLimitsService.Limits;
import com.qai.execution.ExecutionSelector.MutationPolicy;
import com.qai.execution.ExecutionSelector.Resolved;
import com.qai.execution.ExecutionSelector.RoleNeed;
import com.qai.execution.ExecutionSelector.Selection;
import com.qai.execution.ExecutionStore.BrowserTarget;
import com.qai.execution.ExecutionStore.Config;
import com.qai.execution.ExecutionStore.Resolution;
import com.qai.execution.ExecutionStore.Run;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.JobView;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import com.qai.projects.ProjectPolicies.ExecutionPolicy;
import com.qai.projects.ProjectService;
import com.qai.testrepository.PublicationService;
import com.qai.testrepository.PublicationService.Plan;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Starts, cancels and re-runs test executions. A run executes one published repository version against one
 * environment; it is split into shard jobs ({@code execution.run}, queue automation) and, once every shard finished,
 * a report job ({@code execution.report}) merges the shards' blob reports. Users need execution.run; CI tokens and
 * schedules start runs through {@link #start} with their own actor.
 */
@Service
public class ExecutionService {

    public static final String RUN_JOB = "execution.run";
    public static final String REPORT_JOB = "execution.report";
    public static final String QUEUE = "automation";
    static final Set<String> ARTIFACT_MODES = Set.of("OFF", "ON", "ON_FAILURE");
    static final Set<String> DEVICES = Set.of("DESKTOP", "MOBILE", "TABLET");
    private static final String NAME = "^[A-Za-z0-9_-]{1,64}$";

    /** contract: ExecutionRequest */
    public record Request(
        UUID environmentId,
        Selection selection,
        Config config,
        Integer publicationNumber
    ) {}

    /** Who starts a run (user, CI token or schedule). */
    public record Starter(
        String trigger,
        Actor actor,
        String requestedBy,
        UUID scheduleId
    ) {}

    /** What a selection would run (no run is created). */
    public record Preview(
        int publicationNumber,
        List<String> files,
        int cases,
        List<String> serialTags,
        int blockedTests,
        List<String> blocked,
        List<String> roles,
        List<String> rolesWithoutProfile
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final JobService jobs;
    private final ExecutionSelector selector;
    private final ExecutionLimitsService limits;
    private final ExecutionStore store;
    private final ExecutionReadService reads;
    private final EnvironmentService environments;
    private final ProjectService projects;
    private final AuthProfileService authProfiles;
    private final PublicationService publications;
    private final ProjectEventLog events;
    private final AuditService audit;
    private final TransactionTemplate tx;

    public ExecutionService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        JobService jobs,
        ExecutionSelector selector,
        ExecutionLimitsService limits,
        ExecutionStore store,
        ExecutionReadService reads,
        EnvironmentService environments,
        ProjectService projects,
        AuthProfileService authProfiles,
        PublicationService publications,
        ProjectEventLog events,
        AuditService audit,
        PlatformTransactionManager transactions
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.jobs = jobs;
        this.selector = selector;
        this.limits = limits;
        this.store = store;
        this.reads = reads;
        this.environments = environments;
        this.projects = projects;
        this.authProfiles = authProfiles;
        this.publications = publications;
        this.events = events;
        this.audit = audit;
        this.tx = new TransactionTemplate(transactions);
    }

    // --- users ---------------------------------------------------------------------------------------------------

    public ExecutionReadService.RunView submit(
        UUID projectId,
        Request in,
        String idempotencyKey
    ) {
        QaiPrincipal user = access.require(projectId, Permission.EXECUTION_RUN);
        UUID id = start(
            projectId,
            in,
            new Starter(
                "MANUAL",
                Actor.user(user.userId()),
                user.userId().toString(),
                null
            ),
            idempotencyKey
        );
        return reads.view(projectId, id);
    }

    public Preview preview(UUID projectId, Request in) {
        access.require(projectId, Permission.EXECUTION_READ);
        if (in == null || in.environmentId() == null) throw invalid(
            "environmentId is required"
        );
        EnvironmentView env = environment(projectId, in.environmentId());
        Config config = resolveConfig(
            in.config(),
            limits.current(),
            projects.executionPolicy(projectId).withDefaults()
        );
        int publication = publicationFor(projectId, in);
        Plan plan = selector.plan(projectId, publication);
        Resolved r = selector.resolve(
            projectId,
            plan,
            in.selection(),
            config.role(),
            mutationPolicy(projectId, env, config)
        );
        Set<String> profiled = profiledRoles(projectId, env.id());
        List<String> roles = r.roles().stream().map(RoleNeed::role).toList();
        return new Preview(
            publication,
            r.files(),
            r.cases(),
            r.serialGrep(),
            r.excludeGrep().size(),
            r.blocked(),
            roles,
            roles
                .stream()
                .filter(x -> !profiled.contains(x.toLowerCase(Locale.ROOT)))
                .toList()
        );
    }

    public ExecutionReadService.RunView cancel(UUID projectId, UUID runId) {
        QaiPrincipal user = access.require(projectId, Permission.EXECUTION_RUN);
        cancelRun(
            projectId,
            runId,
            Actor.user(user.userId()),
            "Cancelled by a user"
        );
        return reads.view(projectId, runId);
    }

    /** A new run of the tests that failed, timed out or were interrupted in {@code runId} (same config). */
    public ExecutionReadService.RunView rerunFailed(
        UUID projectId,
        UUID runId
    ) {
        QaiPrincipal user = access.require(projectId, Permission.EXECUTION_RUN);
        Run original = store.load(projectId, runId);
        if (original.active()) throw new QaiException(
            ErrorCode.CONFLICT,
            "The run is still in progress"
        );
        UUID id = start(
            projectId,
            new Request(
                original.environmentId(),
                new Selection(
                    "RERUN_FAILED",
                    null,
                    null,
                    null,
                    null,
                    null,
                    runId
                ),
                original.config(),
                original.publicationNumber()
            ),
            new Starter(
                "MANUAL",
                Actor.user(user.userId()),
                user.userId().toString(),
                null
            ),
            null
        );
        return reads.view(projectId, id);
    }

    // --- every starter -------------------------------------------------------------------------------------------

    /** Validates and queues a run; returns its id (the existing run for a repeated idempotency key). */
    public UUID start(
        UUID projectId,
        Request in,
        Starter starter,
        String idempotencyKey
    ) {
        projects.requireActive(projectId);
        if (in == null || in.environmentId() == null) throw invalid(
            "environmentId is required"
        );
        if (in.selection() == null) throw invalid("selection is required");
        if (
            idempotencyKey != null &&
            !idempotencyKey.matches("^[A-Za-z0-9._:-]{1,128}$")
        ) throw invalid("Invalid Idempotency-Key");
        if (idempotencyKey != null) {
            List<String> same = jdbc.queryForList(
                "SELECT id FROM execution_runs WHERE project_id = :p AND idempotency_key = :k",
                p(projectId).addValue("k", idempotencyKey),
                String.class
            );
            if (!same.isEmpty()) return UUID.fromString(same.get(0));
        }
        EnvironmentView env = environment(projectId, in.environmentId());
        Limits lim = limits.current();
        ExecutionPolicy policy = projects
            .executionPolicy(projectId)
            .withDefaults();
        if (
            "SCHEDULE".equals(starter.trigger()) &&
            !Boolean.TRUE.equals(policy.allowScheduledRuns())
        ) throw new QaiException(
            ErrorCode.CONFLICT,
            "The project's execution policy does not allow scheduled runs"
        );
        Config config = resolveConfig(in.config(), lim, policy);
        int publication = publicationFor(projectId, in);
        Plan plan = selector.plan(projectId, publication);
        Resolved resolved = selector.resolve(
            projectId,
            plan,
            in.selection(),
            config.role(),
            mutationPolicy(projectId, env, config)
        );
        if (resolved.isEmpty()) throw invalid(
            "The selection matches no published tests"
        );
        String manifest = jdbc
            .queryForList(
                "SELECT manifest_sha256 FROM repository_publications WHERE project_id = :p AND publication_number = :n",
                p(projectId).addValue("n", publication),
                String.class
            )
            .stream()
            .filter(java.util.Objects::nonNull)
            .findFirst()
            .orElse(null);
        List<Map<String, Object>> roles = roles(projectId, env, resolved);
        Resolution resolution = new Resolution(
            resolved.files(),
            resolved.grep(),
            resolved.serialGrep(),
            resolved.excludeGrep(),
            resolved.rerunKeys(),
            roles,
            resolved.blocked(),
            resolved.cases()
        );
        int shards = Math.min(
            config.shards(),
            Math.max(1, resolved.files().size())
        );
        return tx.execute(s -> {
            jdbc.queryForList(
                "SELECT id FROM projects WHERE id = :p FOR UPDATE",
                p(projectId)
            );
            if (idempotencyKey != null) {
                List<String> same = jdbc.queryForList(
                    "SELECT id FROM execution_runs WHERE project_id = :p AND idempotency_key = :k",
                    p(projectId).addValue("k", idempotencyKey),
                    String.class
                );
                if (!same.isEmpty()) return UUID.fromString(same.get(0));
            }
            requireCapacity(
                projectId,
                env,
                policy,
                lim,
                resolved.hasMutations()
            );
            UUID id = Ids.newId();
            Timestamp now = store.now();
            jdbc.update(
                "INSERT INTO execution_runs (id, project_id, environment_id, schedule_id, trigger_type, state, mode, selection, config, " +
                    "isolation, publication_number, manifest_sha256, rerun_of, shard_count, resolved, counts, has_mutations, " +
                    "report_state, requested_by, idempotency_key, deadline_at, created_at, updated_at) VALUES (:id, :p, :env, :sched, " +
                    ":trig, 'QUEUED', :mode, CAST(:sel AS JSON), CAST(:cfg AS JSON), :iso, :pub, :man, :rerun, :shards, " +
                    "CAST(:res AS JSON), CAST(:counts AS JSON), :mut, 'NONE', :by, :key, :deadline, :now, :now)",
                p(projectId)
                    .addValue("id", id.toString())
                    .addValue("env", env.id().toString())
                    .addValue(
                        "sched",
                        starter.scheduleId() == null
                            ? null
                            : starter.scheduleId().toString()
                    )
                    .addValue("trig", starter.trigger())
                    .addValue("mode", in.selection().mode())
                    .addValue("sel", store.write(in.selection()))
                    .addValue("cfg", store.write(config))
                    .addValue("iso", lim.isolation())
                    .addValue("pub", publication)
                    .addValue("man", manifest)
                    .addValue(
                        "rerun",
                        in.selection().rerunOf() == null
                            ? null
                            : in.selection().rerunOf().toString()
                    )
                    .addValue("shards", shards)
                    .addValue("res", store.write(resolution))
                    .addValue("counts", store.write(ExecutionStore.Counts.ZERO))
                    .addValue("mut", resolved.hasMutations())
                    .addValue(
                        "by",
                        ExecutionStore.limit(starter.requestedBy(), 128)
                    )
                    .addValue("key", idempotencyKey)
                    .addValue(
                        "deadline",
                        Timestamp.from(
                            store
                                .instantNow()
                                .plus(
                                    Duration.ofMinutes(
                                        config.runTimeoutMinutes()
                                    )
                                )
                        )
                    )
                    .addValue("now", now)
            );
            for (int i = 0; i < shards; i++) {
                JobView job = jobs
                    .submit(
                        new SubmitJobRequest(
                            projectId,
                            RUN_JOB,
                            QUEUE,
                            Map.of("runId", id.toString(), "shard", i),
                            null,
                            2,
                            null
                        ),
                        "execution:" + id + ":shard:" + i,
                        Actor.system("executions")
                    )
                    .job();
                jdbc.update(
                    "INSERT INTO execution_shards (run_id, shard_index, project_id, job_id, state, updated_at) VALUES " +
                        "(:r, :i, :p, :j, 'QUEUED', :now)",
                    p(projectId)
                        .addValue("r", id.toString())
                        .addValue("i", i)
                        .addValue("j", job.id().toString())
                        .addValue("now", now)
                );
            }
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("mode", in.selection().mode());
            meta.put("trigger", starter.trigger());
            meta.put("publication", publication);
            meta.put("files", resolved.files().size());
            meta.put("shards", shards);
            meta.put(
                "browsers",
                config.browsers().stream().map(BrowserTarget::project).toList()
            );
            events.append(
                EventDraft.of(
                    "execution.requested",
                    projectId,
                    EventStage.EXECUTION,
                    EventSeverity.INFO,
                    "Execution requested on " +
                        env.name() +
                        ": " +
                        in
                            .selection()
                            .mode()
                            .toLowerCase(Locale.ROOT)
                            .replace('_', ' ') +
                        ", " +
                        resolved.files().size() +
                        " spec file(s), repository version " +
                        publication +
                        ", " +
                        shards +
                        " shard(s)"
                )
                    .withRun(id)
                    .withMetadata(meta)
            );
            for (String b : resolved.blocked())
                events.append(
                    EventDraft.of(
                        "execution.tests_blocked",
                        projectId,
                        EventStage.EXECUTION,
                        EventSeverity.WARN,
                        ExecutionStore.limit(b, 500)
                    ).withRun(id)
                );
            audit.record(
                starter.actor(),
                "execution.start",
                "execution_run",
                id.toString(),
                projectId,
                AuditService.Outcome.SUCCESS,
                meta
            );
            return id;
        });
    }

    /** Stops scheduling new tests: queued shards are cancelled, running shards finish their current tests. */
    public void cancelRun(
        UUID projectId,
        UUID runId,
        Actor actor,
        String reason
    ) {
        tx.executeWithoutResult(s -> {
            Run run = store.lock(projectId, runId);
            if (!run.active()) throw new QaiException(
                ErrorCode.INVALID_STATE_TRANSITION,
                "The run is " + run.state().toLowerCase(Locale.ROOT)
            );
            if ("CANCELLING".equals(run.state())) return;
            jdbc.update(
                "UPDATE execution_runs SET state = 'CANCELLING', cancel_requested_at = :now, error = :e, updated_at = :now, " +
                    "version = version + 1 WHERE project_id = :p AND id = :id",
                p(projectId)
                    .addValue("id", runId.toString())
                    .addValue("e", ExecutionStore.limit(reason, 2000))
                    .addValue("now", store.now())
            );
            for (ExecutionStore.Shard sh : store.shards(runId)) {
                if (
                    ExecutionStore.TERMINAL_SHARD_STATES.contains(sh.state()) ||
                    sh.jobId() == null
                ) continue;
                JobView job = jobs.cancel(sh.jobId(), actor);
                String state = switch (job.state()) {
                    case CANCELLED -> "CANCELLED";
                    default -> "CANCELLING";
                };
                jdbc.update(
                    "UPDATE execution_shards SET state = :s, updated_at = :now" +
                        ("CANCELLED".equals(state)
                            ? ", finished_at = :now"
                            : "") +
                        " WHERE run_id = :r AND shard_index = :i",
                    new MapSqlParameterSource("r", runId.toString())
                        .addValue("i", sh.index())
                        .addValue("s", state)
                        .addValue("now", store.now())
                );
            }
            events.append(
                EventDraft.of(
                    "execution.cancel_requested",
                    projectId,
                    EventStage.EXECUTION,
                    EventSeverity.WARN,
                    "Cancellation requested: no new tests are scheduled; running tests finish"
                ).withRun(runId)
            );
            audit.record(
                actor,
                "execution.cancel",
                "execution_run",
                runId.toString(),
                projectId,
                AuditService.Outcome.SUCCESS,
                Map.of("reason", ExecutionStore.limit(reason, 200))
            );
        });
    }

    // --- configuration -------------------------------------------------------------------------------------------

    /** Applies defaults and rejects anything beyond the administrator's limits and the project policy. */
    static Config resolveConfig(Config in, Limits lim, ExecutionPolicy policy) {
        Config c =
            in == null
                ? new Config(
                      null,
                      null,
                      null,
                      null,
                      null,
                      null,
                      null,
                      null,
                      null,
                      null,
                      null,
                      null,
                      null,
                      null,
                      null
                  )
                : in;
        List<BrowserTarget> browsers = new ArrayList<>(
            new LinkedHashSet<>(
                c.browsers() == null || c.browsers().isEmpty()
                    ? List.of(new BrowserTarget("CHROMIUM", "DESKTOP"))
                    : c.browsers()
            )
        );
        if (browsers.size() > 10) throw invalid("browsers: at most 10 targets");
        for (BrowserTarget b : browsers) {
            if (
                b == null || b.engine() == null || b.device() == null
            ) throw invalid("browsers: engine and device are required");
            if (
                !ExecutionLimitsService.ENGINES.contains(b.engine())
            ) throw invalid("Unknown engine " + b.engine());
            if (!DEVICES.contains(b.device())) throw invalid(
                "Unknown device " + b.device()
            );
            if (!lim.allowedEngines().contains(b.engine())) throw invalid(
                "The administrator does not allow " + b.engine() + " runs"
            );
        }
        int maxMinutes = Math.min(lim.maxRunMinutes(), policy.maxRunMinutes());
        int workers = bounded(
            "workers",
            c.workers(),
            Math.min(2, lim.maxWorkers()),
            1,
            lim.maxWorkers()
        );
        int shards = bounded("shards", c.shards(), 1, 1, lim.maxShards());
        int retries = bounded("retries", c.retries(), 0, 0, lim.maxRetries());
        int timeout = bounded(
            "testTimeoutMs",
            c.testTimeoutMs(),
            Math.min(30_000, lim.maxTestTimeoutMs()),
            1000,
            lim.maxTestTimeoutMs()
        );
        int runMinutes = bounded(
            "runTimeoutMinutes",
            c.runTimeoutMinutes(),
            Math.min(60, maxMinutes),
            1,
            maxMinutes
        );
        boolean headless = c.headless() == null || c.headless();
        if (!headless && !lim.allowHeaded()) throw invalid(
            "Headed runs are not allowed by the administrator"
        );
        String screenshots = mode("screenshots", c.screenshots(), "ON_FAILURE");
        String video = mode("video", c.video(), "OFF");
        String trace = mode("trace", c.trace(), "ON_FAILURE");
        if (!"OFF".equals(video) && !lim.allowVideo()) throw invalid(
            "Video recording is not allowed by the administrator"
        );
        String behavior =
            c.failureBehavior() == null ? "CONTINUE" : c.failureBehavior();
        if (
            !"CONTINUE".equals(behavior) &&
            !"STOP_AFTER_FAILURES".equals(behavior)
        ) throw invalid(
            "failureBehavior must be CONTINUE or STOP_AFTER_FAILURES"
        );
        Integer maxFailures = c.maxFailures();
        if ("STOP_AFTER_FAILURES".equals(behavior)) {
            if (maxFailures == null) maxFailures = 1;
            if (maxFailures < 1 || maxFailures > 10_000) throw invalid(
                "maxFailures must be between 1 and 10000"
            );
        } else maxFailures = null;
        if (c.role() != null && !c.role().matches(NAME)) throw invalid(
            "Invalid role"
        );
        if (
            c.testDataProfile() != null && !c.testDataProfile().matches(NAME)
        ) throw invalid("Invalid testDataProfile");
        return new Config(
            browsers,
            workers,
            shards,
            retries,
            timeout,
            runMinutes,
            headless,
            screenshots,
            video,
            trace,
            behavior,
            maxFailures,
            blankToNull(c.role()),
            blankToNull(c.testDataProfile()),
            Boolean.TRUE.equals(c.includeMutations())
        );
    }

    private static int bounded(
        String name,
        Integer v,
        int dflt,
        int min,
        int max
    ) {
        int value = v == null ? dflt : v;
        if (value < min || value > max) throw invalid(
            name +
                " must be between " +
                min +
                " and " +
                max +
                " (administrator limit)"
        );
        return value;
    }

    private static String mode(String name, String v, String dflt) {
        String value = v == null ? dflt : v;
        if (!ARTIFACT_MODES.contains(value)) throw invalid(
            name + " must be OFF, ON or ON_FAILURE"
        );
        return value;
    }

    // --- helpers -------------------------------------------------------------------------------------------------

    private MutationPolicy mutationPolicy(
        UUID projectId,
        EnvironmentView env,
        Config config
    ) {
        return new MutationPolicy(
            Boolean.TRUE.equals(config.includeMutations()),
            environments.mutationAllowed(projectId, env.id()),
            config.testDataProfile() != null
        );
    }

    private int publicationFor(UUID projectId, Request in) {
        int head = publications.head(projectId).number();
        if (head == 0) throw new QaiException(
            ErrorCode.CONFLICT,
            "Nothing is published yet: generate and publish scripts first"
        );
        if (in.publicationNumber() == null) return head;
        if (
            in.publicationNumber() < 1 || in.publicationNumber() > head
        ) throw invalid("publicationNumber must be between 1 and " + head);
        return in.publicationNumber();
    }

    private EnvironmentView environment(UUID projectId, UUID environmentId) {
        if (!environments.exists(projectId, environmentId)) throw invalid(
            "Environment not found in this project"
        );
        EnvironmentView env = environments.get(projectId, environmentId);
        if (env.baseUrl() == null || env.baseUrl().isBlank()) throw invalid(
            "The environment has no base URL"
        );
        return env;
    }

    private void requireCapacity(
        UUID projectId,
        EnvironmentView env,
        ExecutionPolicy policy,
        Limits lim,
        boolean mutations
    ) {
        Long project = jdbc.queryForObject(
            "SELECT COUNT(*) FROM execution_runs WHERE project_id = :p AND state IN (:a)",
            p(projectId).addValue("a", ExecutionStore.ACTIVE_STATES),
            Long.class
        );
        if (
            project != null && project >= policy.maxParallelRuns()
        ) throw new QaiException(
            ErrorCode.CONFLICT,
            "The project already has " +
                project +
                " active run(s); its policy allows " +
                policy.maxParallelRuns()
        );
        Integer envMax =
            env.executionRestrictions() == null
                ? null
                : env.executionRestrictions().maxParallelRuns();
        if (envMax != null) {
            Long inEnv = jdbc.queryForObject(
                "SELECT COUNT(*) FROM execution_runs WHERE project_id = :p AND environment_id = :e AND state IN (:a)",
                p(projectId)
                    .addValue("e", env.id().toString())
                    .addValue("a", ExecutionStore.ACTIVE_STATES),
                Long.class
            );
            if (inEnv != null && inEnv >= envMax) throw new QaiException(
                ErrorCode.CONFLICT,
                "The environment allows " + envMax + " concurrent run(s)"
            );
        }
        Long global = jdbc.queryForObject(
            "SELECT COUNT(*) FROM execution_runs WHERE state IN (:a)",
            new MapSqlParameterSource("a", ExecutionStore.ACTIVE_STATES),
            Long.class
        );
        if (
            global != null && global >= lim.maxConcurrentRuns()
        ) throw new QaiException(
            ErrorCode.CONFLICT,
            "The platform is running its maximum of " +
                lim.maxConcurrentRuns() +
                " concurrent runs; try again later"
        );
        if (mutations) {
            Long mut = jdbc.queryForObject(
                "SELECT COUNT(*) FROM execution_runs WHERE project_id = :p AND environment_id = :e AND has_mutations = TRUE " +
                    "AND state IN (:a)",
                p(projectId)
                    .addValue("e", env.id().toString())
                    .addValue("a", ExecutionStore.ACTIVE_STATES),
                Long.class
            );
            if (mut != null && mut > 0) throw new QaiException(
                ErrorCode.CONFLICT,
                "Another run with create/update/delete scenarios is active in this environment; mutation runs never overlap"
            );
        }
    }

    /** Roles with the auth profile the worker signs in with (profile of the environment first, then project-wide). */
    private List<Map<String, Object>> roles(
        UUID projectId,
        EnvironmentView env,
        Resolved resolved
    ) {
        List<AuthProfileView> profiles = authProfiles.list(projectId, null);
        List<Map<String, Object>> out = new ArrayList<>();
        for (RoleNeed need : resolved.roles()) {
            AuthProfileView chosen = null;
            for (AuthProfileView p : profiles) {
                if (
                    p.appRole() == null ||
                    !p.appRole().equalsIgnoreCase(need.role())
                ) continue;
                if (env.id().equals(p.environmentId())) {
                    chosen = p;
                    break;
                }
                if (p.environmentId() == null && chosen == null) chosen = p;
            }
            Map<String, Object> role = new LinkedHashMap<>();
            role.put("role", need.role());
            role.put(
                "caseIds",
                need.caseIds().stream().map(UUID::toString).toList()
            );
            if (chosen != null) role.put(
                "authProfileId",
                chosen.id().toString()
            );
            out.add(role);
        }
        return out;
    }

    private Set<String> profiledRoles(UUID projectId, UUID environmentId) {
        Set<String> out = new LinkedHashSet<>();
        for (AuthProfileView p : authProfiles.list(projectId, null))
            if (
                p.appRole() != null &&
                (p.environmentId() == null ||
                    p.environmentId().equals(environmentId))
            ) out.add(p.appRole().toLowerCase(Locale.ROOT));
        return out;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static MapSqlParameterSource p(UUID projectId) {
        return new MapSqlParameterSource("p", projectId.toString());
    }

    static QaiException invalid(String message) {
        return new QaiException(ErrorCode.VALIDATION_FAILED, message);
    }
}
