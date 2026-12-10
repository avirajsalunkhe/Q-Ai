package com.qai.execution;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.common.error.QaiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** SQL and JSON helpers shared by the execution services (execution_runs, execution_shards, execution_tests). */
@Component
public class ExecutionStore {

    public static final Set<String> ACTIVE_STATES = Set.of(
        "QUEUED",
        "PREPARING",
        "RUNNING",
        "CANCELLING"
    );
    public static final Set<String> TERMINAL_SHARD_STATES = Set.of(
        "COMPLETED",
        "FAILED",
        "CANCELLED"
    );

    /** contract: BrowserTarget */
    public record BrowserTarget(String engine, String device) {
        public String project() {
            return (
                engine.toLowerCase(java.util.Locale.ROOT) +
                "-" +
                device.toLowerCase(java.util.Locale.ROOT)
            );
        }
    }

    /** contract: ExecutionConfig (every field optional on input; resolved runs store every field). */
    public record Config(
        List<BrowserTarget> browsers,
        Integer workers,
        Integer shards,
        Integer retries,
        Integer testTimeoutMs,
        Integer runTimeoutMinutes,
        Boolean headless,
        String screenshots,
        String video,
        String trace,
        String failureBehavior,
        Integer maxFailures,
        String role,
        String testDataProfile,
        Boolean includeMutations
    ) {}

    /** contract: RunCounts */
    public record Counts(
        int selected,
        int executed,
        int passed,
        int failed,
        int skipped,
        int timedOut,
        int interrupted,
        int flaky,
        int notRun,
        int retries
    ) {
        public static final Counts ZERO = new Counts(
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0
        );
    }

    /** The server-side resolution stored on the run (execution_runs.resolved). */
    public record Resolution(
        List<String> files,
        List<String> grep,
        List<String> serialGrep,
        List<String> excludeGrep,
        List<String> rerunKeys,
        List<Map<String, Object>> roles,
        List<String> blocked,
        int cases
    ) {}

    public record Run(
        UUID id,
        UUID projectId,
        UUID environmentId,
        UUID scheduleId,
        UUID rerunOf,
        String trigger,
        String mode,
        String state,
        Map<String, Object> selection,
        Config config,
        String isolation,
        int publicationNumber,
        String manifestSha256,
        int shardCount,
        Resolution resolved,
        boolean hasMutations,
        String reportState,
        UUID reportJobId,
        String error,
        String requestedBy,
        Instant deadlineAt,
        Instant startedAt,
        Instant finishedAt,
        Instant cancelRequestedAt,
        Instant createdAt
    ) {
        public boolean active() {
            return ACTIVE_STATES.contains(state);
        }
    }

    public record Shard(
        UUID runId,
        int index,
        UUID jobId,
        String state,
        int attempt,
        String workerId,
        Instant heartbeatAt,
        int tests,
        boolean stoppedEarly,
        String error,
        Instant startedAt,
        Instant finishedAt
    ) {}

    static final String RUN_COLUMNS =
        "id, project_id, environment_id, schedule_id, rerun_of, trigger_type, mode, state, CAST(selection AS CHAR) selection, " +
        "CAST(config AS CHAR) config, isolation, publication_number, manifest_sha256, shard_count, CAST(resolved AS CHAR) resolved, " +
        "has_mutations, report_state, report_job_id, error, requested_by, deadline_at, started_at, finished_at, " +
        "cancel_requested_at, created_at";

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    public ExecutionStore(
        NamedParameterJdbcTemplate jdbc,
        ObjectMapper json,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    public Run load(UUID projectId, UUID runId) {
        return query(projectId, runId, "");
    }

    /** Locks the run row (call inside a transaction). */
    public Run lock(UUID projectId, UUID runId) {
        return query(projectId, runId, " FOR UPDATE");
    }

    private Run query(UUID projectId, UUID runId, String suffix) {
        List<Run> rows = jdbc.query(
            "SELECT " +
                RUN_COLUMNS +
                " FROM execution_runs WHERE project_id = :p AND id = :id" +
                suffix,
            new MapSqlParameterSource("p", projectId.toString()).addValue(
                "id",
                runId.toString()
            ),
            (rs, i) -> run(rs)
        );
        if (rows.isEmpty()) throw QaiException.notFound("Execution run", runId);
        return rows.get(0);
    }

    Run run(ResultSet rs) throws SQLException {
        return new Run(
            UUID.fromString(rs.getString("id")),
            UUID.fromString(rs.getString("project_id")),
            UUID.fromString(rs.getString("environment_id")),
            uuid(rs.getString("schedule_id")),
            uuid(rs.getString("rerun_of")),
            rs.getString("trigger_type"),
            rs.getString("mode"),
            rs.getString("state"),
            readMap(rs.getString("selection")),
            read(rs.getString("config"), Config.class),
            rs.getString("isolation"),
            rs.getInt("publication_number"),
            rs.getString("manifest_sha256"),
            rs.getInt("shard_count"),
            read(rs.getString("resolved"), Resolution.class),
            rs.getBoolean("has_mutations"),
            rs.getString("report_state"),
            uuid(rs.getString("report_job_id")),
            rs.getString("error"),
            rs.getString("requested_by"),
            instant(rs.getTimestamp("deadline_at")),
            instant(rs.getTimestamp("started_at")),
            instant(rs.getTimestamp("finished_at")),
            instant(rs.getTimestamp("cancel_requested_at")),
            instant(rs.getTimestamp("created_at"))
        );
    }

    public List<Shard> shards(UUID runId) {
        return jdbc.query(
            "SELECT run_id, shard_index, job_id, state, attempt, worker_id, heartbeat_at, tests, stopped_early, error, " +
                "started_at, finished_at FROM execution_shards WHERE run_id = :r ORDER BY shard_index",
            new MapSqlParameterSource("r", runId.toString()),
            (rs, i) ->
                new Shard(
                    UUID.fromString(rs.getString("run_id")),
                    rs.getInt("shard_index"),
                    uuid(rs.getString("job_id")),
                    rs.getString("state"),
                    rs.getInt("attempt"),
                    rs.getString("worker_id"),
                    instant(rs.getTimestamp("heartbeat_at")),
                    rs.getInt("tests"),
                    rs.getBoolean("stopped_early"),
                    rs.getString("error"),
                    instant(rs.getTimestamp("started_at")),
                    instant(rs.getTimestamp("finished_at"))
                )
        );
    }

    /** Final outcomes of the run (retries never change these numbers; they are counted separately). */
    public Counts counts(UUID projectId, UUID runId) {
        Map<String, int[]> by = new LinkedHashMap<>();
        jdbc.query(
            "SELECT outcome, COUNT(*) n, COALESCE(SUM(GREATEST(attempts - 1, 0)), 0) r FROM execution_tests " +
                "WHERE project_id = :p AND run_id = :id GROUP BY outcome",
            new MapSqlParameterSource("p", projectId.toString()).addValue(
                "id",
                runId.toString()
            ),
            rs -> {
                by.put(rs.getString("outcome"), new int[] {
                    rs.getInt("n"),
                    rs.getInt("r"),
                });
            }
        );
        return counts(by);
    }

    static Counts counts(Map<String, int[]> by) {
        int total = 0;
        int retries = 0;
        for (int[] v : by.values()) {
            total += v[0];
            retries += v[1];
        }
        int passed = n(by, "PASSED");
        int failed = n(by, "FAILED");
        int skipped = n(by, "SKIPPED");
        int timedOut = n(by, "TIMED_OUT");
        int interrupted = n(by, "INTERRUPTED");
        int flaky = n(by, "FLAKY");
        int notRun = n(by, "NOT_RUN");
        return new Counts(
            total,
            passed + failed + timedOut + interrupted + flaky,
            passed,
            failed,
            skipped,
            timedOut,
            interrupted,
            flaky,
            notRun,
            retries
        );
    }

    private static int n(Map<String, int[]> by, String key) {
        int[] v = by.get(key);
        return v == null ? 0 : v[0];
    }

    /** Stores the counts on the run (JSON + the Phase 1 count columns the dashboard reads). */
    public Counts refreshCounts(UUID projectId, UUID runId) {
        Counts c = counts(projectId, runId);
        jdbc.update(
            "UPDATE execution_runs SET counts = CAST(:c AS JSON), total_count = :t, passed_count = :pa, failed_count = :f, " +
                "skipped_count = :s, flaky_count = :fl, updated_at = :now WHERE project_id = :p AND id = :id",
            new MapSqlParameterSource("p", projectId.toString())
                .addValue("id", runId.toString())
                .addValue("c", write(c))
                .addValue("t", c.selected())
                .addValue("pa", c.passed())
                .addValue("f", c.failed() + c.timedOut() + c.interrupted())
                .addValue("s", c.skipped() + c.notRun())
                .addValue("fl", c.flaky())
                .addValue("now", now())
        );
        return c;
    }

    // --- JSON ----------------------------------------------------------------------------------------------------

    public String write(Object value) {
        if (value == null) return null;
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public <T> T read(String value, Class<T> type) {
        if (value == null || value.isBlank()) return null;
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored JSON is invalid", e);
        }
    }

    public Map<String, Object> readMap(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return json.readValue(value, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored JSON is invalid", e);
        }
    }

    public List<Object> readList(String value) {
        if (value == null || value.isBlank()) return new ArrayList<>();
        try {
            return json.readValue(value, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored JSON is invalid", e);
        }
    }

    public <T> T convert(Object value, Class<T> type) {
        return json.convertValue(value, type);
    }

    public Timestamp now() {
        return Timestamp.from(clock.instant());
    }

    public Instant instantNow() {
        return clock.instant();
    }

    static UUID uuid(String s) {
        return s == null ? null : UUID.fromString(s);
    }

    static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    public static String limit(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
