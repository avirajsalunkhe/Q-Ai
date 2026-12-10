package com.qai.agents;

import com.qai.ai.AiUsageService;
import com.qai.ai.AiUsageService.Totals;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.orchestration.WorkerRegistry;
import com.qai.orchestration.WorkerRegistry.WorkerInfo;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Agent monitoring (contract: dashboard.schema.json#/$defs/AgentMonitor): registered workers, this project's queue
 * state, and its agent tasks with retries, duration and recorded token usage. Only stored data is reported; metrics
 * the platform does not collect are listed in {@code unavailable}. Requires project.read; token usage additionally
 * needs ai.usage.read.
 */
@Service
public class AgentMonitorService {

    static final int MAX_TASKS = 100;
    private static final Set<String> ACTIVE = Set.of(
        "QUEUED",
        "RUNNING",
        "PAUSED",
        "CANCELLING"
    );

    public record WorkerStatus(
        String workerId,
        String service,
        List<String> queues,
        List<String> jobTypes,
        String status,
        int concurrency,
        int activeJobs,
        String version,
        Instant lastHeartbeatAt
    ) {}

    public record QueueStatus(
        String queue,
        long queued,
        long running,
        long paused,
        Instant oldestQueuedAt
    ) {}

    public record AgentStatus(
        UUID taskId,
        UUID jobId,
        String agentType,
        String kind,
        String state,
        int attempt,
        int maxAttempts,
        int retryCount,
        Instant createdAt,
        Instant lastActivityAt,
        long durationMs,
        Long totalTokens,
        Double estimatedCostUsd,
        String provider,
        String model
    ) {}

    public record Unavailable(String metric, String reason) {}

    public record AgentMonitor(
        Instant generatedAt,
        List<WorkerStatus> workers,
        List<QueueStatus> queues,
        List<AgentStatus> agents,
        List<Unavailable> unavailable
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final WorkerRegistry workers;
    private final AiUsageService aiUsage;
    private final Clock clock;

    public AgentMonitorService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        WorkerRegistry workers,
        AiUsageService aiUsage,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.workers = workers;
        this.aiUsage = aiUsage;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public AgentMonitor monitor(UUID projectId) {
        access.require(projectId, Permission.PROJECT_READ);
        boolean usage = access
            .permissionsIn(projectId)
            .contains(Permission.AI_USAGE_READ);
        Instant now = clock.instant();
        MapSqlParameterSource p = new MapSqlParameterSource(
            "p",
            projectId.toString()
        );

        List<WorkerStatus> workerRows = workers
            .recentWorkers()
            .stream()
            .map(this::worker)
            .toList();

        Map<String, long[]> queueCounts = new LinkedHashMap<>();
        Map<String, Instant> oldest = new LinkedHashMap<>();
        jdbc.query(
            "SELECT queue, state, COUNT(*) n, MIN(created_at) o FROM jobs WHERE project_id = :p AND state IN ('QUEUED', 'RUNNING', 'PAUSED') " +
                "GROUP BY queue, state ORDER BY queue",
            p,
            rs -> {
                long[] c = queueCounts.computeIfAbsent(
                    rs.getString("queue"),
                    k -> new long[3]
                );
                switch (rs.getString("state")) {
                    case "QUEUED" -> {
                        c[0] = rs.getLong("n");
                        oldest.put(
                            rs.getString("queue"),
                            rs.getTimestamp("o").toInstant()
                        );
                    }
                    case "RUNNING" -> c[1] = rs.getLong("n");
                    default -> c[2] = rs.getLong("n");
                }
            }
        );
        List<QueueStatus> queues = new ArrayList<>();
        queueCounts.forEach((q, c) ->
            queues.add(new QueueStatus(q, c[0], c[1], c[2], oldest.get(q)))
        );

        List<AgentStatus> base = jdbc.query(
            "SELECT id, job_id, agent_type, kind, state, attempt, max_attempts, provider, model, created_at, updated_at FROM agent_tasks " +
                "WHERE project_id = :p ORDER BY (state IN ('QUEUED','RUNNING','PAUSED','CANCELLING')) DESC, updated_at DESC LIMIT " +
                MAX_TASKS,
            p,
            (rs, i) -> {
                String state = rs.getString("state");
                Instant created = rs.getTimestamp("created_at").toInstant();
                Instant updated = rs.getTimestamp("updated_at").toInstant();
                int attempt = rs.getInt("attempt");
                Instant end = ACTIVE.contains(state) ? now : updated;
                return new AgentStatus(
                    UUID.fromString(rs.getString("id")),
                    UUID.fromString(rs.getString("job_id")),
                    rs.getString("agent_type"),
                    rs.getString("kind"),
                    state,
                    attempt,
                    rs.getInt("max_attempts"),
                    Math.max(0, attempt - 1),
                    created,
                    updated,
                    Math.max(0, Duration.between(created, end).toMillis()),
                    null,
                    null,
                    rs.getString("provider"),
                    rs.getString("model")
                );
            }
        );
        List<AgentStatus> agents = base;
        if (usage && !base.isEmpty()) {
            Map<UUID, Totals> tokens = aiUsage.byAgentTask(
                projectId,
                base.stream().map(AgentStatus::taskId).toList()
            );
            agents = base
                .stream()
                .map(a -> {
                    Totals t = tokens.getOrDefault(a.taskId(), Totals.ZERO);
                    return new AgentStatus(
                        a.taskId(),
                        a.jobId(),
                        a.agentType(),
                        a.kind(),
                        a.state(),
                        a.attempt(),
                        a.maxAttempts(),
                        a.retryCount(),
                        a.createdAt(),
                        a.lastActivityAt(),
                        a.durationMs(),
                        t.totalTokens(),
                        t.costUsd(),
                        a.provider(),
                        a.model()
                    );
                })
                .toList();
        }

        List<Unavailable> unavailable = new ArrayList<>();
        unavailable.add(
            new Unavailable(
                "agent.currentStep",
                "Agents do not report intermediate steps yet; see Live Logs for job events"
            )
        );
        unavailable.add(
            new Unavailable(
                "worker.cpu",
                "Workers do not report resource usage"
            )
        );
        unavailable.add(
            new Unavailable(
                "worker.memory",
                "Workers do not report resource usage"
            )
        );
        if (!usage) {
            unavailable.add(
                new Unavailable("agent.tokens", "Requires ai.usage.read")
            );
        }
        if (workerRows.isEmpty()) {
            unavailable.add(
                new Unavailable(
                    "workers",
                    "No worker has registered with the backend"
                )
            );
        }
        return new AgentMonitor(now, workerRows, queues, agents, unavailable);
    }

    private WorkerStatus worker(WorkerInfo w) {
        return new WorkerStatus(w.workerId(), w.service(), w.queues(), w.jobTypes(), w.status(), w.concurrency(), w.activeJobs(), w.version(), w.lastHeartbeatAt());
    }
}
