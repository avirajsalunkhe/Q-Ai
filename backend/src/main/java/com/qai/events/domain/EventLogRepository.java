package com.qai.events.domain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEvent;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** JDBC access to event_log and project_event_sequences. Every query is bounded by a project and a row limit. */
@Repository
public class EventLogRepository {

    private static final TypeReference<Map<String, Object>> MAP =
        new TypeReference<>() {};

    /** Optional history filters; null fields are ignored. */
    public record Filter(
        UUID jobId,
        UUID runId,
        EventStage stage,
        EventSeverity minSeverity,
        String agentId,
        String search
    ) {
        public static Filter none() {
            return new Filter(null, null, null, null, null, null);
        }
    }

    private static final String COLUMNS =
        "id, project_id, sequence_number, event_type, occurred_at, job_id, run_id, correlation_id, agent_id, " +
        "module_name, stage, severity, message, metadata, progress_percent";

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;

    public EventLogRepository(
        NamedParameterJdbcTemplate jdbc,
        ObjectMapper json
    ) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * Allocates the next sequence number of a project. Must run inside a transaction: the upsert keeps the
     * project's sequence row locked until commit, so concurrent appends to the same project serialize and their
     * rows become visible in sequence order. LAST_INSERT_ID(expr) is connection-scoped, so the follow-up SELECT
     * returns this transaction's value.
     */
    public long allocateSequence(UUID projectId) {
        jdbc.update(
            "INSERT INTO project_event_sequences (project_id, last_sequence) VALUES (:p, LAST_INSERT_ID(1)) " +
                "ON DUPLICATE KEY UPDATE last_sequence = LAST_INSERT_ID(last_sequence + 1)",
            Map.of("p", projectId.toString())
        );
        Long seq = jdbc
            .getJdbcTemplate()
            .queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        if (seq == null || seq < 1) {
            throw new IllegalStateException(
                "Sequence allocation failed for project " + projectId
            );
        }
        return seq;
    }

    public void insert(ProjectEvent e) {
        jdbc.update(
            "INSERT INTO event_log (" +
                COLUMNS +
                ") VALUES (:id, :project, :seq, :type, :at, :job, :run, :corr, " +
                ":agent, :module, :stage, :severity, :message, :metadata, :progress)",
            new MapSqlParameterSource()
                .addValue("id", e.eventId().toString())
                .addValue("project", e.projectId().toString())
                .addValue("seq", e.sequenceNumber())
                .addValue("type", e.eventType())
                .addValue("at", Timestamp.from(e.timestamp()))
                .addValue("job", str(e.jobId()))
                .addValue("run", str(e.runId()))
                .addValue("corr", e.correlationId())
                .addValue("agent", e.agentId())
                .addValue("module", e.moduleName())
                .addValue("stage", e.stage().name())
                .addValue("severity", e.severity().name())
                .addValue("message", e.message())
                .addValue(
                    "metadata",
                    e.metadata().isEmpty() ? null : write(e.metadata())
                )
                .addValue("progress", e.progressPercent())
        );
    }

    /** Highest committed sequence of a project (0 = none). */
    /** Whether the job already has an event of this type (uses ix_event_log_job). */
    public boolean jobHasEvent(UUID projectId, UUID jobId, String eventType) {
        return Boolean.TRUE.equals(
            jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM event_log WHERE project_id = :p AND job_id = :j AND event_type = :t)",
                new MapSqlParameterSource()
                    .addValue("p", projectId.toString())
                    .addValue("j", jobId.toString())
                    .addValue("t", eventType),
                Boolean.class
            )
        );
    }

    public long latestSequence(UUID projectId) {
        Long v = jdbc.queryForObject(
            "SELECT COALESCE(MAX(sequence_number), 0) FROM event_log WHERE project_id = :p",
            Map.of("p", projectId.toString()),
            Long.class
        );
        return v == null ? 0 : v;
    }

    /** Events with sequence > after, ascending. */
    public List<ProjectEvent> findAfter(
        UUID projectId,
        long after,
        Filter filter,
        int limit
    ) {
        MapSqlParameterSource params = params(projectId, filter)
            .addValue("after", after)
            .addValue("limit", limit);
        return jdbc.query(
            "SELECT " +
                COLUMNS +
                " FROM event_log WHERE project_id = :p AND sequence_number > :after" +
                where(filter) +
                " ORDER BY sequence_number ASC LIMIT :limit",
            params,
            (rs, i) -> map(rs)
        );
    }

    /** Events with sequence < before, newest first (callers reverse for display). */
    public List<ProjectEvent> findBefore(
        UUID projectId,
        long before,
        Filter filter,
        int limit
    ) {
        MapSqlParameterSource params = params(projectId, filter)
            .addValue("before", before)
            .addValue("limit", limit);
        return jdbc.query(
            "SELECT " +
                COLUMNS +
                " FROM event_log WHERE project_id = :p AND sequence_number < :before" +
                where(filter) +
                " ORDER BY sequence_number DESC LIMIT :limit",
            params,
            (rs, i) -> map(rs)
        );
    }

    /** Most recent events across projects (dashboard activity), newest first. Empty scope = no rows. */
    public List<ProjectEvent> recent(
        Collection<UUID> projectIds,
        boolean allProjects,
        EventSeverity minSeverity,
        int limit
    ) {
        if (!allProjects && projectIds.isEmpty()) {
            return List.of();
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("sev", severities(minSeverity))
            .addValue("limit", limit);
        String scope = "";
        if (!allProjects) {
            scope = " AND project_id IN (:projects)";
            params.addValue(
                "projects",
                projectIds.stream().map(UUID::toString).toList()
            );
        }
        return jdbc.query(
            "SELECT " +
                COLUMNS +
                " FROM event_log WHERE severity IN (:sev)" +
                scope +
                " ORDER BY occurred_at DESC, sequence_number DESC LIMIT :limit",
            params,
            (rs, i) -> map(rs)
        );
    }

    private static MapSqlParameterSource params(UUID projectId, Filter f) {
        MapSqlParameterSource p = new MapSqlParameterSource().addValue(
            "p",
            projectId.toString()
        );
        if (f.jobId() != null) p.addValue("job", f.jobId().toString());
        if (f.runId() != null) p.addValue("run", f.runId().toString());
        if (f.stage() != null) p.addValue("stage", f.stage().name());
        if (f.minSeverity() != null) p.addValue(
            "sev",
            severities(f.minSeverity())
        );
        if (f.agentId() != null) p.addValue("agent", f.agentId());
        if (f.search() != null) p.addValue(
            "q",
            "%" + escapeLike(f.search()) + "%"
        );
        return p;
    }

    private static String where(Filter f) {
        StringBuilder sb = new StringBuilder();
        if (f.jobId() != null) sb.append(" AND job_id = :job");
        if (f.runId() != null) sb.append(" AND run_id = :run");
        if (f.stage() != null) sb.append(" AND stage = :stage");
        if (f.minSeverity() != null) sb.append(" AND severity IN (:sev)");
        if (f.agentId() != null) sb.append(" AND agent_id = :agent");
        if (f.search() != null) sb.append(
            " AND (message LIKE :q OR event_type LIKE :q OR module_name LIKE :q)"
        );
        return sb.toString();
    }

    private static List<String> severities(EventSeverity min) {
        EventSeverity floor = min == null ? EventSeverity.DEBUG : min;
        return java.util.Arrays.stream(EventSeverity.values())
            .filter(s -> s.ordinal() >= floor.ordinal())
            .map(Enum::name)
            .toList();
    }

    static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private ProjectEvent map(ResultSet rs) throws SQLException {
        String metadata = rs.getString("metadata");
        int progress = rs.getInt("progress_percent");
        Integer progressPercent = rs.wasNull() ? null : progress;
        return new ProjectEvent(
            UUID.fromString(rs.getString("id")),
            rs.getString("event_type"),
            rs.getTimestamp("occurred_at").toInstant(),
            UUID.fromString(rs.getString("project_id")),
            uuid(rs.getString("job_id")),
            uuid(rs.getString("run_id")),
            rs.getString("correlation_id"),
            rs.getString("agent_id"),
            rs.getString("module_name"),
            EventStage.valueOf(rs.getString("stage")),
            EventSeverity.valueOf(rs.getString("severity")),
            rs.getString("message"),
            metadata == null ? Map.of() : read(metadata),
            progressPercent,
            rs.getLong("sequence_number")
        );
    }

    private String write(Map<String, Object> value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(
                "Event metadata is not serializable",
                e
            );
        }
    }

    private Map<String, Object> read(String value) {
        try {
            return json.readValue(value, MAP);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupt event metadata", e);
        }
    }

    private static String str(UUID id) {
        return id == null ? null : id.toString();
    }

    private static UUID uuid(String s) {
        return s == null ? null : UUID.fromString(s);
    }
}
