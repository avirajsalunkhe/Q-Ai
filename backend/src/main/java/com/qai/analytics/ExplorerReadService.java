package com.qai.analytics;

import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.web.PageResponse;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Module explorer read model: the application module hierarchy with per-module statistics, and the pages
 * (canonical URLs) discovered per module. Requires exploration.read. Read-only SQL, bounded per project.
 */
@Service
public class ExplorerReadService {

    static final int MAX_MODULES = 2000;

    /** contract: dashboard.schema.json#/$defs/ModuleNode */
    public record ModuleNode(
        UUID id,
        UUID parentModuleId,
        String key,
        String name,
        String description,
        String source,
        String status,
        String changeStatus,
        long pageCount,
        long testCaseCount,
        long scriptCount,
        List<String> categories,
        Instant lastExploredAt,
        Instant lastGeneratedAt,
        Instant lastExecutedAt,
        String lastExecutionStatus,
        List<ModuleNode> children
    ) {}

    /** contract: dashboard.schema.json#/$defs/ModuleTree */
    public record ModuleTree(
        List<ModuleNode> modules,
        long unassignedPageCount
    ) {}

    /** contract: listing.schema.json#/$defs/PageSummary */
    public record PageSummary(
        UUID id,
        UUID environmentId,
        UUID moduleId,
        String url,
        String title,
        Instant firstSeenAt,
        Instant lastSeenAt
    ) {}

    private record Row(
        UUID id,
        UUID parent,
        String key,
        String name,
        String description,
        String source,
        String status,
        String changeStatus,
        Instant lastExploredAt,
        Instant lastGeneratedAt,
        Instant lastExecutedAt,
        String lastExecutionStatus
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;

    public ExplorerReadService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access
    ) {
        this.jdbc = jdbc;
        this.access = access;
    }

    @Transactional(readOnly = true)
    public ModuleTree tree(UUID projectId) {
        access.require(projectId, Permission.EXPLORATION_READ);
        MapSqlParameterSource p = new MapSqlParameterSource(
            "p",
            projectId.toString()
        );
        List<Row> rows = jdbc.query(
            "SELECT id, parent_module_id, module_key, name, description, source, status, change_status, last_explored_at, " +
                "last_generated_at, last_executed_at, last_execution_status FROM application_modules WHERE project_id = :p " +
                "ORDER BY name LIMIT " +
                MAX_MODULES,
            p,
            (rs, i) -> row(rs)
        );
        Map<String, Long> pages = new HashMap<>();
        jdbc.query(
            "SELECT COALESCE(module_id, '') m, COUNT(*) n FROM application_pages WHERE project_id = :p GROUP BY m",
            p,
            rs -> {
                pages.put(rs.getString("m"), rs.getLong("n"));
            }
        );
        Map<String, Long> cases = new HashMap<>();
        Map<String, Set<String>> categories = new HashMap<>();
        jdbc.query(
            "SELECT module_id m, category c, COUNT(*) n FROM test_cases WHERE project_id = :p AND module_id IS NOT NULL " +
                "AND status <> 'ARCHIVED' GROUP BY module_id, category",
            p,
            rs -> {
                String m = rs.getString("m");
                cases.merge(m, rs.getLong("n"), Long::sum);
                if (rs.getString("c") != null) {
                    categories
                        .computeIfAbsent(m, k -> new TreeSet<>())
                        .add(rs.getString("c"));
                }
            }
        );
        Map<String, Long> scripts = new HashMap<>();
        jdbc.query(
            "SELECT c.module_id m, COUNT(DISTINCT s.test_script_id) n FROM test_script_cases s JOIN test_cases c " +
                "ON c.project_id = s.project_id AND c.id = s.test_case_id WHERE s.project_id = :p AND c.module_id IS NOT NULL " +
                "GROUP BY c.module_id",
            p,
            rs -> {
                scripts.put(rs.getString("m"), rs.getLong("n"));
            }
        );
        return new ModuleTree(
            build(rows, pages, cases, categories, scripts),
            pages.getOrDefault("", 0L)
        );
    }

    @Transactional(readOnly = true)
    public PageResponse<PageSummary> pages(
        UUID projectId,
        UUID moduleId,
        boolean unassigned,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.EXPLORATION_READ);
        int s =
            size == null || size < 1
                ? 50
                : Math.min(size, PageResponse.MAX_SIZE);
        int pg = page == null || page < 0 ? 0 : page;
        MapSqlParameterSource p = new MapSqlParameterSource(
            "p",
            projectId.toString()
        )
            .addValue("limit", s)
            .addValue("offset", (long) pg * s);
        String where = " WHERE project_id = :p";
        if (moduleId != null) {
            where += " AND module_id = :m";
            p.addValue("m", moduleId.toString());
        } else if (unassigned) {
            where += " AND module_id IS NULL";
        }
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM application_pages" + where,
            p,
            Long.class
        );
        List<PageSummary> items = jdbc.query(
            "SELECT id, environment_id, module_id, url, title, first_seen_at, last_seen_at FROM application_pages" +
                where +
                " ORDER BY url LIMIT :limit OFFSET :offset",
            p,
            (rs, i) ->
                new PageSummary(
                    UUID.fromString(rs.getString("id")),
                    UUID.fromString(rs.getString("environment_id")),
                    uuid(rs.getString("module_id")),
                    rs.getString("url"),
                    rs.getString("title"),
                    instant(rs.getTimestamp("first_seen_at")),
                    instant(rs.getTimestamp("last_seen_at"))
                )
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    /** Builds the forest; a module whose parent is missing (or that would form a cycle) becomes a root. */
    static List<ModuleNode> build(
        List<Row> rows,
        Map<String, Long> pages,
        Map<String, Long> cases,
        Map<String, Set<String>> categories,
        Map<String, Long> scripts
    ) {
        Map<UUID, Row> byId = new LinkedHashMap<>();
        rows.forEach(r -> byId.put(r.id(), r));
        Map<UUID, List<Row>> children = new HashMap<>();
        List<Row> roots = new ArrayList<>();
        for (Row r : rows) {
            if (
                r.parent() == null ||
                !byId.containsKey(r.parent()) ||
                cyclic(r, byId)
            ) {
                roots.add(r);
            } else {
                children
                    .computeIfAbsent(r.parent(), k -> new ArrayList<>())
                    .add(r);
            }
        }
        return roots
            .stream()
            .map(r ->
                node(
                    r,
                    children,
                    pages,
                    cases,
                    categories,
                    scripts,
                    new HashSet<>()
                )
            )
            .sorted(Comparator.comparing(ModuleNode::name))
            .toList();
    }

    private static boolean cyclic(Row start, Map<UUID, Row> byId) {
        Set<UUID> seen = new HashSet<>();
        Row cur = start;
        while (cur != null && cur.parent() != null) {
            if (!seen.add(cur.id())) {
                return true;
            }
            cur = byId.get(cur.parent());
        }
        return false;
    }

    private static ModuleNode node(
        Row r,
        Map<UUID, List<Row>> children,
        Map<String, Long> pages,
        Map<String, Long> cases,
        Map<String, Set<String>> categories,
        Map<String, Long> scripts,
        Set<UUID> visiting
    ) {
        visiting.add(r.id());
        List<ModuleNode> kids = children
            .getOrDefault(r.id(), List.of())
            .stream()
            .filter(c -> !visiting.contains(c.id()))
            .map(c ->
                node(c, children, pages, cases, categories, scripts, visiting)
            )
            .sorted(Comparator.comparing(ModuleNode::name))
            .toList();
        String id = r.id().toString();
        return new ModuleNode(
            r.id(),
            r.parent(),
            r.key(),
            r.name(),
            r.description(),
            r.source(),
            r.status(),
            r.changeStatus(),
            pages.getOrDefault(id, 0L),
            cases.getOrDefault(id, 0L),
            scripts.getOrDefault(id, 0L),
            List.copyOf(categories.getOrDefault(id, Set.of())),
            r.lastExploredAt(),
            r.lastGeneratedAt(),
            r.lastExecutedAt(),
            r.lastExecutionStatus(),
            kids
        );
    }

    private static Row row(ResultSet rs) throws SQLException {
        return new Row(
            UUID.fromString(rs.getString("id")),
            uuid(rs.getString("parent_module_id")),
            rs.getString("module_key"),
            rs.getString("name"),
            rs.getString("description"),
            rs.getString("source"),
            rs.getString("status"),
            rs.getString("change_status"),
            instant(rs.getTimestamp("last_explored_at")),
            instant(rs.getTimestamp("last_generated_at")),
            instant(rs.getTimestamp("last_executed_at")),
            rs.getString("last_execution_status")
        );
    }

    private static UUID uuid(String s) {
        return s == null ? null : UUID.fromString(s);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
