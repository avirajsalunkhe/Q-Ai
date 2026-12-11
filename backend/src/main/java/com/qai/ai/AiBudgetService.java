package com.qai.ai;

import com.qai.ai.AiCatalogService.ModelView;
import com.qai.ai.AiPolicyService.PolicyView;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.events.EventDraft;
import com.qai.events.EventQueryService;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI budgets. Before every provider request the AI engine reserves the request's worst case (prompt tokens plus
 * the maximum output tokens, priced from the catalogue); the reservation fails with AI_BUDGET_EXHAUSTED when the
 * project's monthly limits or the job budget would be exceeded. Afterwards the actual usage is settled into
 * ai_usage (cost computed here from catalogue prices, never trusted from the worker) or the reservation is released.
 *
 * <p>Concurrency: reservations of one project are serialized by locking the project row, so parallel agents
 * cannot jointly overshoot a limit. Unsettled reservations stop counting after {@link #RESERVATION_TTL} (a crashed
 * worker cannot block a project forever).
 *
 * <p>The first refused reservation of a job records the project event {@value #EXHAUSTED_EVENT} (once per job, under
 * the same project lock), which notifications map to BUDGET_EXHAUSTED. It is recorded even when the worker carries on
 * without AI (generation, script authoring), so the budget owner hears about it either way.
 */
@Service
public class AiBudgetService {

    public static final Duration RESERVATION_TTL = Duration.ofMinutes(20);

    public record Reservation(UUID id, long tokens, long costMicros) {}

    public record Usage(
        String provider,
        String model,
        long inputTokens,
        long outputTokens,
        long cacheReadTokens,
        long cacheWriteTokens,
        Integer latencyMs,
        UUID agentAttemptId,
        String correlationId
    ) {}

    public record Settlement(long costMicros) {}

    public record JobTotals(long tokens, long costMicros) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final AiCatalogService catalog;
    private final AiPolicyService policies;
    private final Clock clock;
    private final ProjectEventLog projectEvents;
    private final EventQueryService eventQueries;

    public static final String EXHAUSTED_EVENT = "budget.exhausted";

    public AiBudgetService(
        NamedParameterJdbcTemplate jdbc,
        AiCatalogService catalog,
        AiPolicyService policies,
        Clock clock,
        ProjectEventLog projectEvents,
        EventQueryService eventQueries
    ) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.policies = policies;
        this.clock = clock;
        this.projectEvents = projectEvents;
        this.eventQueries = eventQueries;
    }

    /**
     * Reserves the worst case of one request. Callers have verified that the worker holds the job's lease. A refusal
     * commits (nothing but the budget event is written before it), so the event survives the 409.
     */
    @Transactional(
        isolation = Isolation.READ_COMMITTED,
        noRollbackFor = QaiException.class
    )
    public Reservation reserve(
        UUID projectId,
        UUID jobId,
        String provider,
        String modelId,
        long promptTokens,
        long maxOutputTokens
    ) {
        if (promptTokens < 0 || maxOutputTokens < 0) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Token counts must not be negative"
            );
        }
        MapSqlParameterSource p = new MapSqlParameterSource()
            .addValue("p", projectId.toString())
            .addValue("j", jobId.toString());
        // Serializes concurrent reservations of this project. The lock comes first and the transaction reads
        // committed data: a read before the lock would (under REPEATABLE READ) pin a snapshot that misses the
        // reservations committed while this request waited, letting parallel requests overshoot the budget.
        jdbc.queryForList(
            "SELECT id FROM projects WHERE id = :p FOR UPDATE",
            p
        );
        ModelView model = requireModel(provider, modelId);
        long tokens = promptTokens + maxOutputTokens;
        long cost = AiCatalogService.costMicros(
            model,
            promptTokens,
            maxOutputTokens,
            0,
            0
        );
        PolicyView policy = policies.policyFor(projectId);
        Instant now = clock.instant();
        Timestamp activeSince = Timestamp.from(now.minus(RESERVATION_TTL));
        YearMonth month = YearMonth.now(clock.withZone(ZoneOffset.UTC));
        p.addValue(
            "from",
            Timestamp.from(
                month.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC)
            )
        ).addValue("active", activeSince);

        Map<String, Object> monthUsed = jdbc.queryForMap(
            "SELECT COALESCE(SUM(input_tokens + output_tokens + cache_read_tokens + cache_write_tokens), 0) t, " +
                "COALESCE(SUM(cost_micros), 0) c FROM ai_usage WHERE project_id = :p AND occurred_at >= :from",
            p
        );
        Map<String, Object> monthReserved = jdbc.queryForMap(
            "SELECT COALESCE(SUM(tokens), 0) t, COALESCE(SUM(cost_micros), 0) c FROM ai_budget_reservations " +
                "WHERE project_id = :p AND state = 'RESERVED' AND created_at >= :active",
            p
        );
        long monthTokens =
            num(monthUsed.get("t")) + num(monthReserved.get("t"));
        long monthCost = num(monthUsed.get("c")) + num(monthReserved.get("c"));
        if (
            policy.monthlyTokenLimit() != null &&
            monthTokens + tokens > policy.monthlyTokenLimit()
        ) {
            throw exhausted(projectId, jobId, "PROJECT_MONTH_TOKENS", "monthly token limit of the project");
        }
        if (
            policy.monthlyCostLimitUsd() != null &&
            monthCost + cost > micros(policy.monthlyCostLimitUsd())
        ) {
            throw exhausted(projectId, jobId, "PROJECT_MONTH_COST", "monthly cost limit of the project");
        }
        JobTotals job = jobCommitted(projectId, jobId, activeSince);
        if (
            policy.jobTokenBudget() != null &&
            job.tokens() + tokens > policy.jobTokenBudget()
        ) {
            throw exhausted(projectId, jobId, "JOB_TOKENS", "token budget of the job");
        }
        // A Studio run carries the user's "maximum token budget" (payload maxTokens): enforced here like the policy
        // budget, so the cap shown at preflight is real and not only a per-request output limit.
        Long runCap = runTokenCap(p);
        if (runCap != null && job.tokens() + tokens > runCap) {
            throw exhausted(projectId, jobId, "JOB_TOKENS", "maximum token budget of the run (" + runCap + " tokens)");
        }
        if (
            policy.jobCostBudgetMicros() != null &&
            job.costMicros() + cost > policy.jobCostBudgetMicros()
        ) {
            throw exhausted(projectId, jobId, "JOB_COST", "cost budget of the job");
        }
        UUID id = Ids.newId();
        jdbc.update(
            "INSERT INTO ai_budget_reservations (id, project_id, job_id, provider, model, tokens, cost_micros, state, created_at) " +
                "VALUES (:id, :p, :j, :provider, :model, :tokens, :cost, 'RESERVED', :now)",
            p
                .addValue("id", id.toString())
                .addValue("provider", provider)
                .addValue("model", modelId)
                .addValue("tokens", tokens)
                .addValue("cost", cost)
                .addValue("now", Timestamp.from(now))
        );
        return new Reservation(id, tokens, cost);
    }

    /** Records the actual usage of a reserved request and closes the reservation (exactly once). */
    @Transactional
    public Settlement settle(
        UUID projectId,
        UUID jobId,
        UUID reservationId,
        Usage usage
    ) {
        ModelView model = requireModel(usage.provider(), usage.model());
        if (
            usage.inputTokens() < 0 ||
            usage.outputTokens() < 0 ||
            usage.cacheReadTokens() < 0 ||
            usage.cacheWriteTokens() < 0
        ) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Token counts must not be negative"
            );
        }
        Instant now = clock.instant();
        int closed = jdbc.update(
            "UPDATE ai_budget_reservations SET state = 'SETTLED', settled_at = :now " +
                "WHERE id = :id AND project_id = :p AND job_id = :j AND state = 'RESERVED'",
            new MapSqlParameterSource()
                .addValue("id", reservationId.toString())
                .addValue("p", projectId.toString())
                .addValue("j", jobId.toString())
                .addValue("now", Timestamp.from(now))
        );
        if (closed == 0) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Reservation is unknown or already closed"
            );
        }
        if (usage.agentAttemptId() != null) {
            Integer owned = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_attempts a JOIN agent_tasks t ON t.id = a.agent_task_id " +
                    "WHERE a.id = :a AND a.project_id = :p AND t.job_id = :j",
                new MapSqlParameterSource()
                    .addValue("a", usage.agentAttemptId().toString())
                    .addValue("p", projectId.toString())
                    .addValue("j", jobId.toString()),
                Integer.class
            );
            if (owned == null || owned == 0) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "Agent attempt does not belong to this job"
                );
            }
        }
        long cost = AiCatalogService.costMicros(
            model,
            usage.inputTokens(),
            usage.outputTokens(),
            usage.cacheReadTokens(),
            usage.cacheWriteTokens()
        );
        jdbc.update(
            "INSERT INTO ai_usage (id, project_id, job_id, agent_attempt_id, provider, model, input_tokens, output_tokens, " +
                "cache_read_tokens, cache_write_tokens, cost_micros, latency_ms, correlation_id, occurred_at) " +
                "VALUES (:id, :p, :j, :a, :provider, :model, :in, :out, :cr, :cw, :cost, :latency, :corr, :now)",
            new MapSqlParameterSource()
                .addValue("id", Ids.newId().toString())
                .addValue("p", projectId.toString())
                .addValue("j", jobId.toString())
                .addValue(
                    "a",
                    usage.agentAttemptId() == null
                        ? null
                        : usage.agentAttemptId().toString()
                )
                .addValue("provider", usage.provider())
                .addValue("model", usage.model())
                .addValue("in", usage.inputTokens())
                .addValue("out", usage.outputTokens())
                .addValue("cr", usage.cacheReadTokens())
                .addValue("cw", usage.cacheWriteTokens())
                .addValue("cost", cost)
                .addValue("latency", usage.latencyMs())
                .addValue(
                    "corr",
                    usage.correlationId() == null
                        ? "ai-engine"
                        : usage.correlationId()
                )
                .addValue("now", Timestamp.from(now))
        );
        return new Settlement(cost);
    }

    /** Releases a reservation whose request was not sent or produced no billable usage. Idempotent. */
    @Transactional
    public void release(UUID projectId, UUID jobId, UUID reservationId) {
        jdbc.update(
            "UPDATE ai_budget_reservations SET state = 'RELEASED', settled_at = :now " +
                "WHERE id = :id AND project_id = :p AND job_id = :j AND state = 'RESERVED'",
            new MapSqlParameterSource()
                .addValue("id", reservationId.toString())
                .addValue("p", projectId.toString())
                .addValue("j", jobId.toString())
                .addValue("now", Timestamp.from(clock.instant()))
        );
    }

    /** Recorded usage of a job (settled requests only). */
    @Transactional(readOnly = true)
    public JobTotals jobUsage(UUID projectId, UUID jobId) {
        return jdbc.queryForObject(
            "SELECT COALESCE(SUM(input_tokens + output_tokens + cache_read_tokens + cache_write_tokens), 0) t, " +
                "COALESCE(SUM(cost_micros), 0) c FROM ai_usage WHERE project_id = :p AND job_id = :j",
            new MapSqlParameterSource()
                .addValue("p", projectId.toString())
                .addValue("j", jobId.toString()),
            (rs, i) -> new JobTotals(rs.getLong("t"), rs.getLong("c"))
        );
    }

    private JobTotals jobCommitted(
        UUID projectId,
        UUID jobId,
        Timestamp activeSince
    ) {
        JobTotals used = jobUsage(projectId, jobId);
        JobTotals reserved = jdbc.queryForObject(
            "SELECT COALESCE(SUM(tokens), 0) t, COALESCE(SUM(cost_micros), 0) c FROM ai_budget_reservations " +
                "WHERE project_id = :p AND job_id = :j AND state = 'RESERVED' AND created_at >= :active",
            new MapSqlParameterSource()
                .addValue("p", projectId.toString())
                .addValue("j", jobId.toString())
                .addValue("active", activeSince),
            (rs, i) -> new JobTotals(rs.getLong("t"), rs.getLong("c"))
        );
        return new JobTotals(
            used.tokens() + reserved.tokens(),
            used.costMicros() + reserved.costMicros()
        );
    }

    private ModelView requireModel(String provider, String modelId) {
        return catalog
            .model(provider, modelId)
            .orElseThrow(() ->
                new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "Model " +
                        modelId +
                        " is not catalogued for provider " +
                        provider
                )
            );
    }

    private QaiException exhausted(
        UUID projectId,
        UUID jobId,
        String limit,
        String what
    ) {
        String message = "The request would exceed the " + what;
        if (!eventQueries.systemJobHasEvent(projectId, jobId, EXHAUSTED_EVENT)) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("limit", limit);
            projectEvents.append(
                EventDraft.of(
                    EXHAUSTED_EVENT,
                    projectId,
                    EventStage.AI_REQUEST,
                    EventSeverity.ERROR,
                    "AI budget exhausted: " +
                        message.substring(0, 1).toLowerCase(java.util.Locale.ROOT) +
                        message.substring(1) +
                        "; no further AI requests are accepted for this job"
                )
                    .withJob(jobId)
                    .withMetadata(details)
            );
        }
        return new QaiException(ErrorCode.AI_BUDGET_EXHAUSTED, message);
    }

    private static long micros(BigDecimal usd) {
        return usd.movePointRight(6).longValue();
    }

    /** The run's own token cap (Studio maxTokens in the job payload), or null when the job has none. */
    private Long runTokenCap(MapSqlParameterSource p) {
        List<Long> caps = jdbc.queryForList(
            "SELECT CAST(JSON_EXTRACT(payload, '$.maxTokens') AS UNSIGNED) FROM jobs " +
                "WHERE id = :j AND JSON_TYPE(JSON_EXTRACT(payload, '$.maxTokens')) IN ('INTEGER', 'UNSIGNED INTEGER')",
            p,
            Long.class
        );
        return caps.isEmpty() ? null : caps.get(0);
    }

    private static long num(Object v) {
        return v == null ? 0 : ((Number) v).longValue();
    }
}
