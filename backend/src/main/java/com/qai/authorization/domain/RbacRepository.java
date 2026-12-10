package com.qai.authorization.domain;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Persistence for roles, permissions, global role grants and project memberships (tables roles, permissions,
 * role_permissions, user_roles, project_members). All queries are bounded by a user or a project.
 */
@Repository
public class RbacRepository {

    public record RoleRow(
        UUID id,
        String code,
        String name,
        String description,
        String scope,
        boolean system
    ) {}

    public record MemberRow(UUID userId, String roleCode, Instant addedAt) {}

    private final NamedParameterJdbcTemplate jdbc;

    public RbacRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // --- catalog ---------------------------------------------------------------------------------------------

    public void upsertPermission(
        UUID id,
        String code,
        String description,
        Instant now
    ) {
        jdbc.update(
            "INSERT INTO permissions (id, code, description, created_at) VALUES (:id, :code, :description, :now) " +
                "ON DUPLICATE KEY UPDATE description = VALUES(description)",
            new MapSqlParameterSource()
                .addValue("id", id.toString())
                .addValue("code", code)
                .addValue("description", description)
                .addValue("now", ts(now))
        );
    }

    public Optional<RoleRow> findRole(String code) {
        return jdbc
            .query(
                "SELECT id, code, name, description, scope, is_system FROM roles WHERE code = :code",
                Map.of("code", code),
                (rs, i) -> role(rs)
            )
            .stream()
            .findFirst();
    }

    public List<RoleRow> listRoles() {
        return jdbc.query(
            "SELECT id, code, name, description, scope, is_system FROM roles ORDER BY is_system DESC, code",
            Map.of(),
            (rs, i) -> role(rs)
        );
    }

    public void insertRole(
        UUID id,
        String code,
        String name,
        String description,
        String scope,
        boolean system,
        Instant now
    ) {
        jdbc.update(
            "INSERT INTO roles (id, code, name, description, scope, is_system, created_at, updated_at) " +
                "VALUES (:id, :code, :name, :description, :scope, :system, :now, :now)",
            new MapSqlParameterSource()
                .addValue("id", id.toString())
                .addValue("code", code)
                .addValue("name", name)
                .addValue("description", description)
                .addValue("scope", scope)
                .addValue("system", system)
                .addValue("now", ts(now))
        );
    }

    public void deleteRole(UUID roleId) {
        jdbc.update(
            "DELETE FROM roles WHERE id = :id",
            Map.of("id", roleId.toString())
        );
    }

    public void replaceRolePermissions(
        UUID roleId,
        Collection<String> permissionCodes,
        Instant now
    ) {
        jdbc.update(
            "DELETE FROM role_permissions WHERE role_id = :role",
            Map.of("role", roleId.toString())
        );
        if (!permissionCodes.isEmpty()) {
            jdbc.update(
                "INSERT INTO role_permissions (role_id, permission_id) " +
                    "SELECT :role, p.id FROM permissions p WHERE p.code IN (:codes)",
                new MapSqlParameterSource()
                    .addValue("role", roleId.toString())
                    .addValue("codes", permissionCodes)
            );
        }
        jdbc.update(
            "UPDATE roles SET updated_at = :now WHERE id = :role",
            new MapSqlParameterSource()
                .addValue("role", roleId.toString())
                .addValue("now", ts(now))
        );
    }

    public Set<String> rolePermissionCodes(UUID roleId) {
        return new HashSet<>(
            jdbc.queryForList(
                "SELECT p.code FROM role_permissions rp JOIN permissions p ON p.id = rp.permission_id WHERE rp.role_id = :role",
                Map.of("role", roleId.toString()),
                String.class
            )
        );
    }

    public long countRoleUsage(UUID roleId) {
        Long n = jdbc.queryForObject(
            "SELECT (SELECT COUNT(*) FROM user_roles WHERE role_id = :r) + (SELECT COUNT(*) FROM project_members WHERE role_id = :r)",
            Map.of("r", roleId.toString()),
            Long.class
        );
        return n == null ? 0 : n;
    }

    // --- global roles ------------------------------------------------------------------------------------------

    public Set<String> globalRoleCodes(UUID userId) {
        return new HashSet<>(
            jdbc.queryForList(
                "SELECT r.code FROM user_roles ur JOIN roles r ON r.id = ur.role_id WHERE ur.user_id = :u",
                Map.of("u", userId.toString()),
                String.class
            )
        );
    }

    public Set<String> globalPermissionCodes(UUID userId) {
        return new HashSet<>(
            jdbc.queryForList(
                "SELECT DISTINCT p.code FROM user_roles ur JOIN role_permissions rp ON rp.role_id = ur.role_id " +
                    "JOIN permissions p ON p.id = rp.permission_id WHERE ur.user_id = :u",
                Map.of("u", userId.toString()),
                String.class
            )
        );
    }

    public void replaceGlobalRoles(
        UUID userId,
        Collection<UUID> roleIds,
        UUID grantedBy,
        Instant now
    ) {
        jdbc.update(
            "DELETE FROM user_roles WHERE user_id = :u",
            Map.of("u", userId.toString())
        );
        for (UUID roleId : roleIds) {
            jdbc.update(
                "INSERT INTO user_roles (user_id, role_id, granted_at, granted_by) VALUES (:u, :r, :now, :by)",
                new MapSqlParameterSource()
                    .addValue("u", userId.toString())
                    .addValue("r", roleId.toString())
                    .addValue("now", ts(now))
                    .addValue(
                        "by",
                        grantedBy == null ? null : grantedBy.toString()
                    )
            );
        }
    }

    public long countUsersWithGlobalRole(String roleCode) {
        Long n = jdbc.queryForObject(
            "SELECT COUNT(*) FROM user_roles ur JOIN roles r ON r.id = ur.role_id JOIN users u ON u.id = ur.user_id " +
                "WHERE r.code = :code AND u.status = 'ACTIVE'",
            Map.of("code", roleCode),
            Long.class
        );
        return n == null ? 0 : n;
    }

    // --- project membership ----------------------------------------------------------------------------------

    /** Permission codes of the member's role, or empty if the user is not a member. */
    public Optional<Set<String>> memberPermissionCodes(
        UUID projectId,
        UUID userId
    ) {
        List<String> rows = jdbc.queryForList(
            "SELECT COALESCE(p.code, '') FROM project_members m " +
                "LEFT JOIN role_permissions rp ON rp.role_id = m.role_id " +
                "LEFT JOIN permissions p ON p.id = rp.permission_id " +
                "WHERE m.project_id = :p AND m.user_id = :u",
            new MapSqlParameterSource()
                .addValue("p", projectId.toString())
                .addValue("u", userId.toString()),
            String.class
        );
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Set<String> codes = new HashSet<>(rows);
        codes.remove("");
        return Optional.of(codes);
    }

    public Optional<MemberRow> findMember(UUID projectId, UUID userId) {
        return jdbc
            .query(
                "SELECT m.user_id, r.code, m.added_at FROM project_members m JOIN roles r ON r.id = m.role_id " +
                    "WHERE m.project_id = :p AND m.user_id = :u",
                new MapSqlParameterSource()
                    .addValue("p", projectId.toString())
                    .addValue("u", userId.toString()),
                (rs, i) -> member(rs)
            )
            .stream()
            .findFirst();
    }

    public List<MemberRow> listMembers(UUID projectId) {
        return jdbc.query(
            "SELECT m.user_id, r.code, m.added_at FROM project_members m JOIN roles r ON r.id = m.role_id " +
                "WHERE m.project_id = :p ORDER BY m.added_at",
            Map.of("p", projectId.toString()),
            (rs, i) -> member(rs)
        );
    }

    public void upsertMember(
        UUID projectId,
        UUID userId,
        UUID roleId,
        UUID addedBy,
        Instant now
    ) {
        jdbc.update(
            "INSERT INTO project_members (project_id, user_id, role_id, added_at, added_by) " +
                "VALUES (:p, :u, :r, :now, :by) ON DUPLICATE KEY UPDATE role_id = VALUES(role_id)",
            new MapSqlParameterSource()
                .addValue("p", projectId.toString())
                .addValue("u", userId.toString())
                .addValue("r", roleId.toString())
                .addValue("now", ts(now))
                .addValue("by", addedBy == null ? null : addedBy.toString())
        );
    }

    public int removeMember(UUID projectId, UUID userId) {
        return jdbc.update(
            "DELETE FROM project_members WHERE project_id = :p AND user_id = :u",
            new MapSqlParameterSource()
                .addValue("p", projectId.toString())
                .addValue("u", userId.toString())
        );
    }

    /** Locks the project's membership rows (consistent "last administrator" checks under concurrency). */
    public long countMembersWithRoleForUpdate(UUID projectId, String roleCode) {
        List<String> ids = jdbc.queryForList(
            "SELECT m.user_id FROM project_members m JOIN roles r ON r.id = m.role_id " +
                "WHERE m.project_id = :p AND r.code = :code FOR UPDATE",
            new MapSqlParameterSource()
                .addValue("p", projectId.toString())
                .addValue("code", roleCode),
            String.class
        );
        return ids.size();
    }

    public List<UUID> projectIdsOf(UUID userId) {
        return jdbc
            .queryForList(
                "SELECT project_id FROM project_members WHERE user_id = :u",
                Map.of("u", userId.toString()),
                String.class
            )
            .stream()
            .map(UUID::fromString)
            .toList();
    }

    private static RoleRow role(
        java.sql.ResultSet rs
    ) throws java.sql.SQLException {
        return new RoleRow(
            UUID.fromString(rs.getString("id")),
            rs.getString("code"),
            rs.getString("name"),
            rs.getString("description"),
            rs.getString("scope"),
            rs.getBoolean("is_system")
        );
    }

    private static MemberRow member(
        java.sql.ResultSet rs
    ) throws java.sql.SQLException {
        return new MemberRow(
            UUID.fromString(rs.getString(1)),
            rs.getString(2),
            rs.getTimestamp(3).toInstant()
        );
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }
}
