package com.qai.testcases;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.io.Csv;
import com.qai.common.io.Xlsx;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.projects.ProjectService;
import com.qai.testcases.ModuleDirectory.Modules;
import com.qai.testcases.TestCaseModel.Content;
import com.qai.testcases.TestCaseModel.DataItem;
import com.qai.testcases.TestCaseModel.Expected;
import com.qai.testcases.TestCaseModel.Ref;
import com.qai.testcases.TestCaseModel.Step;
import com.qai.testcases.TestCaseQueryService.Filter;
import com.qai.testcases.TestCaseQueryService.TestCaseSummary;
import com.qai.testcases.TestCaseService.FieldChange;
import com.qai.testcases.TestCaseStore.Existing;
import com.qai.testcases.TestCaseStore.Write;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Excel (.xlsx), CSV and JSON export and validated import of test cases. Import is previewed row by row (create,
 * update with field changes, unchanged, duplicate, error); applying writes every row in one transaction, or nothing
 * when any row has an error. Rows with a key update that case (new version, same id); rows without a key create a
 * case unless the scenario already exists in the module.
 */
@Service
public class TestCaseExchange {

    public static final int MAX_BYTES = 5 * 1024 * 1024;
    public static final int MAX_ROWS = 2000;
    public static final int MAX_EXPORT = 5000;

    static final List<String> COLUMNS = List.of(
        "key",
        "title",
        "module",
        "category",
        "subcategory",
        "priority",
        "severity",
        "status",
        "description",
        "intent",
        "tags",
        "preconditions",
        "testData",
        "steps",
        "expectedResults",
        "evidenceRefs",
        "requiredRole",
        "environmentRestrictions",
        "mutationRisk",
        "automationFeasibility",
        "confidence",
        "dependencies",
        "assumptions",
        "version"
    );

    public record Exported(String fileName, String mediaType, byte[] bytes) {}

    /** contract: test-generation.schema.json#/$defs/ImportRow */
    public record ImportRow(
        int row,
        String action,
        String key,
        String title,
        List<String> errors,
        List<FieldChange> changes
    ) {}

    /** contract: ImportPreview */
    public record ImportPreview(
        String format,
        boolean dryRun,
        boolean applied,
        List<ImportRow> rows,
        Map<String, Integer> summary
    ) {}

    private record Item(
        int row,
        String key,
        UUID moduleId,
        String modulePath,
        Content content,
        Integer baseVersion,
        List<String> errors
    ) {}

    private record Planned(
        Item item,
        String action,
        Existing existing,
        Content normalized,
        List<FieldChange> changes
    ) {}

    private final TestCaseQueryService query;
    private final TestCaseStore store;
    private final TestCaseService service;
    private final ModuleDirectory modules;
    private final ProjectAccess access;
    private final ProjectService projects;
    private final ProjectEventLog events;
    private final AuditService audit;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;

    public TestCaseExchange(
        TestCaseQueryService query,
        TestCaseStore store,
        TestCaseService service,
        ModuleDirectory modules,
        ProjectAccess access,
        ProjectService projects,
        ProjectEventLog events,
        AuditService audit,
        NamedParameterJdbcTemplate jdbc,
        ObjectMapper json
    ) {
        this.query = query;
        this.store = store;
        this.service = service;
        this.modules = modules;
        this.access = access;
        this.projects = projects;
        this.events = events;
        this.audit = audit;
        this.jdbc = jdbc;
        this.json = json;
    }

    // --- export ----------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public Exported export(UUID projectId, Filter filter, String format) {
        List<TestCaseSummary> cases = query.all(projectId, filter, MAX_EXPORT);
        Map<UUID, Content> contents = contents(
            projectId,
            cases.stream().map(TestCaseSummary::id).toList()
        );
        String stamp = "test-cases";
        switch (format) {
            case "json" -> {
                List<Map<String, Object>> docs = new ArrayList<>();
                for (TestCaseSummary s : cases) {
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("id", s.id());
                    d.put("key", s.key());
                    if (s.moduleId() != null) d.put("moduleId", s.moduleId());
                    if (s.modulePath() != null) d.put(
                        "modulePath",
                        s.modulePath()
                    );
                    d.put("status", s.status());
                    d.put("source", s.source());
                    d.put("currentVersion", s.currentVersion());
                    d.put("content", contents.get(s.id()));
                    docs.add(d);
                }
                try {
                    byte[] bytes = json
                        .writer(SerializationFeature.INDENT_OUTPUT)
                        .writeValueAsBytes(Map.of("testCases", docs));
                    return new Exported(
                        stamp + ".json",
                        "application/json",
                        bytes
                    );
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException(e);
                }
            }
            case "csv", "xlsx" -> {
                List<List<String>> rows = new ArrayList<>();
                rows.add(COLUMNS);
                for (TestCaseSummary s : cases)
                    rows.add(flatten(s, contents.get(s.id())));
                return "csv".equals(format)
                    ? new Exported(
                          stamp + ".csv",
                          "text/csv",
                          Csv.write(rows).getBytes(StandardCharsets.UTF_8)
                      )
                    : new Exported(
                          stamp + ".xlsx",
                          Xlsx.MEDIA_TYPE,
                          Xlsx.write("Test cases", rows)
                      );
            }
            default -> throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "format must be csv, xlsx or json"
            );
        }
    }

    private Map<UUID, Content> contents(UUID projectId, List<UUID> ids) {
        Map<UUID, Content> out = new HashMap<>();
        for (int i = 0; i < ids.size(); i += 500) {
            List<String> chunk = ids
                .subList(i, Math.min(ids.size(), i + 500))
                .stream()
                .map(UUID::toString)
                .toList();
            jdbc.query(
                "SELECT c.id, CAST(v.content AS CHAR) content, v.title, v.description, v.preconditions, v.priority, " +
                    "CAST(v.steps AS CHAR) steps, CAST(v.tags AS CHAR) tags, c.category FROM test_cases c " +
                    "JOIN test_case_versions v ON v.test_case_id = c.id AND v.version_number = c.current_version " +
                    "WHERE c.project_id = :p AND c.id IN (:ids)",
                TestCaseStore.params(projectId).addValue("ids", chunk),
                rs -> {
                    out.put(
                        UUID.fromString(rs.getString("id")),
                        store.contentOf(rs)
                    );
                }
            );
        }
        return out;
    }

    static List<String> flatten(TestCaseSummary s, Content c) {
        List<String> steps = new ArrayList<>();
        for (Step st : c.steps()) {
            steps.add(
                st.order() +
                    ". " +
                    st.action() +
                    (st.expected() == null
                        ? ""
                        : " => [" + st.basis() + "] " + st.expected())
            );
        }
        List<String> expected = new ArrayList<>();
        for (Expected e : c.expectedResults())
            expected.add("[" + e.basis() + "] " + e.text());
        List<String> data = new ArrayList<>();
        for (DataItem d : c.testData()) {
            data.add(
                d.name() +
                    (Boolean.TRUE.equals(d.sensitive()) ? " [sensitive]" : "") +
                    ": " +
                    nz(d.description())
            );
        }
        List<String> refs = new ArrayList<>();
        for (Ref r : c.evidenceRefs()) refs.add(r.kind() + ":" + r.id());
        return List.of(
            s.key(),
            c.title(),
            nz(s.modulePath()),
            c.category(),
            c.subcategory(),
            c.priority(),
            c.severity(),
            s.status(),
            nz(c.description()),
            nz(c.intent()),
            String.join("; ", c.tags()),
            String.join("\n", c.preconditions()),
            String.join("\n", data),
            String.join("\n", steps),
            String.join("\n", expected),
            String.join("\n", refs),
            nz(c.requiredRole()),
            String.join("; ", c.environmentRestrictions()),
            c.mutationRisk(),
            c.automationFeasibility(),
            c.confidence(),
            String.join("; ", c.dependencies()),
            String.join("\n", c.assumptions()),
            String.valueOf(s.currentVersion())
        );
    }

    // --- import ----------------------------------------------------------------------------------------------------

    @Transactional
    public ImportPreview importCases(
        UUID projectId,
        String fileName,
        byte[] data,
        boolean dryRun
    ) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.GENERATION_RUN
        );
        projects.requireActive(projectId);
        if (data == null || data.length == 0) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "The file is empty"
        );
        if (data.length > MAX_BYTES) throw new QaiException(
            ErrorCode.PAYLOAD_TOO_LARGE,
            "Import files are limited to 5 MB"
        );
        String format = format(fileName, data);
        List<Item> items;
        try {
            items = switch (format) {
                case "JSON" -> fromJson(data);
                case "CSV" -> fromRows(
                    Csv.parse(
                        new String(data, StandardCharsets.UTF_8),
                        MAX_ROWS + 1
                    )
                );
                default -> fromRows(
                    Xlsx.read(data, MAX_ROWS + 1, COLUMNS.size() + 10)
                );
            };
        } catch (IllegalArgumentException e) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "The file cannot be read: " + e.getMessage()
            );
        }
        if (items.isEmpty()) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "The file contains no test cases"
        );
        items = resolveModules(projectId, items);
        if (!dryRun) store.lock(projectId);
        List<Planned> plan = plan(projectId, items);
        Map<String, Integer> summary = new LinkedHashMap<>();
        for (String a : List.of(
            "CREATE",
            "UPDATE",
            "UNCHANGED",
            "DUPLICATE",
            "ERROR"
        ))
            summary.put(a, 0);
        List<ImportRow> rows = new ArrayList<>();
        for (Planned p : plan) {
            summary.merge(p.action(), 1, Integer::sum);
            rows.add(
                new ImportRow(
                    p.item().row(),
                    p.action(),
                    p.existing() != null ? p.existing().key() : p.item().key(),
                    p.normalized() != null
                        ? p.normalized().title()
                        : p.item().content() == null
                          ? null
                          : p.item().content().title(),
                    p.item().errors(),
                    p.changes()
                )
            );
        }
        boolean apply = !dryRun && summary.get("ERROR") == 0;
        if (apply) {
            String by = user.userId().toString();
            for (Planned p : plan) {
                Write w = new Write(
                    p.item().moduleId(),
                    p.normalized(),
                    "IMPORTED",
                    by,
                    "Imported from " + format,
                    null
                );
                if ("CREATE".equals(p.action())) {
                    var written = store.insert(projectId, w);
                    store.flagSimilar(
                        projectId,
                        written.id(),
                        store.similar(
                            projectId,
                            w.moduleId(),
                            w.content(),
                            written.id(),
                            TestCaseRules.SIMILAR
                        )
                    );
                } else if ("UPDATE".equals(p.action())) {
                    store.update(projectId, p.existing(), w);
                }
            }
            audit.record(
                Actor.user(user.userId()),
                "testcase.import",
                "project",
                projectId.toString(),
                projectId,
                Outcome.SUCCESS,
                Map.of(
                    "format",
                    format,
                    "created",
                    summary.get("CREATE"),
                    "updated",
                    summary.get("UPDATE")
                )
            );
            events.append(
                EventDraft.of(
                    "testcase.imported",
                    projectId,
                    EventStage.TEST_DESIGN,
                    EventSeverity.INFO,
                    "Imported " +
                        format +
                        ": " +
                        summary.get("CREATE") +
                        " created, " +
                        summary.get("UPDATE") +
                        " updated, " +
                        summary.get("UNCHANGED") +
                        " unchanged, " +
                        summary.get("DUPLICATE") +
                        " duplicates skipped"
                ).withMetadata(new LinkedHashMap<>(summary))
            );
        }
        return new ImportPreview(format, dryRun, apply, rows, summary);
    }

    private List<Planned> plan(UUID projectId, List<Item> items) {
        Map<String, Integer> createdScenarios = new HashMap<>();
        List<Planned> out = new ArrayList<>();
        for (Item it : items) {
            if (!it.errors().isEmpty()) {
                out.add(new Planned(it, "ERROR", null, null, List.of()));
                continue;
            }
            Content c = TestCaseRules.normalize(it.content(), "DOCUMENTED");
            it.errors().addAll(TestCaseRules.validate(c));
            it.errors().addAll(
                service.unknownRefs(projectId, c.evidenceRefs())
            );
            Existing existing = null;
            if (it.key() != null) {
                existing = store.findByKey(projectId, it.key()).orElse(null);
                if (existing == null) it.errors().add(
                    "key: " +
                        it.key() +
                        " does not exist in this project (leave it empty to create a case)"
                );
                else if ("ARCHIVED".equals(existing.status())) it.errors().add(
                    "key: " + it.key() + " is archived and cannot be changed"
                );
                else if (
                    it.baseVersion() != null &&
                    it.baseVersion() != existing.currentVersion()
                ) {
                    it.errors().add(
                        "version: " +
                            it.key() +
                            " changed since it was exported (file version " +
                            it.baseVersion() +
                            ", now " +
                            existing.currentVersion() +
                            ")"
                    );
                }
            }
            if (!it.errors().isEmpty()) {
                out.add(new Planned(it, "ERROR", existing, c, List.of()));
                continue;
            }
            String fp = TestCaseRules.fingerprint(c);
            Optional<Existing> same = store.findScenario(
                projectId,
                it.moduleId(),
                fp
            );
            String scenarioKey = it.moduleId() + "|" + fp;
            if (existing == null) {
                if (same.isPresent()) {
                    it.errors().add(
                        "Same scenario as " +
                            same.get().key() +
                            " in this module; skipped"
                    );
                    out.add(
                        new Planned(it, "DUPLICATE", same.get(), c, List.of())
                    );
                } else if (createdScenarios.containsKey(scenarioKey)) {
                    it.errors().add(
                        "Same scenario as row " +
                            createdScenarios.get(scenarioKey) +
                            " of this file; skipped"
                    );
                    out.add(new Planned(it, "DUPLICATE", null, c, List.of()));
                } else {
                    createdScenarios.put(scenarioKey, it.row());
                    out.add(new Planned(it, "CREATE", null, c, List.of()));
                }
                continue;
            }
            final UUID existingId = existing.id();
            if (same.isPresent() && !same.get().id().equals(existingId)) {
                it.errors().add(
                    "The changed scenario would duplicate " + same.get().key()
                );
                out.add(new Planned(it, "ERROR", existing, c, List.of()));
                continue;
            }
            if (
                TestCaseRules.contentHash(c, it.moduleId()).equals(
                    existing.contentSha256()
                )
            ) {
                out.add(new Planned(it, "UNCHANGED", existing, c, List.of()));
                continue;
            }
            Content before = store
                .content(projectId, existingId, null)
                .orElseThrow();
            List<FieldChange> changes = new ArrayList<>(
                TestCaseService.diff(before, c)
            );
            if (!java.util.Objects.equals(existing.moduleId(), it.moduleId())) {
                changes.add(
                    0,
                    new FieldChange(
                        "module",
                        existing.moduleId(),
                        it.moduleId()
                    )
                );
            }
            out.add(new Planned(it, "UPDATE", existing, c, changes));
        }
        return out;
    }

    private static String format(String fileName, byte[] data) {
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (
            name.endsWith(".xlsx") ||
            (data.length > 1 && data[0] == 'P' && data[1] == 'K')
        ) return "XLSX";
        if (name.endsWith(".json")) return "JSON";
        if (name.endsWith(".csv") || name.endsWith(".txt")) return "CSV";
        String head = new String(
            data,
            0,
            Math.min(64, data.length),
            StandardCharsets.UTF_8
        ).stripLeading();
        return head.startsWith("{") || head.startsWith("[") ? "JSON" : "CSV";
    }

    private List<Item> fromJson(byte[] data) {
        JsonNode root;
        try {
            root = json.readTree(data);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("invalid JSON");
        }
        JsonNode list = root.isArray() ? root : root.path("testCases");
        if (!list.isArray()) throw new IllegalArgumentException(
            "expected an array or {\"testCases\": [...]}"
        );
        if (list.size() > MAX_ROWS) throw new IllegalArgumentException(
            "more than " + MAX_ROWS + " test cases"
        );
        List<Item> out = new ArrayList<>();
        int row = 0;
        for (JsonNode n : list) {
            row++;
            List<String> errors = new ArrayList<>();
            Content c = null;
            try {
                c = json.treeToValue(n.path("content"), Content.class);
                if (c == null) errors.add("content: required");
            } catch (JsonProcessingException e) {
                errors.add(
                    "content: not a valid test case (" +
                        e.getOriginalMessage() +
                        ")"
                );
            }
            String key = text(n.path("key").asText(null));
            UUID moduleId = null;
            String path = text(n.path("modulePath").asText(null));
            String moduleText = text(n.path("moduleId").asText(null));
            if (moduleText != null) {
                try {
                    moduleId = UUID.fromString(moduleText);
                } catch (IllegalArgumentException e) {
                    errors.add("moduleId: not a UUID");
                }
            }
            Integer version = n.hasNonNull("currentVersion")
                ? n.get("currentVersion").asInt()
                : null;
            out.add(
                new Item(
                    row,
                    key,
                    moduleId,
                    moduleId == null ? path : null,
                    c,
                    version,
                    errors
                )
            );
        }
        return out;
    }

    private static final Pattern STEP = Pattern.compile(
        "^\\s*(?:\\d+[.)]\\s*)?(.+?)(?:\\s*=>\\s*(.*))?$"
    );
    private static final Pattern BASIS = Pattern.compile(
        "^\\s*\\[(OBSERVED|DOCUMENTED|INFERRED|UNKNOWN)]\\s*(.*)$",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DATA = Pattern.compile(
        "^(.+?)(\\s*\\[sensitive])?\\s*:\\s*(.*)$",
        Pattern.CASE_INSENSITIVE
    );

    private List<Item> fromRows(List<List<String>> rows) {
        if (rows.isEmpty()) return List.of();
        Map<String, Integer> col = new HashMap<>();
        List<String> header = rows.get(0);
        for (int i = 0; i < header.size(); i++) col.put(
            header.get(i).trim().toLowerCase(Locale.ROOT),
            i
        );
        if (!col.containsKey("title") || !col.containsKey("steps")) {
            throw new IllegalArgumentException(
                "the header row needs at least the columns title and steps (see the export)"
            );
        }
        if (rows.size() - 1 > MAX_ROWS) throw new IllegalArgumentException(
            "more than " + MAX_ROWS + " rows"
        );
        List<Item> out = new ArrayList<>();
        for (int r = 1; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            java.util.function.Function<String, String> get = name -> {
                Integer i = col.get(name.toLowerCase(Locale.ROOT));
                return i == null || i >= row.size()
                    ? null
                    : text(Csv.unsafeCell(row.get(i)));
            };
            if (row.stream().allMatch(v -> v == null || v.isBlank())) continue;
            List<String> errors = new ArrayList<>();
            List<Step> steps = new ArrayList<>();
            for (String line : lines(get.apply("steps"))) {
                Matcher m = STEP.matcher(line);
                if (!m.matches()) continue;
                String expected = m.group(2);
                String basis = null;
                if (expected != null) {
                    Matcher b = BASIS.matcher(expected);
                    if (b.matches()) {
                        basis = b.group(1).toUpperCase(Locale.ROOT);
                        expected = b.group(2);
                    }
                }
                steps.add(new Step(null, m.group(1), expected, basis));
            }
            List<Expected> expected = new ArrayList<>();
            for (String line : lines(get.apply("expectedResults"))) {
                Matcher b = BASIS.matcher(line);
                expected.add(
                    b.matches()
                        ? new Expected(
                              b.group(2),
                              b.group(1).toUpperCase(Locale.ROOT),
                              null
                          )
                        : new Expected(line, null, null)
                );
            }
            List<DataItem> data = new ArrayList<>();
            for (String line : lines(get.apply("testData"))) {
                Matcher m = DATA.matcher(line);
                data.add(
                    m.matches()
                        ? new DataItem(
                              m.group(1),
                              m.group(3),
                              m.group(2) != null ? true : null
                          )
                        : new DataItem(line, "", null)
                );
            }
            List<Ref> refs = new ArrayList<>();
            for (String token : split(get.apply("evidenceRefs"), "[;\\s]+")) {
                int colon = token.indexOf(':');
                try {
                    refs.add(
                        new Ref(
                            token.substring(0, colon).toUpperCase(Locale.ROOT),
                            UUID.fromString(token.substring(colon + 1)),
                            null
                        )
                    );
                } catch (RuntimeException e) {
                    errors.add(
                        "evidenceRefs: '" + token + "' is not KIND:uuid"
                    );
                }
            }
            Integer version = null;
            String v = get.apply("version");
            if (v != null) {
                try {
                    version = Integer.parseInt(v.trim());
                } catch (NumberFormatException e) {
                    errors.add("version: not a number");
                }
            }
            Content c = new Content(
                get.apply("title"),
                get.apply("description"),
                get.apply("intent"),
                get.apply("category"),
                get.apply("subcategory"),
                get.apply("priority"),
                get.apply("severity"),
                split(get.apply("tags"), ";"),
                lines(get.apply("preconditions")),
                data,
                steps,
                expected,
                refs,
                get.apply("requiredRole"),
                split(get.apply("environmentRestrictions"), ";"),
                get.apply("mutationRisk"),
                get.apply("automationFeasibility"),
                get.apply("confidence"),
                split(get.apply("dependencies"), ";"),
                lines(get.apply("assumptions"))
            );
            out.add(
                new Item(
                    r + 1,
                    get.apply("key"),
                    null,
                    get.apply("module"),
                    c,
                    version,
                    errors
                )
            );
        }
        return out;
    }

    /** Resolves module paths (after parsing, so one directory load serves all rows). */
    private List<Item> resolveModules(UUID projectId, List<Item> items) {
        Modules mods = modules.load(projectId);
        List<Item> out = new ArrayList<>();
        for (Item it : items) {
            UUID module = it.moduleId();
            if (
                module != null && !mods.paths().containsKey(module)
            ) it.errors().add("moduleId: unknown module");
            if (module == null && it.modulePath() != null) {
                module = mods.resolve(it.modulePath()).orElse(null);
                if (module == null) it.errors().add(
                    "module: '" +
                        it.modulePath() +
                        "' is not a module of this project"
                );
            }
            out.add(
                new Item(
                    it.row(),
                    it.key(),
                    module,
                    it.modulePath(),
                    it.content(),
                    it.baseVersion(),
                    it.errors()
                )
            );
        }
        return out;
    }

    private static List<String> lines(String v) {
        return split(v, "\\r?\\n");
    }

    private static List<String> split(String v, String regex) {
        List<String> out = new ArrayList<>();
        if (v == null) return out;
        for (String s : v.split(regex)) if (!s.isBlank()) out.add(s.strip());
        return out;
    }

    private static String text(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
