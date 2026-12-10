package com.qai.execution;

import com.qai.artifacts.storage.StorageArea;
import com.qai.artifacts.storage.StorageLocation;
import com.qai.artifacts.storage.StorageService;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.web.PageResponse;
import com.qai.execution.ExecutionStore.Counts;
import com.qai.execution.ExecutionStore.Run;
import com.qai.execution.ExecutionStore.Shard;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/** Read side of executions (execution.read): runs, tests, attempts, summaries, artifacts, reports and trends. */
@Service
public class ExecutionReadService {

    static final Set<String> OUTCOMES = Set.of(
        "PASSED",
        "FAILED",
        "SKIPPED",
        "TIMED_OUT",
        "INTERRUPTED",
        "FLAKY",
        "NOT_RUN"
    );
    static final Set<String> STATES = Set.of(
        "QUEUED",
        "PREPARING",
        "RUNNING",
        "CANCELLING",
        "CANCELLED",
        "COMPLETED",
        "PARTIALLY_COMPLETED",
        "FAILED"
    );

    /** contract: ExecutionShardView */
    public record ShardView(
        int index,
        int total,
        String state,
        int attempt,
        UUID jobId,
        String workerId,
        Instant heartbeatAt,
        int tests,
        String error,
        Instant startedAt,
        Instant finishedAt
    ) {}

    /** contract: ExecutionRunView */
    public record RunView(
        UUID id,
        UUID projectId,
        UUID environmentId,
        String environmentName,
        UUID scheduleId,
        UUID rerunOf,
        String trigger,
        String mode,
        String state,
        Map<String, Object> selection,
        ExecutionStore.Config config,
        String isolation,
        int publicationNumber,
        String manifestSha256,
        Counts counts,
        List<Object> browsers,
        List<ShardView> shards,
        String reportState,
        List<String> blocked,
        Long durationMs,
        String error,
        String requestedBy,
        Instant createdAt,
        Instant updatedAt,
        Instant startedAt,
        Instant finishedAt
    ) {}

    /** contract: ExecutionTestView */
    public record TestView(
        UUID id,
        String testKey,
        UUID testCaseId,
        String testCaseKey,
        UUID testScriptId,
        String path,
        String title,
        String project,
        String engine,
        String device,
        String module,
        String category,
        String outcome,
        int attempts,
        Long durationMs,
        Map<String, Object> error,
        int shard,
        Instant startedAt,
        Instant finishedAt
    ) {}

    /** contract: ExecutionArtifactView */
    public record ArtifactView(
        UUID id,
        String kind,
        String name,
        String contentType,
        long sizeBytes,
        String sha256,
        UUID testId,
        UUID attemptId,
        Instant createdAt,
        Instant expiresAt
    ) {}

    /** contract: ExecutionAttemptView */
    public record AttemptView(
        UUID id,
        int retry,
        String status,
        Long durationMs,
        Map<String, Object> error,
        Instant startedAt,
        List<ArtifactView> artifacts
    ) {}

    /** contract: ExecutionTestDetail */
    public record TestDetail(TestView test, List<AttemptView> attempts) {}

    /** contract: ExecutionGroupSummary */
    public record GroupSummary(
        String key,
        String label,
        Counts counts,
        long durationMs
    ) {}

    /** contract: ExecutionSummary */
    public record Summary(
        Counts counts,
        List<GroupSummary> browsers,
        List<GroupSummary> modules,
        List<GroupSummary> categories
    ) {}

    /** contract: ExecutionTrendPoint */
    public record TrendPoint(
        UUID runId,
        Instant createdAt,
        String state,
        Counts counts,
        Long durationMs
    ) {}

    /** An artifact opened for download. */
    public record OpenArtifact(ArtifactView meta, InputStream content) {}

    private static final String TEST_COLUMNS =
        "t.id, t.test_key, t.test_case_id, c.case_key, t.test_script_id, t.path, t.title, t.project_name, t.engine, t.device, " +
        "t.module, t.category, t.outcome, t.attempts, t.duration_ms, CAST(t.error AS CHAR) error, t.shard_index, t.started_at, " +
        "t.finished_at";
    private static final String ARTIFACT_COLUMNS =
        "id, kind, name, content_type, size_bytes, sha256, test_id, attempt_id, created_at, expires_at";

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ExecutionStore store;
    private final StorageService storage;

    public ExecutionReadService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        ExecutionStore store,
        StorageService storage
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.store = store;
        this.storage = storage;
    }

    public PageResponse<RunView> list(
        UUID projectId,
        String state,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.EXECUTION_READ);
        if (state != null && !STATES.contains(state)) throw invalid(
            "Unknown state " + state
        );
        int s =
            size == null || size < 1
                ? 25
                : Math.min(size, PageResponse.MAX_SIZE);
        int pg = page == null || page < 0 ? 0 : page;
        MapSqlParameterSource p = p(projectId);
        String where = " WHERE project_id = :p";
        if (state != null) {
            where += " AND state = :st";
            p.addValue("st", state);
        }
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM execution_runs" + where,
            p,
            Long.class
        );
        p.addValue("limit", s).addValue("offset", (long) pg * s);
        List<UUID> ids = jdbc.query(
            "SELECT id FROM execution_runs" +
                where +
                " ORDER BY created_at DESC, id LIMIT :limit OFFSET :offset",
            p,
            (rs, i) -> UUID.fromString(rs.getString(1))
        );
        List<RunView> items = new ArrayList<>();
        for (UUID id : ids) items.add(view(projectId, id, false));
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    public RunView get(UUID projectId, UUID runId) {
        access.require(projectId, Permission.EXECUTION_READ);
        return view(projectId, runId);
    }

    /** No permission check: callers have checked access (or hold a CI token of the project). */
    public RunView view(UUID projectId, UUID runId) {
        return view(projectId, runId, true);
    }

    private RunView view(UUID projectId, UUID runId, boolean detail) {
        Run run = store.load(projectId, runId);
        List<Map<String, Object>> extra = jdbc.queryForList(
            "SELECT CAST(r.counts AS CHAR) counts, CAST(r.browsers AS CHAR) browsers, CAST(r.blocked AS CHAR) blocked, " +
                "r.duration_ms, r.updated_at, e.name env FROM execution_runs r LEFT JOIN environments e ON e.project_id = r.project_id " +
                "AND e.id = r.environment_id WHERE r.project_id = :p AND r.id = :id",
            p(projectId).addValue("id", runId.toString())
        );
        Map<String, Object> x = extra.get(0);
        Counts counts = store.read(str(x.get("counts")), Counts.class);
        List<String> blocked = new ArrayList<>();
        for (Object o : store.readList(str(x.get("blocked"))))
            blocked.add(String.valueOf(o));
        if (
            run.resolved() != null && run.resolved().blocked() != null
        ) for (String b : run.resolved().blocked())
            if (!blocked.contains(b)) blocked.add(b);
        List<ShardView> shards = new ArrayList<>();
        if (detail) for (Shard sh : store.shards(runId))
            shards.add(
                new ShardView(
                    sh.index(),
                    run.shardCount(),
                    sh.state(),
                    sh.attempt(),
                    sh.jobId(),
                    sh.workerId(),
                    sh.heartbeatAt(),
                    sh.tests(),
                    sh.error(),
                    sh.startedAt(),
                    sh.finishedAt()
                )
            );
        Object updated = x.get("updated_at");
        Object duration = x.get("duration_ms");
        return new RunView(
            run.id(),
            run.projectId(),
            run.environmentId(),
            str(x.get("env")),
            run.scheduleId(),
            run.rerunOf(),
            run.trigger(),
            run.mode(),
            run.state(),
            run.selection(),
            run.config(),
            run.isolation(),
            run.publicationNumber(),
            run.manifestSha256(),
            counts == null ? Counts.ZERO : counts,
            store.readList(str(x.get("browsers"))),
            shards,
            run.reportState(),
            blocked.size() > 50 ? blocked.subList(0, 50) : blocked,
            duration == null ? null : ((Number) duration).longValue(),
            run.error(),
            run.requestedBy(),
            run.createdAt(),
            updated instanceof java.sql.Timestamp t
                ? t.toInstant()
                : updated instanceof java.time.LocalDateTime l
                  ? l.atZone(java.time.ZoneId.systemDefault()).toInstant()
                  : run.createdAt(),
            run.startedAt(),
            run.finishedAt()
        );
    }

    public PageResponse<TestView> tests(
        UUID projectId,
        UUID runId,
        String outcome,
        String project,
        String q,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.EXECUTION_READ);
        store.load(projectId, runId);
        if (outcome != null && !OUTCOMES.contains(outcome)) throw invalid(
            "Unknown outcome " + outcome
        );
        int s =
            size == null || size < 1
                ? 50
                : Math.min(size, PageResponse.MAX_SIZE);
        int pg = page == null || page < 0 ? 0 : page;
        MapSqlParameterSource p = p(projectId).addValue("r", runId.toString());
        StringBuilder where = new StringBuilder(
            " WHERE t.project_id = :p AND t.run_id = :r"
        );
        if (outcome != null) {
            where.append(" AND t.outcome = :o");
            p.addValue("o", outcome);
        }
        if (project != null && !project.isBlank()) {
            where.append(" AND t.project_name = :pn");
            p.addValue("pn", project);
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND (t.title LIKE :q OR t.path LIKE :q)");
            p.addValue(
                "q",
                "%" + q.trim().replace("%", "\\%").replace("_", "\\_") + "%"
            );
        }
        String from =
            " FROM execution_tests t LEFT JOIN test_cases c ON c.project_id = t.project_id AND c.id = t.test_case_id";
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*)" + from + where,
            p,
            Long.class
        );
        p.addValue("limit", s).addValue("offset", (long) pg * s);
        List<TestView> items = jdbc.query(
            "SELECT " +
                TEST_COLUMNS +
                from +
                where +
                " ORDER BY FIELD(t.outcome, 'FAILED', 'TIMED_OUT', 'INTERRUPTED', 'FLAKY', 'NOT_RUN', 'SKIPPED', 'PASSED'), " +
                "t.path, t.title, t.project_name LIMIT :limit OFFSET :offset",
            p,
            (rs, i) -> test(rs)
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    public TestDetail test(UUID projectId, UUID runId, UUID testId) {
        access.require(projectId, Permission.EXECUTION_READ);
        List<TestView> rows = jdbc.query(
            "SELECT " +
                TEST_COLUMNS +
                " FROM execution_tests t LEFT JOIN test_cases c ON c.project_id = t.project_id AND c.id = t.test_case_id " +
                "WHERE t.project_id = :p AND t.run_id = :r AND t.id = :id",
            p(projectId)
                .addValue("r", runId.toString())
                .addValue("id", testId.toString()),
            (rs, i) -> test(rs)
        );
        if (rows.isEmpty()) throw QaiException.notFound("Test result", testId);
        Map<UUID, List<ArtifactView>> byAttempt = new LinkedHashMap<>();
        List<ArtifactView> loose = new ArrayList<>();
        for (ArtifactView a : jdbc.query(
            "SELECT " +
                ARTIFACT_COLUMNS +
                " FROM execution_artifacts WHERE project_id = :p AND run_id = :r AND test_id = :t " +
                "ORDER BY created_at, name",
            p(projectId)
                .addValue("r", runId.toString())
                .addValue("t", testId.toString()),
            (rs, i) -> artifact(rs)
        )) {
            if (a.attemptId() == null) loose.add(a);
            else byAttempt
                .computeIfAbsent(a.attemptId(), k -> new ArrayList<>())
                .add(a);
        }
        List<AttemptView> attempts = jdbc.query(
            "SELECT id, attempt, status, duration_ms, CAST(error AS CHAR) error, started_at FROM execution_results " +
                "WHERE project_id = :p AND execution_test_id = :t ORDER BY attempt",
            p(projectId).addValue("t", testId.toString()),
            (rs, i) -> {
                UUID id = UUID.fromString(rs.getString("id"));
                long d = rs.getLong("duration_ms");
                return new AttemptView(
                    id,
                    rs.getInt("attempt") - 1,
                    rs.getString("status"),
                    rs.wasNull() ? null : d,
                    store.readMap(rs.getString("error")),
                    ExecutionStore.instant(rs.getTimestamp("started_at")),
                    byAttempt.getOrDefault(id, List.of())
                );
            }
        );
        if (!loose.isEmpty() && !attempts.isEmpty()) {
            AttemptView last = attempts.get(attempts.size() - 1);
            List<ArtifactView> all = new ArrayList<>(last.artifacts());
            all.addAll(loose);
            attempts.set(
                attempts.size() - 1,
                new AttemptView(
                    last.id(),
                    last.retry(),
                    last.status(),
                    last.durationMs(),
                    last.error(),
                    last.startedAt(),
                    all
                )
            );
        }
        return new TestDetail(rows.get(0), attempts);
    }

    public Summary summary(UUID projectId, UUID runId) {
        access.require(projectId, Permission.EXECUTION_READ);
        store.load(projectId, runId);
        return new Summary(
            store.counts(projectId, runId),
            groups(projectId, runId, "project_name"),
            groups(projectId, runId, "COALESCE(module, '')"),
            groups(projectId, runId, "COALESCE(category, '')")
        );
    }

    private List<GroupSummary> groups(
        UUID projectId,
        UUID runId,
        String column
    ) {
        Map<String, Map<String, int[]>> by = new LinkedHashMap<>();
        Map<String, Long> durations = new LinkedHashMap<>();
        jdbc.query(
            "SELECT " +
                column +
                " k, outcome, COUNT(*) n, COALESCE(SUM(GREATEST(attempts - 1, 0)), 0) r, COALESCE(SUM(duration_ms), 0) d " +
                "FROM execution_tests WHERE project_id = :p AND run_id = :r GROUP BY k, outcome ORDER BY k",
            p(projectId).addValue("r", runId.toString()),
            rs -> {
                String k = rs.getString("k");
                by.computeIfAbsent(k, x -> new LinkedHashMap<>()).put(
                    rs.getString("outcome"),
                    new int[] { rs.getInt("n"), rs.getInt("r") }
                );
                durations.merge(k, rs.getLong("d"), Long::sum);
            }
        );
        List<GroupSummary> out = new ArrayList<>();
        by.forEach((k, v) ->
            out.add(
                new GroupSummary(
                    k,
                    k.isEmpty() ? "(none)" : k,
                    ExecutionStore.counts(v),
                    durations.getOrDefault(k, 0L)
                )
            )
        );
        return out;
    }

    public List<TrendPoint> trends(UUID projectId, Integer limit) {
        access.require(projectId, Permission.EXECUTION_READ);
        int n = limit == null || limit < 1 ? 30 : Math.min(limit, 100);
        List<TrendPoint> out = jdbc.query(
            "SELECT id, created_at, state, CAST(counts AS CHAR) counts, duration_ms FROM execution_runs WHERE project_id = :p " +
                "AND state NOT IN ('QUEUED', 'PREPARING', 'RUNNING', 'CANCELLING') ORDER BY created_at DESC LIMIT :n",
            p(projectId).addValue("n", n),
            (rs, i) -> {
                long d = rs.getLong("duration_ms");
                Counts c = store.read(rs.getString("counts"), Counts.class);
                return new TrendPoint(
                    UUID.fromString(rs.getString("id")),
                    ExecutionStore.instant(rs.getTimestamp("created_at")),
                    rs.getString("state"),
                    c == null ? Counts.ZERO : c,
                    rs.wasNull() ? null : d
                );
            }
        );
        java.util.Collections.reverse(out);
        return out;
    }

    public List<ArtifactView> artifacts(
        UUID projectId,
        UUID runId,
        String kind
    ) {
        access.require(projectId, Permission.EXECUTION_READ);
        store.load(projectId, runId);
        MapSqlParameterSource p = p(projectId).addValue("r", runId.toString());
        String where =
            " WHERE project_id = :p AND run_id = :r AND kind <> 'BLOB'";
        if (kind != null) {
            where += " AND kind = :k";
            p.addValue("k", kind);
        }
        return jdbc.query(
            "SELECT " +
                ARTIFACT_COLUMNS +
                " FROM execution_artifacts" +
                where +
                " ORDER BY kind, name LIMIT 2000",
            p,
            (rs, i) -> artifact(rs)
        );
    }

    /** Opens an artifact of this project's run; artifacts of other projects are indistinguishable from missing. */
    public OpenArtifact open(UUID projectId, UUID runId, UUID artifactId) {
        access.require(projectId, Permission.EXECUTION_READ);
        return openUnchecked(projectId, runId, artifactId);
    }

    OpenArtifact openUnchecked(UUID projectId, UUID runId, UUID artifactId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT storage_area, storage_key FROM execution_artifacts WHERE project_id = :p AND run_id = :r AND id = :id",
            p(projectId)
                .addValue("r", runId.toString())
                .addValue("id", artifactId.toString())
        );
        if (rows.isEmpty()) throw QaiException.notFound("Artifact", artifactId);
        ArtifactView meta = jdbc
            .query(
                "SELECT " +
                    ARTIFACT_COLUMNS +
                    " FROM execution_artifacts WHERE project_id = :p AND id = :id",
                p(projectId).addValue("id", artifactId.toString()),
                (rs, i) -> artifact(rs)
            )
            .get(0);
        InputStream in = storage
            .read(
                StorageLocation.of(
                    projectId,
                    StorageArea.valueOf(
                        String.valueOf(rows.get(0).get("storage_area"))
                    ),
                    String.valueOf(rows.get(0).get("storage_key"))
                )
            )
            .orElseThrow(() ->
                new QaiException(
                    ErrorCode.NOT_FOUND,
                    "The artifact expired or was removed"
                )
            );
        return new OpenArtifact(meta, in);
    }

    /** The HTML report's files (checked before the response starts streaming). */
    public List<Map<String, Object>> reportFiles(UUID projectId, UUID runId) {
        access.require(projectId, Permission.EXECUTION_READ);
        Run run = store.load(projectId, runId);
        if (!"READY".equals(run.reportState())) throw new QaiException(
            ErrorCode.CONFLICT,
            "The HTML report is not available (" +
                run.reportState().toLowerCase(java.util.Locale.ROOT) +
                ")"
        );
        return jdbc.queryForList(
            "SELECT name, storage_area, storage_key FROM execution_artifacts WHERE project_id = :p AND run_id = :r " +
                "AND kind = 'REPORT_HTML' ORDER BY name LIMIT 20000",
            p(projectId).addValue("r", runId.toString())
        );
    }

    /** Writes the given report files (from {@link #reportFiles}) as a zip. */
    public void writeReportZip(
        UUID projectId,
        List<Map<String, Object>> files,
        OutputStream out
    ) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map<String, Object> f : files) {
                String name = String.valueOf(f.get("name"));
                if (
                    name.startsWith("/") ||
                    name.contains("..") ||
                    name.contains("\\")
                ) continue;
                var content = storage.read(
                    StorageLocation.of(
                        projectId,
                        StorageArea.valueOf(
                            String.valueOf(f.get("storage_area"))
                        ),
                        String.valueOf(f.get("storage_key"))
                    )
                );
                if (content.isEmpty()) continue;
                zip.putNextEntry(new ZipEntry("playwright-report/" + name));
                try (InputStream in = content.get()) {
                    in.transferTo(zip);
                }
                zip.closeEntry();
            }
        }
    }

    /** The run's report file of a kind (REPORT_JUNIT, REPORT_JSON) without a permission check (CI callers). */
    public OpenArtifact reportUnchecked(UUID projectId, UUID runId, String kind) {
        List<String> ids = jdbc.queryForList(
            "SELECT id FROM execution_artifacts WHERE project_id = :p AND run_id = :r AND kind = :k ORDER BY created_at DESC LIMIT 1",
            p(projectId).addValue("r", runId.toString()).addValue("k", kind),
            String.class
        );
        if (ids.isEmpty()) throw new QaiException(ErrorCode.NOT_FOUND, "The run has no " + kind + " report yet");
        return openUnchecked(projectId, runId, UUID.fromString(ids.get(0)));
    }

    private TestView test(ResultSet rs) throws SQLException {
        long d = rs.getLong("duration_ms");
        boolean noDuration = rs.wasNull();
        return new TestView(
            UUID.fromString(rs.getString("id")),
            rs.getString("test_key"),
            ExecutionStore.uuid(rs.getString("test_case_id")),
            rs.getString("case_key"),
            ExecutionStore.uuid(rs.getString("test_script_id")),
            rs.getString("path"),
            rs.getString("title"),
            rs.getString("project_name"),
            rs.getString("engine"),
            rs.getString("device"),
            rs.getString("module"),
            rs.getString("category"),
            rs.getString("outcome"),
            rs.getInt("attempts"),
            noDuration ? null : d,
            store.readMap(rs.getString("error")),
            rs.getInt("shard_index"),
            ExecutionStore.instant(rs.getTimestamp("started_at")),
            ExecutionStore.instant(rs.getTimestamp("finished_at"))
        );
    }

    static ArtifactView artifact(ResultSet rs) throws SQLException {
        return new ArtifactView(
            UUID.fromString(rs.getString("id")),
            rs.getString("kind"),
            rs.getString("name"),
            rs.getString("content_type"),
            rs.getLong("size_bytes"),
            rs.getString("sha256"),
            ExecutionStore.uuid(rs.getString("test_id")),
            ExecutionStore.uuid(rs.getString("attempt_id")),
            ExecutionStore.instant(rs.getTimestamp("created_at")),
            ExecutionStore.instant(rs.getTimestamp("expires_at"))
        );
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static MapSqlParameterSource p(UUID projectId) {
        return new MapSqlParameterSource("p", projectId.toString());
    }

    private static QaiException invalid(String message) {
        return new QaiException(ErrorCode.VALIDATION_FAILED, message);
    }
}
