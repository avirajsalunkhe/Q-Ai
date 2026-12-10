package com.qai.testrepository;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The repository's path policy (the automation engine enforces the same rules before a file can be published).
 *
 * <pre>
 * package.json, playwright.config.ts, tsconfig.json            CONFIG
 * fixtures/{name}.ts                                           FIXTURE
 * helpers/{name}.ts                                            HELPER
 * test-data/{category}/{module dirs}/{name}.json               TEST_DATA
 * {category}/{module dirs}/{name}.spec.ts                      SPEC (category: ui, api, integration, ...)
 * manifests/manifest.json                                      MANIFEST (written by the publication only)
 * readme.md, baselines/readme.md                               DOC
 * </pre>
 *
 * Module directories are lowercase_underscore segments derived from the canonical module path; identity lives in
 * test annotations, never in folder names.
 */
public final class ScriptPaths {

    public static final List<String> CATEGORIES = List.of(
        "ui",
        "api",
        "integration",
        "security",
        "accessibility",
        "performance",
        "visual"
    );
    public static final String MANIFEST = "manifests/manifest.json";
    public static final int MAX_LENGTH = 300;
    public static final int MAX_DEPTH = 12;

    private static final Pattern DIRECTORY = Pattern.compile(
        "^[a-z0-9][a-z0-9_]{0,63}$"
    );
    private static final Pattern FILE = Pattern.compile(
        "^[a-z0-9][a-z0-9_]{0,63}(\\.[a-z0-9]{1,16}){1,3}$"
    );
    private static final Set<String> TOP_FILES = Set.of(
        "package.json",
        "playwright.config.ts",
        "tsconfig.json",
        "readme.md"
    );

    private ScriptPaths() {}

    public record Classified(String kind, String category) {}

    /** Kind and category of a valid repository path; VALIDATION_FAILED otherwise. */
    public static Classified classify(String path) {
        if (
            path == null ||
            path.isEmpty() ||
            path.length() > MAX_LENGTH ||
            path.contains("\\") ||
            path.startsWith("/") ||
            path.endsWith("/")
        ) {
            throw invalid(path, "not a repository-relative path");
        }
        String[] parts = path.split("/", -1);
        if (parts.length > MAX_DEPTH) throw invalid(path, "too deep");
        String file = parts[parts.length - 1];
        if (!FILE.matcher(file).matches()) throw invalid(
            path,
            "file names are lowercase letters, digits and underscores with an extension"
        );
        if (parts.length == 1) {
            if (!TOP_FILES.contains(file)) throw invalid(
                path,
                "unexpected top-level file"
            );
            return new Classified(
                file.endsWith(".md") ? "DOC" : "CONFIG",
                null
            );
        }
        String top = parts[0];
        switch (top) {
            case "fixtures", "helpers" -> {
                if (
                    parts.length != 2 ||
                    !file.endsWith(".ts") ||
                    file.endsWith(".spec.ts")
                ) throw invalid(path, top + " holds TypeScript modules only");
                return new Classified(
                    top.equals("fixtures") ? "FIXTURE" : "HELPER",
                    null
                );
            }
            case "manifests" -> {
                if (!path.equals(MANIFEST)) throw invalid(
                    path,
                    "only manifests/manifest.json"
                );
                return new Classified("MANIFEST", null);
            }
            case "baselines" -> {
                if (!path.equals("baselines/readme.md")) throw invalid(
                    path,
                    "baseline images are written by test execution"
                );
                return new Classified("DOC", null);
            }
            case "test-data" -> {
                if (
                    parts.length < 4 ||
                    !CATEGORIES.contains(parts[1]) ||
                    !file.endsWith(".json")
                ) throw invalid(
                    path,
                    "test data lives in test-data/{category}/{module}/{name}.json"
                );
                directories(path, parts, 2);
                return new Classified("TEST_DATA", parts[1]);
            }
            default -> {
                if (!CATEGORIES.contains(top)) throw invalid(
                    path,
                    "unknown top-level directory"
                );
                if (
                    parts.length < 3 || !file.endsWith(".spec.ts")
                ) throw invalid(
                    path,
                    "specs live in {category}/{module}/{name}.spec.ts"
                );
                directories(path, parts, 1);
                return new Classified("SPEC", top);
            }
        }
    }

    private static void directories(String path, String[] parts, int from) {
        for (int i = from; i < parts.length - 1; i++) {
            if (!DIRECTORY.matcher(parts[i]).matches()) throw invalid(
                path,
                "directory names are lowercase_underscore"
            );
        }
    }

    /**
     * Repository directory of a canonical module path ("Inventory/Product-Details" -> "inventory/product_details"):
     * lowercase ASCII, every other character becomes an underscore. Null or blank -> "unassigned".
     */
    public static String directoryOf(String modulePath) {
        if (modulePath == null || modulePath.isBlank()) return "unassigned";
        StringBuilder out = new StringBuilder();
        for (String segment : modulePath.split("/")) {
            String s = segment(segment);
            if (s.isEmpty()) continue;
            if (!out.isEmpty()) out.append('/');
            out.append(s);
        }
        return out.isEmpty() ? "unassigned" : out.toString();
    }

    static String segment(String raw) {
        String ascii = Normalizer.normalize(raw, Normalizer.Form.NFKD)
            .replaceAll("\\p{M}", "")
            .toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9]+", "_")
            .replaceAll("^_+|_+$", "");
        if (ascii.length() > 64) ascii = ascii
            .substring(0, 64)
            .replaceAll("_+$", "");
        return ascii;
    }

    private static QaiException invalid(String path, String reason) {
        String shown =
            path == null
                ? "null"
                : path.length() > 80
                  ? path.substring(0, 80) + "..."
                  : path;
        return new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "Invalid repository path '" + shown + "': " + reason
        );
    }
}
