package com.qai.testcases;

import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.web.PageResponse;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Test case listing (test_cases). Requires generation.read. */
@Service
public class TestCaseQueryService {

    static final Set<String> STATUSES = Set.of(
        "DRAFT",
        "ACTIVE",
        "DEPRECATED",
        "ARCHIVED"
    );
    static final Set<String> PRIORITIES = Set.of("P0", "P1", "P2", "P3");

    /** contract: listing.schema.json#/$defs/TestCaseSummary */
    public record TestCaseSummary(
        UUID id,
        UUID moduleId,
        String key,
        String title,
        String priority,
        String category,
        String status,
        String source,
        int currentVersion,
        long scriptCount,
        Instant updatedAt
    ) {}

    public record Filter(
        UUID moduleId,
        String status,
        String priority,
        String category,
        String q
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;

    public TestCaseQueryService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access
    ) {
        this.jdbc = jdbc;
        this.access = access;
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
        MapSqlParameterSource p = new MapSqlParameterSource(
            "p",
            projectId.toString()
        );
        StringBuilder where = new StringBuilder(" WHERE c.project_id = :p");
        if (f.moduleId() != null) {
            where.append(" AND c.module_id = :m");
            p.addValue("m", f.moduleId().toString());
        }
        if (f.status() != null) {
            where.append(" AND c.status = :st");
            p.addValue("st", f.status());
        }
        if (f.priority() != null) {
            where.append(" AND c.priority = :pr");
            p.addValue("pr", f.priority());
        }
        if (f.category() != null) {
            if ("UNCATEGORIZED".equals(f.category())) {
                where.append(" AND c.category IS NULL");
            } else {
                where.append(" AND c.category = :cat");
                p.addValue("cat", f.category());
            }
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
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM test_cases c" + where,
            p,
            Long.class
        );
        p.addValue("limit", s).addValue("offset", (long) pg * s);
        List<TestCaseSummary> items = jdbc.query(
            "SELECT c.id, c.module_id, c.case_key, c.title, c.priority, c.category, c.status, c.source, c.current_version, " +
                "c.updated_at, (SELECT COUNT(*) FROM test_scripts s WHERE s.project_id = c.project_id AND s.test_case_id = c.id) sc " +
                "FROM test_cases c" +
                where +
                " ORDER BY c.updated_at DESC, c.id LIMIT :limit OFFSET :offset",
            p,
            (rs, i) ->
                new TestCaseSummary(
                    UUID.fromString(rs.getString("id")),
                    rs.getString("module_id") == null
                        ? null
                        : UUID.fromString(rs.getString("module_id")),
                    rs.getString("case_key"),
                    rs.getString("title"),
                    rs.getString("priority"),
                    rs.getString("category"),
                    rs.getString("status"),
                    rs.getString("source"),
                    rs.getInt("current_version"),
                    rs.getLong("sc"),
                    rs.getTimestamp("updated_at").toInstant()
                )
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }
}
