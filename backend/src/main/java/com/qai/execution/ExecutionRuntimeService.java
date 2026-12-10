package com.qai.execution;

import com.qai.artifacts.storage.StorageArea;
import com.qai.artifacts.storage.StorageLocation;
import com.qai.artifacts.storage.StorageService;
import com.qai.artifacts.storage.StoredObject;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.credentials.AuthProfileService;
import com.qai.credentials.AuthProfileService.AuthProfileView;
import com.qai.environments.EnvironmentService;
import com.qai.environments.EnvironmentViews.EnvironmentView;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.execution.ExecutionLimitsService.Limits;
import com.qai.execution.ExecutionStore.BrowserTarget;
import com.qai.execution.ExecutionStore.Counts;
import com.qai.execution.ExecutionStore.Run;
import com.qai.execution.ExecutionStore.Shard;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.JobState;
import com.qai.orchestration.api.JobView;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import com.qai.projects.ProjectService;
import com.qai.testrepository.PublicationService;
import com.qai.testrepository.PublicationService.Plan;
import com.qai.testrepository.PublicationService.PlanCase;
import com.qai.testrepository.PublicationService.PlanFile;
import java.io.InputStream;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The execution workers' side (internal API, lease-checked): context, the published snapshot, discovered inventory,
 * per-test results with their attempts, artifacts and shard completion; plus run finalization, the report job and
 * recovery of shards whose worker died.
 */
@Service
public class ExecutionRuntimeService {

    private static final Logger log = LoggerFactory.getLogger(
        ExecutionRuntimeService.class
    );

    public static final long MAX_ARTIFACT_BYTES = 256L * 1024 * 1024;
    public static final long MAX_RUN_ARTIFACT_BYTES = 8L * 1024 * 1024 * 1024;
    static final Set<String> RUN_ARTIFACTS = Set.of(
        "SCREENSHOT",
        "VIDEO",
        "TRACE",
        "LOG",
        "BLOB",
        "OTHER"
    );
    static final Set<String> REPORT_ARTIFACTS = Set.of(
        "REPORT_HTML",
        "REPORT_JSON",
        "REPORT_JUNIT",
        "LOG"
    );
    private static final java.util.regex.Pattern ARTIFACT_NAME =
        java.util.regex.Pattern.compile(
            "^[A-Za-z0-9_][A-Za-z0-9._@+-]{0,120}(/[A-Za-z0-9_][A-Za-z0-9._@+-]{0,120}){0,7}$"
        );
    private static final java.util.regex.Pattern SHA =
        java.util.regex.Pattern.compile("^[a-f0-9]{64}$");

    // --- worker payloads (contracts in execution.schema.json) ------------------------------------------------------

    public record InventoryTest(
        String testKey,
        String path,
        String title,
        String project,
        Integer line,
        UUID caseId,
        Boolean serial
    ) {}

    public record NotRun(InventoryTest test, String reason) {}

    public record Inventory(
        List<InventoryTest> tests,
        List<Map<String, Object>> browsers,
        List<NotRun> notRun,
        List<String> blocked
    ) {}

    public record TestError(String message, String stack, String location) {}

    public record AttemptReport(
        int retry,
        String status,
        long durationMs,
        TestError error,
        Instant startedAt
    ) {}

    public record TestReport(
        InventoryTest test,
        String outcome,
        List<AttemptReport> attempts
    ) {}

    public record ResultBatch(List<TestReport> tests) {}

    public record ShardFinish(
        String status,
        long durationMs,
        Boolean stoppedEarly,
        String error
    ) {}

    public record ReportFinish(boolean ok, String error) {}

    public record Receipt(UUID id, long sizeBytes, String sha256) {}

    public record Accepted(int accepted) {}

    private record PlanIndex(Map<String, UUID> scripts, Set<UUID> cases) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final JobService jobs;
    private final ExecutionStore store;
    private final ExecutionSelector selector;
    private final ExecutionLimitsService limits;
    private final EnvironmentService environments;
    private final AuthProfileService authProfiles;
    private final ProjectService projects;
    private final PublicationService publications;
    private final StorageService storage;
    private final ProjectEventLog events;
    private final TransactionTemplate tx;
    private final com.qai.testcases.TestCaseService testCases;
    private final Map<String, PlanIndex> planCache = new ConcurrentHashMap<>();

    public ExecutionRuntimeService(
        NamedParameterJdbcTemplate jdbc,
        JobService jobs,
        ExecutionStore store,
        ExecutionSelector selector,
        ExecutionLimitsService limits,
        EnvironmentService environments,
        AuthProfileService authProfiles,
        ProjectService projects,
        PublicationService publications,
        StorageService storage,
        ProjectEventLog events,
        com.qai.testcases.TestCaseService testCases,
        PlatformTransactionManager transactions
    ) {
        this.testCases = testCases;
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.store = store;
        this.selector = selector;
        this.limits = limits;
        this.environments = environments;
        this.authProfiles = authProfiles;
        this.projects = projects;
        this.publications = publications;
        this.storage = storage;
        this.events = events;
        this.tx = new TransactionTemplate(transactions);
    }

    /** The job must be RUNNING (or CANCELLING: it reports what ran), of one of the types and leased by this worker. */
    public JobView requireLease(
        UUID jobId,
        String workerId,
        Set<String> types
    ) {
        JobView job;
        try {
            job = jobs.get(jobId);
        } catch (QaiException e) {
            throw new QaiException(ErrorCode.LEASE_NOT_HELD, "Lease not held");
        }
        boolean held =
            (job.state() == JobState.RUNNING ||
                job.state() == JobState.CANCELLING) &&
            workerId != null &&
            workerId.equals(job.leaseOwner()) &&
            job.leaseExpiresAt() != null &&
            job.leaseExpiresAt().isAfter(store.instantNow());
        if (
            !held || !types.contains(job.type()) || job.projectId() == null
        ) throw new QaiException(ErrorCode.LEASE_NOT_HELD, "Lease not held");
        return job;
    }

    // --- shard jobs ----------------------------------------------------------------------------------------------

    /** contract: ExecutionContext. Marks the shard PREPARING under this worker (a retried job increments attempt). */
    public Map<String, Object> context(JobView job) {
        Run run = runOf(job);
        int shard = shardOf(job);
        if (!run.active()) throw new QaiException(
            ErrorCode.CONFLICT,
            "The run already ended (" + run.state() + ")"
        );
        tx.executeWithoutResult(s -> {
            store.lock(run.projectId(), run.id());
            jdbc.update(
                "UPDATE execution_shards SET state = IF(state = 'CANCELLING', 'CANCELLING', 'PREPARING'), attempt = attempt + 1, " +
                    "worker_id = :w, heartbeat_at = :now, started_at = COALESCE(started_at, :now), error = NULL, updated_at = :now " +
                    "WHERE run_id = :r AND shard_index = :i",
                shardParams(run, shard).addValue("w", job.leaseOwner())
            );
            jdbc.update(
                "UPDATE execution_runs SET state = IF(state = 'QUEUED', 'PREPARING', state), started_at = COALESCE(started_at, :now), " +
                    "updated_at = :now, version = version + 1 WHERE project_id = :p AND id = :id",
                runParams(run)
            );
        });
        EnvironmentView env = environments.get(
            run.projectId(),
            run.environmentId()
        );
        Limits lim = limits.current();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", run.id().toString());
        out.put("shard", shard);
        out.put("shards", run.shardCount());
        out.put("attempt", job.attempt());
        out.put("publicationNumber", run.publicationNumber());
        if (run.manifestSha256() != null) out.put(
            "manifestSha256",
            run.manifestSha256()
        );
        Map<String, Object> environment = new LinkedHashMap<>();
        environment.put("name", env.name());
        environment.put("kind", env.kind());
        environment.put("baseUrl", env.baseUrl());
        if (
            env.apiBaseUrl() != null && !env.apiBaseUrl().isBlank()
        ) environment.put("apiBaseUrl", env.apiBaseUrl());
        List<String> deny = new ArrayList<>();
        if (
            env.executionRestrictions() != null &&
            env.executionRestrictions().blockedPaths() != null
        ) for (String d : env.executionRestrictions().blockedPaths())
            if (d != null && !d.isBlank() && deny.size() < 100) deny.add(
                ExecutionStore.limit(d.trim(), 100)
            );
        environment.put("denyPaths", deny);
        out.put("environment", environment);
        out.put("origins", origins(env));
        ExecutionStore.Resolution res = run.resolved();
        out.put("files", res.files());
        out.put("grep", res.grep());
        out.put("excludeGrep", res.excludeGrep());
        out.put("serialGrep", res.serialGrep());
        out.put("rerunKeys", res.rerunKeys());
        List<Map<String, Object>> targets = new ArrayList<>();
        for (BrowserTarget b : run.config().browsers()) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("project", b.project());
            t.put("engine", b.engine());
            t.put("device", b.device());
            targets.add(t);
        }
        out.put("targets", targets);
        out.put("config", run.config());
        out.put(
            "isolation",
            run.isolation() == null ? lim.isolation() : run.isolation()
        );
        out.put(
            "container",
            Map.of(
                "cpus",
                lim.containerCpus(),
                "memoryMb",
                lim.containerMemoryMb()
            )
        );
        out.put("roles", roles(run, res.roles()));
        out.put("durations", selector.durations(run.projectId(), run.createdAt()));
        if (run.deadlineAt() != null) out.put(
            "deadline",
            run.deadlineAt().toString()
        );
        return out;
    }

    /** contract: ExecutionSnapshot. Every file of the run's repository version, read from the immutable blobs. */
    public Map<String, Object> snapshot(JobView job) {
        Run run = runOf(job);
        Plan plan = selector.plan(run.projectId(), run.publicationNumber());
        List<Map<String, Object>> files = new ArrayList<>();
        for (PlanFile f : plan.files()) {
            if ("MANIFEST".equals(f.kind())) continue;
            String content = publications
                .readBlob(run.projectId(), f.sha256())
                .orElseThrow(() ->
                    new QaiException(
                        ErrorCode.STORAGE_FAILURE,
                        "Repository blob of " + f.path() + " is missing"
                    )
                );
            Map<String, Object> file = new LinkedHashMap<>();
            file.put("path", f.path());
            file.put("sha256", f.sha256());
            file.put("content", content);
            files.add(file);
        }
        return Map.of(
            "publicationNumber",
            run.publicationNumber(),
            "files",
            files
        );
    }

    public void heartbeat(JobView job) {
        Run run = runOf(job);
        jdbc.update(
            "UPDATE execution_shards SET heartbeat_at = :now, worker_id = :w, updated_at = :now WHERE run_id = :r AND shard_index = :i",
            shardParams(run, shardOf(job)).addValue("w", job.leaseOwner())
        );
    }

    /** The tests the shard discovered (placeholders NOT_RUN until results arrive), browser checks and exclusions. */
    public Accepted inventory(JobView job, Inventory in) {
        Run run = runOf(job);
        int shard = shardOf(job);
        if (in == null || in.tests() == null) throw invalid(
            "tests are required"
        );
        if (in.tests().size() > 20_000) throw invalid(
            "At most 20000 tests per shard"
        );
        PlanIndex index = index(run);
        Map<String, BrowserTarget> targets = targets(run);
        tx.executeWithoutResult(s -> {
            store.lock(run.projectId(), run.id());
            Timestamp now = store.now();
            for (InventoryTest t : in.tests())
                insertPlaceholder(run, shard, t, index, targets, now, null);
            if (in.notRun() != null) for (NotRun n : in.notRun()) {
                if (n == null || n.test() == null) continue;
                insertPlaceholder(
                    run,
                    shard,
                    n.test(),
                    index,
                    targets,
                    now,
                    n.reason()
                );
            }
            int count =
                in.tests().size() +
                (in.notRun() == null ? 0 : in.notRun().size());
            jdbc.update(
                "UPDATE execution_shards SET state = IF(state = 'CANCELLING', 'CANCELLING', 'RUNNING'), tests = :n, heartbeat_at = :now, " +
                    "updated_at = :now WHERE run_id = :r AND shard_index = :i",
                shardParams(run, shard).addValue("n", count)
            );
            jdbc.update(
                "UPDATE execution_runs SET state = IF(state IN ('QUEUED', 'PREPARING'), 'RUNNING', state), browsers = CAST(:b AS JSON), " +
                    "blocked = CAST(:bl AS JSON), started_at = COALESCE(started_at, :now), updated_at = :now, version = version + 1 " +
                    "WHERE project_id = :p AND id = :id",
                runParams(run)
                    .addValue(
                        "b",
                        store.write(mergeBrowsers(run, in.browsers()))
                    )
                    .addValue(
                        "bl",
                        store.write(mergeBlocked(run, in.blocked()))
                    )
            );
            store.refreshCounts(run.projectId(), run.id());
        });
        return new Accepted(in.tests().size());
    }

    /** Final outcomes with their attempts; a re-sent test (retried shard) replaces its earlier result. */
    public Accepted results(JobView job, ResultBatch batch) {
        Run run = runOf(job);
        int shard = shardOf(job);
        if (batch == null || batch.tests() == null) throw invalid(
            "tests are required"
        );
        if (batch.tests().size() > 500) throw invalid(
            "At most 500 tests per batch"
        );
        PlanIndex index = index(run);
        Map<String, BrowserTarget> targets = targets(run);
        int accepted = 0;
        for (TestReport r : batch.tests()) {
            if (r == null || r.test() == null || !valid(r.test())) continue;
            if (
                !ExecutionReadService.OUTCOMES.contains(r.outcome())
            ) throw invalid("Unknown outcome " + r.outcome());
            UUID script = index.scripts().get(r.test().path());
            if (script == null) {
                log.warn(
                    "Result for unknown path {} in run {}",
                    r.test().path(),
                    run.id()
                );
                continue;
            }
            accepted++;
            tx.executeWithoutResult(s ->
                storeResult(run, shard, r, script, index, targets)
            );
        }
        tx.executeWithoutResult(s -> {
            store.refreshCounts(run.projectId(), run.id());
            jdbc.update(
                "UPDATE execution_shards SET heartbeat_at = :now, updated_at = :now WHERE run_id = :r AND shard_index = :i",
                shardParams(run, shard)
            );
        });
        return new Accepted(accepted);
    }

    private void storeResult(
        Run run,
        int shard,
        TestReport r,
        UUID script,
        PlanIndex index,
        Map<String, BrowserTarget> targets
    ) {
        insertPlaceholder(
            run,
            shard,
            r.test(),
            index,
            targets,
            store.now(),
            null
        );
        String testId = jdbc.queryForObject(
            "SELECT id FROM execution_tests WHERE run_id = :r AND test_key = :k",
            new MapSqlParameterSource("r", run.id().toString()).addValue(
                "k",
                r.test().testKey()
            ),
            String.class
        );
        List<AttemptReport> attempts =
            r.attempts() == null ? List.of() : r.attempts();
        if (attempts.size() > 30) attempts = attempts.subList(0, 30);
        long duration = 0;
        TestError error = null;
        Instant started = null;
        Instant finished = null;
        for (AttemptReport a : attempts) {
            duration += Math.max(0, a.durationMs());
            if (a.error() != null) error = a.error();
            if (a.startedAt() != null) {
                if (
                    started == null || a.startedAt().isBefore(started)
                ) started = a.startedAt();
                Instant end = a
                    .startedAt()
                    .plusMillis(Math.max(0, a.durationMs()));
                if (finished == null || end.isAfter(finished)) finished = end;
            }
        }
        if (
            "PASSED".equals(r.outcome()) || "SKIPPED".equals(r.outcome())
        ) error = null;
        jdbc.update(
            "UPDATE execution_tests SET outcome = :o, attempts = :a, duration_ms = :d, error = CAST(:e AS JSON), shard_index = :sh, " +
                "started_at = :s, finished_at = :f, updated_at = :now WHERE id = :id",
            new MapSqlParameterSource("id", testId)
                .addValue("o", r.outcome())
                .addValue("a", attempts.size())
                .addValue("d", attempts.isEmpty() ? null : duration)
                .addValue("e", store.write(sanitize(error)))
                .addValue("sh", shard)
                .addValue("s", started == null ? null : Timestamp.from(started))
                .addValue(
                    "f",
                    finished == null ? null : Timestamp.from(finished)
                )
                .addValue("now", store.now())
        );
        jdbc.update(
            "DELETE FROM execution_results WHERE project_id = :p AND execution_test_id = :t",
            new MapSqlParameterSource("p", run.projectId().toString()).addValue(
                "t",
                testId
            )
        );
        BrowserTarget target = targets.get(r.test().project());
        String browser =
            target == null
                ? null
                : switch (target.engine()) {
                      case "FIREFOX" -> "FIREFOX";
                      case "WEBKIT" -> "WEBKIT";
                      default -> "CHROMIUM";
                  };
        UUID caseId =
            r.test().caseId() != null &&
            index.cases().contains(r.test().caseId())
                ? r.test().caseId()
                : null;
        Set<Integer> seen = new HashSet<>();
        for (AttemptReport a : attempts) {
            if (!seen.add(a.retry())) continue;
            Instant at =
                a.startedAt() == null ? store.instantNow() : a.startedAt();
            jdbc.update(
                "INSERT INTO execution_results (id, project_id, execution_run_id, execution_test_id, test_script_id, test_case_id, " +
                    "status, browser, attempt, duration_ms, error, started_at, finished_at) VALUES (:id, :p, :r, :t, :s, :c, :st, :b, " +
                    ":a, :d, CAST(:e AS JSON), :start, :end)",
                new MapSqlParameterSource("id", Ids.newId().toString())
                    .addValue("p", run.projectId().toString())
                    .addValue("r", run.id().toString())
                    .addValue("t", testId)
                    .addValue("s", script.toString())
                    .addValue("c", caseId == null ? null : caseId.toString())
                    .addValue("st", attemptStatus(a.status()))
                    .addValue("b", browser)
                    .addValue("a", a.retry() + 1)
                    .addValue("d", Math.max(0, a.durationMs()))
                    .addValue("e", store.write(sanitize(a.error())))
                    .addValue("start", Timestamp.from(at))
                    .addValue(
                        "end",
                        Timestamp.from(
                            at.plusMillis(Math.max(0, a.durationMs()))
                        )
                    )
            );
        }
    }

    /** Stores one artifact of the run (size-limited, hashed) and links it to a test attempt when given. */
    public Receipt uploadArtifact(
        JobView job,
        String kind,
        String name,
        String testKey,
        Integer retry,
        String contentType,
        InputStream body
    ) {
        Run run = runOf(job);
        boolean report = ExecutionService.REPORT_JOB.equals(job.type());
        if (
            kind == null ||
            !(report ? REPORT_ARTIFACTS : RUN_ARTIFACTS).contains(kind)
        ) throw invalid(
            "Artifact kind " + kind + " is not accepted from this job"
        );
        if (
            name == null ||
            !ARTIFACT_NAME.matcher(name).matches() ||
            name.contains("..")
        ) throw invalid("Invalid artifact name");
        String type =
            contentType == null || contentType.isBlank()
                ? "application/octet-stream"
                : ExecutionStore.limit(contentType.split(";")[0].trim(), 127);
        if (!type.matches("^[a-z0-9.+-]+/[a-z0-9.+-]+$")) type =
            "application/octet-stream";
        Long used = jdbc.queryForObject(
            "SELECT COALESCE(SUM(size_bytes), 0) FROM execution_artifacts WHERE project_id = :p AND run_id = :id",
            runParams(run),
            Long.class
        );
        long room = MAX_RUN_ARTIFACT_BYTES - (used == null ? 0 : used);
        if (room <= 0) throw new QaiException(
            ErrorCode.PAYLOAD_TOO_LARGE,
            "The run's artifact quota is used up"
        );
        UUID id = Ids.newId();
        StorageArea area =
            report || "BLOB".equals(kind)
                ? StorageArea.REPORTS
                : StorageArea.EXECUTION_ARTIFACTS;
        String key = run.id() + "/" + id;
        StoredObject stored = storage.write(
            StorageLocation.of(run.projectId(), area, key),
            body,
            Math.min(MAX_ARTIFACT_BYTES, room),
            false
        );
        String testId = null;
        String attemptId = null;
        if (testKey != null && SHA.matcher(testKey).matches()) {
            List<String> t = jdbc.queryForList(
                "SELECT id FROM execution_tests WHERE run_id = :r AND test_key = :k",
                new MapSqlParameterSource("r", run.id().toString()).addValue(
                    "k",
                    testKey
                ),
                String.class
            );
            if (!t.isEmpty()) {
                testId = t.get(0);
                if (retry != null) attemptId = jdbc
                    .queryForList(
                        "SELECT id FROM execution_results WHERE execution_test_id = :t AND attempt = :a",
                        new MapSqlParameterSource("t", testId).addValue(
                            "a",
                            retry + 1
                        ),
                        String.class
                    )
                    .stream()
                    .filter(java.util.Objects::nonNull)
                    .findFirst()
                    .orElse(null);
            }
        }
        Instant expires = store
            .instantNow()
            .plus(Duration.ofDays(retentionDays(run.projectId())));
        jdbc.update(
            "INSERT INTO execution_artifacts (id, project_id, run_id, test_id, attempt_id, kind, name, storage_area, storage_key, " +
                "content_type, size_bytes, sha256, created_at, expires_at) VALUES (:id, :p, :r, :t, :a, :k, :n, :area, :key, :ct, " +
                ":size, :sha, :now, :exp)",
            new MapSqlParameterSource("id", id.toString())
                .addValue("p", run.projectId().toString())
                .addValue("r", run.id().toString())
                .addValue("t", testId)
                .addValue("a", attemptId)
                .addValue("k", kind)
                .addValue("n", name)
                .addValue("area", area.name())
                .addValue("key", key)
                .addValue("ct", type)
                .addValue("size", stored.sizeBytes())
                .addValue("sha", stored.sha256())
                .addValue("now", store.now())
                .addValue("exp", Timestamp.from(expires))
        );
        return new Receipt(id, stored.sizeBytes(), stored.sha256());
    }

    public Accepted finish(JobView job, ShardFinish in) {
        Run run = runOf(job);
        int shard = shardOf(job);
        if (
            in == null ||
            in.status() == null ||
            !ExecutionStore.TERMINAL_SHARD_STATES.contains(in.status())
        ) throw invalid("status must be COMPLETED, FAILED or CANCELLED");
        tx.executeWithoutResult(s -> {
            store.lock(run.projectId(), run.id());
            jdbc.update(
                "UPDATE execution_shards SET state = :s, stopped_early = :se, error = :e, finished_at = :now, heartbeat_at = :now, " +
                    "updated_at = :now WHERE run_id = :r AND shard_index = :i",
                shardParams(run, shard)
                    .addValue("s", in.status())
                    .addValue("se", Boolean.TRUE.equals(in.stoppedEarly()))
                    .addValue("e", ExecutionStore.limit(in.error(), 2000))
            );
        });
        finalizeIfDone(run.projectId(), run.id());
        return new Accepted(1);
    }

    // --- report job ----------------------------------------------------------------------------------------------

    /** contract: ExecutionReportContext */
    public Map<String, Object> reportContext(JobView job) {
        Run run = runOf(job);
        List<ExecutionReadService.ArtifactView> blobs = jdbc.query(
            "SELECT id, kind, name, content_type, size_bytes, sha256, test_id, attempt_id, created_at, expires_at " +
                "FROM execution_artifacts WHERE project_id = :p AND run_id = :id AND kind = 'BLOB' ORDER BY name",
            runParams(run),
            (rs, i) -> ExecutionReadService.artifact(rs)
        );
        return Map.of("runId", run.id().toString(), "blobs", blobs);
    }

    /** A blob report of this run, for the report job (never another run's or project's). */
    public InputStream blob(JobView job, UUID artifactId) {
        Run run = runOf(job);
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT storage_key FROM execution_artifacts WHERE project_id = :p AND run_id = :id AND id = :a AND kind = 'BLOB'",
            runParams(run).addValue("a", artifactId.toString())
        );
        if (rows.isEmpty()) throw QaiException.notFound("Artifact", artifactId);
        return storage
            .read(
                StorageLocation.of(
                    run.projectId(),
                    StorageArea.REPORTS,
                    String.valueOf(rows.get(0).get("storage_key"))
                )
            )
            .orElseThrow(() -> QaiException.notFound("Artifact", artifactId));
    }

    public Accepted reportFinished(JobView job, ReportFinish in) {
        Run run = runOf(job);
        boolean ok = in != null && in.ok();
        tx.executeWithoutResult(s -> {
            store.lock(run.projectId(), run.id());
            jdbc.update(
                "UPDATE execution_runs SET report_state = :s, updated_at = :now WHERE project_id = :p AND id = :id",
                runParams(run).addValue("s", ok ? "READY" : "FAILED")
            );
            events.append(
                EventDraft.of(
                    ok ? "execution.report_ready" : "execution.report_failed",
                    run.projectId(),
                    EventStage.EXECUTION,
                    ok ? EventSeverity.INFO : EventSeverity.WARN,
                    ok
                        ? "HTML, JSON and JUnit reports are ready"
                        : "The merged report could not be built" +
                              (in == null || in.error() == null
                                  ? ""
                                  : ": " +
                                    ExecutionStore.limit(in.error(), 300))
                ).withRun(run.id())
            );
        });
        if (ok) deleteBlobs(run);
        return new Accepted(1);
    }

    // --- finalization and recovery -------------------------------------------------------------------------------

    /** Ends the run once every shard is terminal: final state, counts, duration, then the report job. */
    public boolean finalizeIfDone(UUID projectId, UUID runId) {
        Boolean done = tx.execute(s -> {
            Run run = store.lock(projectId, runId);
            if (!run.active()) return false;
            List<Shard> shards = store.shards(runId);
            for (Shard sh : shards)
                if (
                    !ExecutionStore.TERMINAL_SHARD_STATES.contains(sh.state())
                ) return false;
            Counts c = store.refreshCounts(projectId, runId);
            boolean cancelled = run.cancelRequestedAt() != null;
            boolean anyFailed = shards
                .stream()
                .anyMatch(x -> "FAILED".equals(x.state()));
            boolean stopped = shards.stream().anyMatch(Shard::stoppedEarly);
            String state;
            if (cancelled) state = "CANCELLED";
            else if (
                c.executed() == 0 &&
                c.skipped() == 0 &&
                (anyFailed || c.selected() == 0)
            ) state = "FAILED";
            else if (anyFailed || stopped || c.notRun() > 0) state =
                "PARTIALLY_COMPLETED";
            else state = "COMPLETED";
            String error = run.error();
            if (error == null && anyFailed) error = shards
                .stream()
                .filter(x -> "FAILED".equals(x.state()) && x.error() != null)
                .map(x -> "Shard " + (x.index() + 1) + ": " + x.error())
                .findFirst()
                .orElse("A shard failed");
            Long blobs = jdbc.queryForObject(
                "SELECT COUNT(*) FROM execution_artifacts WHERE project_id = :p AND run_id = :id AND kind = 'BLOB'",
                new MapSqlParameterSource("p", projectId.toString()).addValue(
                    "id",
                    runId.toString()
                ),
                Long.class
            );
            String reportState =
                blobs != null && blobs > 0 ? "PENDING" : "NONE";
            String reportJob = null;
            if ("PENDING".equals(reportState)) reportJob = jobs
                .submit(
                    new SubmitJobRequest(
                        projectId,
                        ExecutionService.REPORT_JOB,
                        ExecutionService.QUEUE,
                        Map.of("runId", runId.toString()),
                        null,
                        2,
                        null
                    ),
                    "execution:" + runId + ":report",
                    com.qai.audit.AuditService.Actor.system("executions")
                )
                .job()
                .id()
                .toString();
            Instant start =
                run.startedAt() == null ? run.createdAt() : run.startedAt();
            long duration = Math.max(
                0,
                Duration.between(start, store.instantNow()).toMillis()
            );
            jdbc.update(
                "UPDATE execution_runs SET state = :s, error = :e, report_state = :rs, report_job_id = :rj, finished_at = :now, " +
                    "duration_ms = :d, updated_at = :now, version = version + 1 WHERE project_id = :p AND id = :id",
                new MapSqlParameterSource("p", projectId.toString())
                    .addValue("id", runId.toString())
                    .addValue("s", state)
                    .addValue("e", ExecutionStore.limit(error, 2000))
                    .addValue("rs", reportState)
                    .addValue("rj", reportJob)
                    .addValue("d", duration)
                    .addValue("now", store.now())
            );
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("state", state);
            meta.put("counts", store.convert(c, Map.class));
            meta.put("durationMs", duration);
            meta.put("trigger", run.trigger());
            if (run.scheduleId() != null) meta.put(
                "scheduleId",
                run.scheduleId().toString()
            );
            events.append(
                EventDraft.of(
                    "execution.finished",
                    projectId,
                    EventStage.EXECUTION,
                    "COMPLETED".equals(state) &&
                        c.failed() + c.timedOut() + c.interrupted() == 0
                        ? EventSeverity.INFO
                        : EventSeverity.WARN,
                    "Run " +
                        state.toLowerCase(Locale.ROOT).replace('_', ' ') +
                        ": " +
                        c.passed() +
                        " passed, " +
                        c.failed() +
                        " failed, " +
                        c.timedOut() +
                        " timed out, " +
                        c.flaky() +
                        " flaky, " +
                        c.skipped() +
                        " skipped, " +
                        c.notRun() +
                        " not run of " +
                        c.selected() +
                        " (" +
                        c.retries() +
                        " retries) in " +
                        Math.round(duration / 1000.0) +
                        " s"
                )
                    .withRun(runId)
                    .withMetadata(meta)
            );
            return true;
        });
        if (Boolean.TRUE.equals(done)) afterFinished(projectId, runId);
        return Boolean.TRUE.equals(done);
    }

    /**
     * After a run has finalized (its own transaction committed): each module's last execution status, and
     * READY_FOR_AUTOMATION cases whose tests all passed become AUTOMATED. Failures here never change the run's result;
     * they are logged and the next run updates the same data.
     */
    private void afterFinished(UUID projectId, UUID runId) {
        MapSqlParameterSource p = new MapSqlParameterSource(
            "p",
            projectId.toString()
        )
            .addValue("r", runId.toString())
            .addValue("now", store.now());
        try {
            jdbc.update(
                "UPDATE application_modules m JOIN (SELECT tc.module_id mid, MAX(CASE WHEN t.outcome IN " +
                    "('FAILED', 'TIMED_OUT', 'INTERRUPTED') THEN 2 WHEN t.outcome = 'FLAKY' THEN 1 ELSE 0 END) worst " +
                    "FROM execution_tests t JOIN test_cases tc ON tc.project_id = t.project_id AND tc.id = t.test_case_id " +
                    "WHERE t.project_id = :p AND t.run_id = :r AND tc.module_id IS NOT NULL AND t.outcome IN " +
                    "('PASSED', 'FAILED', 'TIMED_OUT', 'INTERRUPTED', 'FLAKY') GROUP BY tc.module_id) x ON x.mid = m.id " +
                    "SET m.last_executed_at = :now, m.last_execution_status = CASE x.worst WHEN 2 THEN 'FAILED' " +
                    "WHEN 1 THEN 'FLAKY' ELSE 'PASSED' END WHERE m.project_id = :p",
                p
            );
            List<UUID> passed = jdbc.queryForList(
                "SELECT test_case_id FROM execution_tests WHERE project_id = :p AND run_id = :r AND test_case_id IS NOT NULL " +
                    "GROUP BY test_case_id HAVING SUM(outcome IN ('PASSED', 'FLAKY')) > 0 AND " +
                    "SUM(outcome IN ('FAILED', 'TIMED_OUT', 'INTERRUPTED')) = 0 LIMIT 5000",
                p,
                String.class
            )
                .stream()
                .map(UUID::fromString)
                .toList();
            testCases.markAutomated(projectId, passed, runId);
        } catch (RuntimeException e) {
            log.warn(
                "Post-run updates failed for run {} (module status, AUTOMATED cases): {}",
                runId,
                e.toString()
            );
        }
    }

    /**
     * Recovery: shards whose job was re-queued after its worker stopped heart-beating go back to QUEUED; shards whose
     * job ended without a finish call are failed; runs whose shards are all done are finalized; report jobs that
     * ended without a result mark the report FAILED.
     */
    public int reconcile() {
        int n = 0;
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT s.run_id, s.shard_index, s.project_id, s.state, s.worker_id, j.state job_state, " +
                "JSON_UNQUOTE(JSON_EXTRACT(j.error, '$.code')) code FROM execution_shards s JOIN jobs j ON j.id = s.job_id " +
                "WHERE s.state NOT IN ('COMPLETED', 'FAILED', 'CANCELLED') AND (j.state IN ('FAILED', 'CANCELLED', 'SUCCEEDED', " +
                "'PARTIALLY_SUCCEEDED') OR (j.state = 'QUEUED' AND s.state IN ('PREPARING', 'RUNNING'))) LIMIT 200",
            new MapSqlParameterSource()
        );
        Set<String> touched = new LinkedHashSet<>();
        for (Map<String, Object> row : rows) {
            String runId = String.valueOf(row.get("run_id"));
            String projectId = String.valueOf(row.get("project_id"));
            String jobState = String.valueOf(row.get("job_state"));
            Object worker = row.get("worker_id");
            MapSqlParameterSource sp = new MapSqlParameterSource("r", runId)
                .addValue("i", row.get("shard_index"))
                .addValue("now", store.now());
            if ("QUEUED".equals(jobState)) {
                jdbc.update(
                    "UPDATE execution_shards SET state = 'QUEUED', error = :e, updated_at = :now WHERE run_id = :r AND shard_index = :i " +
                        "AND state IN ('PREPARING', 'RUNNING')",
                    sp.addValue(
                        "e",
                        "Worker " +
                            worker +
                            " stopped responding; the shard is retried"
                    )
                );
                tx.executeWithoutResult(s ->
                    events.append(
                        EventDraft.of(
                            "execution.shard_recovered",
                            UUID.fromString(projectId),
                            EventStage.EXECUTION,
                            EventSeverity.WARN,
                            "Shard " +
                                (((Number) row.get("shard_index")).intValue() +
                                    1) +
                                ": worker " +
                                worker +
                                " stopped responding; the shard is queued again and re-runs its tests"
                        ).withRun(UUID.fromString(runId))
                    )
                );
                n++;
                continue;
            }
            String state = "CANCELLED".equals(jobState)
                ? "CANCELLED"
                : "FAILED";
            Object code = row.get("code");
            String error = "CANCELLED".equals(jobState)
                ? null
                : "The shard's job " +
                  ("SUCCEEDED".equals(jobState) ||
                  "PARTIALLY_SUCCEEDED".equals(jobState)
                      ? "ended without reporting completion"
                      : "failed" + (code == null ? "" : " (" + code + ")"));
            jdbc.update(
                "UPDATE execution_shards SET state = :s, error = COALESCE(:e, error), finished_at = :now, updated_at = :now " +
                    "WHERE run_id = :r AND shard_index = :i",
                sp.addValue("s", state).addValue("e", error)
            );
            touched.add(projectId + "|" + runId);
            n++;
        }
        // Runs whose shards are all terminal (e.g. every shard cancelled while queued).
        for (Map<String, Object> row : jdbc.queryForList(
            "SELECT r.project_id, r.id FROM execution_runs r WHERE r.state IN ('QUEUED', 'PREPARING', 'RUNNING', 'CANCELLING') " +
                "AND NOT EXISTS (SELECT 1 FROM execution_shards s WHERE s.run_id = r.id AND s.state NOT IN ('COMPLETED', 'FAILED', 'CANCELLED')) " +
                "LIMIT 100",
            new MapSqlParameterSource()
        ))
            touched.add(row.get("project_id") + "|" + row.get("id"));
        for (String t : touched) {
            String[] parts = t.split("\\|");
            if (
                finalizeIfDone(
                    UUID.fromString(parts[0]),
                    UUID.fromString(parts[1])
                )
            ) n++;
        }
        n += jdbc.update(
            "UPDATE execution_runs r JOIN jobs j ON j.id = r.report_job_id SET r.report_state = 'FAILED', r.updated_at = :now " +
                "WHERE r.report_state = 'PENDING' AND j.state IN ('FAILED', 'CANCELLED', 'SUCCEEDED', 'PARTIALLY_SUCCEEDED')",
            new MapSqlParameterSource("now", store.now())
        );
        return n;
    }

    /** Active runs past their deadline (run timeout), for the maintenance job to cancel. */
    public List<Map<String, Object>> overdue() {
        return jdbc.queryForList(
            "SELECT project_id, id FROM execution_runs WHERE state IN ('QUEUED', 'PREPARING', 'RUNNING') AND deadline_at < :now LIMIT 50",
            new MapSqlParameterSource("now", store.now())
        );
    }

    /** Removes expired artifacts (retention policy); returns how many. */
    public int purgeExpired(int limit) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, project_id, storage_area, storage_key FROM execution_artifacts WHERE expires_at < :now ORDER BY expires_at LIMIT :n",
            new MapSqlParameterSource("now", store.now()).addValue("n", limit)
        );
        int n = 0;
        for (Map<String, Object> r : rows) {
            storage.delete(
                StorageLocation.of(
                    UUID.fromString(String.valueOf(r.get("project_id"))),
                    StorageArea.valueOf(String.valueOf(r.get("storage_area"))),
                    String.valueOf(r.get("storage_key"))
                )
            );
            n += jdbc.update(
                "DELETE FROM execution_artifacts WHERE id = :id",
                new MapSqlParameterSource("id", String.valueOf(r.get("id")))
            );
        }
        return n;
    }

    // --- helpers -------------------------------------------------------------------------------------------------

    private void insertPlaceholder(
        Run run,
        int shard,
        InventoryTest t,
        PlanIndex index,
        Map<String, BrowserTarget> targets,
        Timestamp now,
        String notRunReason
    ) {
        if (!valid(t)) throw invalid("Invalid test entry");
        BrowserTarget target = targets.get(t.project());
        UUID caseId =
            t.caseId() != null && index.cases().contains(t.caseId())
                ? t.caseId()
                : null;
        UUID script = index.scripts().get(t.path());
        String error =
            notRunReason == null
                ? null
                : store.write(
                      Map.of("message", ExecutionStore.limit(notRunReason, 500))
                  );
        jdbc.update(
            "INSERT INTO execution_tests (id, project_id, run_id, test_key, shard_index, test_script_id, test_case_id, path, title, " +
                "project_name, engine, device, module, category, outcome, attempts, error, created_at, updated_at) VALUES (:id, :p, :r, " +
                ":k, :sh, :s, :c, :path, :title, :pn, :en, :dev, :mod, :cat, 'NOT_RUN', 0, CAST(:e AS JSON), :now, :now) " +
                "ON DUPLICATE KEY UPDATE error = IF(outcome = 'NOT_RUN' AND :e IS NOT NULL, CAST(:e AS JSON), error)",
            new MapSqlParameterSource("id", Ids.newId().toString())
                .addValue("p", run.projectId().toString())
                .addValue("r", run.id().toString())
                .addValue("k", t.testKey())
                .addValue("sh", shard)
                .addValue("s", script == null ? null : script.toString())
                .addValue("c", caseId == null ? null : caseId.toString())
                .addValue("path", t.path())
                .addValue("title", ExecutionStore.limit(t.title(), 1000))
                .addValue("pn", t.project())
                .addValue("en", target == null ? null : target.engine())
                .addValue("dev", target == null ? null : target.device())
                .addValue("mod", module(t.path()))
                .addValue("cat", category(t.path()))
                .addValue("e", error)
                .addValue("now", now)
        );
    }

    /** "ui/inventory/products/rendering.spec.ts" -> "inventory/products"; the folder layout is the module tree. */
    static String module(String path) {
        String[] parts = path.split("/");
        if (parts.length <= 2) return null;
        return ExecutionStore.limit(
            String.join(
                "/",
                java.util.Arrays.copyOfRange(parts, 1, parts.length - 1)
            ),
            300
        );
    }

    static String category(String path) {
        int slash = path.indexOf('/');
        return slash <= 0
            ? null
            : ExecutionStore.limit(path.substring(0, slash), 24);
    }

    static boolean valid(InventoryTest t) {
        return (
            t.testKey() != null &&
            SHA.matcher(t.testKey()).matches() &&
            t.path() != null &&
            t.path().length() <= 300 &&
            t.title() != null &&
            t.project() != null &&
            t.project().matches("^[a-z]+-(desktop|mobile|tablet)$")
        );
    }

    static Map<String, Object> sanitize(TestError e) {
        if (e == null) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("message", clean(e.message(), 4000));
        if (e.stack() != null) out.put("stack", clean(e.stack(), 8000));
        if (e.location() != null) out.put("location", clean(e.location(), 400));
        return out;
    }

    /** Strips ANSI escapes and control characters; the event log redacts secrets again when shown. */
    static String clean(String s, int max) {
        if (s == null) return "";
        String out = s
            .replaceAll("\u001B\\[[0-9;?]*[ -/]*[@-~]", "")
            .replaceAll("[\\p{Cntrl}&&[^\n\t]]", "")
            .replaceAll(
                "(?i)(authorization|cookie|password|secret|token)(\\s*[:=]\\s*)\\S+",
                "$1$2[redacted]"
            );
        return ExecutionStore.limit(out, max);
    }

    private static String attemptStatus(String s) {
        return switch (s == null ? "" : s) {
            case "PASSED", "FAILED", "SKIPPED", "TIMED_OUT", "INTERRUPTED" -> s;
            default -> throw invalid("Unknown attempt status " + s);
        };
    }

    private List<String> origins(EnvironmentView env) {
        Set<String> out = new LinkedHashSet<>();
        for (String u : List.of(
            env.baseUrl(),
            env.apiBaseUrl() == null ? "" : env.apiBaseUrl()
        )) {
            String o = origin(u);
            if (o != null) out.add(o);
        }
        if (
            env.allowedOrigins() != null
        ) for (String u : env.allowedOrigins()) {
            String o = origin(u);
            if (o != null && out.size() < 20) out.add(o);
        }
        return new ArrayList<>(out);
    }

    static String origin(String url) {
        if (url == null || url.isBlank()) return null;
        try {
            URI u = URI.create(url.trim());
            if (u.getScheme() == null || u.getHost() == null) return null;
            String scheme = u.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) return null;
            return (
                scheme +
                "://" +
                u.getHost().toLowerCase(Locale.ROOT) +
                (u.getPort() == -1 ? "" : ":" + u.getPort())
            );
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private List<Map<String, Object>> roles(
        Run run,
        List<Map<String, Object>> stored
    ) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (stored == null) return out;
        for (Map<String, Object> r : stored) {
            Map<String, Object> role = new LinkedHashMap<>();
            role.put("role", r.get("role"));
            role.put("caseIds", r.getOrDefault("caseIds", List.of()));
            Object profileId = r.get("authProfileId");
            if (profileId != null) {
                try {
                    AuthProfileView p = authProfiles.get(
                        run.projectId(),
                        UUID.fromString(String.valueOf(profileId))
                    );
                    Map<String, Object> profile = new LinkedHashMap<>();
                    profile.put("id", p.id().toString());
                    profile.put("name", p.name());
                    profile.put("kind", p.kind());
                    if (p.appRole() != null) profile.put(
                        "appRole",
                        p.appRole()
                    );
                    if (p.loginUrl() != null) profile.put(
                        "loginUrl",
                        p.loginUrl()
                    );
                    if (p.credentialId() != null) profile.put(
                        "credentialId",
                        p.credentialId().toString()
                    );
                    profile.put("requiresInteraction", p.requiresInteraction());
                    profile.put(
                        "settings",
                        p.settings() == null ? Map.of() : p.settings()
                    );
                    role.put("authProfile", profile);
                } catch (QaiException e) {
                    log.warn(
                        "Auth profile {} of run {} is gone",
                        profileId,
                        run.id()
                    );
                }
            }
            out.add(role);
        }
        return out;
    }

    private List<Object> mergeBrowsers(
        Run run,
        List<Map<String, Object>> reported
    ) {
        Map<String, Object> byProject = new LinkedHashMap<>();
        String current = jdbc
            .queryForList(
                "SELECT CAST(browsers AS CHAR) FROM execution_runs WHERE project_id = :p AND id = :id",
                runParams(run),
                String.class
            )
            .stream()
            .filter(java.util.Objects::nonNull)
            .findFirst()
            .orElse(null);
        for (Object o : store.readList(current))
            if (o instanceof Map<?, ?> m) byProject.put(
                String.valueOf(m.get("project")),
                o
            );
        if (reported != null) for (Map<String, Object> b : reported) {
            Object project = b.get("project");
            if (project == null) continue;
            Object prev = byProject.get(String.valueOf(project));
            boolean prevAvailable =
                prev instanceof Map<?, ?> pm &&
                Boolean.TRUE.equals(pm.get("available"));
            if (!prevAvailable) byProject.put(String.valueOf(project), b);
        }
        return new ArrayList<>(byProject.values());
    }

    private List<String> mergeBlocked(Run run, List<String> reported) {
        String current = jdbc
            .queryForList(
                "SELECT CAST(blocked AS CHAR) FROM execution_runs WHERE project_id = :p AND id = :id",
                runParams(run),
                String.class
            )
            .stream()
            .filter(java.util.Objects::nonNull)
            .findFirst()
            .orElse(null);
        Set<String> out = new LinkedHashSet<>();
        for (Object o : store.readList(current)) out.add(String.valueOf(o));
        if (reported != null) for (String b : reported)
            if (b != null && out.size() < 50) out.add(
                ExecutionStore.limit(b, 500)
            );
        return new ArrayList<>(out);
    }

    private Map<String, BrowserTarget> targets(Run run) {
        Map<String, BrowserTarget> out = new HashMap<>();
        for (BrowserTarget b : run.config().browsers()) out.put(b.project(), b);
        return out;
    }

    private PlanIndex index(Run run) {
        String key = run.projectId() + ":" + run.publicationNumber();
        PlanIndex cached = planCache.get(key);
        if (cached != null) return cached;
        Plan plan = selector.plan(run.projectId(), run.publicationNumber());
        Map<String, UUID> scripts = new HashMap<>();
        Set<UUID> cases = new HashSet<>();
        for (PlanFile f : plan.files()) {
            scripts.put(f.path(), f.scriptId());
            for (PlanCase c : f.cases()) cases.add(c.caseId());
        }
        if (planCache.size() > 50) planCache.clear();
        PlanIndex index = new PlanIndex(scripts, cases);
        planCache.put(key, index);
        return index;
    }

    private int retentionDays(UUID projectId) {
        int days = limits.current().artifactRetentionDays();
        Integer project = projects.get(projectId).artifactRetentionDays();
        return project == null ? days : Math.min(days, project);
    }

    private void deleteBlobs(Run run) {
        for (Map<String, Object> r : jdbc.queryForList(
            "SELECT id, storage_key FROM execution_artifacts WHERE project_id = :p AND run_id = :id AND kind = 'BLOB'",
            runParams(run)
        )) {
            storage.delete(
                StorageLocation.of(
                    run.projectId(),
                    StorageArea.REPORTS,
                    String.valueOf(r.get("storage_key"))
                )
            );
            jdbc.update(
                "DELETE FROM execution_artifacts WHERE id = :id",
                new MapSqlParameterSource("id", String.valueOf(r.get("id")))
            );
        }
    }

    private Run runOf(JobView job) {
        Object runId =
            job.payload() == null ? null : job.payload().get("runId");
        if (runId == null) throw invalid("The job has no run");
        return store.load(
            job.projectId(),
            UUID.fromString(String.valueOf(runId))
        );
    }

    private static int shardOf(JobView job) {
        Object shard =
            job.payload() == null ? null : job.payload().get("shard");
        if (!(shard instanceof Number n)) throw invalid("The job has no shard");
        return n.intValue();
    }

    private MapSqlParameterSource shardParams(Run run, int shard) {
        return new MapSqlParameterSource("r", run.id().toString())
            .addValue("i", shard)
            .addValue("now", store.now());
    }

    private MapSqlParameterSource runParams(Run run) {
        return new MapSqlParameterSource("p", run.projectId().toString())
            .addValue("id", run.id().toString())
            .addValue("now", store.now());
    }

    private static QaiException invalid(String message) {
        return new QaiException(ErrorCode.VALIDATION_FAILED, message);
    }
}
