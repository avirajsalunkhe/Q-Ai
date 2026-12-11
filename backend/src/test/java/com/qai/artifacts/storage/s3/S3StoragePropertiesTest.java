package com.qai.artifacts.storage.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.qai.artifacts.storage.StorageArea;
import org.junit.jupiter.api.Test;

class S3StoragePropertiesTest {

    private static S3StorageProperties props(String prefix) {
        return new S3StorageProperties(
            "b",
            null,
            null,
            null,
            prefix,
            null,
            null
        );
    }

    @Test
    void defaultsAndPrefixNormalization() {
        S3StorageProperties p = props(null);
        assertThat(p.region()).isEqualTo("us-east-1");
        assertThat(p.pathStyle()).isFalse();
        assertThat(p.prefix()).isEmpty();
        assertThat(props("  ").prefix()).isEmpty();
        assertThat(props("/qai/prod/").prefix()).isEqualTo("qai/prod/");
        assertThat(props("qai").prefix()).isEqualTo("qai/");
    }

    @Test
    void rejectsUnsafePrefixes() {
        for (String bad : new String[] { "a/../b", "a//b", "a b", "a\\b" }) {
            assertThatThrownBy(() -> props(bad))
                .as(bad)
                .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void onlyImmutableObjectAreasGoToTheBucket() {
        assertThat(S3StorageService.OBJECT_AREAS).containsExactlyInAnyOrder(
            StorageArea.EVIDENCE,
            StorageArea.EXECUTION_ARTIFACTS,
            StorageArea.REPORTS,
            StorageArea.MANIFESTS
        );
    }
}
