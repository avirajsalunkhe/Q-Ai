package com.qai.discovery;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Compares two snapshots of the knowledge graph (pure, no I/O). Rules:
 * <ul>
 *   <li>Dynamic values (numbers, dates, UUIDs, long hex ids) are normalized away before anything is compared.</li>
 *   <li>Something missing from the newer snapshot is never "removed" on its own: a page is REMOVED only when it was
 *       observed answering 404/410, an element only when its page was observed, visible, in an exploration that
 *       fully succeeded and nothing equivalent took its place. Everything else is UNCERTAIN.</li>
 *   <li>An element that disappeared while an equivalent one (same page, kind, role and normalized name) appeared is
 *       a LOCATOR change, not a removal plus an addition.</li>
 * </ul>
 */
public final class ChangeClassifier {

    private ChangeClassifier() {}

    public enum Kind {
        MODULE,
        PAGE,
        ELEMENT,
        ENDPOINT,
        ACCESS,
        NAVIGATION,
    }

    /** One snapshot item; {@code detail} holds the normalized comparable state. */
    public record Item(
        Kind kind,
        String key,
        String refId,
        String moduleId,
        String pageKey,
        String fingerprint,
        Map<String, Object> detail
    ) {
        String text(String field) {
            Object v = detail.get(field);
            return v == null ? null : v.toString();
        }
    }

    public record Change(
        String classification,
        Kind targetKind,
        String targetKey,
        String refId,
        String previousRefId,
        String moduleId,
        String summary,
        String confidence,
        boolean verified,
        boolean affectsScripts,
        Map<String, Object> before,
        Map<String, Object> after
    ) {}

    /** Element attributes that encode validation or business rules. */
    static final List<String> RULE_ATTRIBUTES = List.of(
        "type",
        "required",
        "minlength",
        "maxlength",
        "pattern",
        "min",
        "max",
        "step",
        "multiple",
        "accept",
        "readonly",
        "disabled",
        "aria-required"
    );

    private static final Pattern UUID_RE = Pattern.compile(
        "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
    );
    private static final Pattern DATE_RE = Pattern.compile(
        "\\d{4}-\\d{2}-\\d{2}(?:[T ]\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d+)?)?(?:Z|[+-]\\d{2}:?\\d{2})?)?|" +
            "\\d{1,2}[/.]\\d{1,2}[/.]\\d{2,4}|\\d{1,2}:\\d{2}(?::\\d{2})?\\s?(?:[AaPp][Mm])?"
    );
    private static final Pattern HEX_RE = Pattern.compile(
        "\\b[0-9a-fA-F]{12,}\\b"
    );
    private static final Pattern NUMBER_RE = Pattern.compile(
        "\\d+(?:[.,]\\d+)*"
    );
    private static final Pattern SPACE_RE = Pattern.compile("\\s+");

    /** Removes values that change between visits without the application changing. */
    public static String normalize(String value) {
        if (value == null) return "";
        String v = UUID_RE.matcher(value).replaceAll("{id}");
        v = DATE_RE.matcher(v).replaceAll("{date}");
        v = HEX_RE.matcher(v).replaceAll("{hex}");
        v = NUMBER_RE.matcher(v).replaceAll("{n}");
        return SPACE_RE.matcher(v).replaceAll(" ").trim();
    }

    /**
     * @param succeeded the newer exploration fully succeeded (its observations can verify a removal)
     */
    public static List<Change> compare(
        Collection<Item> baseline,
        Collection<Item> current,
        boolean succeeded
    ) {
        Map<String, Item> before = index(baseline);
        Map<String, Item> after = index(current);
        List<Change> out = new ArrayList<>();
        Map<String, Item> pagesAfter = byKind(after, Kind.PAGE);
        Map<String, Item> pagesBefore = byKind(before, Kind.PAGE);
        Map<String, Item> accessAfter = byKind(after, Kind.ACCESS);

        // --- modules ---------------------------------------------------------------------------------------------
        for (Item b : byKind(before, Kind.MODULE).values()) {
            Item a = after.get(id(Kind.MODULE, b.key()));
            if (a == null || a.fingerprint().equals(b.fingerprint())) continue;
            List<String> what = new ArrayList<>();
            if (!Objects.equals(b.text("name"), a.text("name"))) what.add(
                "renamed from \"" +
                    b.text("name") +
                    "\" to \"" +
                    a.text("name") +
                    "\""
            );
            if (
                !Objects.equals(b.text("parentId"), a.text("parentId"))
            ) what.add("moved to another parent");
            if (
                "MERGED".equals(a.text("status")) &&
                !"MERGED".equals(b.text("status"))
            ) what.add("merged into another module");
            if (what.isEmpty()) what.add("ownership changed");
            out.add(
                change(
                    "MODIFIED",
                    a,
                    b,
                    "Module " +
                        label(b, "name") +
                        " " +
                        String.join(", ", what),
                    "HIGH",
                    true,
                    true
                )
            );
        }
        for (Item a : byKind(after, Kind.MODULE).values()) {
            if (!before.containsKey(id(Kind.MODULE, a.key()))) out.add(
                change(
                    "NEW",
                    a,
                    null,
                    "New module " + label(a, "name"),
                    "HIGH",
                    true,
                    false
                )
            );
        }

        // --- pages ------------------------------------------------------------------------------------------------
        for (Item a : pagesAfter.values()) {
            Item b = pagesBefore.get(a.key());
            int status = status(a);
            if (b == null) {
                if (status < 400) out.add(
                    change(
                        "NEW",
                        a,
                        null,
                        "New page " + label(a, "route"),
                        "HIGH",
                        true,
                        false
                    )
                );
                continue;
            }
            int was = status(b);
            if ((status == 404 || status == 410) && was < 400) {
                out.add(
                    change(
                        "REMOVED",
                        a,
                        b,
                        "Page " + label(a, "route") + " now answers " + status,
                        succeeded ? "HIGH" : "MEDIUM",
                        succeeded,
                        true
                    )
                );
                continue;
            }
            // A server error or rate limit says the page was unavailable during this exploration, not that it changed:
            // its content is unknown, so nothing may be regenerated from it.
            if ((status >= 500 || status == 429) && was < 400) {
                out.add(
                    change(
                        "UNCERTAIN",
                        a,
                        b,
                        "Page " + label(a, "route") + " was unavailable (HTTP " + status + "); not compared",
                        "LOW",
                        false,
                        false
                    )
                );
                continue;
            }
            if ((status == 401 || status == 403) && was < 400) {
                out.add(
                    change(
                        "PERMISSION",
                        a,
                        b,
                        "Page " + label(a, "route") + " now answers " + status,
                        "HIGH",
                        true,
                        true
                    )
                );
                continue;
            }
            if (!a.fingerprint().equals(b.fingerprint())) {
                boolean structure = !Objects.equals(
                    a.text("domSignature"),
                    b.text("domSignature")
                );
                boolean text =
                    !Objects.equals(a.text("title"), b.text("title")) ||
                    !Objects.equals(a.text("headings"), b.text("headings"));
                String what =
                    structure && text
                        ? "structure and headings changed"
                        : structure
                          ? "structure changed"
                          : "title or headings changed";
                out.add(
                    change(
                        "MODIFIED",
                        a,
                        b,
                        "Page " + label(a, "route") + ": " + what,
                        text ? "HIGH" : "MEDIUM",
                        true,
                        true
                    )
                );
            } else if (
                a.text("screenshot") != null &&
                b.text("screenshot") != null &&
                !a.text("screenshot").equals(b.text("screenshot"))
            ) {
                out.add(
                    change(
                        "VISUAL",
                        a,
                        b,
                        "Page " +
                            label(a, "route") +
                            ": the screenshot differs while its structure is unchanged " +
                            "(no pixel comparison was made)",
                        "LOW",
                        false,
                        false
                    )
                );
            }
        }
        for (Item b : pagesBefore.values()) {
            if (!pagesAfter.containsKey(b.key())) out.add(
                change(
                    "UNCERTAIN",
                    null,
                    b,
                    "Page " +
                        label(b, "route") +
                        " was not observed in this exploration (not treated as removed)",
                    "LOW",
                    false,
                    false
                )
            );
        }

        // --- elements (grouped by page) ----------------------------------------------------------------------------
        Map<String, List<Item>> elementsBefore = group(
            byKind(before, Kind.ELEMENT).values()
        );
        Map<String, List<Item>> elementsAfter = group(
            byKind(after, Kind.ELEMENT).values()
        );
        Set<String> pageKeys = new java.util.LinkedHashSet<>(
            elementsBefore.keySet()
        );
        pageKeys.addAll(elementsAfter.keySet());
        for (String pageKey : pageKeys) {
            Item page = pagesAfter.get(pageKey);
            boolean observed = page != null && status(page) < 400;
            boolean visible = observed && visibleFor(accessAfter, pageKey);
            List<Item> was = elementsBefore.getOrDefault(pageKey, List.of());
            List<Item> now = elementsAfter.getOrDefault(pageKey, List.of());
            Map<String, Item> nowByKey = new LinkedHashMap<>();
            for (Item e : now) nowByKey.put(e.key(), e);
            Map<String, Item> wasByKey = new LinkedHashMap<>();
            for (Item e : was) wasByKey.put(e.key(), e);
            List<Item> appeared = new ArrayList<>();
            for (Item e : now)
                if (!wasByKey.containsKey(e.key())) appeared.add(e);
            for (Item b : was) {
                Item a = nowByKey.get(b.key());
                if (a != null) {
                    if (!a.fingerprint().equals(b.fingerprint())) {
                        boolean rules = !Objects.equals(
                            b.detail().get("rules"),
                            a.detail().get("rules")
                        );
                        out.add(
                            change(
                                rules ? "BUSINESS_RULE" : "MODIFIED",
                                a,
                                b,
                                (rules
                                    ? "Validation rules of "
                                    : "Accessible name of ") +
                                    element(b) +
                                    " changed on " +
                                    label(page, "route"),
                                "HIGH",
                                true,
                                true
                            )
                        );
                    }
                    continue;
                }
                if (!observed) continue; // the page itself is reported as uncertain
                List<Item> candidates = appeared
                    .stream()
                    .filter(c -> equivalent(b, c))
                    .toList();
                if (!candidates.isEmpty()) {
                    Item c = candidates.get(0);
                    appeared.remove(c);
                    boolean strong =
                        candidates.size() == 1 &&
                        !b.text("name").isEmpty() &&
                        Objects.equals(b.text("role"), c.text("role"));
                    out.add(
                        change(
                            "LOCATOR",
                            c,
                            b,
                            "Locator of " +
                                element(b) +
                                " changed on " +
                                label(page, "route"),
                            strong ? "HIGH" : "MEDIUM",
                            true,
                            true
                        )
                    );
                    continue;
                }
                boolean revealed = b.text("revealedBy") != null;
                boolean verified = succeeded && visible && !revealed;
                out.add(
                    change(
                        verified ? "REMOVED" : "UNCERTAIN",
                        null,
                        b,
                        verified
                            ? element(b) +
                                  " is no longer on " +
                                  label(page, "route")
                            : element(b) +
                                  " was not observed on " +
                                  label(page, "route") +
                                  " (not treated as removed)",
                        verified ? "MEDIUM" : "LOW",
                        verified,
                        verified
                    )
                );
            }
            for (Item a : appeared)
                out.add(
                    change(
                        "NEW",
                        a,
                        null,
                        "New " + element(a) + " on " + label(page, "route"),
                        "HIGH",
                        true,
                        false
                    )
                );
        }

        // --- endpoints --------------------------------------------------------------------------------------------
        Map<String, Item> endpointsAfter = byKind(after, Kind.ENDPOINT);
        for (Item a : endpointsAfter.values()) {
            Item b = before.get(id(Kind.ENDPOINT, a.key()));
            boolean external = Boolean.TRUE.equals(a.detail().get("external"));
            String name =
                a.text("method") + " " + a.text("host") + a.text("route");
            if (b == null) {
                out.add(
                    change(
                        external ? "INTEGRATION" : "NEW",
                        a,
                        null,
                        (external
                            ? "New call to an external service: "
                            : "New API endpoint: ") + name,
                        "HIGH",
                        true,
                        false
                    )
                );
            } else if (
                a.text("shape") != null &&
                b.text("shape") != null &&
                !a.fingerprint().equals(b.fingerprint())
            ) {
                out.add(
                    change(
                        external ? "INTEGRATION" : "API_CONTRACT",
                        a,
                        b,
                        "Response shape of " + name + " changed",
                        "HIGH",
                        true,
                        true
                    )
                );
            }
        }
        for (Item b : byKind(before, Kind.ENDPOINT).values()) {
            if (!endpointsAfter.containsKey(b.key())) out.add(
                change(
                    "UNCERTAIN",
                    null,
                    b,
                    b.text("method") +
                        " " +
                        b.text("host") +
                        b.text("route") +
                        " was not called in this exploration (not treated as removed)",
                    "LOW",
                    false,
                    false
                )
            );
        }

        // --- permissions ------------------------------------------------------------------------------------------
        for (Item a : accessAfter.values()) {
            Item b = before.get(id(Kind.ACCESS, a.key()));
            if (b != null && !a.fingerprint().equals(b.fingerprint())) out.add(
                change(
                    "PERMISSION",
                    a,
                    b,
                    "Access of role \"" +
                        a.text("role") +
                        "\" to " +
                        label(pagesAfter.get(a.pageKey()), "route") +
                        " changed from " +
                        b.text("access") +
                        " to " +
                        a.text("access"),
                    "HIGH",
                    true,
                    true
                )
            );
        }

        // --- navigation -------------------------------------------------------------------------------------------
        for (Item a : byKind(after, Kind.NAVIGATION).values()) {
            if (
                !before.containsKey(id(Kind.NAVIGATION, a.key())) &&
                pagesBefore.containsKey(a.pageKey())
            ) out.add(
                change(
                    "MODIFIED",
                    a,
                    null,
                    "New navigation link from " +
                        label(pagesAfter.get(a.pageKey()), "route") +
                        " to " +
                        a.text("target"),
                    "LOW",
                    true,
                    false
                )
            );
        }
        return out;
    }

    /** Same page, same kind, same role and the same normalized accessible name (or, unnamed, the same rules). */
    static boolean equivalent(Item before, Item candidate) {
        if (
            !Objects.equals(before.text("kind"), candidate.text("kind"))
        ) return false;
        String rb = before.text("role");
        String rc = candidate.text("role");
        if (rb != null && rc != null && !rb.equals(rc)) return false;
        String nb = before.text("name");
        String nc = candidate.text("name");
        if (!nb.isEmpty() || !nc.isEmpty()) return (
            nb.equals(nc) &&
            Objects.equals(
                before.detail().get("rules"),
                candidate.detail().get("rules")
            )
        );
        return (
            Objects.equals(
                before.detail().get("rules"),
                candidate.detail().get("rules")
            ) &&
            before.detail().get("rules") != null
        );
    }

    private static boolean visibleFor(
        Map<String, Item> access,
        String pageKey
    ) {
        boolean any = false;
        for (Item a : access.values()) {
            if (!pageKey.equals(a.pageKey())) continue;
            any = true;
            if (!"VISIBLE".equals(a.text("access"))) return false;
        }
        return any;
    }

    private static int status(Item page) {
        Object s = page.detail().get("status");
        return s instanceof Number n ? n.intValue() : 200;
    }

    private static String label(Item item, String field) {
        if (item == null) return "an unobserved page";
        String v = item.text(field);
        return v == null || v.isBlank() ? "(unnamed)" : v;
    }

    private static String element(Item e) {
        String name = e.text("name");
        return (
            e.text("kind").toLowerCase(java.util.Locale.ROOT) +
            (name == null || name.isEmpty() ? "" : " \"" + name + "\"")
        );
    }

    private static Change change(
        String classification,
        Item now,
        Item was,
        String summary,
        String confidence,
        boolean verified,
        boolean affects
    ) {
        Item ref = now != null ? now : was;
        String summaryText =
            summary.length() > 500 ? summary.substring(0, 500) : summary;
        return new Change(
            classification,
            ref.kind(),
            ref.key(),
            now == null ? null : now.refId(),
            was == null ? null : was.refId(),
            ref.moduleId(),
            summaryText,
            confidence,
            verified,
            affects,
            was == null ? null : was.detail(),
            now == null ? null : now.detail()
        );
    }

    private static Map<String, Item> index(Collection<Item> items) {
        Map<String, Item> m = new LinkedHashMap<>();
        for (Item i : items) m.put(id(i.kind(), i.key()), i);
        return m;
    }

    private static Map<String, Item> byKind(Map<String, Item> all, Kind kind) {
        Map<String, Item> m = new LinkedHashMap<>();
        for (Item i : all.values()) if (i.kind() == kind) m.put(i.key(), i);
        return m;
    }

    private static Map<String, List<Item>> group(Collection<Item> elements) {
        Map<String, List<Item>> m = new LinkedHashMap<>();
        for (Item e : elements)
            m.computeIfAbsent(e.pageKey(), k -> new ArrayList<>()).add(e);
        return m;
    }

    private static String id(Kind kind, String key) {
        return kind + ":" + key;
    }
}
