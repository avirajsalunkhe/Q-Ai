package com.qai.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import com.qai.discovery.ChangeClassifier.Change;
import com.qai.discovery.ChangeClassifier.Item;
import com.qai.discovery.ChangeClassifier.Kind;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Change classification between two snapshots: dynamic values, locator changes, missing evidence, contracts. */
class ChangeClassifierTest {

    private static final String PAGE = "p".repeat(64);

    private static Item page(String title, String dom, int status) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("route", "/inventory");
        d.put("title", ChangeClassifier.normalize(title));
        d.put("headings", "");
        d.put("domSignature", dom);
        d.put("status", status);
        return new Item(Kind.PAGE, PAGE, "page-1", "m1", PAGE, RouteKeys.sha256(dom + "|" + d.get("title") + "|"), d);
    }

    private static Item element(String key, String ref, String name, String locator, Map<String, Object> rules) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("kind", "BUTTON");
        d.put("role", "button");
        d.put("name", ChangeClassifier.normalize(name));
        d.put("locator", locator);
        if (rules != null) d.put("rules", rules);
        return new Item(Kind.ELEMENT, key, ref, "m1", PAGE, RouteKeys.sha256(d.get("name") + "|" + rules), d);
    }

    private static Item access(String value) {
        return new Item(Kind.ACCESS, "a".repeat(64), "page-1", null, PAGE, RouteKeys.sha256(value), Map.of("role", "", "access", value));
    }

    private static Item endpoint(String shape, boolean external) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("method", "GET");
        d.put("host", external ? "pay.example.net" : "app.example.com");
        d.put("route", "/api/items");
        d.put("shape", shape);
        d.put("external", external);
        return new Item(Kind.ENDPOINT, "e".repeat(64), "ep-1", null, null, shape, d);
    }

    @Test
    void dynamicValuesAreNormalizedAway() {
        assertThat(ChangeClassifier.normalize("Order 1234 placed 2026-12-11T10:00:00Z by 550e8400-e29b-41d4-a716-446655440000"))
            .isEqualTo(ChangeClassifier.normalize("Order 98 placed 2027-01-02T08:30:12Z by 6fa459ea-ee8a-3ca4-894e-db77e160355e"));
        assertThat(ChangeClassifier.normalize("  Cart   (3)  ")).isEqualTo("Cart ({n})");
    }

    @Test
    void identicalSnapshotsProduceNoChanges() {
        List<Item> snap = List.of(page("Inventory 12 items", "d1", 200), access("VISIBLE"), element("k1", "el-1", "Save", "getByRole('button', { name: 'Save' })", null));
        List<Item> again = List.of(page("Inventory 13 items", "d1", 200), access("VISIBLE"), element("k1", "el-1", "Save", "getByRole('button', { name: 'Save' })", null));
        assertThat(ChangeClassifier.compare(snap, again, true)).isEmpty();
    }

    @Test
    void replacedElementWithSameSemanticsIsALocatorChange() {
        List<Item> before = List.of(page("Inventory", "d1", 200), access("VISIBLE"), element("k1", "el-old", "Save", "#save", null));
        List<Item> after = List.of(page("Inventory", "d1", 200), access("VISIBLE"), element("k2", "el-new", "Save", "[data-test=save]", null));
        List<Change> changes = ChangeClassifier.compare(before, after, true);
        assertThat(changes).hasSize(1);
        Change c = changes.get(0);
        assertThat(c.classification()).isEqualTo("LOCATOR");
        assertThat(c.confidence()).isEqualTo("HIGH");
        assertThat(c.previousRefId()).isEqualTo("el-old");
        assertThat(c.refId()).isEqualTo("el-new");
        assertThat(c.affectsScripts()).isTrue();
    }

    @Test
    void missingEvidenceIsNeverARemoval() {
        // The page was not observed at all: uncertain, not removed.
        List<Change> unobserved = ChangeClassifier.compare(
            List.of(page("Inventory", "d1", 200), element("k1", "el-1", "Save", "#save", null)),
            List.of(),
            true
        );
        assertThat(unobserved).extracting(Change::classification).containsExactly("UNCERTAIN");
        assertThat(unobserved.get(0).affectsScripts()).isFalse();
        // The page was observed, but the exploration did not fully succeed: the element is uncertain.
        List<Change> partial = ChangeClassifier.compare(
            List.of(page("Inventory", "d1", 200), access("VISIBLE"), element("k1", "el-1", "Save", "#save", null)),
            List.of(page("Inventory", "d1", 200), access("VISIBLE")),
            false
        );
        assertThat(partial).extracting(Change::classification).containsExactly("UNCERTAIN");
        // Observed, visible, fully successful exploration and nothing equivalent appeared: a verified removal.
        List<Change> removed = ChangeClassifier.compare(
            List.of(page("Inventory", "d1", 200), access("VISIBLE"), element("k1", "el-1", "Save", "#save", null)),
            List.of(page("Inventory", "d1", 200), access("VISIBLE")),
            true
        );
        assertThat(removed).extracting(Change::classification).containsExactly("REMOVED");
        assertThat(removed.get(0).verified()).isTrue();
    }

    @Test
    void pageStatusDrivesRemovalAndPermission() {
        assertThat(ChangeClassifier.compare(List.of(page("Inventory", "d1", 200)), List.of(page("Not found", "d9", 404)), true))
            .extracting(Change::classification)
            .containsExactly("REMOVED");
        assertThat(ChangeClassifier.compare(List.of(page("Inventory", "d1", 200)), List.of(page("Inventory", "d1", 403)), true))
            .extracting(Change::classification)
            .containsExactly("PERMISSION");
        assertThat(
            ChangeClassifier.compare(List.of(page("Inventory", "d1", 200), access("VISIBLE")), List.of(page("Inventory", "d1", 200), access("DENIED")), true)
        )
            .extracting(Change::classification)
            .containsExactly("PERMISSION");
    }

    @Test
    void unavailablePagesAreUncertainAndNeverRegenerated() {
        for (int status : new int[] { 500, 503, 429 }) {
            List<Change> changes = ChangeClassifier.compare(
                List.of(page("Inventory", "d1", 200)),
                List.of(page("Service unavailable", "d9", status)),
                true
            );
            assertThat(changes).extracting(Change::classification).containsExactly("UNCERTAIN");
            assertThat(changes).extracting(Change::affectsScripts).containsExactly(false);
        }
    }

    @Test
    void rulesContractsAndIntegrationsAreClassified() {
        List<Change> rules = ChangeClassifier.compare(
            List.of(page("Inventory", "d1", 200), element("k1", "el-1", "Quantity", "#qty", Map.of("max", "10"))),
            List.of(page("Inventory", "d1", 200), element("k1", "el-1", "Quantity", "#qty", Map.of("max", "20"))),
            true
        );
        assertThat(rules).extracting(Change::classification).containsExactly("BUSINESS_RULE");
        assertThat(ChangeClassifier.compare(List.of(endpoint("s1", false)), List.of(endpoint("s2", false)), true))
            .extracting(Change::classification)
            .containsExactly("API_CONTRACT");
        assertThat(ChangeClassifier.compare(List.of(endpoint("s1", true)), List.of(endpoint("s2", true)), true))
            .extracting(Change::classification)
            .containsExactly("INTEGRATION");
        List<Change> missingCall = ChangeClassifier.compare(List.of(endpoint("s1", false)), List.of(), true);
        assertThat(missingCall).extracting(Change::classification).containsExactly("UNCERTAIN");
    }

    @Test
    void structureChangeIsModifiedAndScreenshotOnlyIsVisual() {
        assertThat(ChangeClassifier.compare(List.of(page("Inventory", "d1", 200)), List.of(page("Inventory", "d2", 200)), true))
            .extracting(Change::classification)
            .containsExactly("MODIFIED");
        Item a = page("Inventory", "d1", 200);
        Item b = page("Inventory", "d1", 200);
        a.detail().put("screenshot", "x");
        b.detail().put("screenshot", "y");
        List<Change> visual = ChangeClassifier.compare(List.of(a), List.of(b), true);
        assertThat(visual).extracting(Change::classification).containsExactly("VISUAL");
        assertThat(visual.get(0).affectsScripts()).isFalse();
    }
}
