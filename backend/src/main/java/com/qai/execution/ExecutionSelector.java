package com.qai.execution;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.testcases.ModuleDirectory;
import com.qai.testcases.ModuleDirectory.Modules;
import com.qai.testrepository.PublicationService;
import com.qai.testrepository.PublicationService.Plan;
import com.qai.testrepository.PublicationService.PlanCase;
import com.qai.testrepository.PublicationService.PlanFile;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Resolves an {@code ExecutionSelection} against one published repository version: the spec files to run, the case
 * tags ({@code @TC-n}) that restrict them, the tags that must run serially (approved mutation scenarios and cases with
 * dependencies), the tags that are blocked, and the roles whose sessions the tests need. Nothing is hard-coded: files
 * come from the publication's plan, cases from the case mappings, and the worker confirms the result with Playwright
 * discovery.
 */
@Component
public class ExecutionSelector {

    static final Set<String> MODES = Set.of(
        "CASES",
        "SCRIPTS",
        "MODULES",
        "CATEGORY",
        "PROJECT",
        "SMOKE",
        "REGRESSION",
        "TAGS",
        "RERUN_FAILED"
    );
    static final Set<String> RERUN_OUTCOMES = Set.of(
        "FAILED",
        "TIMED_OUT",
        "INTERRUPTED"
    );
    private static final Pattern AUTH_STATE = Pattern.compile(
        "authState\\(\\s*[\"'`]([A-Za-z0-9_-]{1,64})[\"'`]\\s*\\)"
    );

    /** The selection as requested (contract: ExecutionSelection). */
    public record Selection(
        String mode,
        List<UUID> caseIds,
        List<UUID> scriptIds,
        List<UUID> moduleIds,
        List<String> categories,
        List<String> tags,
        UUID rerunOf
    ) {}

    /** Mutation policy inputs, decided by the caller (environment, project policy, run config). */
    public record MutationPolicy(
        boolean requested,
        boolean environmentApproved,
        boolean hasDataProfile
    ) {}

    /** A role the selected tests use, with the cases that need it. */
    public record RoleNeed(String role, List<UUID> caseIds) {}

    public record Resolved(
        List<String> files,
        List<String> grep,
        List<String> serialGrep,
        List<String> excludeGrep,
        List<String> rerunKeys,
        List<RoleNeed> roles,
        boolean hasMutations,
        List<String> blocked,
        int cases
    ) {
        public boolean isEmpty() {
            return files.isEmpty();
        }
    }

    /** Case metadata the selection needs (current version). */
    record CaseMeta(
        UUID id,
        String key,
        String modulePath,
        String priority,
        String mutationRisk,
        String role,
        Set<String> tags,
        boolean hasDependencies
    ) {
        String tag() {
            return "@" + key;
        }

        boolean mutation() {
            return mutationRisk != null && !"NONE".equals(mutationRisk);
        }
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final PublicationService publications;
    private final ModuleDirectory modules;

    public ExecutionSelector(
        NamedParameterJdbcTemplate jdbc,
        PublicationService publications,
        ModuleDirectory modules
    ) {
        this.jdbc = jdbc;
        this.publications = publications;
        this.modules = modules;
    }

    public Plan plan(UUID projectId, int publication) {
        return publications
            .committedPlan(projectId, publication)
            .orElseThrow(() ->
                new QaiException(
                    ErrorCode.CONFLICT,
                    "Repository version " +
                        publication +
                        " is not published; generate and publish scripts first"
                )
            );
    }

    public Resolved resolve(
        UUID projectId,
        Plan plan,
        Selection sel,
        String role,
        MutationPolicy mutation
    ) {
        if (
            sel == null || sel.mode() == null || !MODES.contains(sel.mode())
        ) throw invalid("selection.mode is required");
        Map<String, PlanFile> specs = new TreeMap<>();
        for (PlanFile f : plan.files())
            if ("SPEC".equals(f.kind())) specs.put(f.path(), f);
        Map<UUID, String> fileOfCase = new HashMap<>();
        for (PlanFile f : specs.values())
            for (PlanCase c : f.cases()) fileOfCase.put(c.caseId(), f.path());
        Map<UUID, CaseMeta> meta = caseMeta(projectId, fileOfCase.keySet());

        // 1. The mode picks files (file-level: every test of the file) or cases (case-level: their tags only).
        Set<String> files = new TreeSet<>();
        Set<UUID> cases = new LinkedHashSet<>();
        boolean fileLevel = false;
        List<String> rerunKeys = List.of();
        List<String> blocked = new ArrayList<>();
        switch (sel.mode()) {
            case "PROJECT" -> {
                files.addAll(specs.keySet());
                fileLevel = true;
            }
            case "SCRIPTS" -> {
                Map<UUID, String> byScript = new HashMap<>();
                for (PlanFile f : specs.values())
                    byScript.put(f.scriptId(), f.path());
                for (UUID id : required(sel.scriptIds(), "scriptIds")) {
                    String path = byScript.get(id);
                    if (path == null) throw invalid(
                        "Script " + id + " is not a spec file of the repository version the run uses"
                    );
                    files.add(path);
                }
                fileLevel = true;
            }
            case "CATEGORY" -> {
                Set<String> wanted = new HashSet<>(
                    required(sel.categories(), "categories")
                );
                for (PlanFile f : specs.values())
                    if (wanted.contains(f.category())) files.add(f.path());
                fileLevel = true;
            }
            case "CASES" -> {
                for (UUID id : required(sel.caseIds(), "caseIds")) {
                    if (!fileOfCase.containsKey(id)) throw invalid(
                        "Test case " +
                            id +
                            " has no published script in this repository version"
                    );
                    cases.add(id);
                }
            }
            case "MODULES" -> {
                Modules mods = modules.load(projectId);
                List<String> prefixes = new ArrayList<>();
                for (UUID m : required(sel.moduleIds(), "moduleIds")) {
                    String path = mods.path(m);
                    if (path == null) throw QaiException.notFound("Module", m);
                    prefixes.add(path);
                }
                for (CaseMeta c : meta.values())
                    if (
                        c.modulePath() != null &&
                        underAny(c.modulePath(), prefixes)
                    ) cases.add(c.id());
            }
            case "TAGS" -> {
                Set<String> wanted = lower(required(sel.tags(), "tags"));
                for (CaseMeta c : meta.values())
                    if (c.tags().stream().anyMatch(wanted::contains)) cases.add(
                        c.id()
                    );
            }
            case "SMOKE" -> {
                for (CaseMeta c : meta.values())
                    if (
                        c.tags().contains("smoke") || "P0".equals(c.priority())
                    ) cases.add(c.id());
            }
            case "REGRESSION" -> {
                for (CaseMeta c : meta.values())
                    if (c.tags().contains("regression")) cases.add(c.id());
                if (cases.isEmpty()) {
                    files.addAll(specs.keySet());
                    fileLevel = true;
                }
            }
            case "RERUN_FAILED" -> {
                if (sel.rerunOf() == null) throw invalid(
                    "selection.rerunOf is required"
                );
                List<Map<String, Object>> failed = jdbc.queryForList(
                    "SELECT test_key, path FROM execution_tests WHERE project_id = :p AND run_id = :r AND outcome IN (:o) LIMIT 20000",
                    new MapSqlParameterSource("p", projectId.toString())
                        .addValue("r", sel.rerunOf().toString())
                        .addValue("o", RERUN_OUTCOMES)
                );
                List<String> keys = new ArrayList<>();
                for (Map<String, Object> row : failed) {
                    String path = String.valueOf(row.get("path"));
                    if (specs.containsKey(path)) {
                        files.add(path);
                        keys.add(String.valueOf(row.get("test_key")));
                    }
                }
                rerunKeys = keys;
                fileLevel = true;
            }
            default -> throw invalid("Unknown mode " + sel.mode());
        }
        if (!fileLevel) for (UUID c : cases) files.add(fileOfCase.get(c));

        // 2. Role filter: only the cases of that role (tests without a case cannot be attributed and are left out).
        if (role != null && !role.isBlank()) {
            Collection<UUID> pool = fileLevel ? casesIn(files, specs) : cases;
            Set<UUID> kept = new LinkedHashSet<>();
            for (UUID id : pool) {
                CaseMeta c = meta.get(id);
                if (c != null && role.equalsIgnoreCase(c.role())) kept.add(id);
            }
            cases = kept;
            fileLevel = false;
            files = new TreeSet<>();
            for (UUID c : cases) files.add(fileOfCase.get(c));
            if (rerunKeys.isEmpty()) blocked.add(
                "Role filter '" +
                    role +
                    "': tests without a linked case are not run"
            );
        }

        // 3. Mutation scenarios and dependent cases run serially; unapproved mutation scenarios are blocked.
        Collection<UUID> inScope = fileLevel ? casesIn(files, specs) : cases;
        List<String> serial = new ArrayList<>();
        List<String> exclude = new ArrayList<>();
        int blockedMutations = 0;
        boolean hasMutations = false;
        for (UUID id : inScope) {
            CaseMeta c = meta.get(id);
            if (c == null) continue;
            if (c.mutation()) {
                boolean allowed =
                    mutation.requested() &&
                    mutation.environmentApproved() &&
                    mutation.hasDataProfile();
                if (allowed) {
                    serial.add(c.tag());
                    hasMutations = true;
                } else {
                    exclude.add(c.tag());
                    blockedMutations++;
                }
            } else if (c.hasDependencies()) serial.add(c.tag());
        }
        if (blockedMutations > 0) blocked.add(
            blockedMutations +
                " create/update/delete scenario(s) not run: " +
                mutationReason(mutation)
        );

        // 4. Roles: every authState("role") the selected files use, with the selected cases that need each.
        Map<String, List<UUID>> roleCases = new TreeMap<>(
            String.CASE_INSENSITIVE_ORDER
        );
        for (String path : files) {
            PlanFile f = specs.get(path);
            if (f == null) continue;
            String content = publications
                .readBlob(projectId, f.sha256())
                .orElse("");
            Matcher m = AUTH_STATE.matcher(content);
            while (m.find())
                roleCases.putIfAbsent(m.group(1), new ArrayList<>());
        }
        for (UUID id : inScope) {
            CaseMeta c = meta.get(id);
            if (
                c != null && c.role() != null && roleCases.containsKey(c.role())
            ) roleCases.get(c.role()).add(id);
        }
        List<RoleNeed> roles = new ArrayList<>();
        roleCases.forEach((r, ids) -> roles.add(new RoleNeed(r, ids)));

        List<String> grep = new ArrayList<>();
        if (!fileLevel) for (UUID id : cases) {
            CaseMeta c = meta.get(id);
            if (c != null) grep.add(c.tag());
        }
        return new Resolved(
            List.copyOf(files),
            grep,
            serial,
            exclude,
            rerunKeys,
            roles,
            hasMutations,
            blocked,
            inScope.size()
        );
    }

    /**
     * Average test duration (ms) by "{project}|{path}" over the 30 days before {@code before} (the run's creation), for
     * shard balancing. Anchored to the run so that every shard computes the same weights and the same split.
     */
    public Map<String, Integer> durations(UUID projectId, java.time.Instant before) {
        Map<String, Integer> out = new LinkedHashMap<>();
        jdbc.query(
            "SELECT project_name, path, AVG(duration_ms) d FROM execution_tests WHERE project_id = :p AND duration_ms IS NOT NULL " +
                "AND outcome IN ('PASSED', 'FAILED', 'FLAKY', 'TIMED_OUT') AND created_at < :before AND created_at >= (:before - INTERVAL 30 DAY) " +
                "GROUP BY project_name, path ORDER BY project_name, path LIMIT 5000",
            new MapSqlParameterSource("p", projectId.toString()).addValue(
                "before",
                java.sql.Timestamp.from(before)
            ),
            rs -> {
                out.put(
                    rs.getString("project_name") + "|" + rs.getString("path"),
                    (int) Math.min(
                        Integer.MAX_VALUE,
                        Math.round(rs.getDouble("d"))
                    )
                );
            }
        );
        return out;
    }

    private Map<UUID, CaseMeta> caseMeta(UUID projectId, Set<UUID> ids) {
        Map<UUID, CaseMeta> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        Modules mods = modules.load(projectId);
        List<UUID> all = new ArrayList<>(ids);
        for (int i = 0; i < all.size(); i += 500) {
            List<String> chunk = all
                .subList(i, Math.min(all.size(), i + 500))
                .stream()
                .map(UUID::toString)
                .toList();
            jdbc.query(
                "SELECT c.id, c.case_key, c.module_id, c.priority, c.mutation_risk, c.required_role, CAST(v.tags AS CHAR) tags, " +
                    "COALESCE(JSON_LENGTH(JSON_EXTRACT(v.content, '$.dependencies')), 0) deps FROM test_cases c " +
                    "LEFT JOIN test_case_versions v ON v.test_case_id = c.id AND v.version_number = c.current_version " +
                    "WHERE c.project_id = :p AND c.id IN (:ids) AND c.status NOT IN ('ARCHIVED', 'DEPRECATED')",
                new MapSqlParameterSource("p", projectId.toString()).addValue(
                    "ids",
                    chunk
                ),
                rs -> {
                    UUID id = UUID.fromString(rs.getString("id"));
                    String module = rs.getString("module_id");
                    out.put(
                        id,
                        new CaseMeta(
                            id,
                            rs.getString("case_key"),
                            module == null
                                ? null
                                : mods.path(UUID.fromString(module)),
                            rs.getString("priority"),
                            rs.getString("mutation_risk"),
                            rs.getString("required_role"),
                            tags(rs.getString("tags")),
                            rs.getInt("deps") > 0
                        )
                    );
                }
            );
        }
        return out;
    }

    static Set<String> tags(String raw) {
        Set<String> out = new HashSet<>();
        if (raw == null || raw.isBlank()) return out;
        Matcher m = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(raw);
        while (m.find()) out.add(m.group(1).toLowerCase(Locale.ROOT));
        return out;
    }

    private static Collection<UUID> casesIn(
        Set<String> files,
        Map<String, PlanFile> specs
    ) {
        Set<UUID> out = new LinkedHashSet<>();
        for (String path : files) {
            PlanFile f = specs.get(path);
            if (f != null) for (PlanCase c : f.cases()) out.add(c.caseId());
        }
        return out;
    }

    static boolean underAny(String path, List<String> prefixes) {
        for (String p : prefixes)
            if (path.equals(p) || path.startsWith(p + "/")) return true;
        return false;
    }

    private static String mutationReason(MutationPolicy m) {
        if (
            !m.requested()
        ) return "mutation tests were not requested for this run";
        if (
            !m.environmentApproved()
        ) return "the environment is not approved for mutation testing";
        return "a test data profile (isolated data) is required";
    }

    private static <T> List<T> required(List<T> values, String name) {
        if (values == null || values.isEmpty()) throw invalid(
            "selection." + name + " is required for this mode"
        );
        return values;
    }

    private static Set<String> lower(List<String> values) {
        Set<String> out = new HashSet<>();
        for (String v : values)
            out.add(v.trim().replaceFirst("^@", "").toLowerCase(Locale.ROOT));
        return out;
    }

    private static QaiException invalid(String message) {
        return new QaiException(ErrorCode.VALIDATION_FAILED, message);
    }

}
