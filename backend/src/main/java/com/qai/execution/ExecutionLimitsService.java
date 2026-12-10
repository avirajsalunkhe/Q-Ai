package com.qai.execution;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The platform's execution resource limits (contract: ExecutionLimits); one row, defaults when absent. */
@Service
public class ExecutionLimitsService {

    public static final Set<String> ENGINES = Set.of(
        "CHROMIUM",
        "FIREFOX",
        "WEBKIT",
        "CHROME",
        "EDGE"
    );

    /** contract: ExecutionLimits */
    public record Limits(
        int maxWorkers,
        int maxShards,
        int maxRetries,
        int maxTestTimeoutMs,
        int maxRunMinutes,
        int maxConcurrentRuns,
        List<String> allowedEngines,
        boolean allowHeaded,
        boolean allowVideo,
        String isolation,
        double containerCpus,
        int containerMemoryMb,
        int artifactRetentionDays,
        Instant updatedAt
    ) {}

    public static final Limits DEFAULTS = new Limits(
        4,
        4,
        2,
        120_000,
        120,
        10,
        List.of("CHROMIUM", "FIREFOX", "WEBKIT", "CHROME", "EDGE"),
        false,
        true,
        "PROCESS",
        2.0,
        4096,
        30,
        null
    );

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final AuditService audit;
    private final ObjectMapper json;
    private final Clock clock;

    public ExecutionLimitsService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        AuditService audit,
        ObjectMapper json,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
        this.json = json;
        this.clock = clock;
    }

    /** The current limits (no permission needed: every run is checked against them). */
    @Transactional(readOnly = true)
    public Limits current() {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT CAST(limits AS CHAR) l, updated_at FROM execution_limits WHERE id = 1",
            new MapSqlParameterSource()
        );
        if (rows.isEmpty()) return DEFAULTS;
        try {
            Limits stored = json.readValue(
                String.valueOf(rows.get(0).get("l")),
                Limits.class
            );
            Object at = rows.get(0).get("updated_at");
            return withUpdatedAt(
                stored,
                at instanceof java.time.LocalDateTime t
                    ? t.atZone(java.time.ZoneId.systemDefault()).toInstant()
                    : at instanceof Timestamp ts
                      ? ts.toInstant()
                      : null
            );
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "execution_limits row is not valid JSON",
                e
            );
        }
    }

    @Transactional(readOnly = true)
    public Limits get() {
        access.requireGlobal(Permission.EXECUTION_LIMITS_MANAGE);
        return current();
    }

    @Transactional
    public Limits update(Limits in) {
        QaiPrincipal user = access.requireGlobal(
            Permission.EXECUTION_LIMITS_MANAGE
        );
        Limits l = validate(in);
        String body;
        try {
            body = json.writeValueAsString(withUpdatedAt(l, null));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        Timestamp now = Timestamp.from(clock.instant());
        int n = jdbc.update(
            "UPDATE execution_limits SET limits = CAST(:l AS JSON), updated_by = :by, updated_at = :now, version = version + 1 WHERE id = 1",
            new MapSqlParameterSource("l", body)
                .addValue("by", user.userId().toString())
                .addValue("now", now)
        );
        if (n == 0) jdbc.update(
            "INSERT INTO execution_limits (id, limits, updated_by, updated_at) VALUES (1, CAST(:l AS JSON), :by, :now)",
            new MapSqlParameterSource("l", body)
                .addValue("by", user.userId().toString())
                .addValue("now", now)
        );
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("maxWorkers", l.maxWorkers());
        details.put("maxShards", l.maxShards());
        details.put("isolation", l.isolation());
        details.put("maxConcurrentRuns", l.maxConcurrentRuns());
        audit.record(
            Actor.user(user.userId()),
            "execution.limits_update",
            "execution_limits",
            "1",
            null,
            AuditService.Outcome.SUCCESS,
            details
        );
        return current();
    }

    static Limits validate(Limits in) {
        if (in == null) throw invalid("limits are required");
        range("maxWorkers", in.maxWorkers(), 1, 32);
        range("maxShards", in.maxShards(), 1, 32);
        range("maxRetries", in.maxRetries(), 0, 5);
        range("maxTestTimeoutMs", in.maxTestTimeoutMs(), 1000, 600_000);
        range("maxRunMinutes", in.maxRunMinutes(), 1, 1440);
        range("maxConcurrentRuns", in.maxConcurrentRuns(), 1, 200);
        range("containerMemoryMb", in.containerMemoryMb(), 512, 65_536);
        range("artifactRetentionDays", in.artifactRetentionDays(), 1, 3650);
        if (in.containerCpus() < 0.5 || in.containerCpus() > 32) throw invalid(
            "containerCpus must be between 0.5 and 32"
        );
        if (
            in.allowedEngines() == null || in.allowedEngines().isEmpty()
        ) throw invalid("allowedEngines: at least one engine");
        for (String e : in.allowedEngines())
            if (!ENGINES.contains(e)) throw invalid("Unknown engine " + e);
        if (
            !"PROCESS".equals(in.isolation()) &&
            !"CONTAINER".equals(in.isolation())
        ) throw invalid("isolation must be PROCESS or CONTAINER");
        return new Limits(
            in.maxWorkers(),
            in.maxShards(),
            in.maxRetries(),
            in.maxTestTimeoutMs(),
            in.maxRunMinutes(),
            in.maxConcurrentRuns(),
            in.allowedEngines().stream().distinct().sorted().toList(),
            in.allowHeaded(),
            in.allowVideo(),
            in.isolation(),
            in.containerCpus(),
            in.containerMemoryMb(),
            in.artifactRetentionDays(),
            null
        );
    }

    private static Limits withUpdatedAt(Limits l, Instant at) {
        return new Limits(
            l.maxWorkers(),
            l.maxShards(),
            l.maxRetries(),
            l.maxTestTimeoutMs(),
            l.maxRunMinutes(),
            l.maxConcurrentRuns(),
            l.allowedEngines(),
            l.allowHeaded(),
            l.allowVideo(),
            l.isolation(),
            l.containerCpus(),
            l.containerMemoryMb(),
            l.artifactRetentionDays(),
            at
        );
    }

    private static void range(String name, int v, int min, int max) {
        if (v < min || v > max) throw invalid(
            name + " must be between " + min + " and " + max
        );
    }

    private static QaiException invalid(String message) {
        return new QaiException(ErrorCode.VALIDATION_FAILED, message);
    }
}
