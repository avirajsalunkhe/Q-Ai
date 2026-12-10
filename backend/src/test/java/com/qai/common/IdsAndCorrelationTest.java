package com.qai.common;

import static org.assertj.core.api.Assertions.assertThat;

import com.qai.common.ids.Ids;
import com.qai.common.web.CorrelationId;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class IdsAndCorrelationTest {

    @Test
    void newIdsAreCanonicalVersion7AndUnique() {
        Set<UUID> seen = new HashSet<>();
        for (int i = 0; i < 10_000; i++) {
            UUID id = Ids.newId();
            assertThat(id.version()).isEqualTo(7);
            assertThat(id.variant()).isEqualTo(2);
            assertThat(Ids.isCanonical(id.toString())).isTrue();
            seen.add(id);
        }
        assertThat(seen).hasSize(10_000);
    }

    @Test
    void canonicalCheckRejectsUpperCaseAndGarbage() {
        assertThat(
            Ids.isCanonical("01936B1E-7A3C-7CC2-9B1E-0123456789AB")
        ).isFalse();
        assertThat(Ids.isCanonical("not-a-uuid")).isFalse();
        assertThat(Ids.isCanonical(null)).isFalse();
    }

    @Test
    void correlationIdsAreSanitized() {
        assertThat(CorrelationId.sanitize("client-abc-12345")).isEqualTo(
            "client-abc-12345"
        );
        assertThat(CorrelationId.sanitize("bad id with spaces")).startsWith(
            "qai-"
        );
        assertThat(CorrelationId.sanitize("short")).startsWith("qai-");
        assertThat(CorrelationId.sanitize("x".repeat(200))).startsWith("qai-");
        assertThat(CorrelationId.sanitize(null)).startsWith("qai-");
        assertThat(CorrelationId.isValid(CorrelationId.generate())).isTrue();
    }
}
