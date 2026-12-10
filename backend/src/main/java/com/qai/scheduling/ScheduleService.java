package com.qai.scheduling;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.execution.ExecutionSelector.Selection;
import com.qai.execution.ExecutionService;
import com.qai.execution.ExecutionService.Request;
import com.qai.execution.ExecutionService.Starter;
import com.qai.execution.ExecutionStore;
import com.qai.execution.ExecutionStore.Config;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Scheduled executions: a cron expression evaluated in an IANA time zone starts a run of the stored selection and
 * configuration. Managing schedules needs schedule.manage and execution.run; the project's execution policy can
 * forbid scheduled runs. A due schedule is claimed with FOR UPDATE SKIP LOCKED, so several backend instances never
 * start the same occurrence twice (the occurrence is also the run's idempotency key).
 */
@Service
public class ScheduleService {

    private static final Logger log = LoggerFactory.getLogger(
        ScheduleService.class
    );
    static final Duration MIN_INTERVAL = Duration.ofMinutes(5);
    static final int MAX_SCHEDULES = 100;

    /** contract: ScheduleInput */
    public record ScheduleInput(
        String name,
        UUID environmentId,
        String cronExpression,
        String timezone,
        Boolean enabled,
        Selection selection,
        Config config
    ) {}

    /** contract: ScheduleView */
    public record ScheduleView(
        UUID id,
        UUID environmentId,
        String name,
        String cronExpression,
        String timezone,
        boolean enabled,
        Map<String, Object> selection,
        Map<String, Object> config,
        Instant nextRunAt,
        Instant lastRunAt,
        UUID lastRunId,
        String lastError,
        String createdBy,
        Instant createdAt
    ) {}

    private record Due(
        UUID id,
        UUID projectId,
        UUID environmentId,
        String selection,
        String config,
        String createdBy,
        Instant at
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ExecutionService executions;
    private final ExecutionStore store;
    private final AuditService audit;
    private final Clock clock;
    private final TransactionTemplate tx;

    public ScheduleService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        ExecutionService executions,
        ExecutionStore store,
        AuditService audit,
        Clock clock,
        PlatformTransactionManager transactions
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.executions = executions;
        this.store = store;
        this.audit = audit;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    public ScheduleView get(UUID projectId, UUID id) {
        access.require(projectId, Permission.SCHEDULE_READ);
        return load(projectId, id);
    }

    public ScheduleView create(UUID projectId, ScheduleInput in) {
        QaiPrincipal user = requireManage(projectId);
        Valid v = validate(in);
        UUID id = Ids.newId();
        tx.executeWithoutResult(s -> {
            Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM schedules WHERE project_id = :p",
                new MapSqlParameterSource("p", projectId.toString()),
                Long.class
            );
            if (count != null && count >= MAX_SCHEDULES) throw new QaiException(
                ErrorCode.CONFLICT,
                "A project can have at most " + MAX_SCHEDULES + " schedules"
            );
            requireEnvironment(projectId, in.environmentId());
            Timestamp now = store.now();
            try {
                jdbc.update(
                    "INSERT INTO schedules (id, project_id, environment_id, name, cron_expression, timezone, enabled, target, config, " +
                        "next_run_at, created_by, created_at, updated_at) VALUES (:id, :p, :e, :n, :c, :tz, :en, CAST(:t AS JSON), " +
                        "CAST(:cfg AS JSON), :next, :by, :now, :now)",
                    params(projectId, id, in, v)
                        .addValue("by", user.userId().toString())
                        .addValue("now", now)
                );
            } catch (DuplicateKeyException e) {
                throw new QaiException(
                    ErrorCode.CONFLICT,
                    "A schedule named '" + v.name() + "' already exists"
                );
            }
            audit.record(
                Actor.user(user.userId()),
                "schedule.create",
                "schedule",
                id.toString(),
                projectId,
                AuditService.Outcome.SUCCESS,
                Map.of("name", v.name(), "cron", v.cron())
            );
        });
        return load(projectId, id);
    }

    public ScheduleView update(UUID projectId, UUID id, ScheduleInput in) {
        QaiPrincipal user = requireManage(projectId);
        Valid v = validate(in);
        tx.executeWithoutResult(s -> {
            requireEnvironment(projectId, in.environmentId());
            int n;
            try {
                n = jdbc.update(
                    "UPDATE schedules SET environment_id = :e, name = :n, cron_expression = :c, timezone = :tz, enabled = :en, " +
                        "target = CAST(:t AS JSON), config = CAST(:cfg AS JSON), next_run_at = :next, last_error = NULL, " +
                        "updated_at = :now, version = version + 1 WHERE project_id = :p AND id = :id",
                    params(projectId, id, in, v).addValue("now", store.now())
                );
            } catch (DuplicateKeyException e) {
                throw new QaiException(
                    ErrorCode.CONFLICT,
                    "A schedule named '" + v.name() + "' already exists"
                );
            }
            if (n == 0) throw QaiException.notFound("Schedule", id);
            audit.record(
                Actor.user(user.userId()),
                "schedule.update",
                "schedule",
                id.toString(),
                projectId,
                AuditService.Outcome.SUCCESS,
                Map.of(
                    "name",
                    v.name(),
                    "cron",
                    v.cron(),
                    "enabled",
                    v.enabled()
                )
            );
        });
        return load(projectId, id);
    }

    public void delete(UUID projectId, UUID id) {
        QaiPrincipal user = requireManage(projectId);
        tx.executeWithoutResult(s -> {
            jdbc.update(
                "UPDATE execution_runs SET schedule_id = NULL WHERE project_id = :p AND schedule_id = :id",
                new MapSqlParameterSource("p", projectId.toString()).addValue(
                    "id",
                    id.toString()
                )
            );
            int n = jdbc.update(
                "DELETE FROM schedules WHERE project_id = :p AND id = :id",
                new MapSqlParameterSource("p", projectId.toString()).addValue(
                    "id",
                    id.toString()
                )
            );
            if (n == 0) throw QaiException.notFound("Schedule", id);
            audit.record(
                Actor.user(user.userId()),
                "schedule.delete",
                "schedule",
                id.toString(),
                projectId,
                AuditService.Outcome.SUCCESS,
                Map.of()
            );
        });
    }

    /** Starts every due occurrence; returns how many runs were started. */
    public int tick() {
        Instant now = clock.instant();
        List<Due> due = tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, project_id, environment_id, cron_expression, timezone, CAST(target AS CHAR) target, CAST(config AS CHAR) config, " +
                    "created_by, next_run_at FROM schedules WHERE enabled = TRUE AND next_run_at <= :now ORDER BY next_run_at " +
                    "LIMIT 20 FOR UPDATE SKIP LOCKED",
                new MapSqlParameterSource("now", Timestamp.from(now))
            );
            List<Due> out = new java.util.ArrayList<>();
            for (Map<String, Object> r : rows) {
                String id = String.valueOf(r.get("id"));
                Instant next = next(String.valueOf(r.get("cron_expression")), String.valueOf(r.get("timezone")), now);
                Instant at = jdbc.queryForObject(
                    "SELECT next_run_at FROM schedules WHERE id = :id",
                    new MapSqlParameterSource("id", id),
                    (rs, i) -> rs.getTimestamp(1).toInstant()
                );
                jdbc.update(
                    "UPDATE schedules SET next_run_at = :next, last_run_at = :now, updated_at = :now WHERE id = :id",
                    new MapSqlParameterSource("id", id)
                        .addValue("next", next == null ? null : Timestamp.from(next))
                        .addValue("now", Timestamp.from(now))
                );
                Object by = r.get("created_by");
                out.add(
                    new Due(
                        UUID.fromString(id),
                        UUID.fromString(String.valueOf(r.get("project_id"))),
                        UUID.fromString(String.valueOf(r.get("environment_id"))),
                        String.valueOf(r.get("target")),
                        r.get("config") == null ? null : String.valueOf(r.get("config")),
                        by == null ? null : String.valueOf(by),
                        at
                    )
                );
            }
            return out;
        });
        int started = 0;
        for (Due d : due == null ? List.<Due>of() : due) {
            String error = null;
            UUID runId = null;
            try {
                runId = executions.start(
                    d.projectId(),
                    new Request(
                        d.environmentId(),
                        store.read(d.selection(), Selection.class),
                        store.read(d.config(), Config.class),
                        null
                    ),
                    new Starter(
                        "SCHEDULE",
                        Actor.system("schedule:" + d.id()),
                        d.createdBy(),
                        d.id()
                    ),
                    "schedule:" + d.id() + ":" + d.at().getEpochSecond()
                );
                started++;
            } catch (QaiException e) {
                error = e.getMessage();
                log.warn(
                    "Schedule {} could not start a run: {}",
                    d.id(),
                    e.getMessage()
                );
            }
            jdbc.update(
                "UPDATE schedules SET last_run_id = COALESCE(:r, last_run_id), last_error = :e WHERE id = :id",
                new MapSqlParameterSource("id", d.id().toString())
                    .addValue("r", runId == null ? null : runId.toString())
                    .addValue(
                        "e",
                        error == null
                            ? null
                            : ExecutionStore.limit(error, 500)
                    )
            );
        }
        return started;
    }

    // --- validation ----------------------------------------------------------------------------------------------

    record Valid(
        String name,
        String cron,
        String zone,
        boolean enabled,
        Instant next
    ) {}

    Valid validate(ScheduleInput in) {
        if (in == null) throw invalid("Body is required");
        String name = in.name() == null ? "" : in.name().trim();
        if (name.isEmpty() || name.length() > 200) throw invalid(
            "name is required (at most 200 characters)"
        );
        if (in.environmentId() == null) throw invalid(
            "environmentId is required"
        );
        if (
            in.selection() == null || in.selection().mode() == null
        ) throw invalid("selection.mode is required");
        if ("RERUN_FAILED".equals(in.selection().mode())) throw invalid(
            "A schedule cannot re-run a fixed run's failures"
        );
        String zone =
            in.timezone() == null || in.timezone().isBlank()
                ? "UTC"
                : in.timezone().trim();
        try {
            ZoneId.of(zone);
        } catch (DateTimeException e) {
            throw invalid("Unknown time zone " + zone);
        }
        String cron = normalizeCron(in.cronExpression());
        Instant now = clock.instant();
        Instant first = next(cron, zone, now);
        if (first == null) throw invalid("The cron expression never fires");
        Instant previous = first;
        for (int i = 0; i < 20; i++) {
            Instant following = next(cron, zone, previous);
            if (following == null) break;
            if (
                Duration.between(previous, following).compareTo(MIN_INTERVAL) <
                0
            ) throw invalid(
                "Schedules may fire at most every " +
                    MIN_INTERVAL.toMinutes() +
                    " minutes"
            );
            previous = following;
        }
        return new Valid(
            name,
            cron,
            zone,
            in.enabled() == null || in.enabled(),
            first
        );
    }

    /** Accepts 5-field (minute hour day month weekday) or Spring's 6-field (with seconds) cron. */
    static String normalizeCron(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 120) throw invalid(
            "cronExpression is required"
        );
        String cron = raw.trim().replaceAll("\\s+", " ");
        if (cron.split(" ").length == 5) cron = "0 " + cron;
        if (!CronExpression.isValidExpression(cron)) throw invalid(
            "Invalid cron expression '" + raw.trim() + "'"
        );
        return cron;
    }

    static Instant next(String cron, String zone, Instant after) {
        ZonedDateTime n = CronExpression.parse(cron).next(
            after.atZone(ZoneId.of(zone))
        );
        return n == null ? null : n.toInstant();
    }

    // --- helpers -------------------------------------------------------------------------------------------------

    private QaiPrincipal requireManage(UUID projectId) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.SCHEDULE_MANAGE
        );
        access.require(projectId, Permission.EXECUTION_RUN);
        return user;
    }

    private void requireEnvironment(UUID projectId, UUID environmentId) {
        Long n = jdbc.queryForObject(
            "SELECT COUNT(*) FROM environments WHERE project_id = :p AND id = :e",
            new MapSqlParameterSource("p", projectId.toString()).addValue(
                "e",
                environmentId.toString()
            ),
            Long.class
        );
        if (n == null || n == 0) throw invalid(
            "Environment not found in this project"
        );
    }

    private MapSqlParameterSource params(
        UUID projectId,
        UUID id,
        ScheduleInput in,
        Valid v
    ) {
        return new MapSqlParameterSource("p", projectId.toString())
            .addValue("id", id.toString())
            .addValue("e", in.environmentId().toString())
            .addValue("n", v.name())
            .addValue("c", v.cron())
            .addValue("tz", v.zone())
            .addValue("en", v.enabled())
            .addValue("t", store.write(in.selection()))
            .addValue(
                "cfg",
                in.config() == null ? null : store.write(in.config())
            )
            .addValue("next", Timestamp.from(v.next()));
    }

    private ScheduleView load(UUID projectId, UUID id) {
        List<ScheduleView> rows = jdbc.query(
            "SELECT id, environment_id, name, cron_expression, timezone, enabled, CAST(target AS CHAR) target, CAST(config AS CHAR) config, " +
                "next_run_at, last_run_at, last_run_id, last_error, created_by, created_at FROM schedules WHERE project_id = :p AND id = :id",
            new MapSqlParameterSource("p", projectId.toString()).addValue(
                "id",
                id.toString()
            ),
            (rs, i) ->
                new ScheduleView(
                    UUID.fromString(rs.getString("id")),
                    UUID.fromString(rs.getString("environment_id")),
                    rs.getString("name"),
                    rs.getString("cron_expression"),
                    rs.getString("timezone"),
                    rs.getBoolean("enabled"),
                    store.readMap(rs.getString("target")),
                    store.readMap(rs.getString("config")),
                    instant(rs.getTimestamp("next_run_at")),
                    instant(rs.getTimestamp("last_run_at")),
                    rs.getString("last_run_id") == null
                        ? null
                        : UUID.fromString(rs.getString("last_run_id")),
                    rs.getString("last_error"),
                    rs.getString("created_by"),
                    instant(rs.getTimestamp("created_at"))
                )
        );
        if (rows.isEmpty()) throw QaiException.notFound("Schedule", id);
        return rows.get(0);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static QaiException invalid(String message) {
        return new QaiException(ErrorCode.VALIDATION_FAILED, message);
    }
}
