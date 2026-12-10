package com.qai.testrepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.qai.common.error.QaiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The repository path policy (mirrored by the automation engine's paths.ts). */
class ScriptPathsTest {

    @Test
    void classifiesTheRepositoryLayout() {
        assertThat(
            ScriptPaths.classify("ui/inventory/rendering.spec.ts")
        ).isEqualTo(new ScriptPaths.Classified("SPEC", "ui"));
        assertThat(
            ScriptPaths.classify(
                "api/inventory/products/endpoints.spec.ts"
            ).kind()
        ).isEqualTo("SPEC");
        assertThat(
            ScriptPaths.classify("test-data/ui/inventory/rendering.json")
        ).isEqualTo(new ScriptPaths.Classified("TEST_DATA", "ui"));
        assertThat(ScriptPaths.classify("fixtures/index.ts").kind()).isEqualTo(
            "FIXTURE"
        );
        assertThat(
            ScriptPaths.classify("helpers/locators.ts").kind()
        ).isEqualTo("HELPER");
        assertThat(
            ScriptPaths.classify("playwright.config.ts").kind()
        ).isEqualTo("CONFIG");
        // The framework files the automation engine writes (paths.ts TOP_FILES) are all accepted.
        assertThat(ScriptPaths.classify("package.json").kind()).isEqualTo(
            "CONFIG"
        );
        assertThat(ScriptPaths.classify("tsconfig.json").kind()).isEqualTo(
            "CONFIG"
        );
        assertThat(ScriptPaths.classify("readme.md").kind()).isEqualTo("DOC");
        assertThat(
            ScriptPaths.classify("manifests/manifest.json").kind()
        ).isEqualTo("MANIFEST");
        assertThat(
            ScriptPaths.classify("baselines/readme.md").kind()
        ).isEqualTo("DOC");
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "../etc/passwd",
            "/abs/x.spec.ts",
            "ui\\inventory\\a.spec.ts",
            "ui/inventory/../a.spec.ts",
            "ui/Inventory/a.spec.ts",
            "ui/a.spec.ts",
            "unknown/inventory/a.spec.ts",
            "fixtures/a.spec.ts",
            "fixtures/nested/a.ts",
            "baselines/ui/shot.png",
            "test-data/ui/a.json",
            ".env",
            "ui/inventory/.hidden.spec.ts",
            "",
        }
    )
    void rejectsEverythingElse(String path) {
        assertThatThrownBy(() -> ScriptPaths.classify(path)).isInstanceOf(
            QaiException.class
        );
    }

    @Test
    void directoriesAreLowercaseUnderscoreAndNeverEmpty() {
        assertThat(
            ScriptPaths.directoryOf("Inventory/Product-Details")
        ).isEqualTo("inventory/product_details");
        assertThat(ScriptPaths.directoryOf("Café Menü")).isEqualTo("cafe_menu");
        assertThat(ScriptPaths.directoryOf("  /  ")).isEqualTo("unassigned");
        assertThat(ScriptPaths.directoryOf(null)).isEqualTo("unassigned");
        assertThat(ScriptPaths.directoryOf("../../etc")).isEqualTo("etc");
        assertThat(ScriptPaths.directoryOf("x".repeat(100))).hasSize(64);
    }
}
