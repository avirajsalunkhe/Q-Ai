package com.qai.testcases;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Canonical module paths of a project (slugs joined by "/", e.g. inventory/products), for display, filtering and
 * import. Merged modules are not resolvable (their cases moved to the survivor). Reads application_modules (owned
 * by discovery) only.
 */
@Component
public class ModuleDirectory {

    public record Modules(Map<UUID, String> paths, Map<String, UUID> byPath) {
        public String path(UUID id) {
            return id == null ? null : paths.get(id);
        }

        /** By slug path or display-name path (case-insensitive): "inventory/products" or "Inventory / Products". */
        public Optional<UUID> resolve(String path) {
            if (path == null || path.isBlank()) return Optional.empty();
            return Optional.ofNullable(byPath.get(key(path)));
        }
    }

    private record Row(
        UUID id,
        UUID parent,
        String slug,
        String name,
        boolean merged
    ) {}

    private final NamedParameterJdbcTemplate jdbc;

    public ModuleDirectory(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Modules load(UUID projectId) {
        List<Row> rows = jdbc.query(
            "SELECT id, parent_module_id, slug, name, merged_into_id FROM application_modules " +
                "WHERE project_id = :p LIMIT 5000",
            new MapSqlParameterSource("p", projectId.toString()),
            (rs, i) ->
                new Row(
                    UUID.fromString(rs.getString(1)),
                    rs.getString(2) == null
                        ? null
                        : UUID.fromString(rs.getString(2)),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5) != null
                )
        );
        Map<UUID, Row> byId = new HashMap<>();
        for (Row r : rows) byId.put(r.id(), r);
        Map<UUID, String> paths = new HashMap<>();
        Map<String, UUID> byPath = new HashMap<>();
        for (Row r : rows) {
            StringBuilder slugs = new StringBuilder();
            StringBuilder names = new StringBuilder();
            Row cur = r;
            for (int guard = 0; cur != null && guard < 50; guard++) {
                slugs.insert(
                    0,
                    slugs.isEmpty() ? cur.slug() : cur.slug() + "/"
                );
                names.insert(
                    0,
                    names.isEmpty() ? cur.name() : cur.name() + "/"
                );
                cur = cur.parent() == null ? null : byId.get(cur.parent());
            }
            paths.put(r.id(), slugs.toString());
            if (!r.merged()) {
                byPath.put(key(slugs.toString()), r.id());
                byPath.putIfAbsent(key(names.toString()), r.id());
            }
        }
        return new Modules(paths, byPath);
    }

    public boolean exists(UUID projectId, UUID moduleId) {
        Integer n = jdbc.queryForObject(
            "SELECT COUNT(*) FROM application_modules WHERE project_id = :p AND id = :m AND merged_into_id IS NULL",
            new MapSqlParameterSource("p", projectId.toString()).addValue(
                "m",
                moduleId.toString()
            ),
            Integer.class
        );
        return n != null && n > 0;
    }

    static String key(String path) {
        return path
            .trim()
            .toLowerCase(Locale.ROOT)
            .replaceAll("\\s*/\\s*", "/")
            .replaceAll("^/+|/+$", "");
    }
}
