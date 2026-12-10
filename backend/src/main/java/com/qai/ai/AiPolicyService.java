package com.qai.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Per-project AI policy: which catalogued providers the project may use (ordered: preferred first, then
 * fallbacks), whether fallback is allowed at all, per-job budgets, parallelism and per-agent overrides. A project
 * without a stored policy uses the defaults: any usable provider, no fallback, no job budget, 4 parallel agents.
 */
@Service
public class AiPolicyService {

    /** The 14 agent types of the AI engine (stable identifiers, also used in agent_tasks.agent_type). */
    public static final List<String> AGENT_TYPES = List.of(
        "orchestrator",
        "discovery",
        "ui-rendering",
        "ui-functionality",
        "api-analysis",
        "integration",
        "security-analysis",
        "test-design",
        "script-generation",
        "validation",
        "change-detection",
        "failure-analysis",
        "optimization",
        "maintenance",
        "ui-rendering-design",
        "ui-functionality-design",
        "api-test-design",
        "integration-test-design",
        "security-test-design",
        "accessibility-test-design",
        "visual-regression-design",
        "performance-test-design",
        "e2e-workflow-design",
        "script-authoring"
    );

    public record AgentOverride(
        Boolean enabled,
        AiCatalogService.Tier tier,
        @Min(256) @Max(1000000) Integer maxOutputTokens
    ) {}

    public record PolicyView(
        UUID projectId,
        boolean configured,
        List<String> allowedProviders,
        boolean fallbackEnabled,
        Long jobTokenBudget,
        Long jobCostBudgetMicros,
        int maxParallelAgents,
        Map<String, AgentOverride> agentOverrides,
        Long monthlyTokenLimit,
        BigDecimal monthlyCostLimitUsd,
        Instant updatedAt
    ) {}

    public record PolicyInput(
        @NotNull
        @Size(max = 8)
        List<@jakarta.validation.constraints.Pattern(
            regexp = AiCatalogService.PROVIDER_KEY_REGEX
        ) String> allowedProviders,
        boolean fallbackEnabled,
        @PositiveOrZero Long jobTokenBudget,
        @PositiveOrZero Long jobCostBudgetMicros,
        @Min(1) @Max(16) Integer maxParallelAgents,
        @Size(max = 14) Map<String, @Valid AgentOverride> agentOverrides
    ) {}

    private static final TypeReference<List<String>> STRINGS =
        new TypeReference<>() {};
    private static final TypeReference<Map<String, AgentOverride>> OVERRIDES =
        new TypeReference<>() {};

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final AiCatalogService catalog;
    private final AuditService audit;
    private final ObjectMapper json;
    private final Clock clock;

    public AiPolicyService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        AiCatalogService catalog,
        AuditService audit,
        ObjectMapper json,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.catalog = catalog;
        this.audit = audit;
        this.json = json;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public PolicyView get(UUID projectId) {
        access.require(projectId, Permission.AI_USAGE_READ);
        return policyFor(projectId);
    }

    @Transactional
    public PolicyView update(UUID projectId, PolicyInput in) {
        QaiPrincipal principal = access.require(
            projectId,
            Permission.AI_CONFIGURE
        );
        List<String> known = catalog.providerKeys();
        List<String> providers = List.copyOf(
            new LinkedHashSet<>(in.allowedProviders())
        );
        for (String p : providers) {
            if (!known.contains(p)) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "Unknown AI provider '" + p + "'"
                );
            }
        }
        Map<String, AgentOverride> overrides =
            in.agentOverrides() == null
                ? Map.of()
                : new LinkedHashMap<>(in.agentOverrides());
        for (String agent : overrides.keySet()) {
            if (!AGENT_TYPES.contains(agent)) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "Unknown agent type '" + agent + "'"
                );
            }
        }
        if (Boolean.FALSE.equals(overrideEnabled(overrides, "orchestrator"))) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "The orchestrator agent cannot be disabled"
            );
        }
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update(
            "INSERT INTO project_ai_policies (project_id, allowed_providers, fallback_enabled, job_token_budget, " +
                "job_cost_budget_micros, max_parallel_agents, agent_overrides, updated_by, created_at, updated_at) " +
                "VALUES (:p, CAST(:providers AS JSON), :fallback, :tokens, :cost, :parallel, CAST(:overrides AS JSON), :by, :now, :now) " +
                "ON DUPLICATE KEY UPDATE allowed_providers = VALUES(allowed_providers), fallback_enabled = VALUES(fallback_enabled), " +
                "job_token_budget = VALUES(job_token_budget), job_cost_budget_micros = VALUES(job_cost_budget_micros), " +
                "max_parallel_agents = VALUES(max_parallel_agents), agent_overrides = VALUES(agent_overrides), " +
                "updated_by = VALUES(updated_by), updated_at = VALUES(updated_at), version = version + 1",
            new MapSqlParameterSource()
                .addValue("p", projectId.toString())
                .addValue("providers", write(providers))
                .addValue("fallback", in.fallbackEnabled())
                .addValue("tokens", in.jobTokenBudget())
                .addValue("cost", in.jobCostBudgetMicros())
                .addValue(
                    "parallel",
                    in.maxParallelAgents() == null ? 4 : in.maxParallelAgents()
                )
                .addValue("overrides", write(overrides))
                .addValue("by", principal.userId().toString())
                .addValue("now", now)
        );
        audit.record(
            Actor.user(principal.userId()),
            "ai.policy.update",
            "PROJECT",
            projectId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of(
                "allowedProviders",
                providers,
                "fallbackEnabled",
                in.fallbackEnabled()
            )
        );
        return policyFor(projectId);
    }

    /** The effective policy (defaults when none is stored). No access check: callers authorize. */
    @Transactional(readOnly = true)
    public PolicyView policyFor(UUID projectId) {
        MapSqlParameterSource p = new MapSqlParameterSource(
            "p",
            projectId.toString()
        );
        List<Map<String, Object>> limits = jdbc.queryForList(
            "SELECT ai_monthly_token_limit, ai_monthly_cost_limit_usd FROM projects WHERE id = :p",
            p
        );
        if (limits.isEmpty()) {
            throw QaiException.notFound("Project", projectId);
        }
        Long monthlyTokens = asLong(
            limits.get(0).get("ai_monthly_token_limit")
        );
        BigDecimal monthlyCost = (BigDecimal) limits
            .get(0)
            .get("ai_monthly_cost_limit_usd");
        Optional<PolicyView> stored = jdbc
            .query(
                "SELECT * FROM project_ai_policies WHERE project_id = :p",
                p,
                (rs, i) ->
                    new PolicyView(
                        projectId,
                        true,
                        read(rs.getString("allowed_providers"), STRINGS),
                        rs.getBoolean("fallback_enabled"),
                        asLong(rs.getObject("job_token_budget")),
                        asLong(rs.getObject("job_cost_budget_micros")),
                        rs.getInt("max_parallel_agents"),
                        rs.getString("agent_overrides") == null
                            ? Map.of()
                            : read(rs.getString("agent_overrides"), OVERRIDES),
                        monthlyTokens,
                        monthlyCost,
                        rs.getTimestamp("updated_at").toInstant()
                    )
            )
            .stream()
            .findFirst();
        return stored.orElseGet(() ->
            new PolicyView(
                projectId,
                false,
                List.of(),
                false,
                null,
                null,
                4,
                Map.of(),
                monthlyTokens,
                monthlyCost,
                null
            )
        );
    }

    private static Boolean overrideEnabled(
        Map<String, AgentOverride> overrides,
        String agent
    ) {
        AgentOverride o = overrides.get(agent);
        return o == null ? null : o.enabled();
    }

    private static Long asLong(Object v) {
        return v == null ? null : ((Number) v).longValue();
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize AI policy", e);
        }
    }

    private <T> T read(String value, TypeReference<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored AI policy is unreadable",
                e
            );
        }
    }
}
