package com.qai.execution;

import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.web.PageResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Execution history (execution_runs, whose state and timing live in the shared jobs row, and execution_results).
 * Requires execution.read.
 */
@Service
public class ExecutionQueryService {

    /** contract: listing.schema.json#/$defs/ExecutionRunSummary */
    public record ExecutionRunSummary(
        UUID id,
        UUID environmentId,
        UUID scheduleId,
        String state,
        String trigger,
        int total,
        int passed,
        int failed,
        int skipped,
        int flaky,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt
    ) {}

    /** contract: execution-result.schema.json (subset) */
    public record ExecutionResultSummary(
        UUID id,
        UUID testScriptId,
        UUID testCaseId,
        String status,
        String browser,
        int attempt,
        Long durationMs,
        Map<String, Object> error,
        Instant startedAt,
        Instant finishedAt
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final com.fasterxml.jackson.databind.ObjectMapper json;

    public ExecutionQueryService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        com.fasterxml.jackson.databind.ObjectMapper json
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
    }

    @Transactional(readOnly = true)
    public PageResponse<ExecutionRunSummary> runs(
        UUID projectId,
        String state,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.EXECUTION_READ);
        int s =
            size == null || size < 1
                ? 25
                : Math.min(size, PageResponse.MAX_SIZE);
        int pg = page == null || page < 0 ? 0 : page;
        MapSqlParameterSource p = new MapSqlParameterSource(
            "p",
            projectId.toString()
        );
        String where = " WHERE r.project_id = :p";
        if (state != null) {
            where += " AND j.state = :st";
            p.addValue("st", state);
        }
        String from =
            " FROM execution_runs r JOIN jobs j ON j.project_id = r.project_id AND j.id = r.id";
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*)" + from + where,
            p,
            Long.class
        );
        p.addValue("limit", s).addValue("offset", (long) pg * s);
        List<ExecutionRunSummary> items = jdbc.query(
            "SELECT r.id, r.environment_id, r.schedule_id, j.state, r.trigger_type, r.total_count, r.passed_count, r.failed_count, " +
                "r.skipped_count, r.flaky_count, r.created_at, j.started_at, j.finished_at" +
                from +
                where +
                " ORDER BY r.created_at DESC, r.id LIMIT :limit OFFSET :offset",
            p,
            (rs, i) ->
                new ExecutionRunSummary(
                    UUID.fromString(rs.getString("id")),
                    UUID.fromString(rs.getString("environment_id")),
                    rs.getString("schedule_id") == null
                        ? null
                        : UUID.fromString(rs.getString("schedule_id")),
                    rs.getString("state"),
                    rs.getString("trigger_type"),
                    rs.getInt("total_count"),
                    rs.getInt("passed_count"),
                    rs.getInt("failed_count"),
                    rs.getInt("skipped_count"),
                    rs.getInt("flaky_count"),
                    rs.getTimestamp("created_at").toInstant(),
                    instant(rs.getTimestamp("started_at")),
                    instant(rs.getTimestamp("finished_at"))
                )
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    @Transactional(readOnly = true)
    public PageResponse<ExecutionResultSummary> results(
        UUID projectId,
        UUID runId,
        String status,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.EXECUTION_READ);
        int s =
            size == null || size < 1
                ? 50
                : Math.min(size, PageResponse.MAX_SIZE);
        int pg = page == null || page < 0 ? 0 : page;
        MapSqlParameterSource p = new MapSqlParameterSource(
            "p",
            projectId.toString()
        ).addValue("r", runId.toString());
        String where = " WHERE project_id = :p AND execution_run_id = :r";
        if (status != null) {
            where += " AND status = :st";
            p.addValue("st", status);
        }
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM execution_results" + where,
            p,
            Long.class
        );
        p.addValue("limit", s).addValue("offset", (long) pg * s);
        List<ExecutionResultSummary> items = jdbc.query(
            "SELECT id, test_script_id, test_case_id, status, browser, attempt, duration_ms, error, started_at, finished_at " +
                "FROM execution_results" +
                where +
                " ORDER BY started_at, id LIMIT :limit OFFSET :offset",
            p,
            (rs, i) -> {
                long d = rs.getLong("duration_ms");
                Long duration = rs.wasNull() ? null : d;
                return new ExecutionResultSummary(
                    UUID.fromString(rs.getString("id")),
                    UUID.fromString(rs.getString("test_script_id")),
                    rs.getString("test_case_id") == null
                        ? null
                        : UUID.fromString(rs.getString("test_case_id")),
                    rs.getString("status"),
                    rs.getString("browser"),
                    rs.getInt("attempt"),
                    duration,
                    errorOf(rs.getString("error")),
                    rs.getTimestamp("started_at").toInstant(),
                    instant(rs.getTimestamp("finished_at"))
                );
            }
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    private Map<String, Object> errorOf(String value) {
        if (value == null) {
            return null;
        }
        try {
            return json.readValue(
                value,
                new com.fasterxml.jackson.core.type.TypeReference<
                    Map<String, Object>
                >() {}
            );
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(
                "Corrupt execution result error",
                e
            );
        }
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
