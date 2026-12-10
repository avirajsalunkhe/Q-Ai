package com.qai.scheduling;

import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.web.PageResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Schedule listing (schedules). Requires schedule.read. */
@Service
public class ScheduleQueryService {

    /** contract: listing.schema.json#/$defs/ScheduleSummary */
    public record ScheduleSummary(
        UUID id,
        UUID environmentId,
        String name,
        String cronExpression,
        String timezone,
        boolean enabled,
        Instant nextRunAt,
        Instant lastRunAt,
        String kind,
        Instant runAt,
        int missedCount
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;

    public ScheduleQueryService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access
    ) {
        this.jdbc = jdbc;
        this.access = access;
    }

    @Transactional(readOnly = true)
    public PageResponse<ScheduleSummary> list(
        UUID projectId,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.SCHEDULE_READ);
        int s =
            size == null || size < 1
                ? 25
                : Math.min(size, PageResponse.MAX_SIZE);
        int pg = page == null || page < 0 ? 0 : page;
        MapSqlParameterSource p = new MapSqlParameterSource(
            "p",
            projectId.toString()
        );
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM schedules WHERE project_id = :p",
            p,
            Long.class
        );
        p.addValue("limit", s).addValue("offset", (long) pg * s);
        List<ScheduleSummary> items = jdbc.query(
            "SELECT id, environment_id, name, cron_expression, timezone, enabled, next_run_at, last_run_at, kind, run_at, missed_count FROM schedules " +
                "WHERE project_id = :p ORDER BY name, id LIMIT :limit OFFSET :offset",
            p,
            (rs, i) ->
                new ScheduleSummary(
                    UUID.fromString(rs.getString("id")),
                    UUID.fromString(rs.getString("environment_id")),
                    rs.getString("name"),
                    rs.getString("cron_expression"),
                    rs.getString("timezone"),
                    rs.getBoolean("enabled"),
                    instant(rs.getTimestamp("next_run_at")),
                    instant(rs.getTimestamp("last_run_at")),
                    rs.getString("kind"),
                    instant(rs.getTimestamp("run_at")),
                    rs.getInt("missed_count")
                )
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
