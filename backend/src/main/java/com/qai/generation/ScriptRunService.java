package com.qai.generation;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.artifacts.storage.StagingDirectory;
import com.qai.artifacts.storage.StorageArea;
import com.qai.artifacts.storage.StorageKey;
import com.qai.artifacts.storage.StorageLocation;
import com.qai.artifacts.storage.StorageService;
import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.common.web.PageResponse;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.JobState;
import com.qai.orchestration.api.JobView;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import com.qai.testcases.ModuleDirectory;
import com.qai.testcases.ModuleDirectory.Modules;
import com.qai.testcases.TestCaseModel.Content;
import com.qai.testcases.TestCaseModel.Ref;
import com.qai.testcases.TestCaseStore;
import com.qai.testrepository.PublicationService;
import com.qai.testrepository.PublicationService.FileSpec;
import com.qai.testrepository.PublicationService.PlanCase;
import com.qai.testrepository.PublicationService.PublishCommand;
import com.qai.testrepository.RepositoryService;
import com.qai.testrepository.RepositoryService.ActiveFile;
import com.qai.testrepository.ScriptPaths;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Playwright script generation and manual-edit validation runs.
 *
 * <pre>
 * GENERATE: QUEUED -> BUILDING (script.build, automation) -> [AUTHORING (script.author, ai) -> BUILDING]* ->
 *           PUBLISHING -> PUBLISHED | NO_CHANGES          (FAILED / CANCELLED at any point)
 * VALIDATE: BUILDING (script.build of the candidate tree) -> PUBLISHING -> PUBLISHED | REJECTED
 * </pre>
 *
 * Workers post results to the internal API; the run advances in the same transaction that records them, so each
 * step happens once. Generated code is untrusted until the automation engine's validation pipeline passes; only
 * files that passed are published, everything that still fails after at most {@link #MAX_REPAIRS} authoring
 * rounds is quarantined. Publication goes through {@link PublicationService} (atomic, versioned).
 */
@Service
public class ScriptRunService {

    private static final Logger log = LoggerFactory.getLogger(
        ScriptRunService.class
    );

    public static final String BUILD_JOB = "script.build";
    public static final String AUTHOR_JOB = "script.author";
    static final String BUILD_QUEUE = "automation";
    static final String AUTHOR_QUEUE = "ai";
    static final int MAX_REPAIRS = 2;
    static final int MAX_BUILDS = 5;
    static final int MAX_CASES = 2000;
    static final int AUTHOR_BATCH = 100;
    static final Duration PUBLISHING_TIMEOUT = Duration.ofMinutes(10);
    static final Set<String> ACTIVE = Set.of(
        "QUEUED",
        "BUILDING",
        "AUTHORING",
        "PUBLISHING"
    );
    private static final Pattern ABSOLUTE_PATH = Pattern.compile(
        "(?:[A-Za-z]:[\\\\/]|\\\\\\\\|/(?:home|Users|tmp|var|usr|opt|etc|root|mnt|private)/)[^\\s'\"`)]*"
    );

    /** contract: test-script.schema.json#/$defs/ScriptRunRequest */
    public record Request(
        List<UUID> moduleIds,
        Boolean useAi,
        Boolean overwriteManual,
        String provider,
        String model
    ) {}

    /** contract: ScriptEditRequest */
    public record EditRequest(String content, Integer baseVersion) {}

    /** contract: RunTotals */
    public record Totals(
        int cases,
        int rendered,
        int authored,
        int rejected,
        int unrendered,
        int files,
        int added,
        int updated,
        int unchanged,
        int removed
    ) {
        static final Totals ZERO = new Totals(0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    /** contract: Diagnostic */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Diagnostic(
        String check,
        String severity,
        String path,
        Integer line,
        Integer column,
        String rule,
        UUID caseId,
        String message
    ) {}

    /** contract: CheckResult */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CheckResult(
        String name,
        String status,
        int issues,
        Long durationMs
    ) {}

    /** contract: RepositoryFile */
    public record RepoFile(
        String path,
        String kind,
        String content,
        String sha256,
        List<UUID> caseIds
    ) {}

    /** contract: BuiltTest */
    public record BuiltTest(
        UUID caseId,
        String path,
        String title,
        Integer line
    ) {}

    /** contract: RejectedCase */
    public record Rejected(
        UUID caseId,
        String path,
        String stage,
        String content,
        List<Diagnostic> diagnostics
    ) {}

    /** contract: UnrenderedCase */
    public record Unrendered(UUID caseId, String code, String reason) {}

    /** contract: ScriptBuildResult */
    public record BuildResult(
        Boolean valid,
        List<RepoFile> files,
        List<BuiltTest> tests,
        List<Rejected> rejected,
        List<Unrendered> unrendered,
        List<CheckResult> checks,
        List<Diagnostic> diagnostics,
        Integer listedTests,
        String playwrightVersion
    ) {}

    public record Body(UUID caseId, String body) {}

    /** contract: AuthoredBodies */
    public record Bodies(List<Body> bodies, String ai) {}

    /** contract: ScriptRun */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RunView(
        UUID id,
        String kind,
        String state,
        int attempt,
        Map<String, Object> input,
        String targetPath,
        Totals totals,
        List<CheckResult> checks,
        List<Diagnostic> diagnostics,
        Integer publicationNumber,
        UUID jobId,
        String error,
        Instant createdAt,
        Instant updatedAt,
        Instant finishedAt
    ) {}

    /** Worker acknowledgement of a posted result. */
    public record Ack(UUID runId, String state) {}

    private record Run(
        UUID id,
        UUID projectId,
        String kind,
        String state,
        int attempt,
        int repairs,
        Map<String, Object> input,
        UUID targetScriptId,
        String targetPath,
        Integer baseVersion,
        String candidateKey,
        int basePublication,
        UUID jobId,
        Map<String, String> authored,
        List<Map<String, Object>> pending,
        Totals totals,
        String requestedBy
    ) {
        boolean useAi() {
            return !Boolean.FALSE.equals(input.get("useAi"));
        }
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final JobService jobs;
    private final RepositoryService repository;
    private final PublicationService publications;
    private final StorageService storage;
    private final ModuleDirectory modules;
    private final TestCaseStore cases;
    private final ProjectEventLog events;
    private final AuditService audit;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate tx;

    public ScriptRunService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        JobService jobs,
        RepositoryService repository,
        PublicationService publications,
        StorageService storage,
        ModuleDirectory modules,
        TestCaseStore cases,
        ProjectEventLog events,
        AuditService audit,
        ObjectMapper json,
        Clock clock,
        PlatformTransactionManager transactions
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.jobs = jobs;
        this.repository = repository;
        this.publications = publications;
        this.storage = storage;
        this.modules = modules;
        this.cases = cases;
        this.events = events;
        this.audit = audit;
        this.json = json;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    // --- public API --------------------------------------------------------------------------------------------

    /** Starts a generation run (one active generation per project). */
    public RunView submit(UUID projectId, Request in, String idempotencyKey) {
        QaiPrincipal user = access.require(projectId, Permission.SCRIPT_EDIT);
        return start(
            projectId,
            in,
            idempotencyKey,
            user.userId().toString(),
            Actor.user(user.userId())
        );
    }

    /**
     * Maintenance: selective regeneration of the given modules without AI (deterministic rendering, the same
     * validation pipeline, unchanged files keep their version). Callers check access; {@code actor} names the
     * system component. 409 when a generation run is already active.
     */
    public RunView submitSystem(
        UUID projectId,
        List<UUID> moduleIds,
        String actor,
        String idempotencyKey
    ) {
        return start(
            projectId,
            new Request(moduleIds, false, false, null, null),
            idempotencyKey,
            actor,
            Actor.system(actor)
        );
    }

    private RunView start(
        UUID projectId,
        Request in,
        String idempotencyKey,
        String requestedBy,
        Actor actor
    ) {
        requireActiveProject(projectId);
        Request r = in == null ? new Request(null, null, null, null, null) : in;
        if (
            r.moduleIds() != null && r.moduleIds().size() > 50
        ) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "moduleIds: at most 50"
        );
        if (
            idempotencyKey != null &&
            !idempotencyKey.matches("^[A-Za-z0-9._:-]{1,128}$")
        ) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "Invalid Idempotency-Key"
        );
        Map<String, Object> input = new LinkedHashMap<>();
        if (r.moduleIds() != null && !r.moduleIds().isEmpty()) {
            Modules mods = modules.load(projectId);
            for (UUID m : r.moduleIds())
                if (mods.path(m) == null) throw QaiException.notFound(
                    "Module",
                    m
                );
            input.put(
                "moduleIds",
                r.moduleIds().stream().distinct().map(UUID::toString).toList()
            );
        }
        input.put("useAi", !Boolean.FALSE.equals(r.useAi()));
        input.put("overwriteManual", Boolean.TRUE.equals(r.overwriteManual()));
        if (r.provider() != null && !r.provider().isBlank()) input.put(
            "provider",
            limit(r.provider(), 64)
        );
        if (r.model() != null && !r.model().isBlank()) input.put(
            "model",
            limit(r.model(), 200)
        );
        if (idempotencyKey != null) input.put("idempotencyKey", idempotencyKey);
        UUID runId = tx.execute(s -> {
            jdbc.queryForList(
                "SELECT id FROM projects WHERE id = :p FOR UPDATE",
                p(projectId)
            );
            if (idempotencyKey != null) {
                List<String> same = jdbc.queryForList(
                    "SELECT id FROM script_runs WHERE project_id = :p AND kind = 'GENERATE' AND " +
                        "JSON_UNQUOTE(JSON_EXTRACT(input, '$.idempotencyKey')) = :k",
                    p(projectId).addValue("k", idempotencyKey),
                    String.class
                );
                if (!same.isEmpty()) return UUID.fromString(same.get(0));
            }
            Long active = jdbc.queryForObject(
                "SELECT COUNT(*) FROM script_runs WHERE project_id = :p AND kind = 'GENERATE' AND state IN (:active)",
                p(projectId).addValue("active", ACTIVE),
                Long.class
            );
            if (active != null && active > 0) throw new QaiException(
                ErrorCode.CONFLICT,
                "A script generation run is already in progress for this project"
            );
            UUID id = Ids.newId();
            insertRun(
                id,
                projectId,
                "GENERATE",
                input,
                null,
                null,
                null,
                null,
                requestedBy
            );
            submitBuild(load(projectId, id), 1);
            events.append(
                EventDraft.of(
                    "script.run_requested",
                    projectId,
                    EventStage.SCRIPT_GENERATION,
                    EventSeverity.INFO,
                    "Playwright script generation requested" +
                        (Boolean.FALSE.equals(input.get("useAi"))
                            ? " (deterministic rendering only)"
                            : "")
                ).withRun(id)
            );
            audit.record(
                actor,
                "script.generation_requested",
                "script_run",
                id.toString(),
                projectId,
                AuditService.Outcome.SUCCESS,
                Map.of(
                    "useAi",
                    input.get("useAi"),
                    "overwriteManual",
                    input.get("overwriteManual")
                )
            );
            return id;
        });
        return view(projectId, runId, false);
    }

    /** The state of a run (maintenance follows the runs it queued; callers check access). */
    public java.util.Optional<String> runState(UUID projectId, UUID runId) {
        return jdbc
            .queryForList(
                "SELECT state FROM script_runs WHERE project_id = :p AND id = :id",
                p(projectId).addValue("id", runId.toString()),
                String.class
            )
            .stream()
            .findFirst();
    }

    /** A manual edit: validated by the same pipeline as generated code, published only when it passes. */
    public RunView edit(UUID projectId, UUID scriptId, EditRequest in) {
        QaiPrincipal user = access.require(projectId, Permission.SCRIPT_EDIT);
        requireActiveProject(projectId);
        if (
            in == null || in.content() == null || in.baseVersion() == null
        ) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "content and baseVersion are required"
        );
        byte[] bytes = in.content().getBytes(StandardCharsets.UTF_8);
        if (
            bytes.length > PublicationService.MAX_FILE_BYTES
        ) throw new QaiException(
            ErrorCode.PAYLOAD_TOO_LARGE,
            "Repository files are limited to " +
                PublicationService.MAX_FILE_BYTES +
                " bytes"
        );
        RepositoryService.Entry entry = repository.entry(projectId, scriptId);
        if (!"ACTIVE".equals(entry.status())) throw new QaiException(
            ErrorCode.CONFLICT,
            "Only active repository files can be edited"
        );
        if ("MANIFEST".equals(entry.kind())) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "The manifest is written by the publication"
        );
        if (entry.currentVersion() != in.baseVersion()) throw new QaiException(
            ErrorCode.CONFLICT,
            "The file changed since version " +
                in.baseVersion() +
                " (current version " +
                entry.currentVersion() +
                ")"
        );
        UUID runId = Ids.newId();
        String candidateKey = runId + "/candidate/" + entry.path();
        storage.write(
            StorageLocation.of(
                projectId,
                StorageArea.TMP_GENERATION,
                candidateKey
            ),
            new ByteArrayInputStream(bytes),
            PublicationService.MAX_FILE_BYTES,
            true
        );
        tx.executeWithoutResult(s -> {
            insertRun(
                runId,
                projectId,
                "VALIDATE",
                Map.of(
                    "scriptId",
                    scriptId.toString(),
                    "sha256",
                    PublicationService.sha256(bytes)
                ),
                scriptId,
                entry.path(),
                in.baseVersion(),
                candidateKey,
                user.userId().toString()
            );
            submitBuild(load(projectId, runId), 1);
            events.append(
                EventDraft.of(
                    "script.edit_submitted",
                    projectId,
                    EventStage.VALIDATION,
                    EventSeverity.INFO,
                    "Manual edit of " +
                        entry.path() +
                        " submitted for validation"
                ).withRun(runId)
            );
            audit.record(
                Actor.user(user.userId()),
                "script.edited",
                "test_script",
                scriptId.toString(),
                projectId,
                AuditService.Outcome.SUCCESS,
                Map.of(
                    "path",
                    entry.path(),
                    "baseVersion",
                    in.baseVersion(),
                    "runId",
                    runId.toString()
                )
            );
        });
        return view(projectId, runId, false);
    }

    public PageResponse<RunView> list(
        UUID projectId,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.SCRIPT_READ);
        int s =
            size == null || size < 1
                ? 25
                : Math.min(size, PageResponse.MAX_SIZE);
        int pg = page == null || page < 0 ? 0 : page;
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM script_runs WHERE project_id = :p",
            p(projectId),
            Long.class
        );
        List<RunView> items = jdbc.query(
            RUN_VIEW_SQL +
                " WHERE project_id = :p ORDER BY created_at DESC, id LIMIT :limit OFFSET :offset",
            p(projectId)
                .addValue("limit", s)
                .addValue("offset", (long) pg * s),
            (rs, i) -> runView(rs, false)
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    public RunView get(UUID projectId, UUID runId) {
        access.require(projectId, Permission.SCRIPT_READ);
        return view(projectId, runId, true);
    }

    public RunView cancel(UUID projectId, UUID runId) {
        QaiPrincipal user = access.require(projectId, Permission.SCRIPT_EDIT);
        tx.executeWithoutResult(s -> {
            Run run = lock(projectId, runId);
            if (
                !Set.of("QUEUED", "BUILDING", "AUTHORING").contains(run.state())
            ) throw new QaiException(
                ErrorCode.INVALID_STATE_TRANSITION,
                "The run is " + run.state().toLowerCase()
            );
            if (run.jobId() != null) jobs.cancel(
                run.jobId(),
                Actor.user(user.userId())
            );
            finish(run, "CANCELLED", "Cancelled by a user", null);
            events.append(
                EventDraft.of(
                    "script.run_cancelled",
                    projectId,
                    EventStage.SCRIPT_GENERATION,
                    EventSeverity.WARN,
                    "Script run cancelled"
                ).withRun(runId)
            );
        });
        return view(projectId, runId, true);
    }

    // --- internal API (workers) --------------------------------------------------------------------------------

    /** The job must be RUNNING, of the expected type and leased by this worker. */
    public JobView requireLease(UUID jobId, String workerId, String type) {
        JobView job;
        try {
            job = jobs.get(jobId);
        } catch (QaiException e) {
            throw new QaiException(ErrorCode.LEASE_NOT_HELD, "Lease not held");
        }
        boolean held =
            job.state() == JobState.RUNNING &&
            workerId != null &&
            workerId.equals(job.leaseOwner()) &&
            job.leaseExpiresAt() != null &&
            job.leaseExpiresAt().isAfter(clock.instant());
        if (
            !held || !type.equals(job.type()) || job.projectId() == null
        ) throw new QaiException(ErrorCode.LEASE_NOT_HELD, "Lease not held");
        return job;
    }

    /** contract: ScriptBuildContext */
    public Map<String, Object> buildContext(JobView job) {
        Run run = runOf(job);
        UUID projectId = run.projectId();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", run.id().toString());
        out.put("mode", run.kind());
        out.put("attempt", run.attempt());
        out.put("basePublication", run.basePublication());
        List<ActiveFile> active = repository.activeFiles(projectId);
        out.put("roles", roles(projectId));
        out.put("knownCaseIds", knownCases(projectId));
        if ("VALIDATE".equals(run.kind())) {
            String candidate = readTemporary(projectId, run.candidateKey());
            List<Map<String, Object>> files = new ArrayList<>();
            for (ActiveFile f : active) {
                if ("MANIFEST".equals(f.kind())) continue;
                files.add(
                    repoFile(
                        f.path(),
                        f.kind(),
                        f.path().equals(run.targetPath())
                            ? candidate
                            : repository.content(projectId, f.sha256())
                    )
                );
            }
            out.put("cases", List.of());
            out.put("preserved", List.of());
            out.put("files", files);
            return out;
        }
        // GENERATE: the eligible cases (scoped), plus kept files (manual edits and files outside the scope).
        Modules mods = modules.load(projectId);
        Map<UUID, String> directories = directories(mods);
        Set<String> scopeIds = scope(run, mods);
        Set<String> scopeDirs = new HashSet<>();
        for (String id : scopeIds)
            scopeDirs.add(directories.get(UUID.fromString(id)));
        List<Map<String, Object>> buildCases = eligibleCases(
            run,
            scopeIds,
            directories
        );
        boolean overwrite = Boolean.TRUE.equals(
            run.input().get("overwriteManual")
        );
        List<Map<String, Object>> preserved = new ArrayList<>();
        // Published generated specs: their test bodies are carried forward for cases without a new rendering.
        List<Map<String, Object>> previous = new ArrayList<>();
        Set<String> rendered = new HashSet<>();
        for (Map<String, Object> c : buildCases) rendered.add(
            String.valueOf(c.get("id"))
        );
        for (ActiveFile f : active) {
            if ("MANIFEST".equals(f.kind())) continue;
            boolean manual = "MANUAL".equals(f.source());
            // A generated file outside the scope whose cases are all rendered by this run moved with its module
            // (parent discovered later, rename, merge): it is replaced, not kept beside the new file.
            boolean moved =
                !manual &&
                f.cases() != null &&
                !f.cases().isEmpty() &&
                f.cases().stream().allMatch(c -> rendered.contains(c.caseId().toString()));
            boolean outside =
                !scopeIds.isEmpty() &&
                isModuleFile(f.path()) &&
                !scopeDirs.contains(moduleDirectory(f.path())) &&
                !moved;
            if ((manual && !overwrite) || outside) preserved.add(
                repoFile(
                    f.path(),
                    f.kind(),
                    repository.content(projectId, f.sha256())
                )
            );
            else if (!manual && "SPEC".equals(f.kind())) previous.add(
                repoFile(
                    f.path(),
                    f.kind(),
                    repository.content(projectId, f.sha256())
                )
            );
        }
        out.put("cases", buildCases);
        out.put("preserved", preserved);
        out.put("files", previous);
        tx.executeWithoutResult(s ->
            jdbc.update(
                "UPDATE script_runs SET totals = JSON_SET(totals, '$.cases', :n), updated_at = :now WHERE id = :id",
                p(projectId)
                    .addValue("id", run.id().toString())
                    .addValue("n", buildCases.size())
                    .addValue("now", now())
            )
        );
        return out;
    }

    /** Records a build result and advances the run (author, publish, reject or fail). */
    public Ack buildResult(JobView job, BuildResult result) {
        if (
            result == null || result.files() == null || result.checks() == null
        ) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "Malformed build result"
        );
        Run current = runOf(job);
        UUID projectId = current.projectId();
        // Step 1 (short transaction): record the result and decide what comes next.
        String next = tx.execute(s -> {
            Run run = lock(projectId, current.id());
            if (
                !"BUILDING".equals(run.state()) || !job.id().equals(run.jobId())
            ) return "IGNORED";
            List<Diagnostic> diagnostics = sanitize(result.diagnostics());
            jdbc.update(
                "UPDATE script_runs SET checks = CAST(:checks AS JSON), diagnostics = CAST(:d AS JSON), updated_at = :now WHERE id = :id",
                p(projectId)
                    .addValue("id", run.id().toString())
                    .addValue("checks", write(result.checks()))
                    .addValue("d", write(diagnostics))
                    .addValue("now", now())
            );
            if ("VALIDATE".equals(run.kind())) {
                setState(
                    run,
                    Boolean.TRUE.equals(result.valid())
                        ? "PUBLISHING"
                        : "REJECTING"
                );
                return Boolean.TRUE.equals(result.valid())
                    ? "PUBLISH"
                    : "REJECT";
            }
            List<Map<String, Object>> pending = new ArrayList<>();
            if (run.useAi() && run.repairs() < MAX_REPAIRS) {
                for (Rejected r : list(result.rejected())) {
                    if (
                        r.caseId() == null || pending.size() >= AUTHOR_BATCH
                    ) continue;
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("caseId", r.caseId().toString());
                    item.put("diagnostics", sanitize(r.diagnostics()));
                    pending.add(item);
                }
                for (Unrendered u : list(result.unrendered())) {
                    if (
                        !"NO_RENDERER".equals(u.code()) ||
                        run.authored().containsKey(u.caseId().toString()) ||
                        pending.size() >= AUTHOR_BATCH
                    ) continue;
                    pending.add(
                        new LinkedHashMap<>(
                            Map.of("caseId", u.caseId().toString())
                        )
                    );
                }
            }
            if (!pending.isEmpty()) {
                jdbc.update(
                    "UPDATE script_runs SET pending = CAST(:pending AS JSON), updated_at = :now WHERE id = :id",
                    p(projectId)
                        .addValue("id", run.id().toString())
                        .addValue("pending", write(pending))
                        .addValue("now", now())
                );
                submitAuthor(run);
                events.append(
                    EventDraft.of(
                        "script.authoring_requested",
                        projectId,
                        EventStage.SCRIPT_GENERATION,
                        EventSeverity.INFO,
                        pending.size() +
                            " test cases sent to the script-authoring agent (round " +
                            (run.repairs() + 1) +
                            ")"
                    ).withRun(run.id())
                );
                return "AUTHOR";
            }
            if (
                !Boolean.TRUE.equals(result.valid()) && result.files().isEmpty()
            ) {
                finish(
                    run,
                    "FAILED",
                    "The repository framework failed validation; nothing was published",
                    null
                );
                return "FAILED";
            }
            setState(run, "PUBLISHING");
            return "PUBLISH";
        });
        switch (next) {
            case "PUBLISH" -> {
                if ("VALIDATE".equals(current.kind())) publishEdit(
                    current,
                    result
                );
                else publishGeneration(current, result);
            }
            case "REJECT" -> rejectEdit(current, result);
            default -> {
            }
        }
        return new Ack(current.id(), state(projectId, current.id()));
    }

    /** contract: ScriptAuthorContext */
    public Map<String, Object> authorContext(JobView job) {
        Run run = runOf(job);
        if (
            !"AUTHORING".equals(run.state()) || !job.id().equals(run.jobId())
        ) throw new QaiException(
            ErrorCode.CONFLICT,
            "The run is not waiting for authoring"
        );
        Modules mods = modules.load(run.projectId());
        Map<UUID, String> directories = directories(mods);
        Map<String, List<Object>> diagnosticsById = new HashMap<>();
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> item : run.pending()) {
            String id = String.valueOf(item.get("caseId"));
            ids.add(id);
            Object d = item.get("diagnostics");
            if (d instanceof List<?> l) diagnosticsById.put(
                id,
                new ArrayList<>(l)
            );
        }
        List<Map<String, Object>> authorCases = new ArrayList<>();
        for (Map<String, Object> c : casesById(run, ids, directories)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("case", c);
            List<Object> d = diagnosticsById.get(String.valueOf(c.get("id")));
            if (d != null && !d.isEmpty()) item.put("diagnostics", d);
            authorCases.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", run.id().toString());
        out.put("attempt", run.repairs() + 1);
        out.put("cases", authorCases);
        if (run.input().get("provider") != null) out.put(
            "provider",
            run.input().get("provider")
        );
        if (run.input().get("model") != null) out.put(
            "model",
            run.input().get("model")
        );
        return out;
    }

    /** Records authored bodies and starts the next build. */
    public Ack authored(JobView job, Bodies bodies) {
        if (bodies == null || bodies.bodies() == null) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "Malformed bodies"
        );
        Run current = runOf(job);
        tx.executeWithoutResult(s -> {
            Run run = lock(current.projectId(), current.id());
            if (
                !"AUTHORING".equals(run.state()) ||
                !job.id().equals(run.jobId())
            ) return;
            Set<String> asked = new HashSet<>();
            for (Map<String, Object> item : run.pending())
                asked.add(String.valueOf(item.get("caseId")));
            Map<String, String> authored = new TreeMap<>(run.authored());
            int received = 0;
            for (Body b : bodies.bodies()) {
                if (
                    b.caseId() == null ||
                    b.body() == null ||
                    !asked.contains(b.caseId().toString())
                ) continue;
                if (b.body().length() > 20_000) continue;
                authored.put(b.caseId().toString(), b.body());
                received++;
            }
            jdbc.update(
                "UPDATE script_runs SET authored = CAST(:a AS JSON), pending = NULL, repairs = repairs + 1, updated_at = :now WHERE id = :id",
                p(run.projectId())
                    .addValue("id", run.id().toString())
                    .addValue("a", write(authored))
                    .addValue("now", now())
            );
            events.append(
                EventDraft.of(
                    "script.authoring_finished",
                    run.projectId(),
                    EventStage.SCRIPT_GENERATION,
                    "USED".equals(bodies.ai())
                        ? EventSeverity.INFO
                        : EventSeverity.WARN,
                    "Script-authoring agent returned " +
                        received +
                        " of " +
                        asked.size() +
                        " test bodies (" +
                        String.valueOf(bodies.ai()).toLowerCase() +
                        ")"
                ).withRun(run.id())
            );
            submitBuild(load(run.projectId(), run.id()), run.attempt() + 1);
        });
        return new Ack(current.id(), state(current.projectId(), current.id()));
    }

    /** Fails runs whose current job ended without a result, and runs stuck while publishing. */
    public int reconcile() {
        List<Map<String, Object>> stuck = jdbc.queryForList(
            "SELECT r.id, r.project_id, j.state, JSON_UNQUOTE(JSON_EXTRACT(j.error, '$.code')) error_code FROM script_runs r JOIN jobs j ON j.id = r.job_id " +
                "WHERE r.state IN ('BUILDING', 'AUTHORING') AND j.state IN ('FAILED', 'CANCELLED', 'SUCCEEDED', 'PARTIALLY_SUCCEEDED') LIMIT 50",
            new MapSqlParameterSource()
        );
        int n = 0;
        for (Map<String, Object> row : stuck) {
            UUID projectId = UUID.fromString(
                String.valueOf(row.get("project_id"))
            );
            UUID runId = UUID.fromString(String.valueOf(row.get("id")));
            String jobState = String.valueOf(row.get("state"));
            Boolean done = tx.execute(s -> {
                Run run = lock(projectId, runId);
                if (
                    !Set.of("BUILDING", "AUTHORING").contains(run.state())
                ) return false;
                String reason = switch (jobState) {
                    case "CANCELLED" -> "The " +
                        jobLabel(run) +
                        " job was cancelled";
                    case "FAILED" -> "The " +
                        jobLabel(run) +
                        " job failed" +
                        (row.get("error_code") == null
                            ? ""
                            : " (" + row.get("error_code") + ")");
                    default -> "The " +
                        jobLabel(run) +
                        " job ended without reporting a result";
                };
                finish(
                    run,
                    "CANCELLED".equals(jobState) ? "CANCELLED" : "FAILED",
                    reason,
                    null
                );
                events.append(
                    EventDraft.of(
                        "script.run_failed",
                        projectId,
                        EventStage.SCRIPT_GENERATION,
                        EventSeverity.ERROR,
                        reason + "; nothing was published"
                    ).withRun(runId)
                );
                return true;
            });
            if (Boolean.TRUE.equals(done)) n++;
        }
        n += jdbc.update(
            "UPDATE script_runs SET state = 'FAILED', error = 'Publication was interrupted; the repository is unchanged or was recovered', " +
                "finished_at = :now, updated_at = :now, version = version + 1 WHERE state IN ('PUBLISHING', 'REJECTING') AND updated_at < :before",
            new MapSqlParameterSource("now", now()).addValue(
                "before",
                Timestamp.from(clock.instant().minus(PUBLISHING_TIMEOUT))
            )
        );
        return n;
    }

    // --- publication -------------------------------------------------------------------------------------------

    private void publishGeneration(Run run, BuildResult result) {
        UUID projectId = run.projectId();
        try {
            Map<String, String> keys = caseKeys(projectId);
            Map<String, List<PlanCase>> byPath = new HashMap<>();
            int authored = 0;
            for (BuiltTest t : list(result.tests())) {
                if (t.caseId() == null || t.path() == null) continue;
                byPath
                    .computeIfAbsent(t.path(), k -> new ArrayList<>())
                    .add(
                        new PlanCase(
                            t.caseId(),
                            keys.get(t.caseId().toString()),
                            limit(t.title() == null ? "" : t.title(), 600)
                        )
                    );
                if (
                    run.authored().containsKey(t.caseId().toString())
                ) authored++;
            }
            List<FileSpec> files = new ArrayList<>();
            Map<String, byte[]> contents = new HashMap<>();
            for (RepoFile f : result.files()) {
                byte[] bytes = f.content().getBytes(StandardCharsets.UTF_8);
                String sha = PublicationService.sha256(bytes);
                contents.put(sha, bytes);
                files.add(
                    new FileSpec(
                        f.path(),
                        sha,
                        bytes.length,
                        "GENERATED",
                        byPath.getOrDefault(f.path(), List.of())
                    )
                );
            }
            writeTemporaryTree(run, result.files());
            for (Rejected r : list(result.rejected())) {
                repository.recordQuarantine(
                    projectId,
                    run.id(),
                    r.caseId(),
                    r.path(),
                    r.stage() == null ? "policy" : r.stage(),
                    diagnosticMaps(sanitize(r.diagnostics())),
                    r.content()
                );
            }
            PublicationService.Outcome outcome = publications.publish(
                new PublishCommand(
                    projectId,
                    "GENERATE",
                    run.id(),
                    null,
                    run.basePublication(),
                    files,
                    contents,
                    run.requestedBy()
                )
            );
            int tests = list(result.tests()).size();
            Totals totals = new Totals(
                run.totals().cases(),
                tests - authored,
                authored,
                list(result.rejected()).size(),
                list(result.unrendered()).size(),
                files.size(),
                outcome.added(),
                outcome.updated(),
                outcome.unchanged(),
                outcome.removed()
            );
            List<Diagnostic> notes = new ArrayList<>(
                sanitize(result.diagnostics())
            );
            for (Unrendered u : list(result.unrendered()))
                notes.add(
                    new Diagnostic(
                        "traceability",
                        "WARNING",
                        null,
                        null,
                        null,
                        u.code(),
                        u.caseId(),
                        limit("Not automated: " + u.reason(), 1000)
                    )
                );
            tx.executeWithoutResult(s -> {
                Run locked = lock(projectId, run.id());
                if (!"PUBLISHING".equals(locked.state())) return;
                jdbc.update(
                    "UPDATE script_runs SET totals = CAST(:t AS JSON), diagnostics = CAST(:d AS JSON), updated_at = :now WHERE id = :id",
                    p(projectId)
                        .addValue("id", run.id().toString())
                        .addValue("t", write(totals))
                        .addValue(
                            "d",
                            write(notes.subList(0, Math.min(notes.size(), 500)))
                        )
                        .addValue("now", now())
                );
                switch (outcome.status()) {
                    case PUBLISHED -> {
                        finish(locked, "PUBLISHED", null, outcome.number());
                        events.append(
                            EventDraft.of(
                                "script.published",
                                projectId,
                                EventStage.PUBLICATION,
                                totals.rejected() > 0
                                    ? EventSeverity.WARN
                                    : EventSeverity.INFO,
                                "Scripts published as repository version " +
                                    outcome.number() +
                                    ": " +
                                    totals.added() +
                                    " added, " +
                                    totals.updated() +
                                    " updated, " +
                                    totals.removed() +
                                    " removed, " +
                                    totals.rejected() +
                                    " quarantined"
                            ).withRun(run.id())
                        );
                    }
                    case UNCHANGED -> {
                        finish(locked, "NO_CHANGES", null, null);
                        events.append(
                            EventDraft.of(
                                "script.no_changes",
                                projectId,
                                EventStage.PUBLICATION,
                                EventSeverity.INFO,
                                "Generated scripts are identical to the published repository; no new version"
                            ).withRun(run.id())
                        );
                    }
                    case STALE -> {
                        if (locked.attempt() < MAX_BUILDS) {
                            jdbc.update(
                                "UPDATE script_runs SET base_publication = :b WHERE id = :id",
                                p(projectId)
                                    .addValue("id", run.id().toString())
                                    .addValue("b", outcome.number())
                            );
                            submitBuild(
                                load(projectId, run.id()),
                                locked.attempt() + 1
                            );
                        } else {
                            finish(
                                locked,
                                "FAILED",
                                "The repository kept changing during generation; run it again",
                                null
                            );
                        }
                    }
                }
            });
        } catch (RuntimeException e) {
            failPublishing(run, e);
        }
    }

    private void publishEdit(Run run, BuildResult result) {
        UUID projectId = run.projectId();
        try {
            Map<String, String> keys = caseKeys(projectId);
            Map<String, List<PlanCase>> byPath = new HashMap<>();
            for (BuiltTest t : list(result.tests())) {
                if (t.caseId() == null || t.path() == null) continue;
                byPath
                    .computeIfAbsent(t.path(), k -> new ArrayList<>())
                    .add(
                        new PlanCase(
                            t.caseId(),
                            keys.get(t.caseId().toString()),
                            limit(t.title() == null ? "" : t.title(), 600)
                        )
                    );
            }
            List<FileSpec> files = new ArrayList<>();
            Map<String, byte[]> contents = new HashMap<>();
            for (RepoFile f : result.files()) {
                byte[] bytes = f.content().getBytes(StandardCharsets.UTF_8);
                String sha = PublicationService.sha256(bytes);
                contents.put(sha, bytes);
                files.add(
                    new FileSpec(
                        f.path(),
                        sha,
                        bytes.length,
                        f.path().equals(run.targetPath())
                            ? "MANUAL"
                            : "GENERATED",
                        byPath.getOrDefault(f.path(), List.of())
                    )
                );
            }
            PublicationService.Outcome outcome = publications.publish(
                new PublishCommand(
                    projectId,
                    "EDIT",
                    run.id(),
                    null,
                    run.basePublication(),
                    files,
                    contents,
                    run.requestedBy()
                )
            );
            tx.executeWithoutResult(s -> {
                Run locked = lock(projectId, run.id());
                if (!"PUBLISHING".equals(locked.state())) return;
                switch (outcome.status()) {
                    case PUBLISHED -> {
                        finish(locked, "PUBLISHED", null, outcome.number());
                        events.append(
                            EventDraft.of(
                                "script.edit_published",
                                projectId,
                                EventStage.PUBLICATION,
                                EventSeverity.INFO,
                                "Validated edit of " +
                                    run.targetPath() +
                                    " published as repository version " +
                                    outcome.number()
                            ).withRun(run.id())
                        );
                    }
                    case UNCHANGED -> finish(locked, "NO_CHANGES", null, null);
                    case STALE -> {
                        RepositoryService.Entry entry = repository.entry(
                            projectId,
                            run.targetScriptId()
                        );
                        if (
                            locked.attempt() < MAX_BUILDS &&
                            "ACTIVE".equals(entry.status()) &&
                            run.baseVersion() != null &&
                            entry.currentVersion() == run.baseVersion()
                        ) {
                            jdbc.update(
                                "UPDATE script_runs SET base_publication = :b WHERE id = :id",
                                p(projectId)
                                    .addValue("id", run.id().toString())
                                    .addValue("b", outcome.number())
                            );
                            submitBuild(
                                load(projectId, run.id()),
                                locked.attempt() + 1
                            );
                        } else {
                            finish(
                                locked,
                                "REJECTED",
                                "The file changed while the edit was validated; reload it and edit again",
                                null
                            );
                        }
                    }
                }
            });
        } catch (RuntimeException e) {
            failPublishing(run, e);
        }
    }

    private void rejectEdit(Run run, BuildResult result) {
        UUID projectId = run.projectId();
        List<Diagnostic> diagnostics = sanitize(result.diagnostics());
        String candidate = readTemporary(projectId, run.candidateKey());
        String stage = diagnostics
            .stream()
            .filter(d -> "ERROR".equals(d.severity()))
            .map(Diagnostic::check)
            .findFirst()
            .orElse("policy");
        repository.recordQuarantine(
            projectId,
            run.id(),
            null,
            run.targetPath(),
            stage,
            diagnosticMaps(diagnostics),
            candidate
        );
        tx.executeWithoutResult(s -> {
            Run locked = lock(projectId, run.id());
            if (!"REJECTING".equals(locked.state())) return;
            long errors = diagnostics
                .stream()
                .filter(d -> "ERROR".equals(d.severity()))
                .count();
            finish(
                locked,
                "REJECTED",
                "The edit failed validation (" +
                    errors +
                    " errors); the published file is unchanged",
                null
            );
            events.append(
                EventDraft.of(
                    "script.edit_rejected",
                    projectId,
                    EventStage.VALIDATION,
                    EventSeverity.WARN,
                    "Edit of " +
                        run.targetPath() +
                        " failed validation and was quarantined; the published file is unchanged"
                ).withRun(run.id())
            );
        });
    }

    private void failPublishing(Run run, RuntimeException e) {
        log.warn(
            "Script run {} could not be published: {}",
            run.id(),
            e.getMessage()
        );
        tx.executeWithoutResult(s -> {
            Run locked = lock(run.projectId(), run.id());
            if (
                !Set.of("PUBLISHING", "REJECTING").contains(locked.state())
            ) return;
            finish(
                locked,
                "FAILED",
                limit("Publication failed: " + e.getMessage(), 2000),
                null
            );
            events.append(
                EventDraft.of(
                    "script.run_failed",
                    run.projectId(),
                    EventStage.PUBLICATION,
                    EventSeverity.ERROR,
                    "Publication failed; the active repository is unchanged"
                ).withRun(run.id())
            );
        });
    }

    /** The run's validated output under workspace/temporary/{runId}/tests/ (replaced on every attempt). */
    private void writeTemporaryTree(Run run, List<RepoFile> files) {
        try (
            StagingDirectory staging = storage.openStaging(
                run.projectId(),
                StorageArea.TMP_GENERATION
            )
        ) {
            for (RepoFile f : files)
                staging.write(
                    StorageKey.of(f.path()),
                    new ByteArrayInputStream(
                        f.content().getBytes(StandardCharsets.UTF_8)
                    ),
                    PublicationService.MAX_FILE_BYTES
                );
            staging.publish(StorageKey.of(run.id() + "/tests"), true);
        }
    }

    // --- context helpers ---------------------------------------------------------------------------------------

    /** Module id -> repository directory (lowercase_underscore, collisions resolved deterministically). */
    static Map<UUID, String> directories(Modules mods) {
        List<Map.Entry<UUID, String>> sorted = new ArrayList<>(
            mods.paths().entrySet()
        );
        sorted.sort(
            Map.Entry.<UUID, String>comparingByValue().thenComparing(
                Map.Entry.comparingByKey()
            )
        );
        Map<UUID, String> out = new HashMap<>();
        Set<String> used = new HashSet<>();
        used.add("unassigned");
        for (Map.Entry<UUID, String> e : sorted) {
            String dir = ScriptPaths.directoryOf(e.getValue());
            String candidate = dir;
            for (int i = 2; !used.add(candidate); i++) candidate =
                dir + "_" + i;
            out.put(e.getKey(), candidate);
        }
        return out;
    }

    private Set<String> scope(Run run, Modules mods) {
        Set<String> scope = new HashSet<>();
        if (run.input().get("moduleIds") instanceof List<?> ids) {
            for (Object id : ids) {
                String root = mods.path(UUID.fromString(String.valueOf(id)));
                scope.add(String.valueOf(id));
                if (root != null) mods.paths().forEach((m, path) -> {
                    if (path.startsWith(root + "/")) scope.add(m.toString());
                });
            }
        }
        return scope;
    }

    private static boolean isModuleFile(String path) {
        String top = path.contains("/")
            ? path.substring(0, path.indexOf('/'))
            : "";
        return ScriptPaths.CATEGORIES.contains(top) || "test-data".equals(top);
    }

    /** The module directory of a spec or test-data path ("ui/inventory/x.spec.ts" -> "inventory"). */
    static String moduleDirectory(String path) {
        String[] parts = path.split("/");
        int from = parts[0].equals("test-data") ? 2 : 1;
        return String.join(
            "/",
            java.util.Arrays.copyOfRange(parts, from, parts.length - 1)
        );
    }

    private List<Map<String, Object>> eligibleCases(
        Run run,
        Set<String> scopeIds,
        Map<UUID, String> directories
    ) {
        MapSqlParameterSource params = p(run.projectId());
        String filter = "";
        if (!scopeIds.isEmpty()) {
            filter = " AND module_id IN (:scope)";
            params.addValue("scope", scopeIds);
        }
        List<String> ids = jdbc.queryForList(
            "SELECT id FROM test_cases WHERE project_id = :p AND status IN ('VALIDATED', 'READY_FOR_AUTOMATION', 'AUTOMATED') " +
                "AND (automation_feasibility IS NULL OR automation_feasibility <> 'MANUAL_ONLY') " +
                "AND (mutation_risk IS NULL OR mutation_risk IN ('NONE', 'LOW'))" +
                filter +
                " ORDER BY CAST(SUBSTRING(case_key, 4) AS UNSIGNED), id LIMIT " +
                MAX_CASES,
            params,
            String.class
        );
        return casesById(run, ids, directories);
    }

    /** BuildCase objects (contract) with the evidence each case cites. */
    private List<Map<String, Object>> casesById(
        Run run,
        List<String> ids,
        Map<UUID, String> directories
    ) {
        if (ids.isEmpty()) return List.of();
        UUID projectId = run.projectId();
        record Row(
            String id,
            String key,
            String moduleId,
            String status,
            String content
        ) {}
        Map<String, Row> rows = new LinkedHashMap<>();
        for (String id : ids) rows.put(id, null);
        jdbc.query(
            "SELECT c.id, c.case_key, c.module_id, c.status, CAST(v.content AS CHAR) content FROM test_cases c JOIN test_case_versions v " +
                "ON v.project_id = c.project_id AND v.test_case_id = c.id AND v.version_number = c.current_version " +
                "WHERE c.project_id = :p AND c.id IN (:ids)",
            p(projectId).addValue("ids", ids),
            rs -> {
                rows.put(
                    rs.getString(1),
                    new Row(
                        rs.getString(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getString(5)
                    )
                );
            }
        );
        Map<String, Content> contents = new LinkedHashMap<>();
        Set<String> pageIds = new HashSet<>();
        Set<String> elementIds = new HashSet<>();
        Set<String> endpointIds = new HashSet<>();
        for (Row r : rows.values()) {
            if (r == null) continue;
            Content c =
                r.content() == null
                    ? cases
                          .content(projectId, UUID.fromString(r.id()), null)
                          .orElse(null)
                    : readContent(r.content());
            if (c == null) continue;
            contents.put(r.id(), c);
            for (Ref ref : c.evidenceRefs() == null
                ? List.<Ref>of()
                : c.evidenceRefs()) {
                if (ref.id() == null) continue;
                switch (ref.kind()) {
                    case "PAGE" -> pageIds.add(ref.id().toString());
                    case "UI_ELEMENT" -> elementIds.add(ref.id().toString());
                    case "API_ENDPOINT" -> endpointIds.add(ref.id().toString());
                    default -> {
                    }
                }
            }
        }
        Map<String, Map<String, Object>> elements = elements(
            projectId,
            elementIds
        );
        for (Map<String, Object> e : elements.values())
            pageIds.add(String.valueOf(e.get("pageId")));
        Map<String, Map<String, Object>> pages = pages(projectId, pageIds);
        Map<String, Map<String, Object>> endpoints = endpoints(
            projectId,
            endpointIds
        );
        List<Map<String, Object>> out = new ArrayList<>();
        for (Row r : rows.values()) {
            if (r == null || !contents.containsKey(r.id())) continue;
            Content c = contents.get(r.id());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id());
            m.put("key", r.key());
            m.put("title", limit(c.title(), 500));
            m.put(
                "category",
                c.category() == null ? "FUNCTIONAL" : c.category()
            );
            if (c.subcategory() != null) m.put("subcategory", c.subcategory());
            if (c.intent() != null) m.put("intent", limit(c.intent(), 500));
            m.put(
                "directory",
                r.moduleId() == null
                    ? "unassigned"
                    : directories.getOrDefault(
                          UUID.fromString(r.moduleId()),
                          "unassigned"
                      )
            );
            if (c.requiredRole() != null && !c.requiredRole().isBlank()) m.put(
                "requiredRole",
                limit(c.requiredRole(), 100)
            );
            if (c.priority() != null) m.put("priority", c.priority());
            m.put(
                "tags",
                c.tags() == null
                    ? List.of()
                    : c
                          .tags()
                          .stream()
                          .limit(20)
                          .map(t -> limit(t, 64))
                          .toList()
            );
            m.put(
                "preconditions",
                c.preconditions() == null
                    ? List.of()
                    : c
                          .preconditions()
                          .stream()
                          .limit(30)
                          .map(t -> limit(t, 1000))
                          .toList()
            );
            List<Map<String, Object>> steps = new ArrayList<>();
            for (var st : c.steps() == null
                ? List.<com.qai.testcases.TestCaseModel.Step>of()
                : c.steps()) {
                if (steps.size() >= 50) break;
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("action", limit(st.action(), 2000));
                if (st.expected() != null) s.put(
                    "expected",
                    limit(st.expected(), 2000)
                );
                if (st.basis() != null) s.put("basis", st.basis());
                steps.add(s);
            }
            m.put("steps", steps);
            List<Map<String, Object>> expected = new ArrayList<>();
            for (var e : c.expectedResults() == null
                ? List.<com.qai.testcases.TestCaseModel.Expected>of()
                : c.expectedResults()) {
                if (expected.size() >= 30) break;
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("text", limit(e.text(), 2000));
                if (e.basis() != null) x.put("basis", e.basis());
                expected.add(x);
            }
            m.put("expectedResults", expected);
            List<Map<String, Object>> data = new ArrayList<>();
            for (var d : c.testData() == null
                ? List.<com.qai.testcases.TestCaseModel.DataItem>of()
                : c.testData()) {
                if (data.size() >= 30) break;
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("name", limit(d.name(), 100));
                if (d.description() != null) x.put(
                    "description",
                    limit(d.description(), 500)
                );
                if (d.sensitive() != null) x.put("sensitive", d.sensitive());
                data.add(x);
            }
            m.put("testData", data);
            List<Map<String, Object>> casePages = new ArrayList<>();
            List<Map<String, Object>> caseElements = new ArrayList<>();
            List<Map<String, Object>> caseEndpoints = new ArrayList<>();
            Set<String> seenPages = new HashSet<>();
            for (Ref ref : c.evidenceRefs() == null
                ? List.<Ref>of()
                : c.evidenceRefs()) {
                if (ref.id() == null) continue;
                String id = ref.id().toString();
                switch (ref.kind()) {
                    case "PAGE" -> {
                        if (
                            pages.containsKey(id) &&
                            seenPages.add(id) &&
                            casePages.size() < 20
                        ) casePages.add(pages.get(id));
                    }
                    case "UI_ELEMENT" -> {
                        Map<String, Object> e = elements.get(id);
                        if (e != null && caseElements.size() < 60) {
                            caseElements.add(e);
                            String pg = String.valueOf(e.get("pageId"));
                            if (
                                pages.containsKey(pg) &&
                                seenPages.add(pg) &&
                                casePages.size() < 20
                            ) casePages.add(pages.get(pg));
                        }
                    }
                    case "API_ENDPOINT" -> {
                        if (
                            endpoints.containsKey(id) &&
                            caseEndpoints.size() < 20
                        ) caseEndpoints.add(endpoints.get(id));
                    }
                    default -> {
                    }
                }
            }
            m.put(
                "evidence",
                Map.of(
                    "pages",
                    casePages,
                    "elements",
                    caseElements,
                    "endpoints",
                    caseEndpoints
                )
            );
            String body = run.authored().get(r.id());
            if (body != null) m.put("body", body);
            out.add(m);
        }
        return out;
    }

    private Map<String, Map<String, Object>> pages(
        UUID projectId,
        Set<String> ids
    ) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (ids.isEmpty()) return out;
        jdbc.query(
            "SELECT id, route_key, title, CAST(headings AS CHAR) headings FROM application_pages WHERE project_id = :p AND id IN (:ids)",
            p(projectId).addValue("ids", ids),
            rs -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", rs.getString(1));
                m.put("routeKey", limit(rs.getString(2), 2048));
                m.put(
                    "title",
                    rs.getString(3) == null ? "" : limit(rs.getString(3), 1000)
                );
                m.put("headings", headings(rs.getString(4)));
                m.put("access", new ArrayList<Map<String, Object>>());
                out.put(rs.getString(1), m);
            }
        );
        if (out.isEmpty()) return out;
        jdbc.query(
            "SELECT page_id, app_role, access, http_status FROM page_access WHERE project_id = :p AND page_id IN (:ids) ORDER BY page_id, app_role",
            p(projectId).addValue("ids", out.keySet()),
            rs -> {
                Map<String, Object> a = new LinkedHashMap<>();
                String role = rs.getString(2);
                a.put(
                    "role",
                    role == null || role.isEmpty()
                        ? "anonymous"
                        : limit(role, 100)
                );
                a.put("access", rs.getString(3));
                int status = rs.getInt(4);
                if (!rs.wasNull()) a.put("httpStatus", status);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> list = (List<Map<String, Object>>) out
                    .get(rs.getString(1))
                    .get("access");
                if (list.size() < 50) list.add(a);
            }
        );
        return out;
    }

    private Map<String, Map<String, Object>> elements(
        UUID projectId,
        Set<String> ids
    ) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (ids.isEmpty()) return out;
        jdbc.query(
            "SELECT id, page_id, kind, role, name, locator, CAST(attributes AS CHAR) attrs, revealed_by FROM ui_elements " +
                "WHERE project_id = :p AND id IN (:ids)",
            p(projectId).addValue("ids", ids),
            rs -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", rs.getString(1));
                m.put("pageId", rs.getString(2));
                m.put("kind", rs.getString(3));
                if (rs.getString(4) != null) m.put(
                    "role",
                    limit(rs.getString(4), 64)
                );
                m.put(
                    "name",
                    limit(rs.getString(5) == null ? "" : rs.getString(5), 500)
                );
                m.put("locator", limit(rs.getString(6), 1000));
                if (rs.getString(7) != null) m.put(
                    "attributes",
                    attributes(rs.getString(7))
                );
                if (rs.getString(8) != null) m.put(
                    "revealedBy",
                    limit(rs.getString(8), 1000)
                );
                out.put(rs.getString(1), m);
            }
        );
        return out;
    }

    private Map<String, Map<String, Object>> endpoints(
        UUID projectId,
        Set<String> ids
    ) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (ids.isEmpty()) return out;
        jdbc.query(
            "SELECT id, method, route, CAST(statuses AS CHAR) statuses, content_type, CAST(response_shape AS CHAR) shape FROM api_endpoints " +
                "WHERE project_id = :p AND id IN (:ids) AND blocked = FALSE",
            p(projectId).addValue("ids", ids),
            rs -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", rs.getString(1));
                m.put("method", rs.getString(2));
                m.put("route", limit(rs.getString(3), 2048));
                m.put("statuses", statuses(rs.getString(4)));
                if (rs.getString(5) != null) m.put(
                    "contentType",
                    limit(rs.getString(5), 200)
                );
                if (rs.getString(6) != null) m.put(
                    "responseShape",
                    readJson(rs.getString(6))
                );
                out.put(rs.getString(1), m);
            }
        );
        return out;
    }

    private List<String> roles(UUID projectId) {
        return jdbc
            .queryForList(
                "SELECT DISTINCT app_role FROM page_access WHERE project_id = :p AND app_role IS NOT NULL AND app_role <> '' " +
                    "ORDER BY app_role LIMIT 50",
                p(projectId),
                String.class
            )
            .stream()
            .map(r -> limit(r, 100))
            .toList();
    }

    private List<String> knownCases(UUID projectId) {
        return jdbc.queryForList(
            "SELECT id FROM test_cases WHERE project_id = :p AND status <> 'ARCHIVED' ORDER BY id LIMIT 5000",
            p(projectId),
            String.class
        );
    }

    private Map<String, String> caseKeys(UUID projectId) {
        Map<String, String> out = new HashMap<>();
        jdbc.query(
            "SELECT id, case_key FROM test_cases WHERE project_id = :p",
            p(projectId),
            rs -> {
                out.put(rs.getString(1), rs.getString(2));
            }
        );
        return out;
    }

    private static Map<String, Object> repoFile(
        String path,
        String kind,
        String content
    ) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path);
        m.put("kind", kind);
        m.put("content", content);
        return m;
    }

    // --- run persistence ---------------------------------------------------------------------------------------

    private static final String RUN_VIEW_SQL =
        "SELECT id, kind, state, attempt, CAST(input AS CHAR) input, target_path, CAST(totals AS CHAR) totals, " +
        "CAST(checks AS CHAR) checks, CAST(diagnostics AS CHAR) diagnostics, publication_number, job_id, error, created_at, " +
        "updated_at, finished_at FROM script_runs";

    private void insertRun(
        UUID id,
        UUID projectId,
        String kind,
        Map<String, Object> input,
        UUID targetScriptId,
        String targetPath,
        Integer baseVersion,
        String candidateKey,
        String requestedBy
    ) {
        Timestamp now = now();
        jdbc.update(
            "INSERT INTO script_runs (id, project_id, kind, state, input, target_script_id, target_path, base_version, candidate_key, " +
                "base_publication, totals, requested_by, created_at, updated_at) VALUES (:id, :p, :k, 'QUEUED', CAST(:input AS JSON), " +
                ":script, :path, :bv, :ck, :base, CAST(:totals AS JSON), :by, :now, :now)",
            p(projectId)
                .addValue("id", id.toString())
                .addValue("k", kind)
                .addValue("input", write(input))
                .addValue(
                    "script",
                    targetScriptId == null ? null : targetScriptId.toString()
                )
                .addValue("path", targetPath)
                .addValue("bv", baseVersion)
                .addValue("ck", candidateKey)
                .addValue("base", publications.head(projectId).number())
                .addValue("totals", write(Totals.ZERO))
                .addValue("by", requestedBy)
                .addValue("now", now)
        );
    }

    /** Submits the next build job (in the caller's transaction) and moves the run to BUILDING. */
    private void submitBuild(Run run, int attempt) {
        JobView job = jobs
            .submit(
                new SubmitJobRequest(
                    run.projectId(),
                    BUILD_JOB,
                    BUILD_QUEUE,
                    Map.of("runId", run.id().toString(), "attempt", attempt),
                    null,
                    2,
                    null
                ),
                "script-run:" + run.id() + ":build:" + attempt,
                Actor.system("script-runs")
            )
            .job();
        jdbc.update(
            "UPDATE script_runs SET state = 'BUILDING', attempt = :a, job_id = :j, updated_at = :now, version = version + 1 WHERE id = :id",
            p(run.projectId())
                .addValue("id", run.id().toString())
                .addValue("a", attempt)
                .addValue("j", job.id().toString())
                .addValue("now", now())
        );
    }

    private void submitAuthor(Run run) {
        JobView job = jobs
            .submit(
                new SubmitJobRequest(
                    run.projectId(),
                    AUTHOR_JOB,
                    AUTHOR_QUEUE,
                    Map.of(
                        "runId",
                        run.id().toString(),
                        "round",
                        run.repairs() + 1
                    ),
                    null,
                    2,
                    null
                ),
                "script-run:" + run.id() + ":author:" + (run.repairs() + 1),
                Actor.system("script-runs")
            )
            .job();
        jdbc.update(
            "UPDATE script_runs SET state = 'AUTHORING', job_id = :j, updated_at = :now, version = version + 1 WHERE id = :id",
            p(run.projectId())
                .addValue("id", run.id().toString())
                .addValue("j", job.id().toString())
                .addValue("now", now())
        );
    }

    private void setState(Run run, String state) {
        jdbc.update(
            "UPDATE script_runs SET state = :s, updated_at = :now, version = version + 1 WHERE id = :id",
            p(run.projectId())
                .addValue("id", run.id().toString())
                .addValue("s", state)
                .addValue("now", now())
        );
    }

    private void finish(
        Run run,
        String state,
        String error,
        Integer publication
    ) {
        jdbc.update(
            "UPDATE script_runs SET state = :s, error = :e, publication_number = :n, pending = NULL, finished_at = :now, " +
                "updated_at = :now, version = version + 1 WHERE id = :id",
            p(run.projectId())
                .addValue("id", run.id().toString())
                .addValue("s", state)
                .addValue("e", error == null ? null : limit(error, 2000))
                .addValue("n", publication)
                .addValue("now", now())
        );
    }

    private Run runOf(JobView job) {
        Object runId =
            job.payload() == null ? null : job.payload().get("runId");
        if (runId == null) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "The job has no run"
        );
        return load(job.projectId(), UUID.fromString(String.valueOf(runId)));
    }

    private Run load(UUID projectId, UUID runId) {
        return loadRun(projectId, runId, "");
    }

    private Run lock(UUID projectId, UUID runId) {
        return loadRun(projectId, runId, " FOR UPDATE");
    }

    private Run loadRun(UUID projectId, UUID runId, String suffix) {
        List<Run> rows = jdbc.query(
            "SELECT id, project_id, kind, state, attempt, repairs, CAST(input AS CHAR) input, target_script_id, target_path, base_version, " +
                "candidate_key, base_publication, job_id, CAST(authored AS CHAR) authored, CAST(pending AS CHAR) pending, " +
                "CAST(totals AS CHAR) totals, requested_by FROM script_runs WHERE project_id = :p AND id = :id" +
                suffix,
            p(projectId).addValue("id", runId.toString()),
            (rs, i) ->
                new Run(
                    UUID.fromString(rs.getString(1)),
                    UUID.fromString(rs.getString(2)),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getInt(5),
                    rs.getInt(6),
                    readMap(rs.getString(7)),
                    rs.getString(8) == null
                        ? null
                        : UUID.fromString(rs.getString(8)),
                    rs.getString(9),
                    (Integer) rs.getObject(10),
                    rs.getString(11),
                    rs.getInt(12),
                    rs.getString(13) == null
                        ? null
                        : UUID.fromString(rs.getString(13)),
                    rs.getString(14) == null
                        ? Map.of()
                        : read(
                              rs.getString(14),
                              new TypeReference<Map<String, String>>() {}
                          ),
                    rs.getString(15) == null
                        ? List.of()
                        : read(
                              rs.getString(15),
                              new TypeReference<List<Map<String, Object>>>() {}
                          ),
                    rs.getString(16) == null
                        ? Totals.ZERO
                        : read(
                              rs.getString(16),
                              new TypeReference<Totals>() {}
                          ),
                    rs.getString(17)
                )
        );
        if (rows.isEmpty()) throw QaiException.notFound("Script run", runId);
        return rows.get(0);
    }

    private String state(UUID projectId, UUID runId) {
        return jdbc.queryForObject(
            "SELECT state FROM script_runs WHERE project_id = :p AND id = :id",
            p(projectId).addValue("id", runId.toString()),
            String.class
        );
    }

    private RunView view(UUID projectId, UUID runId, boolean detail) {
        List<RunView> rows = jdbc.query(
            RUN_VIEW_SQL + " WHERE project_id = :p AND id = :id",
            p(projectId).addValue("id", runId.toString()),
            (rs, i) -> runView(rs, detail)
        );
        if (rows.isEmpty()) throw QaiException.notFound("Script run", runId);
        return rows.get(0);
    }

    private RunView runView(ResultSet rs, boolean detail) throws SQLException {
        Map<String, Object> input = new LinkedHashMap<>(
            readMap(rs.getString(5))
        );
        input.remove("idempotencyKey");
        String state = rs.getString(3);
        return new RunView(
            UUID.fromString(rs.getString(1)),
            rs.getString(2),
            "REJECTING".equals(state) ? "PUBLISHING" : state,
            rs.getInt(4),
            input,
            rs.getString(6),
            read(rs.getString(7), new TypeReference<Totals>() {}),
            rs.getString(8) == null
                ? List.of()
                : read(
                      rs.getString(8),
                      new TypeReference<List<CheckResult>>() {}
                  ),
            detail && rs.getString(9) != null
                ? read(
                      rs.getString(9),
                      new TypeReference<List<Diagnostic>>() {}
                  )
                : null,
            (Integer) rs.getObject(10),
            rs.getString(11) == null ? null : UUID.fromString(rs.getString(11)),
            rs.getString(12),
            rs.getTimestamp(13).toInstant(),
            rs.getTimestamp(14).toInstant(),
            rs.getTimestamp(15) == null ? null : rs.getTimestamp(15).toInstant()
        );
    }

    private static String jobLabel(Run run) {
        return "AUTHORING".equals(run.state())
            ? "script authoring"
            : "script build";
    }

    // --- sanitizing & JSON -------------------------------------------------------------------------------------

    /** Diagnostics are bounded, never carry absolute paths, and only name valid repository paths. */
    static List<Diagnostic> sanitize(List<Diagnostic> in) {
        List<Diagnostic> out = new ArrayList<>();
        for (Diagnostic d : in == null ? List.<Diagnostic>of() : in) {
            if (d == null || out.size() >= 500) continue;
            String path = d.path();
            if (path != null) {
                try {
                    ScriptPaths.classify(path);
                } catch (QaiException e) {
                    path = null;
                }
            }
            String message =
                d.message() == null
                    ? ""
                    : ABSOLUTE_PATH.matcher(d.message()).replaceAll("<path>");
            out.add(
                new Diagnostic(
                    d.check() == null ? "policy" : limit(d.check(), 32),
                    "WARNING".equals(d.severity()) ? "WARNING" : "ERROR",
                    path,
                    d.line() != null && d.line() > 0 ? d.line() : null,
                    d.column() != null && d.column() > 0 ? d.column() : null,
                    d.rule() == null ? null : limit(d.rule(), 100),
                    d.caseId(),
                    limit(message, 1000)
                )
            );
        }
        return out;
    }

    private List<Map<String, Object>> diagnosticMaps(
        List<Diagnostic> diagnostics
    ) {
        return json.convertValue(
            diagnostics,
            new TypeReference<List<Map<String, Object>>>() {}
        );
    }

    private String readTemporary(UUID projectId, String key) {
        Optional<InputStream> in = storage.read(
            StorageLocation.of(projectId, StorageArea.TMP_GENERATION, key)
        );
        if (in.isEmpty()) throw new QaiException(
            ErrorCode.STORAGE_FAILURE,
            "The edited content is missing"
        );
        try (InputStream stream = in.get()) {
            return new String(
                stream.readNBytes((int) PublicationService.MAX_FILE_BYTES),
                StandardCharsets.UTF_8
            );
        } catch (IOException e) {
            throw new QaiException(
                ErrorCode.STORAGE_FAILURE,
                "Cannot read the edited content",
                e
            );
        }
    }

    private Content readContent(String value) {
        return read(value, new TypeReference<Content>() {});
    }

    private List<String> headings(String value) {
        if (value == null) return List.of();
        List<String> out = new ArrayList<>();
        for (Object h : read(value, new TypeReference<List<Object>>() {})) {
            if (out.size() >= 50) break;
            Object text = h instanceof Map<?, ?> m ? m.get("text") : h;
            if (text != null) out.add(limit(String.valueOf(text), 500));
        }
        return out;
    }

    private List<Integer> statuses(String value) {
        if (value == null) return List.of();
        List<Integer> out = new ArrayList<>();
        Object v = readJson(value);
        if (v instanceof List<?> l) for (Object s : l)
            if (s instanceof Number n && out.size() < 20) out.add(n.intValue());
        out.sort(Comparator.naturalOrder());
        return out;
    }

    private Map<String, Object> attributes(String value) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (readJson(value) instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                Object v = e.getValue();
                if (
                    v == null ||
                    v instanceof String ||
                    v instanceof Number ||
                    v instanceof Boolean
                ) out.put(
                    limit(String.valueOf(e.getKey()), 100),
                    v instanceof String s ? limit(s, 500) : v
                );
            }
        }
        return out;
    }

    private Object readJson(String value) {
        return value == null
            ? null
            : read(value, new TypeReference<Object>() {});
    }

    private Map<String, Object> readMap(String value) {
        return value == null
            ? Map.of()
            : read(value, new TypeReference<Map<String, Object>>() {});
    }

    private <T> T read(String value, TypeReference<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored JSON is unreadable", e);
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Value not serialisable", e);
        }
    }

    private static <T> List<T> list(List<T> in) {
        return in == null ? List.of() : in;
    }

    static String limit(String s, int max) {
        return s == null ? null : s.length() <= max ? s : s.substring(0, max);
    }

    private Timestamp now() {
        return Timestamp.from(clock.instant());
    }

    private void requireActiveProject(UUID projectId) {
        List<String> status = jdbc.queryForList(
            "SELECT status FROM projects WHERE id = :p",
            p(projectId),
            String.class
        );
        if (status.isEmpty()) throw QaiException.notFound("Project", projectId);
        if (!"ACTIVE".equals(status.get(0))) throw new QaiException(
            ErrorCode.PROJECT_ARCHIVED,
            "The project is archived"
        );
    }

    private static MapSqlParameterSource p(UUID projectId) {
        return new MapSqlParameterSource("p", projectId.toString());
    }
}
