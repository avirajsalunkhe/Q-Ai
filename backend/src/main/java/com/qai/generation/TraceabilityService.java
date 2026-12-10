package com.qai.generation;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.web.PageResponse;
import java.time.Clock;
import java.time.Instant;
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
 * Traceability matrix (requirements, pages, UI elements, endpoints and modules, each linked to the test cases that
 * reference them and to the scripts of those cases) and the coverage report. Discovered, requirements and automation
 * coverage are reported separately, with the known gaps; coverage is measured against what was discovered or
 * uploaded and is never presented as complete application coverage.
 */
@Service
public class TraceabilityService {

    static final int GAP_LIMIT = 50;
    static final String STATEMENT =
        "Coverage is measured against the pages, elements and endpoints discovery observed and the requirements that " +
        "were uploaded. Parts of the application that were not discovered or documented are not counted, so these " +
        "figures never show complete application coverage.";

    /** contract: TraceTarget */
    public record Target(String kind, UUID id, String label, String detail) {}

    public record CaseRef(UUID id, String key, String status) {}

    /** contract: TraceabilityRow */
    public record Row(Target target, List<CaseRef> testCases, long scripts) {}

    /** contract: CoverageCount */
    public record Count(long total, long covered) {}

    public record Discovered(
        Count modules,
        Count pages,
        Count elements,
        Count endpoints
    ) {}

    public record Requirements(long total, long covered, long proposed) {}

    public record Automation(
        long cases,
        Map<String, Long> byStatus,
        long withScripts
    ) {}

    public record Gaps(
        List<Target> pagesWithoutCases,
        List<Target> endpointsWithoutCases,
        List<Target> requirementsWithoutCases,
        long unverifiedCases,
        long blockedCases
    ) {}

    /** contract: CoverageReport */
    public record Coverage(
        Discovered discovered,
        Requirements requirements,
        Automation automation,
        Gaps gaps,
        String statement,
        Instant generatedAt
    ) {}

    private record View(String kind, String select, String order) {}

    private static final Map<String, View> VIEWS = Map.of(
        "requirements",
        new View(
            "REQUIREMENT",
            "SELECT t.id, CONCAT(t.req_key, ' ', t.title) label, t.kind detail FROM requirements t " +
                "WHERE t.project_id = :p AND t.status <> 'RETIRED'",
            "CAST(SUBSTRING(t.req_key, 5) AS UNSIGNED)"
        ),
        "pages",
        new View(
            "PAGE",
            "SELECT t.id, COALESCE(NULLIF(t.title, ''), t.route_key) label, t.route_key detail FROM application_pages t " +
                "WHERE t.project_id = :p",
            "t.route_key"
        ),
        "elements",
        new View(
            "UI_ELEMENT",
            "SELECT t.id, t.name label, CONCAT(t.kind, ' · ', pg.route_key) detail FROM ui_elements t " +
                "JOIN application_pages pg ON pg.id = t.page_id WHERE t.project_id = :p " +
                "AND t.kind NOT IN ('HEADING', 'BREADCRUMB')",
            "pg.route_key, t.name"
        ),
        "endpoints",
        new View(
            "API_ENDPOINT",
            "SELECT t.id, CONCAT(t.method, ' ', t.route) label, t.content_type detail FROM api_endpoints t " +
                "WHERE t.project_id = :p",
            "t.route, t.method"
        ),
        "modules",
        new View(
            "MODULE",
            "SELECT t.id, t.name label, t.slug detail FROM application_modules t WHERE t.project_id = :p " +
                "AND t.merged_into_id IS NULL",
            "t.name"
        )
    );

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final Clock clock;

    public TraceabilityService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
    }

    /**
     * One page of the matrix for a view (requirements, pages, elements, endpoints, modules). uncovered=true lists only
     * targets without a live test case. A module row counts the cases filed in the module; other rows count the cases
     * that reference the target as evidence.
     */
    @Transactional(readOnly = true)
    public PageResponse<Row> matrix(
        UUID projectId,
        String view,
        boolean uncovered,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.GENERATION_READ);
        View v = VIEWS.get(view);
        if (v == null) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "view must be one of " + VIEWS.keySet()
        );
        int s =
            size == null || size < 1
                ? 50
                : Math.min(size, PageResponse.MAX_SIZE);
        int pg = page == null || page < 0 ? 0 : page;
        String covered = coveredBy(v.kind(), "t.id");
        String sql =
            v.select() + (uncovered ? " AND NOT EXISTS (" + covered + ")" : "");
        MapSqlParameterSource p = GenerationService.p(projectId);
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM (" + sql + ") x",
            p,
            Long.class
        );
        p.addValue("limit", s).addValue("offset", (long) pg * s);
        List<Target> targets = jdbc.query(
            sql + " ORDER BY " + v.order() + " LIMIT :limit OFFSET :offset",
            p,
            (rs, i) ->
                new Target(
                    v.kind(),
                    UUID.fromString(rs.getString("id")),
                    rs.getString("label"),
                    rs.getString("detail")
                )
        );
        Map<UUID, List<CaseRef>> cases = new LinkedHashMap<>();
        Map<UUID, Long> scripts = new LinkedHashMap<>();
        if (!targets.isEmpty()) {
            List<String> ids = targets
                .stream()
                .map(t -> t.id().toString())
                .toList();
            String join = "MODULE".equals(v.kind())
                ? "SELECT c.module_id target, c.id, c.case_key, c.status FROM test_cases c WHERE c.project_id = :p " +
                  "AND c.module_id IN (:ids) AND c.status <> 'ARCHIVED'"
                : "SELECT l.target_id target, c.id, c.case_key, c.status FROM test_case_links l JOIN test_cases c " +
                  "ON c.id = l.test_case_id WHERE l.project_id = :p AND l.target_kind = '" +
                  v.kind() +
                  "' " +
                  "AND l.target_id IN (:ids) AND c.status <> 'ARCHIVED'";
            MapSqlParameterSource q = GenerationService.p(projectId).addValue(
                "ids",
                ids
            );
            jdbc.query(join + " ORDER BY c.case_key LIMIT 20000", q, rs -> {
                UUID target = UUID.fromString(rs.getString("target"));
                List<CaseRef> list = cases.computeIfAbsent(target, k ->
                    new ArrayList<>()
                );
                if (list.size() < 100) {
                    list.add(
                        new CaseRef(
                            UUID.fromString(rs.getString("id")),
                            rs.getString("case_key"),
                            rs.getString("status")
                        )
                    );
                }
            });
            jdbc.query(
                "SELECT x.target, COUNT(DISTINCT s.id) n FROM (" +
                    join +
                    ") x JOIN test_scripts s ON s.project_id = :p " +
                    "AND s.test_case_id = x.id AND s.status <> 'DEPRECATED' GROUP BY x.target",
                q,
                rs -> {
                    scripts.put(
                        UUID.fromString(rs.getString("target")),
                        rs.getLong("n")
                    );
                }
            );
        }
        List<Row> rows = new ArrayList<>();
        for (Target t : targets)
            rows.add(
                new Row(
                    t,
                    cases.getOrDefault(t.id(), List.of()),
                    scripts.getOrDefault(t.id(), 0L)
                )
            );
        return new PageResponse<>(rows, pg, s, total == null ? 0 : total);
    }

    @Transactional(readOnly = true)
    public Coverage coverage(UUID projectId) {
        access.require(projectId, Permission.GENERATION_READ);
        MapSqlParameterSource p = GenerationService.p(projectId);
        Discovered discovered = new Discovered(
            count(p, VIEWS.get("modules"), "MODULE"),
            count(p, VIEWS.get("pages"), "PAGE"),
            count(p, VIEWS.get("elements"), "UI_ELEMENT"),
            count(p, VIEWS.get("endpoints"), "API_ENDPOINT")
        );
        String approved =
            VIEWS.get("requirements").select() + " AND t.status = 'APPROVED'";
        long reqTotal = scalar("SELECT COUNT(*) FROM (" + approved + ") x", p);
        long reqCovered = scalar(
            "SELECT COUNT(*) FROM (" +
                approved +
                " AND EXISTS (" +
                coveredBy("REQUIREMENT", "t.id") +
                ")) x",
            p
        );
        long proposed = scalar(
            "SELECT COUNT(*) FROM requirements WHERE project_id = :p AND status = 'PROPOSED'",
            p
        );

        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (String st : List.of(
            "DRAFT",
            "VALIDATED",
            "READY_FOR_AUTOMATION",
            "AUTOMATED",
            "BLOCKED",
            "DEPRECATED"
        ))
            byStatus.put(st, 0L);
        jdbc.query(
            "SELECT status, COUNT(*) n FROM test_cases WHERE project_id = :p AND status <> 'ARCHIVED' GROUP BY status",
            p,
            rs -> {
                byStatus.put(rs.getString("status"), rs.getLong("n"));
            }
        );
        long cases = byStatus
            .values()
            .stream()
            .mapToLong(Long::longValue)
            .sum();
        long withScripts = scalar(
            "SELECT COUNT(DISTINCT c.id) FROM test_cases c JOIN test_scripts s ON s.test_case_id = c.id AND " +
                "s.project_id = c.project_id AND s.status <> 'DEPRECATED' WHERE c.project_id = :p AND c.status <> 'ARCHIVED'",
            p
        );
        long unverified = scalar(
            "SELECT COUNT(*) FROM test_cases WHERE project_id = :p AND status NOT IN ('ARCHIVED', 'DEPRECATED') " +
                "AND basis IN ('INFERRED', 'UNKNOWN')",
            p
        );

        Gaps gaps = new Gaps(
            gaps(projectId, "pages"),
            gaps(projectId, "endpoints"),
            gaps(projectId, "requirements"),
            unverified,
            byStatus.getOrDefault("BLOCKED", 0L)
        );
        return new Coverage(
            discovered,
            new Requirements(reqTotal, reqCovered, proposed),
            new Automation(cases, byStatus, withScripts),
            gaps,
            STATEMENT,
            clock.instant()
        );
    }

    private Count count(MapSqlParameterSource p, View v, String kind) {
        long total = scalar("SELECT COUNT(*) FROM (" + v.select() + ") x", p);
        long covered = scalar(
            "SELECT COUNT(*) FROM (" +
                v.select() +
                " AND EXISTS (" +
                coveredBy(kind, "t.id") +
                ")) x",
            p
        );
        return new Count(total, covered);
    }

    private List<Target> gaps(UUID projectId, String view) {
        View v = VIEWS.get(view);
        String extra = "requirements".equals(view)
            ? " AND t.status = 'APPROVED'"
            : "";
        return jdbc.query(
            v.select() +
                extra +
                " AND NOT EXISTS (" +
                coveredBy(v.kind(), "t.id") +
                ") ORDER BY " +
                v.order() +
                " LIMIT " +
                GAP_LIMIT,
            GenerationService.p(projectId),
            (rs, i) ->
                new Target(
                    v.kind(),
                    UUID.fromString(rs.getString("id")),
                    rs.getString("label"),
                    rs.getString("detail")
                )
        );
    }

    /** A correlated subquery that finds a live test case for the target (by evidence link, or by module). */
    private static String coveredBy(String kind, String column) {
        if ("MODULE".equals(kind)) {
            return (
                "SELECT 1 FROM test_cases c WHERE c.project_id = :p AND c.module_id = " +
                column +
                " AND c.status NOT IN ('ARCHIVED', 'DEPRECATED')"
            );
        }
        return (
            "SELECT 1 FROM test_case_links l JOIN test_cases c ON c.id = l.test_case_id WHERE l.project_id = :p " +
            "AND l.target_kind = '" +
            kind +
            "' AND l.target_id = " +
            column +
            " AND c.status NOT IN ('ARCHIVED', 'DEPRECATED')"
        );
    }

    private long scalar(String sql, MapSqlParameterSource p) {
        Long n = jdbc.queryForObject(sql, p, Long.class);
        return n == null ? 0 : n;
    }
}
