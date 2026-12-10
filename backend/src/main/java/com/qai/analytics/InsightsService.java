package com.qai.analytics;

import com.qai.common.error.QaiException;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Production analytics for one project: run pass rates and durations, flaky trend, browser compatibility, slowest tests,
 * agent durations, AI tokens and cost, queue latency and worker utilization. Every section states its basis: MEASURED
 * values come from recorded timestamps, outcomes and provider token counts; ESTIMATED values (AI cost) are computed
 * from a price table and are not invoices. Percentiles are computed over at most {@value #SAMPLE} values per series
 * (newest first); {@code sampled} says when that bound was reached. Needs report.read; the AI section needs
 * ai.usage.read and is otherwise listed as restricted.
 */
@Service
public class InsightsService {

    static final int SAMPLE = 20_000;

    public record Percentiles(
        Long p50,
        Long p95,
        Long max,
        int samples,
        boolean sampled
    ) {}

    public record RunDay(
        String day,
        long runs,
        long executed,
        long passed,
        long failed,
        long flaky,
        Double passRate
    ) {}

    public record Runs(
        String basis,
        List<RunDay> days,
        Percentiles runDurationMs,
        Percentiles testDurationMs
    ) {}

    public record FlakyDay(
        String day,
        long flakyResults,
        long executedResults
    ) {}

    public record Flaky(
        String basis,
        List<FlakyDay> days,
        Map<String, Long> currentStates
    ) {}

    public record BrowserRow(
        String engine,
        long executed,
        long passed,
        long failed,
        long flaky,
        Double passRate
    ) {}

    public record Browsers(String basis, List<BrowserRow> engines) {}

    public record SlowTest(
        String path,
        String title,
        String engine,
        long results,
        long avgMs,
        long maxMs
    ) {}

    public record Slowest(String basis, List<SlowTest> tests) {}

    public record AgentRow(
        String agentType,
        long attempts,
        long failed,
        Percentiles durationMs,
        long inputTokens,
        long outputTokens
    ) {}

    public record Agents(String basis, List<AgentRow> agents) {}

    public record AiDay(
        String day,
        long inputTokens,
        long outputTokens,
        long calls,
        Double estimatedCostUsd
    ) {}

    public record Ai(
        String basis,
        String costBasis,
        List<AiDay> days,
        long inputTokens,
        long outputTokens,
        Double estimatedCostUsd
    ) {}

    public record QueueRow(
        String queue,
        long jobs,
        long succeeded,
        long failed,
        long deadLettered,
        Percentiles waitMs,
        Percentiles runMs
    ) {}

    public record Queues(String basis, List<QueueRow> queues) {}

    public record WorkerRow(
        String service,
        long active,
        long stale,
        long concurrency,
        long activeJobs,
        Double utilization
    ) {}

    public record Workers(
        String basis,
        Instant observedAt,
        List<WorkerRow> services
    ) {}

    /** contract: analytics.schema.json#/$defs/Insights */
    public record Insights(
        Instant generatedAt,
        int windowDays,
        Runs runs,
        Flaky flaky,
        Browsers browsers,
        Slowest slowest,
        Agents agents,
        Ai ai,
        Queues queues,
        Workers workers,
        List<String> restricted
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final Clock clock;

    public InsightsService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Insights insights(UUID projectId, Integer days) {
        access.require(projectId, Permission.REPORT_READ);
        Long exists = jdbc.queryForObject(
            "SELECT COUNT(*) FROM projects WHERE id = :p",
            new MapSqlParameterSource("p", projectId.toString()),
            Long.class
        );
        if (exists == null || exists == 0) throw QaiException.notFound("Project", projectId);
        int window = days == null ? 30 : Math.max(1, Math.min(days, 180));
        Instant now = clock.instant();
        MapSqlParameterSource p = new MapSqlParameterSource(
            "p",
            projectId.toString()
        )
            .addValue(
                "since",
                Timestamp.from(now.minus(window, ChronoUnit.DAYS))
            )
            .addValue("sample", SAMPLE);
        List<String> restricted = new ArrayList<>();
        Ai ai = null;
        if (access.permissionsIn(projectId).contains(Permission.AI_USAGE_READ)) ai = ai(p);
        else restricted.add("ai");
        return new Insights(
            now,
            window,
            runs(p),
            flaky(p),
            browsers(p),
            slowest(p),
            agents(p),
            ai,
            queues(p),
            workers(now),
            restricted
        );
    }

    private Runs runs(MapSqlParameterSource p) {
        List<RunDay> days = jdbc.query(
            "SELECT DATE(r.created_at) d, COUNT(DISTINCT r.id) runs, " +
                "SUM(t.outcome NOT IN ('NOT_RUN', 'SKIPPED')) executed, SUM(t.outcome = 'PASSED') passed, " +
                "SUM(t.outcome IN ('FAILED', 'TIMED_OUT', 'INTERRUPTED')) failed, SUM(t.outcome = 'FLAKY') flaky " +
                "FROM execution_runs r LEFT JOIN execution_tests t ON t.project_id = r.project_id AND t.run_id = r.id " +
                "WHERE r.project_id = :p AND r.created_at >= :since GROUP BY DATE(r.created_at) ORDER BY d",
            p,
            (rs, i) -> {
                long executed = rs.getLong("executed");
                long passed = rs.getLong("passed");
                long flaky = rs.getLong("flaky");
                return new RunDay(
                    rs.getString("d"),
                    rs.getLong("runs"),
                    executed,
                    passed,
                    rs.getLong("failed"),
                    flaky,
                    rate(passed + flaky, executed)
                );
            }
        );
        Percentiles run = percentiles(
            "SELECT duration_ms FROM execution_runs WHERE project_id = :p AND created_at >= :since AND duration_ms IS NOT NULL " +
                "ORDER BY created_at DESC LIMIT :sample",
            p
        );
        Percentiles test = percentiles(
            "SELECT duration_ms FROM execution_tests WHERE project_id = :p AND created_at >= :since AND duration_ms IS NOT NULL " +
                "ORDER BY created_at DESC LIMIT :sample",
            p
        );
        return new Runs("MEASURED", days, run, test);
    }

    private Flaky flaky(MapSqlParameterSource p) {
        List<FlakyDay> days = jdbc.query(
            "SELECT DATE(created_at) d, SUM(outcome = 'FLAKY') flaky, SUM(outcome NOT IN ('NOT_RUN', 'SKIPPED')) executed " +
                "FROM execution_tests WHERE project_id = :p AND created_at >= :since GROUP BY DATE(created_at) ORDER BY d",
            p,
            (rs, i) ->
                new FlakyDay(
                    rs.getString("d"),
                    rs.getLong("flaky"),
                    rs.getLong("executed")
                )
        );
        Map<String, Long> states = new LinkedHashMap<>();
        jdbc.query(
            "SELECT state, COUNT(*) n FROM flaky_tests WHERE project_id = :p GROUP BY state ORDER BY state",
            p,
            rs -> {
                states.put(rs.getString("state"), rs.getLong("n"));
            }
        );
        return new Flaky("MEASURED", days, states);
    }

    private Browsers browsers(MapSqlParameterSource p) {
        List<BrowserRow> rows = jdbc.query(
            "SELECT COALESCE(engine, 'unknown') engine, SUM(outcome NOT IN ('NOT_RUN', 'SKIPPED')) executed, " +
                "SUM(outcome = 'PASSED') passed, SUM(outcome IN ('FAILED', 'TIMED_OUT', 'INTERRUPTED')) failed, " +
                "SUM(outcome = 'FLAKY') flaky FROM execution_tests WHERE project_id = :p AND created_at >= :since " +
                "GROUP BY COALESCE(engine, 'unknown') ORDER BY engine",
            p,
            (rs, i) -> {
                long executed = rs.getLong("executed");
                long passed = rs.getLong("passed");
                long flaky = rs.getLong("flaky");
                return new BrowserRow(
                    rs.getString("engine"),
                    executed,
                    passed,
                    rs.getLong("failed"),
                    flaky,
                    rate(passed + flaky, executed)
                );
            }
        );
        return new Browsers("MEASURED", rows);
    }

    private Slowest slowest(MapSqlParameterSource p) {
        List<SlowTest> rows = jdbc.query(
            "SELECT path, MAX(title) title, project_name, COUNT(*) n, ROUND(AVG(duration_ms)) avg_ms, MAX(duration_ms) max_ms " +
                "FROM execution_tests WHERE project_id = :p AND created_at >= :since AND duration_ms IS NOT NULL " +
                "GROUP BY test_key, path, project_name ORDER BY avg_ms DESC LIMIT 10",
            p,
            (rs, i) ->
                new SlowTest(
                    rs.getString("path"),
                    rs.getString("title"),
                    rs.getString("project_name"),
                    rs.getLong("n"),
                    rs.getLong("avg_ms"),
                    rs.getLong("max_ms")
                )
        );
        return new Slowest("MEASURED", rows);
    }

    private Agents agents(MapSqlParameterSource p) {
        List<AgentRow> rows = new ArrayList<>();
        List<Map<String, Object>> groups = jdbc.queryForList(
            "SELECT t.agent_type, COUNT(*) attempts, SUM(a.outcome = 'FAILED') failed, " +
                "COALESCE(SUM(u.input_tokens), 0) input_tokens, COALESCE(SUM(u.output_tokens), 0) output_tokens " +
                "FROM agent_attempts a JOIN agent_tasks t ON t.project_id = a.project_id AND t.id = a.agent_task_id " +
                "LEFT JOIN (SELECT agent_attempt_id, SUM(input_tokens) input_tokens, SUM(output_tokens) output_tokens FROM ai_usage " +
                "WHERE project_id = :p AND occurred_at >= :since GROUP BY agent_attempt_id) u ON u.agent_attempt_id = a.id " +
                "WHERE a.project_id = :p AND a.started_at >= :since GROUP BY t.agent_type ORDER BY t.agent_type",
            p
        );
        for (Map<String, Object> g : groups) {
            String type = String.valueOf(g.get("agent_type"));
            Percentiles d = percentiles(
                "SELECT TIMESTAMPDIFF(MICROSECOND, a.started_at, a.finished_at) DIV 1000 FROM agent_attempts a " +
                    "JOIN agent_tasks t ON t.project_id = a.project_id AND t.id = a.agent_task_id WHERE a.project_id = :p " +
                    "AND a.started_at >= :since AND a.finished_at IS NOT NULL AND t.agent_type = :type ORDER BY a.started_at DESC LIMIT :sample",
                new MapSqlParameterSource(p.getValues()).addValue("type", type)
            );
            rows.add(
                new AgentRow(
                    type,
                    number(g.get("attempts")),
                    number(g.get("failed")),
                    d,
                    number(g.get("input_tokens")),
                    number(g.get("output_tokens"))
                )
            );
        }
        return new Agents("MEASURED", rows);
    }

    private Ai ai(MapSqlParameterSource p) {
        long[] totals = new long[2];
        long[] cost = new long[1];
        boolean[] anyCost = new boolean[1];
        List<AiDay> days = jdbc.query(
            "SELECT DATE(occurred_at) d, SUM(input_tokens) i, SUM(output_tokens) o, COUNT(*) calls, SUM(cost_micros) cost " +
                "FROM ai_usage WHERE project_id = :p AND occurred_at >= :since GROUP BY DATE(occurred_at) ORDER BY d",
            p,
            (rs, i) -> {
                long in = rs.getLong("i");
                long out = rs.getLong("o");
                long micros = rs.getLong("cost");
                boolean known = !rs.wasNull();
                totals[0] += in;
                totals[1] += out;
                if (known) {
                    cost[0] += micros;
                    anyCost[0] = true;
                }
                return new AiDay(
                    rs.getString("d"),
                    in,
                    out,
                    rs.getLong("calls"),
                    known ? micros / 1_000_000.0 : null
                );
            }
        );
        return new Ai(
            "MEASURED",
            "ESTIMATED",
            days,
            totals[0],
            totals[1],
            anyCost[0] ? cost[0] / 1_000_000.0 : null
        );
    }

    private Queues queues(MapSqlParameterSource p) {
        List<QueueRow> rows = new ArrayList<>();
        List<Map<String, Object>> groups = jdbc.queryForList(
            "SELECT queue, COUNT(*) jobs, SUM(state IN ('SUCCEEDED', 'PARTIALLY_SUCCEEDED')) succeeded, SUM(state = 'FAILED') failed, " +
                "SUM(dead_lettered_at IS NOT NULL) dead FROM jobs WHERE project_id = :p AND created_at >= :since GROUP BY queue ORDER BY queue",
            p
        );
        for (Map<String, Object> g : groups) {
            String queue = String.valueOf(g.get("queue"));
            MapSqlParameterSource q = new MapSqlParameterSource(
                p.getValues()
            ).addValue("queue", queue);
            rows.add(
                new QueueRow(
                    queue,
                    number(g.get("jobs")),
                    number(g.get("succeeded")),
                    number(g.get("failed")),
                    number(g.get("dead")),
                    percentiles(
                        "SELECT TIMESTAMPDIFF(MICROSECOND, created_at, started_at) DIV 1000 FROM jobs WHERE project_id = :p " +
                            "AND queue = :queue AND created_at >= :since AND started_at IS NOT NULL ORDER BY created_at DESC LIMIT :sample",
                        q
                    ),
                    percentiles(
                        "SELECT TIMESTAMPDIFF(MICROSECOND, started_at, finished_at) DIV 1000 FROM jobs WHERE project_id = :p " +
                            "AND queue = :queue AND created_at >= :since AND started_at IS NOT NULL AND finished_at IS NOT NULL " +
                            "ORDER BY created_at DESC LIMIT :sample",
                        q
                    )
                )
            );
        }
        return new Queues("MEASURED", rows);
    }

    /** Platform-wide snapshot from worker heartbeats (no host names or ids). */
    private Workers workers(Instant now) {
        List<WorkerRow> rows = jdbc.query(
            "SELECT service, SUM(status = 'ACTIVE') active, SUM(status = 'STALE') stale, " +
                "SUM(CASE WHEN status = 'ACTIVE' THEN concurrency ELSE 0 END) concurrency, " +
                "SUM(CASE WHEN status = 'ACTIVE' THEN active_jobs ELSE 0 END) active_jobs FROM workers GROUP BY service ORDER BY service",
            new MapSqlParameterSource(),
            (rs, i) -> {
                long concurrency = rs.getLong("concurrency");
                long busy = rs.getLong("active_jobs");
                return new WorkerRow(
                    rs.getString("service"),
                    rs.getLong("active"),
                    rs.getLong("stale"),
                    concurrency,
                    busy,
                    rate(busy, concurrency)
                );
            }
        );
        return new Workers("MEASURED", now, rows);
    }

    private Percentiles percentiles(String sql, MapSqlParameterSource p) {
        List<Long> values = jdbc.queryForList(sql, p, Long.class);
        return of(values, SAMPLE);
    }

    /** Nearest-rank percentiles (pure); nulls are ignored. */
    static Percentiles of(List<Long> raw, int bound) {
        List<Long> values = new ArrayList<>();
        for (Long v : raw) if (v != null) values.add(v);
        if (values.isEmpty()) return new Percentiles(
            null,
            null,
            null,
            0,
            false
        );
        values.sort(Long::compare);
        return new Percentiles(
            rank(values, 50),
            rank(values, 95),
            values.get(values.size() - 1),
            values.size(),
            raw.size() >= bound
        );
    }

    private static Long rank(List<Long> sorted, int percentile) {
        int index = (int) Math.ceil((percentile / 100.0) * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    static Double rate(long part, long whole) {
        return whole == 0 ? null : Math.round((part * 10000.0) / whole) / 100.0;
    }

    private static long number(Object o) {
        return o instanceof Number n ? n.longValue() : 0;
    }
}
