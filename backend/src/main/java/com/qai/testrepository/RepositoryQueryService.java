package com.qai.testrepository;

import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.web.PageResponse;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Test repository listings (test_scripts, repository_manifests). Requires script.read. */
@Service
public class RepositoryQueryService {

    /** contract: listing.schema.json#/$defs/TestScriptSummary */
    public record TestScriptSummary(
        UUID id,
        UUID testCaseId,
        String language,
        String framework,
        String path,
        String status,
        int currentVersion,
        Instant updatedAt
    ) {}

    /** contract: listing.schema.json#/$defs/ManifestSummary */
    public record ManifestSummary(
        UUID id,
        int manifestVersion,
        int scriptCount,
        Instant createdAt
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;

    public RepositoryQueryService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access
    ) {
        this.jdbc = jdbc;
        this.access = access;
    }

    @Transactional(readOnly = true)
    public PageResponse<TestScriptSummary> scripts(
        UUID projectId,
        String status,
        UUID testCaseId,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.SCRIPT_READ);
        int s = size(size);
        int pg = page(page);
        MapSqlParameterSource p = new MapSqlParameterSource(
            "p",
            projectId.toString()
        );
        String where = " WHERE project_id = :p";
        if (status != null) {
            where += " AND status = :st";
            p.addValue("st", status);
        }
        if (testCaseId != null) {
            where += " AND test_case_id = :c";
            p.addValue("c", testCaseId.toString());
        }
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM test_scripts" + where,
            p,
            Long.class
        );
        p.addValue("limit", s).addValue("offset", (long) pg * s);
        List<TestScriptSummary> items = jdbc.query(
            "SELECT id, test_case_id, language, framework, script_path, status, current_version, updated_at FROM test_scripts" +
                where +
                " ORDER BY updated_at DESC, id LIMIT :limit OFFSET :offset",
            p,
            (rs, i) ->
                new TestScriptSummary(
                    UUID.fromString(rs.getString("id")),
                    rs.getString("test_case_id") == null
                        ? null
                        : UUID.fromString(rs.getString("test_case_id")),
                    rs.getString("language"),
                    rs.getString("framework"),
                    rs.getString("script_path"),
                    rs.getString("status"),
                    rs.getInt("current_version"),
                    rs.getTimestamp("updated_at").toInstant()
                )
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    @Transactional(readOnly = true)
    public PageResponse<ManifestSummary> manifests(
        UUID projectId,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.SCRIPT_READ);
        int s = size(size);
        int pg = page(page);
        MapSqlParameterSource p = new MapSqlParameterSource(
            "p",
            projectId.toString()
        );
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM repository_manifests WHERE project_id = :p",
            p,
            Long.class
        );
        p.addValue("limit", s).addValue("offset", (long) pg * s);
        List<ManifestSummary> items = jdbc.query(
            "SELECT id, manifest_version, script_count, created_at FROM repository_manifests WHERE project_id = :p " +
                "ORDER BY manifest_version DESC LIMIT :limit OFFSET :offset",
            p,
            (rs, i) ->
                new ManifestSummary(
                    UUID.fromString(rs.getString("id")),
                    rs.getInt("manifest_version"),
                    rs.getInt("script_count"),
                    rs.getTimestamp("created_at").toInstant()
                )
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    private static int size(Integer size) {
        return size == null || size < 1
            ? 25
            : Math.min(size, PageResponse.MAX_SIZE);
    }

    private static int page(Integer page) {
        return page == null || page < 0 ? 0 : page;
    }
}
