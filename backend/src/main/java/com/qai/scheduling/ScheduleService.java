package com.qai.scheduling;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.discovery.DiscoveryService;
import com.qai.discovery.DiscoveryService.DiscoveryInput;
import com.qai.execution.ExecutionSelector.Selection;
import com.qai.execution.ExecutionService;
import com.qai.execution.ExecutionService.Request;
import com.qai.execution.ExecutionService.Starter;
import com.qai.execution.ExecutionStore;
import com.qai.execution.ExecutionStore.Config;
import com.qai.orchestration.JobService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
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
 * Schedules: a cron expression evaluated in an IANA time zone (recurring) or a single instant (one-time) starts an
 * execution run of the stored selection (kind EXECUTION) or a re-exploration of an environment (kind EXPLORATION).
 * Managing schedules needs schedule.manage plus execution.run or exploration.run for the kind; the project's execution
 * policy can forbid scheduled runs. A due schedule is claimed with FOR UPDATE SKIP LOCKED, so several backend instances
 * never start the same occurrence twice (the occurrence is also the run's idempotency key). An occurrence found more
 * than {@link #MISSED_GRACE} late (backend down, paused workers) is missed: RUN_ONCE starts one run for all missed
 * occurrences, SKIP starts none; both count it. Resuming a paused schedule starts from the next future occurrence.
 */
@Service
public class ScheduleService {

    private static final Logger log = LoggerFactory.getLogger(
        ScheduleService.class
    );
    static final Duration MIN_INTERVAL = Duration.ofMinutes(5);
    static final int MAX_SCHEDULES = 100;
    static final Duration MISSED_GRACE = Duration.ofMinutes(15);
    static final Duration MAX_AHEAD = Duration.ofDays(366);
    static final Set<String> KINDS = Set.of("EXECUTION", "EXPLORATION");
    static final Set<String> MISSED_POLICIES = Set.of("RUN_ONCE", "SKIP");

    /** contract: ScheduleInput */
    public record ScheduleInput(
        String name,
        UUID environmentId,
        String cronExpression,
        String timezone,
        Boolean enabled,
        Selection selection,
        Config config,
        String kind,
        Instant runAt,
        String missedPolicy,
        DiscoveryInput exploration
    ) {}

    /** contract: ScheduleView (lastRunId is the execution run, or the discovery job for EXPLORATION). */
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
        Instant createdAt,
        String kind,
        Instant runAt,
        String missedPolicy,
        int missedCount,
        Instant lastMissedAt,
        Map<String, Object> exploration
    ) {}

    private record Due(
        UUID id,
        UUID projectId,
        UUID environmentId,
        String kind,
        String selection,
        String config,
        String createdBy,
        Instant at
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ExecutionService executions;
    private final DiscoveryService discovery;
    private final ExecutionStore store;
    private final Validator validator;
    private final AuditService audit;
    private final Clock clock;
    private final TransactionTemplate tx;

    public ScheduleService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        ExecutionService executions,
        DiscoveryService discovery,
        ExecutionStore store,
        Validator validator,
        AuditService audit,
        Clock clock,
        PlatformTransactionManager transactions
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.executions = executions;
        this.discovery = discovery;
        this.store = store;
        this.validator = validator;
        this.audit = audit;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    public ScheduleView get(UUID projectId, UUID id) {
        access.require(projectId, Permission.SCHEDULE_READ);
        return load(projectId, id);
    }

    public ScheduleView create(UUID projectId, ScheduleInput in) {
        Valid v = validate(in);
        QaiPrincipal user = requireManage(projectId, v.kind());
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
                    "INSERT INTO schedules (id, project_id, environment_id, name, kind, cron_expression, timezone, run_at, missed_policy, " +
                        "enabled, target, config, next_run_at, created_by, created_at, updated_at) VALUES (:id, :p, :e, :n, :kind, :c, :tz, " +
                        ":runAt, :missed, :en, CAST(:t AS JSON), CAST(:cfg AS JSON), :next, :by, :now, :now)",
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
                Map.of("name", v.name(), "kind", v.kind(), "when", v.when())
            );
        });
        return load(projectId, id);
    }

    public ScheduleView update(UUID projectId, UUID id, ScheduleInput in) {
        Valid v = validate(in);
        QaiPrincipal user = requireManage(projectId, v.kind());
        String previous = load(projectId, id).kind();
        if (!previous.equals(v.kind())) requireManage(projectId, previous);
        tx.executeWithoutResult(s -> {
            requireEnvironment(projectId, in.environmentId());
            int n;
            try {
                n = jdbc.update(
                    "UPDATE schedules SET environment_id = :e, name = :n, kind = :kind, cron_expression = :c, timezone = :tz, run_at = :runAt, " +
                        "missed_policy = :missed, enabled = :en, target = CAST(:t AS JSON), config = CAST(:cfg AS JSON), next_run_at = :next, last_error = NULL, " +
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
                    "kind",
                    v.kind(),
                    "when",
                    v.when(),
                    "enabled",
                    v.enabled()
                )
            );
        });
        return load(projectId, id);
    }

    public void delete(UUID projectId, UUID id) {
        access.require(projectId, Permission.SCHEDULE_MANAGE);
        QaiPrincipal user = requireManage(projectId, load(projectId, id).kind());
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

    /** Pauses a schedule: nothing starts until it is resumed (paused occurrences are not counted as missed). */
    public ScheduleView pause(UUID projectId, UUID id) {
        return setEnabled(projectId, id, false);
    }

    /** Resumes a paused schedule from its next future occurrence; a one-time schedule must still be in the future. */
    public ScheduleView resume(UUID projectId, UUID id) {
        return setEnabled(projectId, id, true);
    }

    private ScheduleView setEnabled(UUID projectId, UUID id, boolean enabled) {
        access.require(projectId, Permission.SCHEDULE_MANAGE);
        ScheduleView current = load(projectId, id);
        QaiPrincipal user = requireManage(projectId, current.kind());
        Instant now = clock.instant();
        Instant next;
        if (!enabled) next = current.nextRunAt();
        else if (current.cronExpression() != null) next = next(
            current.cronExpression(),
            current.timezone(),
            now
        );
        else if (current.runAt() != null && current.runAt().isAfter(now)) next = current.runAt();
        else throw new QaiException(
            ErrorCode.CONFLICT,
            "This one-time schedule's time has passed; set a new runAt to use it again"
        );
        tx.executeWithoutResult(s -> {
            jdbc.update(
                "UPDATE schedules SET enabled = :en, next_run_at = :next, updated_at = :now, version = version + 1 " +
                    "WHERE project_id = :p AND id = :id",
                new MapSqlParameterSource("p", projectId.toString())
                    .addValue("id", id.toString())
                    .addValue("en", enabled)
                    .addValue("next", next == null ? null : Timestamp.from(next))
                    .addValue("now", Timestamp.from(now))
            );
            audit.record(
                Actor.user(user.userId()),
                enabled ? "schedule.resume" : "schedule.pause",
                "schedule",
                id.toString(),
                projectId,
                AuditService.Outcome.SUCCESS,
                Map.of()
            );
        });
        return load(projectId, id);
    }

    /** Starts every due occurrence; returns how many runs (or explorations) were started. */
    public int tick() {
        Instant now = clock.instant();
        List<Due> due = tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, project_id, environment_id, kind, cron_expression, timezone, missed_policy, CAST(target AS CHAR) target, " +
                    "CAST(config AS CHAR) config, created_by, next_run_at FROM schedules WHERE enabled = TRUE AND next_run_at <= :now ORDER BY next_run_at " +
                    "LIMIT 20 FOR UPDATE SKIP LOCKED",
                new MapSqlParameterSource("now", Timestamp.from(now))
            );
            List<Due> out = new java.util.ArrayList<>();
            for (Map<String, Object> r : rows) {
                String id = String.valueOf(r.get("id"));
                Object cron = r.get("cron_expression");
                // One-time schedules have no next occurrence; recurring ones continue from now (misses coalesce).
                Instant next = cron == null ? null : next(String.valueOf(cron), String.valueOf(r.get("timezone")), now);
                Instant at = jdbc.queryForObject(
                    "SELECT next_run_at FROM schedules WHERE id = :id",
                    new MapSqlParameterSource("id", id),
                    (rs, i) -> rs.getTimestamp(1).toInstant()
                );
                boolean missed = missed(at, now);
                boolean skip = missed && "SKIP".equals(r.get("missed_policy"));
                jdbc.update(
                    "UPDATE schedules SET next_run_at = :next, " +
                        (skip ? "" : "last_run_at = :now, ") +
                        (missed ? "missed_count = missed_count + 1, last_missed_at = :now, " : "") +
                        "updated_at = :now WHERE id = :id",
                    new MapSqlParameterSource("id", id)
                        .addValue("next", next == null ? null : Timestamp.from(next))
                        .addValue("now", Timestamp.from(now))
                );
                if (missed) log.warn(
                    "Schedule {} missed its occurrence at {} ({}).",
                    id,
                    at,
                    skip ? "skipped by policy" : "running it once now"
                );
                if (skip) continue;
                Object by = r.get("created_by");
                out.add(
                    new Due(
                        UUID.fromString(id),
                        UUID.fromString(String.valueOf(r.get("project_id"))),
                        UUID.fromString(String.valueOf(r.get("environment_id"))),
                        String.valueOf(r.get("kind")),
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
                String key =
                    JobService.SCHEDULED_KEY_PREFIX +
                    d.id() +
                    ":" +
                    d.at().getEpochSecond();
                if ("EXPLORATION".equals(d.kind())) runId = discovery.submitScheduled(
                    d.projectId(),
                    store.read(d.selection(), DiscoveryInput.class),
                    key,
                    Actor.system("schedule:" + d.id())
                );
                else runId = executions.start(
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
                    key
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
        String kind,
        String cron,
        String zone,
        Instant runAt,
        String missedPolicy,
        boolean enabled,
        Instant next,
        String target
    ) {
        String when() {
            return cron != null ? cron + " (" + zone + ")" : String.valueOf(runAt);
        }
    }

    /** An occurrence is missed when it is found more than the grace period after its time. */
    static boolean missed(Instant at, Instant now) {
        return at.plus(MISSED_GRACE).isBefore(now);
    }

    Valid validate(ScheduleInput in) {
        if (in == null) throw invalid("Body is required");
        String name = in.name() == null ? "" : in.name().trim();
        if (name.isEmpty() || name.length() > 200) throw invalid(
            "name is required (at most 200 characters)"
        );
        if (in.environmentId() == null) throw invalid(
            "environmentId is required"
        );
        String kind = in.kind() == null || in.kind().isBlank() ? "EXECUTION" : in.kind().trim();
        if (!KINDS.contains(kind)) throw invalid("kind must be one of " + KINDS);
        String missedPolicy =
            in.missedPolicy() == null || in.missedPolicy().isBlank() ? "RUN_ONCE" : in.missedPolicy().trim();
        if (!MISSED_POLICIES.contains(missedPolicy)) throw invalid("missedPolicy must be one of " + MISSED_POLICIES);
        String target;
        if ("EXECUTION".equals(kind)) {
            if (
                in.selection() == null || in.selection().mode() == null
            ) throw invalid("selection.mode is required");
            if ("RERUN_FAILED".equals(in.selection().mode())) throw invalid(
                "A schedule cannot re-run a fixed run's failures"
            );
            target = store.write(in.selection());
        } else {
            DiscoveryInput e = in.exploration();
            if (e == null) throw invalid("exploration is required for an EXPLORATION schedule");
            if (!in.environmentId().equals(e.environmentId())) throw invalid(
                "exploration.environmentId must match environmentId"
            );
            Set<ConstraintViolation<DiscoveryInput>> violations = validator.validate(e);
            if (!violations.isEmpty()) {
                ConstraintViolation<DiscoveryInput> v = violations.iterator().next();
                throw invalid("exploration." + v.getPropertyPath() + ": " + v.getMessage());
            }
            target = store.write(e);
        }
        String zone =
            in.timezone() == null || in.timezone().isBlank()
                ? "UTC"
                : in.timezone().trim();
        try {
            ZoneId.of(zone);
        } catch (DateTimeException e) {
            throw invalid("Unknown time zone " + zone);
        }
        boolean hasCron = in.cronExpression() != null && !in.cronExpression().isBlank();
        if (hasCron == (in.runAt() != null)) throw invalid(
            "Give either cronExpression (recurring) or runAt (one-time)"
        );
        Instant now = clock.instant();
        boolean enabled = in.enabled() == null || in.enabled();
        if (!hasCron) {
            if (!in.runAt().isAfter(now)) throw invalid("runAt must be in the future");
            if (in.runAt().isAfter(now.plus(MAX_AHEAD))) throw invalid("runAt must be within a year");
            return new Valid(name, kind, null, zone, in.runAt(), missedPolicy, enabled, in.runAt(), target);
        }
        String cron = normalizeCron(in.cronExpression());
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
        return new Valid(name, kind, cron, zone, null, missedPolicy, enabled, first, target);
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

    private QaiPrincipal requireManage(UUID projectId, String kind) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.SCHEDULE_MANAGE
        );
        access.require(
            projectId,
            "EXPLORATION".equals(kind) ? Permission.EXPLORATION_RUN : Permission.EXECUTION_RUN
        );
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
            .addValue("kind", v.kind())
            .addValue("c", v.cron())
            .addValue("tz", v.zone())
            .addValue("runAt", v.runAt() == null ? null : Timestamp.from(v.runAt()))
            .addValue("missed", v.missedPolicy())
            .addValue("en", v.enabled())
            .addValue("t", v.target())
            .addValue(
                "cfg",
                in.config() == null || "EXPLORATION".equals(v.kind()) ? null : store.write(in.config())
            )
            .addValue("next", Timestamp.from(v.next()));
    }

    private ScheduleView load(UUID projectId, UUID id) {
        List<ScheduleView> rows = jdbc.query(
            "SELECT id, environment_id, name, cron_expression, timezone, enabled, CAST(target AS CHAR) target, CAST(config AS CHAR) config, " +
                "next_run_at, last_run_at, last_run_id, last_error, created_by, created_at, kind, run_at, missed_policy, missed_count, last_missed_at " +
                "FROM schedules WHERE project_id = :p AND id = :id",
            new MapSqlParameterSource("p", projectId.toString()).addValue(
                "id",
                id.toString()
            ),
            (rs, i) -> {
                boolean exploration = "EXPLORATION".equals(rs.getString("kind"));
                Map<String, Object> target = store.readMap(rs.getString("target"));
                return new ScheduleView(
                    UUID.fromString(rs.getString("id")),
                    UUID.fromString(rs.getString("environment_id")),
                    rs.getString("name"),
                    rs.getString("cron_expression"),
                    rs.getString("timezone"),
                    rs.getBoolean("enabled"),
                    exploration ? null : target,
                    store.readMap(rs.getString("config")),
                    instant(rs.getTimestamp("next_run_at")),
                    instant(rs.getTimestamp("last_run_at")),
                    rs.getString("last_run_id") == null
                        ? null
                        : UUID.fromString(rs.getString("last_run_id")),
                    rs.getString("last_error"),
                    rs.getString("created_by"),
                    instant(rs.getTimestamp("created_at")),
                    rs.getString("kind"),
                    instant(rs.getTimestamp("run_at")),
                    rs.getString("missed_policy"),
                    rs.getInt("missed_count"),
                    instant(rs.getTimestamp("last_missed_at")),
                    exploration ? target : null
                );
            }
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
