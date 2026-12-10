package com.qai.ai;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Recorded AI usage (ai_usage rows written by the AI gateway per provider request). Only sums of recorded rows:
 * nothing is estimated here. Callers check project permissions; every query is bounded by a project.
 */
@Service
public class AiUsageService {

    /** Token and cost totals. cost is in micro-USD as recorded by the gateway. */
    public record Totals(
        long inputTokens,
        long outputTokens,
        long costMicros,
        long requests
    ) {
        public static final Totals ZERO = new Totals(0, 0, 0, 0);

        public long totalTokens() {
            return inputTokens + outputTokens;
        }

        public double costUsd() {
            return costMicros / 1_000_000.0;
        }
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    public AiUsageService(NamedParameterJdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** The current UTC month (budgets are monthly, in UTC). */
    public YearMonth currentMonth() {
        return YearMonth.now(clock.withZone(ZoneOffset.UTC));
    }

    /** Usage of a project in the current UTC month. */
    @Transactional(readOnly = true)
    public Totals monthToDate(UUID projectId) {
        YearMonth month = currentMonth();
        Instant from = month.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
        Instant to = month
            .plusMonths(1)
            .atDay(1)
            .atStartOfDay()
            .toInstant(ZoneOffset.UTC);
        return jdbc.queryForObject(
            "SELECT COALESCE(SUM(input_tokens), 0) i, COALESCE(SUM(output_tokens), 0) o, " +
                "COALESCE(SUM(cost_micros), 0) c, COUNT(*) n FROM ai_usage " +
                "WHERE project_id = :p AND occurred_at >= :from AND occurred_at < :to",
            new MapSqlParameterSource()
                .addValue("p", projectId.toString())
                .addValue("from", Timestamp.from(from))
                .addValue("to", Timestamp.from(to)),
            (rs, i) ->
                new Totals(
                    rs.getLong("i"),
                    rs.getLong("o"),
                    rs.getLong("c"),
                    rs.getLong("n")
                )
        );
    }

    /** Usage per agent task (through agent_attempts), for the given tasks of a project. Missing = no usage. */
    @Transactional(readOnly = true)
    public Map<UUID, Totals> byAgentTask(
        UUID projectId,
        Collection<UUID> taskIds
    ) {
        Map<UUID, Totals> out = new HashMap<>();
        if (taskIds.isEmpty()) {
            return out;
        }
        jdbc.query(
            "SELECT a.agent_task_id t, COALESCE(SUM(u.input_tokens), 0) i, COALESCE(SUM(u.output_tokens), 0) o, " +
                "COALESCE(SUM(u.cost_micros), 0) c, COUNT(*) n FROM ai_usage u " +
                "JOIN agent_attempts a ON a.project_id = u.project_id AND a.id = u.agent_attempt_id " +
                "WHERE u.project_id = :p AND a.agent_task_id IN (:tasks) GROUP BY a.agent_task_id",
            new MapSqlParameterSource()
                .addValue("p", projectId.toString())
                .addValue(
                    "tasks",
                    taskIds.stream().map(UUID::toString).toList()
                ),
            rs -> {
                out.put(
                    UUID.fromString(rs.getString("t")),
                    new Totals(
                        rs.getLong("i"),
                        rs.getLong("o"),
                        rs.getLong("c"),
                        rs.getLong("n")
                    )
                );
            }
        );
        return out;
    }
}
