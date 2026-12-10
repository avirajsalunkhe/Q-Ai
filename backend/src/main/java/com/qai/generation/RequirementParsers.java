package com.qai.generation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.common.io.Csv;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Turns uploaded requirement documents (untrusted text) into requirement items: Markdown/plain-text user stories,
 * acceptance criteria (including Given/When/Then), requirements and business rules; CSV with a header row; OpenAPI
 * 3 / Swagger 2 operations (JSON or YAML, parsed without object construction or alias expansion bombs). Nothing in
 * the content is interpreted beyond its structure.
 */
public final class RequirementParsers {

    public static final int MAX_ITEMS = 500;

    /** One parsed item; parent is the index of the item it belongs to (an acceptance criterion's story). */
    public record Parsed(
        String kind,
        String title,
        String body,
        String externalRef,
        Integer parent,
        String module
    ) {}

    public record Result(List<Parsed> items, List<String> warnings) {}

    private static final Pattern STORY = Pattern.compile(
        "(?is)^\\s*as an?\\s+.+?\\bi\\s+(want|need|would like|can|should)\\b.*"
    );
    private static final Pattern GHERKIN = Pattern.compile(
        "(?i)^\\s*(given|when|then|and|but)\\b.*"
    );
    private static final Pattern BULLET = Pattern.compile(
        "^\\s*(?:[-*+•]|\\d+[.)]|\\[[ xX]])\\s+(.*)$"
    );
    private static final Pattern HEADING = Pattern.compile(
        "^\\s{0,3}#{1,6}\\s+(.*)$"
    );
    private static final Pattern AC_HEADING = Pattern.compile(
        "(?i).*acceptance\\s+criteri(a|on).*"
    );

    private RequirementParsers() {}

    public static Result parse(
        String sourceKind,
        String content,
        ObjectMapper json
    ) {
        return switch (sourceKind) {
            case "OPENAPI" -> openApi(content, json);
            case "CSV" -> csv(content);
            default -> text(sourceKind, content);
        };
    }

    // --- text ------------------------------------------------------------------------------------------------------

    static Result text(String sourceKind, String content) {
        List<String> warnings = new ArrayList<>();
        List<List<String>> blocks = new ArrayList<>();
        List<Boolean> underAc = new ArrayList<>();
        boolean ac = "ACCEPTANCE_CRITERIA".equals(sourceKind);
        List<String> current = null;
        for (String raw : content
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .split("\n")) {
            String line = raw.stripTrailing();
            var heading = HEADING.matcher(line);
            if (heading.matches()) {
                current = null;
                ac =
                    "ACCEPTANCE_CRITERIA".equals(sourceKind) ||
                    AC_HEADING.matcher(heading.group(1)).matches();
                continue;
            }
            if (line.isBlank()) {
                current = null;
                continue;
            }
            if (
                AC_HEADING.matcher(line).matches() && line.strip().endsWith(":")
            ) {
                current = null;
                ac = true;
                continue;
            }
            var bullet = BULLET.matcher(line);
            boolean gherkinContinuation =
                current != null &&
                GHERKIN.matcher(line).matches() &&
                GHERKIN.matcher(current.get(0)).matches();
            if (bullet.matches() && !gherkinContinuation) {
                current = new ArrayList<>();
                current.add(bullet.group(1).strip());
                blocks.add(current);
                underAc.add(ac);
            } else if (current == null) {
                current = new ArrayList<>();
                current.add(line.strip());
                blocks.add(current);
                underAc.add(ac);
            } else {
                current.add(line.strip());
            }
        }
        List<Parsed> items = new ArrayList<>();
        Integer lastStory = null;
        for (int i = 0; i < blocks.size(); i++) {
            if (items.size() >= MAX_ITEMS) {
                warnings.add(
                    "Only the first " + MAX_ITEMS + " items were imported"
                );
                break;
            }
            List<String> b = blocks.get(i);
            String body = String.join("\n", b);
            boolean gherkin =
                b.stream().anyMatch(l -> GHERKIN.matcher(l).matches()) ||
                b.get(0).toLowerCase(Locale.ROOT).startsWith("scenario");
            String kind;
            if (STORY.matcher(body).matches()) kind = "USER_STORY";
            else if (gherkin || underAc.get(i)) kind = "ACCEPTANCE_CRITERION";
            else kind = switch (sourceKind) {
                case "BUSINESS_RULES" -> "BUSINESS_RULE";
                case "USER_STORIES" -> "USER_STORY";
                default -> "REQUIREMENT";
            };
            String title = b
                .get(0)
                .replaceFirst("(?i)^scenario( outline)?:\\s*", "");
            Integer parent = "ACCEPTANCE_CRITERION".equals(kind)
                ? lastStory
                : null;
            items.add(
                new Parsed(
                    kind,
                    clip(title, 300),
                    clip(body, 4000),
                    null,
                    parent,
                    null
                )
            );
            if ("USER_STORY".equals(kind)) lastStory = items.size() - 1;
        }
        if (items.isEmpty()) warnings.add(
            "No requirement items were found in the text"
        );
        return new Result(items, warnings);
    }

    // --- CSV -------------------------------------------------------------------------------------------------------

    static Result csv(String content) {
        List<String> warnings = new ArrayList<>();
        List<List<String>> rows = Csv.parse(content, MAX_ITEMS + 2);
        if (rows.isEmpty()) return new Result(
            List.of(),
            List.of("The CSV is empty")
        );
        Map<String, Integer> col = new HashMap<>();
        for (int i = 0; i < rows.get(0).size(); i++) col.put(
            rows.get(0).get(i).trim().toLowerCase(Locale.ROOT),
            i
        );
        if (!col.containsKey("title")) throw new IllegalArgumentException(
            "The CSV needs a header row with a title column"
        );
        List<Parsed> items = new ArrayList<>();
        for (int r = 1; r < rows.size(); r++) {
            if (items.size() >= MAX_ITEMS) {
                warnings.add(
                    "Only the first " + MAX_ITEMS + " rows were imported"
                );
                break;
            }
            List<String> row = rows.get(r);
            String title = cell(row, col, "title");
            if (title == null) {
                warnings.add(
                    "Row " + (r + 1) + " has no title and was skipped"
                );
                continue;
            }
            String kind = cell(row, col, "kind");
            kind =
                kind == null
                    ? "REQUIREMENT"
                    : kind.toUpperCase(Locale.ROOT).replace(' ', '_');
            if (
                !List.of(
                    "REQUIREMENT",
                    "USER_STORY",
                    "ACCEPTANCE_CRITERION",
                    "BUSINESS_RULE",
                    "API_OPERATION"
                ).contains(kind)
            ) {
                warnings.add(
                    "Row " + (r + 1) + ": unknown kind, stored as REQUIREMENT"
                );
                kind = "REQUIREMENT";
            }
            String body = cell(row, col, "description");
            if (body == null) body = cell(row, col, "body");
            String ref = cell(row, col, "id");
            if (ref == null) ref = cell(row, col, "key");
            items.add(
                new Parsed(
                    kind,
                    clip(title, 300),
                    body == null ? null : clip(body, 4000),
                    ref == null ? null : clip(ref, 200),
                    null,
                    cell(row, col, "module")
                )
            );
        }
        return new Result(items, warnings);
    }

    private static String cell(
        List<String> row,
        Map<String, Integer> col,
        String name
    ) {
        Integer i = col.get(name);
        if (i == null || i >= row.size()) return null;
        String v = Csv.unsafeCell(row.get(i)).strip();
        return v.isEmpty() ? null : v;
    }

    // --- OpenAPI ---------------------------------------------------------------------------------------------------

    private static final List<String> METHODS = List.of(
        "get",
        "put",
        "post",
        "delete",
        "patch",
        "head",
        "options"
    );

    @SuppressWarnings("unchecked")
    static Result openApi(String content, ObjectMapper json) {
        Object doc;
        String trimmed = content.stripLeading();
        try {
            if (trimmed.startsWith("{")) {
                doc = json.readValue(content, Map.class);
            } else {
                LoaderOptions options = new LoaderOptions();
                options.setMaxAliasesForCollections(20);
                options.setAllowDuplicateKeys(false);
                options.setCodePointLimit(2_000_000);
                options.setNestingDepthLimit(60);
                doc = new Yaml(new SafeConstructor(options)).load(content);
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException | org.yaml.snakeyaml.error.YAMLException e) {
            // Parser exceptions describe the position only; the content itself is never echoed.
            throw new IllegalArgumentException(
                "The OpenAPI document is not valid JSON or YAML"
            );
        }
        if (
            !(doc instanceof Map<?, ?> root) ||
            !(root.containsKey("openapi") || root.containsKey("swagger"))
        ) {
            throw new IllegalArgumentException(
                "Not an OpenAPI or Swagger document (no openapi/swagger field)"
            );
        }
        List<String> warnings = new ArrayList<>();
        List<Parsed> items = new ArrayList<>();
        Object paths = root.get("paths");
        if (!(paths instanceof Map<?, ?> pathMap)) return new Result(
            items,
            List.of("The document has no paths")
        );
        outer: for (Map.Entry<?, ?> p : pathMap.entrySet()) {
            if (!(p.getValue() instanceof Map<?, ?> ops)) continue;
            String path = String.valueOf(p.getKey());
            for (String method : METHODS) {
                if (!(ops.get(method) instanceof Map<?, ?> op)) continue;
                if (items.size() >= MAX_ITEMS) {
                    warnings.add(
                        "Only the first " +
                            MAX_ITEMS +
                            " operations were imported"
                    );
                    break outer;
                }
                String upper = method.toUpperCase(Locale.ROOT);
                StringBuilder body = new StringBuilder();
                appendLine(body, str(op.get("summary")));
                appendLine(body, clip(str(op.get("description")), 1000));
                List<String> params = new ArrayList<>();
                for (Object list : List.of(
                    listOf(ops.get("parameters")),
                    listOf(op.get("parameters"))
                )) {
                    for (Object param : (List<Object>) list) {
                        if (
                            param instanceof Map<?, ?> pm &&
                            pm.get("name") != null
                        ) {
                            params.add(
                                pm.get("name") +
                                    " (" +
                                    pm.get("in") +
                                    (Boolean.TRUE.equals(pm.get("required"))
                                        ? ", required"
                                        : "") +
                                    ")"
                            );
                        }
                    }
                }
                if (!params.isEmpty()) appendLine(
                    body,
                    "Parameters: " + String.join(", ", params)
                );
                if (op.get("requestBody") instanceof Map<?, ?> rb) {
                    appendLine(
                        body,
                        "Request body" +
                            (Boolean.TRUE.equals(rb.get("required"))
                                ? " (required)"
                                : "")
                    );
                }
                if (op.get("responses") instanceof Map<?, ?> responses) {
                    List<String> codes = new ArrayList<>();
                    for (Map.Entry<?, ?> r : responses.entrySet()) {
                        String desc =
                            r.getValue() instanceof Map<?, ?> rm
                                ? str(rm.get("description"))
                                : null;
                        codes.add(
                            r.getKey() +
                                (desc == null ? "" : " " + clip(desc, 100))
                        );
                    }
                    appendLine(body, "Responses: " + String.join("; ", codes));
                }
                String operationId = str(op.get("operationId"));
                items.add(
                    new Parsed(
                        "API_OPERATION",
                        clip(upper + " " + path, 300),
                        clip(body.toString().strip(), 4000),
                        clip(
                            operationId == null
                                ? upper + " " + path
                                : operationId,
                            200
                        ),
                        null,
                        null
                    )
                );
            }
        }
        if (items.isEmpty()) warnings.add("The document defines no operations");
        return new Result(items, warnings);
    }

    private static List<Object> listOf(Object v) {
        return v instanceof List<?> l ? new ArrayList<>(l) : new ArrayList<>();
    }

    private static void appendLine(StringBuilder b, String line) {
        if (line != null && !line.isBlank()) b.append(line.strip()).append(
            '\n'
        );
    }

    private static String str(Object v) {
        return v == null ? null : v.toString();
    }

    static String clip(String s, int max) {
        if (s == null) return null;
        return s.length() > max ? s.substring(0, max) : s;
    }
}
