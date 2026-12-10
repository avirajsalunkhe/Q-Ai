package com.qai.testcases;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.web.PageResponse;
import com.qai.testcases.ModuleDirectory.Modules;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Test case listing with filtering, search and module hierarchy (test_cases). Requires generation.read. */
@Service
public class TestCaseQueryService {

    static final Set<String> STATUSES = Set.copyOf(TestCaseModel.STATUSES);
    static final Set<String> PRIORITIES = TestCaseModel.PRIORITIES;

    /** contract: listing.schema.json#/$defs/TestCaseSummary */
    public record TestCaseSummary(
        UUID id,
        UUID moduleId,
        String modulePath,
        String key,
        String title,
        String priority,
        String category,
        String subcategory,
        String severity,
        String basis,
        String mutationRisk,
        String automationFeasibility,
        String confidence,
        String requiredRole,
        List<String> tags,
        String status,
        String source,
        int currentVersion,
        long scriptCount,
        Instant updatedAt
    ) {}

    /**
     * @param moduleId the module and all modules below it
     * @param ids explicit selection (export of selected cases)
     */
    public record Filter(
        UUID moduleId,
        String status,
        String priority,
        String category,
        String subcategory,
        String severity,
        String basis,
        String source,
        String automationFeasibility,
        String tag,
        String q,
        List<UUID> ids
    ) {
        public static Filter none() {
            return new Filter(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null
            );
        }
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ModuleDirectory modules;
    private final ObjectMapper json;

    public TestCaseQueryService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        ModuleDirectory modules,
        ObjectMapper json
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.modules = modules;
        this.json = json;
    }

    @Transactional(readOnly = true)
    public PageResponse<TestCaseSummary> list(
        UUID projectId,
        Filter f,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.GENERATION_READ);
        int s =
            size == null || size < 1
                ? 25
                : Math.min(size, PageResponse.MAX_SIZE);
        int pg = page == null || page < 0 ? 0 : page;
        Modules mods = modules.load(projectId);
        MapSqlParameterSource p = new MapSqlParameterSource(
            "p",
            projectId.toString()
        );
        String where = where(f, mods, p);
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM test_cases c" + where,
            p,
            Long.class
        );
        p.addValue("limit", s).addValue("offset", (long) pg * s);
        List<TestCaseSummary> items = query(
            where +
                " ORDER BY c.updated_at DESC, c.id LIMIT :limit OFFSET :offset",
            p,
            mods
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    /** Every matching case (bounded) for export. */
    @Transactional(readOnly = true)
    public List<TestCaseSummary> all(UUID projectId, Filter f, int max) {
        access.require(projectId, Permission.GENERATION_READ);
        Modules mods = modules.load(projectId);
        MapSqlParameterSource p = new MapSqlParameterSource(
            "p",
            projectId.toString()
        ).addValue("limit", max);
        return query(
            where(f, mods, p) + " ORDER BY c.case_key LIMIT :limit",
            p,
            mods
        );
    }

    /** Case counts per module (for the module tree); key "" counts cases without a module. */
    @Transactional(readOnly = true)
    public Map<String, Long> countsByModule(UUID projectId) {
        access.require(projectId, Permission.GENERATION_READ);
        Map<String, Long> out = new java.util.LinkedHashMap<>();
        jdbc.query(
            "SELECT COALESCE(module_id, '') m, COUNT(*) n FROM test_cases WHERE project_id = :p " +
                "AND status <> 'ARCHIVED' GROUP BY module_id",
            new MapSqlParameterSource("p", projectId.toString()),
            rs -> {
                out.put(rs.getString("m"), rs.getLong("n"));
            }
        );
        return out;
    }

    private String where(Filter f, Modules mods, MapSqlParameterSource p) {
        StringBuilder where = new StringBuilder(" WHERE c.project_id = :p");
        if (f.moduleId() != null) {
            String root = mods.path(f.moduleId());
            List<String> ids = new ArrayList<>();
            ids.add(f.moduleId().toString());
            if (root != null) {
                mods.paths().forEach((id, path) -> {
                    if (path.startsWith(root + "/")) ids.add(id.toString());
                });
            }
            where.append(" AND c.module_id IN (:m)");
            p.addValue("m", ids);
        }
        eq(where, p, "c.status", "st", f.status());
        eq(where, p, "c.priority", "pr", f.priority());
        eq(where, p, "c.subcategory", "sub", f.subcategory());
        eq(where, p, "c.severity", "sev", f.severity());
        eq(where, p, "c.basis", "basis", f.basis());
        eq(where, p, "c.source", "src", f.source());
        eq(
            where,
            p,
            "c.automation_feasibility",
            "af",
            f.automationFeasibility()
        );
        if (f.category() != null) {
            if ("UNCATEGORIZED".equals(f.category())) where.append(
                " AND c.category IS NULL"
            );
            else eq(where, p, "c.category", "cat", f.category());
        }
        if (f.tag() != null) {
            where.append(
                " AND EXISTS (SELECT 1 FROM test_case_versions tv WHERE tv.test_case_id = c.id " +
                    "AND tv.version_number = c.current_version AND JSON_CONTAINS(tv.tags, JSON_QUOTE(:tag)))"
            );
            p.addValue("tag", f.tag());
        }
        if (f.ids() != null && !f.ids().isEmpty()) {
            where.append(" AND c.id IN (:ids)");
            p.addValue("ids", f.ids().stream().map(UUID::toString).toList());
        }
        if (f.q() != null) {
            where.append(" AND (c.title LIKE :q OR c.case_key LIKE :q)");
            p.addValue(
                "q",
                "%" +
                    f
                        .q()
                        .replace("\\", "\\\\")
                        .replace("%", "\\%")
                        .replace("_", "\\_") +
                    "%"
            );
        }
        return where.toString();
    }

    private static void eq(
        StringBuilder where,
        MapSqlParameterSource p,
        String column,
        String name,
        String value
    ) {
        if (value == null) return;
        where.append(" AND ").append(column).append(" = :").append(name);
        p.addValue(name, value);
    }

    private List<TestCaseSummary> query(
        String tail,
        MapSqlParameterSource p,
        Modules mods
    ) {
        return jdbc.query(
            "SELECT c.id, c.module_id, c.case_key, c.title, c.priority, c.category, c.subcategory, c.severity, c.basis, " +
                "c.mutation_risk, c.automation_feasibility, c.confidence, c.required_role, c.status, c.source, c.current_version, " +
                "c.updated_at, CAST(v.tags AS CHAR) tags, (SELECT COUNT(*) FROM test_script_cases s WHERE s.project_id = c.project_id " +
                "AND s.test_case_id = c.id) sc FROM test_cases c LEFT JOIN test_case_versions v ON v.test_case_id = c.id " +
                "AND v.version_number = c.current_version" +
                tail,
            p,
            (rs, i) -> {
                UUID module = TestCaseStore.uuid(rs.getString("module_id"));
                return new TestCaseSummary(
                    UUID.fromString(rs.getString("id")),
                    module,
                    mods.path(module),
                    rs.getString("case_key"),
                    rs.getString("title"),
                    rs.getString("priority"),
                    rs.getString("category"),
                    rs.getString("subcategory"),
                    rs.getString("severity"),
                    rs.getString("basis"),
                    rs.getString("mutation_risk"),
                    rs.getString("automation_feasibility"),
                    rs.getString("confidence"),
                    rs.getString("required_role"),
                    tags(rs.getString("tags")),
                    rs.getString("status"),
                    rs.getString("source"),
                    rs.getInt("current_version"),
                    rs.getLong("sc"),
                    rs.getTimestamp("updated_at").toInstant()
                );
            }
        );
    }

    private List<String> tags(String raw) {
        if (raw == null) return List.of();
        try {
            return List.of(json.readValue(raw, String[].class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored test case tags are unreadable",
                e
            );
        }
    }
}
