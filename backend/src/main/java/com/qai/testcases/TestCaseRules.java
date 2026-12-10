package com.qai.testcases;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.qai.testcases.TestCaseModel.Content;
import com.qai.testcases.TestCaseModel.DataItem;
import com.qai.testcases.TestCaseModel.Expected;
import com.qai.testcases.TestCaseModel.Ref;
import com.qai.testcases.TestCaseModel.Step;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Deterministic rules shared by manual authoring, import and generation: normalisation, validation against the
 * contract, the evidence basis of a case, the scenario fingerprint, the content hash, near-duplicate similarity and
 * the lifecycle state machine.
 */
public final class TestCaseRules {

    private TestCaseRules() {}

    /** Similarity at or above which a pair is flagged as a possible duplicate (never merged automatically). */
    public static final double SIMILAR = 0.8;

    private static final ObjectMapper CANONICAL = JsonMapper.builder()
        .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
        .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
        .build();

    // --- normalisation ---------------------------------------------------------------------------------------------

    /**
     * Trims text, removes control characters, drops empty list entries, renumbers steps, de-duplicates tags and
     * references, strips display labels and derives {@code executable}. A missing basis becomes {@code
     * defaultBasis}: DOCUMENTED for cases a person wrote (they are accountable for them), UNKNOWN for generated
     * drafts.
     */
    public static Content normalize(Content c, String defaultBasis) {
        List<Step> steps = new ArrayList<>();
        int order = 1;
        for (Step s : list(c.steps())) {
            if (s == null || blank(s.action())) continue;
            String expected = text(s.expected());
            steps.add(
                new Step(
                    order++,
                    text(s.action()),
                    expected,
                    expected == null ? null : basisOr(s.basis(), defaultBasis)
                )
            );
        }
        List<Expected> expected = new ArrayList<>();
        for (Expected e : list(c.expectedResults())) {
            if (e == null || blank(e.text())) continue;
            String b = basisOr(e.basis(), defaultBasis);
            expected.add(
                new Expected(text(e.text()), b, TestCaseModel.executable(b))
            );
        }
        Map<String, Ref> refs = new LinkedHashMap<>();
        for (Ref r : list(c.evidenceRefs())) {
            if (r == null || r.id() == null || r.kind() == null) continue;
            String kind = upper(r.kind());
            refs.putIfAbsent(kind + ":" + r.id(), new Ref(kind, r.id(), null));
        }
        List<DataItem> data = new ArrayList<>();
        for (DataItem d : list(c.testData())) {
            if (d == null || blank(d.name())) continue;
            data.add(
                new DataItem(
                    text(d.name()),
                    d.description() == null ? "" : text(d.description()),
                    Boolean.TRUE.equals(d.sensitive()) ? Boolean.TRUE : null
                )
            );
        }
        return new Content(
            text(c.title()),
            text(c.description()),
            text(c.intent()),
            upper(c.category()),
            upper(c.subcategory()),
            upper(c.priority()),
            upper(c.severity()),
            strings(c.tags(), true),
            strings(c.preconditions(), false),
            data,
            steps,
            expected,
            new ArrayList<>(refs.values()),
            text(c.requiredRole()),
            strings(c.environmentRestrictions(), true),
            upper(c.mutationRisk()),
            upper(c.automationFeasibility()),
            upper(c.confidence()),
            strings(c.dependencies(), true),
            strings(c.assumptions(), false)
        );
    }

    private static String basisOr(String basis, String dflt) {
        String b = upper(basis);
        return b == null ? dflt : b;
    }

    // --- validation ------------------------------------------------------------------------------------------------

    /** Contract violations of normalised content (empty when valid). */
    public static List<String> validate(Content c) {
        List<String> e = new ArrayList<>();
        required(e, "title", c.title(), 300);
        max(e, "description", c.description(), 4000);
        max(e, "intent", c.intent(), 500);
        oneOf(e, "category", c.category(), TestCaseModel.CATEGORIES);
        oneOf(e, "subcategory", c.subcategory(), TestCaseModel.SCENARIOS);
        oneOf(e, "priority", c.priority(), TestCaseModel.PRIORITIES);
        oneOf(e, "severity", c.severity(), TestCaseModel.SEVERITIES);
        oneOf(e, "mutationRisk", c.mutationRisk(), TestCaseModel.RISKS);
        oneOf(
            e,
            "automationFeasibility",
            c.automationFeasibility(),
            TestCaseModel.FEASIBILITIES
        );
        oneOf(e, "confidence", c.confidence(), TestCaseModel.CONFIDENCES);
        max(e, "requiredRole", c.requiredRole(), 100);
        items(e, "tags", c.tags(), 30, 64);
        items(e, "preconditions", c.preconditions(), 20, 1000);
        items(
            e,
            "environmentRestrictions",
            c.environmentRestrictions(),
            10,
            100
        );
        items(e, "dependencies", c.dependencies(), 20, 300);
        items(e, "assumptions", c.assumptions(), 20, 1000);
        if (c.steps().isEmpty()) e.add("steps: at least one step is required");
        if (c.steps().size() > 100) e.add("steps: at most 100 steps");
        for (Step s : c.steps()) {
            max(e, "steps[" + s.order() + "].action", s.action(), 2000);
            max(e, "steps[" + s.order() + "].expected", s.expected(), 2000);
            if (s.basis() != null) oneOf(
                e,
                "steps[" + s.order() + "].basis",
                s.basis(),
                new HashSet<>(TestCaseModel.BASES)
            );
        }
        if (c.expectedResults().size() > 30) e.add(
            "expectedResults: at most 30"
        );
        for (int i = 0; i < c.expectedResults().size(); i++) {
            Expected x = c.expectedResults().get(i);
            max(e, "expectedResults[" + (i + 1) + "].text", x.text(), 2000);
            oneOf(
                e,
                "expectedResults[" + (i + 1) + "].basis",
                x.basis(),
                new HashSet<>(TestCaseModel.BASES)
            );
        }
        if (c.testData().size() > 30) e.add("testData: at most 30 items");
        for (DataItem d : c.testData()) {
            max(e, "testData.name", d.name(), 100);
            max(e, "testData.description", d.description(), 500);
        }
        if (c.evidenceRefs().size() > 50) e.add("evidenceRefs: at most 50");
        for (Ref r : c.evidenceRefs())
            oneOf(e, "evidenceRefs.kind", r.kind(), TestCaseModel.REF_KINDS);
        return e;
    }

    /** Problems that keep a case from leaving DRAFT (VALIDATED and later states). */
    public static List<String> completeness(Content c) {
        List<String> e = new ArrayList<>();
        if (c.steps().isEmpty()) e.add("The case has no steps");
        boolean anyExpected =
            !c.expectedResults().isEmpty() ||
            c
                .steps()
                .stream()
                .anyMatch(s -> s.expected() != null);
        if (!anyExpected) e.add("The case has no expected result");
        return e;
    }

    /** Problems that keep a case from READY_FOR_AUTOMATION (and AUTOMATED). */
    public static List<String> automationReadiness(Content c) {
        List<String> e = new ArrayList<>(completeness(c));
        if ("MANUAL_ONLY".equals(c.automationFeasibility())) e.add(
            "The case is marked manual only"
        );
        if ("LOW".equals(c.confidence())) e.add("Confidence is low");
        boolean assertion =
            c
                .expectedResults()
                .stream()
                .anyMatch(x -> TestCaseModel.executable(x.basis())) ||
            c
                .steps()
                .stream()
                .anyMatch(
                    s ->
                        s.expected() != null &&
                        TestCaseModel.executable(s.basis())
                );
        if (!assertion) {
            e.add(
                "No expected result is observed or documented: unverified assumptions cannot become assertions"
            );
        }
        return e;
    }

    // --- evidence basis --------------------------------------------------------------------------------------------

    /** The weakest basis of all expectations (UNKNOWN when there are none). */
    public static String basis(Content c) {
        int weakest = -1;
        for (Expected x : c.expectedResults())
            weakest = Math.max(weakest, rank(x.basis()));
        for (Step s : c.steps())
            if (s.expected() != null) weakest = Math.max(
                weakest,
                rank(s.basis())
            );
        return weakest < 0 ? "UNKNOWN" : TestCaseModel.BASES.get(weakest);
    }

    private static int rank(String basis) {
        int i = TestCaseModel.BASES.indexOf(basis);
        return i < 0 ? TestCaseModel.BASES.size() - 1 : i;
    }

    // --- identity --------------------------------------------------------------------------------------------------

    /**
     * Scenario fingerprint: SHA-256 of the normalised intent (title when absent), preconditions (order-insensitive),
     * step actions and expected outcomes. Category, priority, wording of the title (when an intent exists), tags and
     * evidence ids are not part of it, so the same scenario proposed under two categories is one case. Together with
     * the module id it identifies a case.
     */
    public static String fingerprint(Content c) {
        List<String> pre = new ArrayList<>();
        for (String p : c.preconditions()) pre.add(norm(p));
        pre.sort(String::compareTo);
        StringBuilder actions = new StringBuilder();
        StringBuilder expected = new StringBuilder();
        for (Step s : c.steps()) {
            actions.append(norm(s.action())).append('\n');
            if (s.expected() != null) expected
                .append(norm(s.expected()))
                .append('\n');
        }
        for (Expected x : c.expectedResults())
            expected.append(norm(x.text())).append('\n');
        String intent = norm(c.intent() == null ? c.title() : c.intent());
        return sha256(
            "v1|" +
                intent +
                "|" +
                String.join("\n", pre) +
                "|" +
                actions +
                "|" +
                expected
        );
    }

    /** SHA-256 of the canonical JSON of (module, content): equal hashes mean nothing changed. */
    public static String contentHash(Content c, Object moduleId) {
        try {
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("module", moduleId == null ? "" : moduleId.toString());
            doc.put("content", c);
            return sha256(CANONICAL.writeValueAsString(doc));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("content hash", e);
        }
    }

    static String norm(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFKC).toLowerCase(
            java.util.Locale.ROOT
        );
        return n.replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    // --- similarity ------------------------------------------------------------------------------------------------

    private static final Set<String> STOP = Set.of(
        "a",
        "an",
        "the",
        "and",
        "or",
        "of",
        "to",
        "in",
        "on",
        "for",
        "with",
        "is",
        "are",
        "be",
        "it",
        "that",
        "this",
        "as",
        "at",
        "by",
        "from",
        "user",
        "page",
        "verify",
        "check",
        "should",
        "then",
        "when",
        "given"
    );

    /** Content words of a case (title, intent, actions, expectations) for near-duplicate detection. */
    public static Set<String> tokens(Content c) {
        Set<String> out = new LinkedHashSet<>();
        Function<String, Void> add = s -> {
            for (String w : norm(s).split(" "))
                if (w.length() > 1 && !STOP.contains(w)) out.add(w);
            return null;
        };
        add.apply(c.title());
        add.apply(c.intent());
        for (Step s : c.steps()) {
            add.apply(s.action());
            add.apply(s.expected());
        }
        for (Expected x : c.expectedResults()) add.apply(x.text());
        return out;
    }

    /** Jaccard similarity of two token sets (0 when either is empty). */
    public static double similarity(
        Collection<String> a,
        Collection<String> b
    ) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        Set<String> inter = new HashSet<>(a);
        inter.retainAll(b);
        Set<String> union = new HashSet<>(a);
        union.addAll(b);
        return (
            Math.round(((double) inter.size() / union.size()) * 1000) / 1000.0
        );
    }

    // --- lifecycle -------------------------------------------------------------------------------------------------

    private static final Map<String, Set<String>> TRANSITIONS = Map.of(
        "DRAFT",
        Set.of("VALIDATED", "BLOCKED", "DEPRECATED", "ARCHIVED"),
        "VALIDATED",
        Set.of("DRAFT", "READY_FOR_AUTOMATION", "BLOCKED", "DEPRECATED"),
        "READY_FOR_AUTOMATION",
        Set.of("VALIDATED", "AUTOMATED", "BLOCKED", "DEPRECATED"),
        "AUTOMATED",
        Set.of("READY_FOR_AUTOMATION", "BLOCKED", "DEPRECATED"),
        "BLOCKED",
        Set.of("DRAFT", "DEPRECATED"),
        "DEPRECATED",
        Set.of("DRAFT", "ARCHIVED"),
        "ARCHIVED",
        Set.of()
    );

    /**
     * Problems with moving a case from {@code from} to {@code to} (empty when allowed). AUTOMATED needs a linked
     * script and every automation requirement, so blocked or incomplete cases are never marked automated.
     */
    public static List<String> transition(
        String from,
        String to,
        Content c,
        long scripts,
        String reason
    ) {
        List<String> e = new ArrayList<>();
        if (from.equals(to)) return e;
        if (!TRANSITIONS.getOrDefault(from, Set.of()).contains(to)) {
            e.add("A " + from + " case cannot become " + to);
            return e;
        }
        switch (to) {
            case "VALIDATED" -> e.addAll(completeness(c));
            case "READY_FOR_AUTOMATION" -> e.addAll(automationReadiness(c));
            case "AUTOMATED" -> {
                e.addAll(automationReadiness(c));
                if (scripts == 0) e.add("No test script is linked to the case");
            }
            case "BLOCKED" -> {
                if (blank(reason)) e.add(
                    "A reason is required to block a case"
                );
            }
            default -> {
            }
        }
        return e;
    }

    /** States whose validation is invalidated by a content change (the case returns to DRAFT). */
    public static boolean reviewed(String status) {
        return (
            "VALIDATED".equals(status) ||
            "READY_FOR_AUTOMATION".equals(status) ||
            "AUTOMATED".equals(status)
        );
    }

    // --- helpers ---------------------------------------------------------------------------------------------------

    static <T> List<T> list(List<T> v) {
        return v == null ? List.of() : v;
    }

    private static List<String> strings(List<String> v, boolean unique) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String s : list(v)) {
            String t = text(s);
            // Unique lists (tags, restrictions, dependencies) ignore case; the first spelling is kept.
            if (
                t != null &&
                (!unique || seen.add(t.toLowerCase(java.util.Locale.ROOT)))
            ) out.add(t);
        }
        return out;
    }

    static String text(String s) {
        if (s == null) return null;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= 0x20 || ch == '\n' || ch == '\t') b.append(ch);
        }
        String t = b.toString().strip();
        return t.isEmpty() ? null : t;
    }

    private static String upper(String s) {
        String t = text(s);
        return t == null ? null : t.toUpperCase(java.util.Locale.ROOT);
    }

    static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static void required(
        List<String> e,
        String field,
        String v,
        int max
    ) {
        if (blank(v)) e.add(field + ": required");
        else max(e, field, v, max);
    }

    private static void max(List<String> e, String field, String v, int max) {
        if (v != null && v.length() > max) e.add(
            field + ": at most " + max + " characters"
        );
    }

    private static void oneOf(
        List<String> e,
        String field,
        String v,
        Set<String> allowed
    ) {
        if (v == null) e.add(field + ": required");
        else if (!allowed.contains(v)) e.add(
            field +
                ": '" +
                clip(v) +
                "' is not one of " +
                new java.util.TreeSet<>(allowed)
        );
    }

    private static void items(
        List<String> e,
        String field,
        List<String> v,
        int maxItems,
        int maxLen
    ) {
        if (v.size() > maxItems) e.add(
            field + ": at most " + maxItems + " entries"
        );
        for (String s : v)
            if (s.length() > maxLen) {
                e.add(
                    field + ": entries have at most " + maxLen + " characters"
                );
                break;
            }
    }

    private static String clip(String v) {
        return v.length() > 40 ? v.substring(0, 40) + "…" : v;
    }

    public static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(
                    s.getBytes(StandardCharsets.UTF_8)
                )
            );
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
