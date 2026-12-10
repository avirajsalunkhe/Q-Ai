package com.qai.analytics;

import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.ProjectAccess.ProjectScope;
import com.qai.events.EventQueryService;
import com.qai.events.ProjectEvent;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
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
 * Dashboard read model (contract: dashboard.schema.json). Read-only SQL over the owning modules' tables (a
 * documented exception to "use the owning module's service": aggregate reads only, never writes). Every figure is
 * a count or sum of stored rows; nothing is estimated except cost, which sums the costs recorded per AI request.
 *
 * <p>Scope: the requested project or every project the caller can read. A section that needs an extra permission
 * is computed only over the projects where the caller has it; projects without it are reported in
 * {@code restricted}, and the section is omitted when no project qualifies.
 */
@Service
public class DashboardService {

    static final int MAX_PROJECTS = 1000;
    private static final List<String> ACTIVE_STATES = List.of(
        "QUEUED",
        "RUNNING",
        "PAUSED",
        "CANCELLING"
    );
    private static final Map<String, String> FAMILY_GROUP = Map.of(
        "exploration",
        "exploration",
        "discovery",
        "exploration",
        "generation",
        "generation",
        "script",
        "generation",
        "validation",
        "generation",
        "publication",
        "generation",
        "execution",
        "execution"
    );
    private static final Map<String, Permission> GROUP_PERMISSION = Map.of(
        "exploration",
        Permission.EXPLORATION_READ,
        "generation",
        Permission.GENERATION_READ,
        "execution",
        Permission.EXECUTION_READ
    );

    public record Restricted(String section, String reason) {}

    public record ResultCounts(
        long total,
        long passed,
        long failed,
        long skipped,
        long flaky,
        long error,
        long timedOut
    ) {
        static ResultCounts of(Map<String, Long> byStatus) {
            long passed = byStatus.getOrDefault("PASSED", 0L);
            long failed = byStatus.getOrDefault("FAILED", 0L);
            long skipped = byStatus.getOrDefault("SKIPPED", 0L);
            long flaky = byStatus.getOrDefault("FLAKY", 0L);
            long error = byStatus.getOrDefault("ERROR", 0L);
            long timedOut = byStatus.getOrDefault("TIMED_OUT", 0L);
            return new ResultCounts(
                passed + failed + skipped + flaky + error + timedOut,
                passed,
                failed,
                skipped,
                flaky,
                error,
                timedOut
            );
        }
    }

    public record CategoryCount(String category, long count) {}

    public record TestCaseStats(long total, List<CategoryCount> byCategory) {}

    public record ScriptStats(long total, long published) {}

    public record ProjectStats(long total, long active, long archived) {}

    public record ModuleStats(long total) {}

    public record ActiveJobs(
        long exploration,
        long generation,
        long execution
    ) {}

    public record BrowserResults(String browser, ResultCounts counts) {}

    public record Coverage(
        long modulesWithTests,
        long modulesTotal,
        long casesWithScripts,
        long casesTotal,
        long pagesMapped,
        long pagesTotal
    ) {}

    public record ModelUsage(
        String provider,
        String model,
        long totalTokens,
        double estimatedCostUsd,
        long requests
    ) {}

    public record AiUsage(
        String month,
        long inputTokens,
        long outputTokens,
        long totalTokens,
        double estimatedCostUsd,
        Long tokenLimit,
        Double costLimitUsd,
        List<ModelUsage> byModel
    ) {}

    /** contract: dashboard.schema.json */
    public record Overview(
        Instant generatedAt,
        int windowDays,
        List<UUID> projectIds,
        ProjectStats projects,
        ModuleStats modules,
        TestCaseStats testCases,
        ScriptStats scripts,
        ActiveJobs activeJobs,
        ResultCounts results,
        List<BrowserResults> browsers,
        Coverage coverage,
        AiUsage aiUsage,
        List<ProjectEvent> recentActivity,
        List<Restricted> restricted
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final EventQueryService events;
    private final Clock clock;

    public DashboardService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        EventQueryService events,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.events = events;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Overview overview(UUID projectId, Integer days) {
        int window = days == null ? 7 : Math.max(1, Math.min(days, 90));
        List<UUID> ids = scope(projectId);
        Instant now = clock.instant();
        if (ids.isEmpty()) {
            ResultCounts none = ResultCounts.of(Map.of());
            return new Overview(
                now,
                window,
                List.of(),
                new ProjectStats(0, 0, 0),
                new ModuleStats(0),
                new TestCaseStats(0, List.of()),
                new ScriptStats(0, 0),
                new ActiveJobs(0, 0, 0),
                none,
                List.of(),
                new Coverage(0, 0, 0, 0, 0, 0),
                null,
                List.of(),
                List.of()
            );
        }
        Map<UUID, Set<Permission>> perms = new HashMap<>();
        for (UUID id : ids) {
            perms.put(id, access.permissionsIn(id));
        }
        List<Restricted> restricted = new ArrayList<>();
        Set<UUID> caseProjects = permitted(
            ids,
            perms,
            Permission.GENERATION_READ,
            "testCases",
            restricted
        );
        Set<UUID> scriptProjects = permitted(
            ids,
            perms,
            Permission.SCRIPT_READ,
            "scripts",
            restricted
        );
        Set<UUID> execProjects = permitted(
            ids,
            perms,
            Permission.EXECUTION_READ,
            "results",
            restricted
        );
        Set<UUID> aiProjects = permitted(
            ids,
            perms,
            Permission.AI_USAGE_READ,
            "aiUsage",
            restricted
        );

        Instant since = now.minus(window, ChronoUnit.DAYS);
        return new Overview(
            now,
            window,
            ids,
            projects(ids),
            new ModuleStats(
                count(
                    "SELECT COUNT(*) FROM application_modules WHERE project_id IN (:ids) AND status <> 'REMOVED'",
                    ids
                )
            ),
            caseProjects.isEmpty() ? null : testCases(caseProjects),
            scriptProjects.isEmpty() ? null : scripts(scriptProjects),
            activeJobs(ids, perms),
            execProjects.isEmpty() ? null : results(execProjects, since),
            execProjects.isEmpty() ? List.of() : browsers(execProjects, since),
            coverage(ids, caseProjects),
            aiProjects.isEmpty() ? null : aiUsage(aiProjects),
            events.recentAcross(ids, 15),
            List.copyOf(restricted)
        );
    }

    // --- sections --------------------------------------------------------------------------------------------

    private ProjectStats projects(List<UUID> ids) {
        Map<String, Long> byStatus = new HashMap<>();
        jdbc.query(
            "SELECT status, COUNT(*) n FROM projects WHERE id IN (:ids) GROUP BY status",
            ids(ids),
            rs -> {
                byStatus.put(rs.getString("status"), rs.getLong("n"));
            }
        );
        long active = byStatus.getOrDefault("ACTIVE", 0L);
        long archived = byStatus.getOrDefault("ARCHIVED", 0L);
        return new ProjectStats(
            byStatus.values().stream().mapToLong(Long::longValue).sum(),
            active,
            archived
        );
    }

    private TestCaseStats testCases(Collection<UUID> ids) {
        List<CategoryCount> rows = jdbc.query(
            "SELECT COALESCE(category, 'UNCATEGORIZED') c, COUNT(*) n FROM test_cases " +
                "WHERE project_id IN (:ids) AND status <> 'ARCHIVED' GROUP BY c ORDER BY n DESC, c",
            ids(ids),
            (rs, i) -> new CategoryCount(rs.getString("c"), rs.getLong("n"))
        );
        return new TestCaseStats(
            rows.stream().mapToLong(CategoryCount::count).sum(),
            rows
        );
    }

    private ScriptStats scripts(Collection<UUID> ids) {
        return jdbc.queryForObject(
            "SELECT COUNT(*) t, COALESCE(SUM(status = 'ACTIVE'), 0) a FROM test_scripts WHERE project_id IN (:ids) AND kind = 'SPEC'",
            ids(ids),
            (rs, i) -> new ScriptStats(rs.getLong("t"), rs.getLong("a"))
        );
    }

    private ActiveJobs activeJobs(
        List<UUID> ids,
        Map<UUID, Set<Permission>> perms
    ) {
        Map<String, Long> totals = new HashMap<>();
        jdbc.query(
            "SELECT project_id, SUBSTRING_INDEX(job_type, '.', 1) fam, COUNT(*) n FROM jobs " +
                "WHERE project_id IN (:ids) AND state IN (:states) GROUP BY project_id, fam",
            ids(ids).addValue("states", ACTIVE_STATES),
            rs -> {
                String group = FAMILY_GROUP.get(rs.getString("fam"));
                UUID project = UUID.fromString(rs.getString("project_id"));
                if (
                    group != null &&
                    perms.get(project).contains(GROUP_PERMISSION.get(group))
                ) {
                    totals.merge(group, rs.getLong("n"), Long::sum);
                }
            }
        );
        return new ActiveJobs(
            totals.getOrDefault("exploration", 0L),
            totals.getOrDefault("generation", 0L),
            totals.getOrDefault("execution", 0L)
        );
    }

    private ResultCounts results(Collection<UUID> ids, Instant since) {
        Map<String, Long> byStatus = new HashMap<>();
        jdbc.query(
            "SELECT IF(outcome = 'INTERRUPTED', 'ERROR', outcome) status, COUNT(*) n FROM execution_tests WHERE project_id IN (:ids) " +
                "AND created_at >= :since AND outcome <> 'NOT_RUN' GROUP BY status",
            ids(ids).addValue("since", Timestamp.from(since)),
            rs -> {
                byStatus.put(rs.getString("status"), rs.getLong("n"));
            }
        );
        return ResultCounts.of(byStatus);
    }

    private List<BrowserResults> browsers(Collection<UUID> ids, Instant since) {
        Map<String, Map<String, Long>> byBrowser = new LinkedHashMap<>();
        jdbc.query(
            "SELECT COALESCE(engine, 'UNKNOWN') b, IF(outcome = 'INTERRUPTED', 'ERROR', outcome) status, COUNT(*) n FROM execution_tests " +
                "WHERE project_id IN (:ids) AND created_at >= :since AND outcome <> 'NOT_RUN' GROUP BY b, status ORDER BY b",
            ids(ids).addValue("since", Timestamp.from(since)),
            rs -> {
                byBrowser
                    .computeIfAbsent(rs.getString("b"), k -> new HashMap<>())
                    .put(rs.getString("status"), rs.getLong("n"));
            }
        );
        List<BrowserResults> out = new ArrayList<>();
        byBrowser.forEach((b, counts) ->
            out.add(new BrowserResults(b, ResultCounts.of(counts)))
        );
        return out;
    }

    private Coverage coverage(List<UUID> ids, Set<UUID> caseProjects) {
        long modulesTotal = count(
            "SELECT COUNT(*) FROM application_modules WHERE project_id IN (:ids) AND status <> 'REMOVED'",
            ids
        );
        long pagesTotal = count(
            "SELECT COUNT(*) FROM application_pages WHERE project_id IN (:ids)",
            ids
        );
        long pagesMapped = count(
            "SELECT COUNT(*) FROM application_pages WHERE project_id IN (:ids) AND module_id IS NOT NULL",
            ids
        );
        if (caseProjects.isEmpty()) {
            return new Coverage(0, modulesTotal, 0, 0, pagesMapped, pagesTotal);
        }
        List<UUID> cases = List.copyOf(caseProjects);
        return new Coverage(
            count(
                "SELECT COUNT(DISTINCT module_id) FROM test_cases WHERE project_id IN (:ids) AND module_id IS NOT NULL AND status <> 'ARCHIVED'",
                cases
            ),
            modulesTotal,
            count(
                "SELECT COUNT(DISTINCT m.test_case_id) FROM test_script_cases m JOIN test_cases c " +
                    "ON c.project_id = m.project_id AND c.id = m.test_case_id " +
                    "WHERE m.project_id IN (:ids) AND c.status <> 'ARCHIVED'",
                cases
            ),
            count(
                "SELECT COUNT(*) FROM test_cases WHERE project_id IN (:ids) AND status <> 'ARCHIVED'",
                cases
            ),
            pagesMapped,
            pagesTotal
        );
    }

    private AiUsage aiUsage(Collection<UUID> ids) {
        YearMonth month = YearMonth.now(clock.withZone(ZoneOffset.UTC));
        Instant from = month.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
        long[] totals = new long[3];
        List<ModelUsage> byModel = jdbc.query(
            "SELECT provider, model, SUM(input_tokens) i, SUM(output_tokens) o, SUM(cost_micros) c, COUNT(*) n " +
                "FROM ai_usage WHERE project_id IN (:ids) AND occurred_at >= :from GROUP BY provider, model ORDER BY c DESC",
            ids(ids).addValue("from", Timestamp.from(from)),
            (rs, i) -> {
                totals[0] += rs.getLong("i");
                totals[1] += rs.getLong("o");
                totals[2] += rs.getLong("c");
                return new ModelUsage(
                    rs.getString("provider"),
                    rs.getString("model"),
                    rs.getLong("i") + rs.getLong("o"),
                    rs.getLong("c") / 1_000_000.0,
                    rs.getLong("n")
                );
            }
        );
        Long tokenLimit = 0L;
        BigDecimal costLimit = BigDecimal.ZERO;
        for (Map<String, Object> row : jdbc.queryForList(
            "SELECT ai_monthly_token_limit t, ai_monthly_cost_limit_usd c FROM projects WHERE id IN (:ids)",
            ids(ids)
        )) {
            Object t = row.get("t");
            Object c = row.get("c");
            tokenLimit =
                tokenLimit == null || t == null
                    ? null
                    : tokenLimit + ((Number) t).longValue();
            costLimit =
                costLimit == null || c == null
                    ? null
                    : costLimit.add(new BigDecimal(c.toString()));
        }
        return new AiUsage(
            month.toString(),
            totals[0],
            totals[1],
            totals[0] + totals[1],
            totals[2] / 1_000_000.0,
            tokenLimit,
            costLimit == null ? null : costLimit.doubleValue(),
            byModel
        );
    }

    // --- trends ----------------------------------------------------------------------------------------------

    public record TrendDay(
        LocalDate date,
        long passed,
        long failed,
        long skipped,
        long flaky,
        long otherResults,
        long jobsCreated,
        long jobsFailed,
        long totalTokens,
        double estimatedCostUsd
    ) {}

    /** contract: dashboard.schema.json#/$defs/Trends */
    public record Trends(int windowDays, List<TrendDay> days) {}

    /** Daily figures for one project (UTC days, oldest first, zero-filled). Requires report.read. */
    @Transactional(readOnly = true)
    public Trends trends(UUID projectId, Integer days) {
        access.require(projectId, Permission.REPORT_READ);
        int window = days == null ? 14 : Math.max(1, Math.min(days, 90));
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        LocalDate first = today.minusDays(window - 1L);
        Timestamp since = Timestamp.from(
            first.atStartOfDay().toInstant(ZoneOffset.UTC)
        );
        MapSqlParameterSource p = new MapSqlParameterSource()
            .addValue("p", projectId.toString())
            .addValue("since", since);

        Map<LocalDate, Map<String, Long>> results = new HashMap<>();
        jdbc.query(
            "SELECT DATE(created_at) d, IF(outcome = 'INTERRUPTED', 'ERROR', outcome) status, COUNT(*) n FROM execution_tests WHERE project_id = :p " +
                "AND created_at >= :since AND outcome <> 'NOT_RUN' GROUP BY d, status",
            p,
            rs -> {
                results
                    .computeIfAbsent(rs.getDate("d").toLocalDate(), k ->
                        new HashMap<>()
                    )
                    .put(rs.getString("status"), rs.getLong("n"));
            }
        );
        Map<LocalDate, long[]> jobs = new HashMap<>();
        jdbc.query(
            "SELECT DATE(created_at) d, COUNT(*) n, COALESCE(SUM(state = 'FAILED'), 0) f FROM jobs WHERE project_id = :p AND created_at >= :since GROUP BY d",
            p,
            rs -> {
                jobs.put(rs.getDate("d").toLocalDate(), new long[] {
                    rs.getLong("n"),
                    rs.getLong("f"),
                });
            }
        );
        Map<LocalDate, long[]> ai = new HashMap<>();
        jdbc.query(
            "SELECT DATE(occurred_at) d, SUM(input_tokens + output_tokens) t, SUM(cost_micros) c FROM ai_usage WHERE project_id = :p AND occurred_at >= :since GROUP BY d",
            p,
            rs -> {
                ai.put(rs.getDate("d").toLocalDate(), new long[] {
                    rs.getLong("t"),
                    rs.getLong("c"),
                });
            }
        );
        List<TrendDay> out = new ArrayList<>();
        for (LocalDate d = first; !d.isAfter(today); d = d.plusDays(1)) {
            Map<String, Long> r = results.getOrDefault(d, Map.of());
            long[] j = jobs.getOrDefault(d, new long[2]);
            long[] a = ai.getOrDefault(d, new long[2]);
            long other =
                r.getOrDefault("ERROR", 0L) + r.getOrDefault("TIMED_OUT", 0L);
            out.add(
                new TrendDay(
                    d,
                    r.getOrDefault("PASSED", 0L),
                    r.getOrDefault("FAILED", 0L),
                    r.getOrDefault("SKIPPED", 0L),
                    r.getOrDefault("FLAKY", 0L),
                    other,
                    j[0],
                    j[1],
                    a[0],
                    a[1] / 1_000_000.0
                )
            );
        }
        return new Trends(window, out);
    }

    // --- helpers ---------------------------------------------------------------------------------------------

    private List<UUID> scope(UUID projectId) {
        if (projectId != null) {
            access.require(projectId, Permission.PROJECT_READ);
            return List.of(projectId);
        }
        ProjectScope scope = access.readableProjects();
        if (!scope.all()) {
            return scope
                .projectIds()
                .stream()
                .sorted()
                .limit(MAX_PROJECTS)
                .toList();
        }
        return jdbc
            .queryForList(
                "SELECT id FROM projects ORDER BY created_at LIMIT " +
                    MAX_PROJECTS,
                Map.of(),
                String.class
            )
            .stream()
            .map(UUID::fromString)
            .toList();
    }

    private static Set<UUID> permitted(
        List<UUID> ids,
        Map<UUID, Set<Permission>> perms,
        Permission permission,
        String section,
        List<Restricted> restricted
    ) {
        Set<UUID> out = new HashSet<>();
        for (UUID id : ids) {
            if (perms.get(id).contains(permission)) {
                out.add(id);
            }
        }
        if (out.size() < ids.size()) {
            restricted.add(
                new Restricted(
                    section,
                    out.isEmpty()
                        ? "Requires " + permission.code()
                        : "Requires " +
                              permission.code() +
                              "; counted in " +
                              out.size() +
                              " of " +
                              ids.size() +
                              " projects"
                )
            );
        }
        return out;
    }

    private long count(String sql, Collection<UUID> ids) {
        Long n = jdbc.queryForObject(sql, ids(ids), Long.class);
        return n == null ? 0 : n;
    }

    private static MapSqlParameterSource ids(Collection<UUID> ids) {
        return new MapSqlParameterSource(
            "ids",
            ids.stream().map(UUID::toString).toList()
        );
    }
}
