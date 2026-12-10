package com.qai.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EventSanitizerTest {

    @Test
    void redactsValuesUnderSensitiveKeysAtAnyDepth() {
        Map<String, Object> out = EventSanitizer.metadata(
            Map.of(
                "password",
                "hunter2",
                "apiKey",
                "abc",
                "request",
                Map.of(
                    "Authorization",
                    "Basic xyz",
                    "Cookie",
                    "sid=1",
                    "url",
                    "https://app.test/a"
                ),
                "sessionId",
                "s-1",
                "reasoning",
                "I think the button is...",
                "requestBody",
                "{\"card\":\"4111\"}"
            )
        );
        assertThat(out.get("password")).isEqualTo(EventSanitizer.REDACTED);
        assertThat(out.get("apiKey")).isEqualTo(EventSanitizer.REDACTED);
        assertThat(out.get("sessionId")).isEqualTo(EventSanitizer.REDACTED);
        assertThat(out.get("reasoning")).isEqualTo(EventSanitizer.REDACTED);
        assertThat(out.get("requestBody")).isEqualTo(EventSanitizer.REDACTED);
        @SuppressWarnings("unchecked")
        Map<String, Object> request = (Map<String, Object>) out.get("request");
        assertThat(request.get("Authorization")).isEqualTo(
            EventSanitizer.REDACTED
        );
        assertThat(request.get("Cookie")).isEqualTo(EventSanitizer.REDACTED);
        assertThat(request.get("url")).isEqualTo("https://app.test/a");
    }

    @Test
    void keepsTestCountsWhoseNamesStartWithPass() {
        Map<String, Object> out = EventSanitizer.metadata(
            Map.of("passed", 19, "passRate", 95, "password", "x", "passwd", "y", "pass", "z", "passphrase", "w")
        );
        assertThat(out.get("passed")).isEqualTo(19);
        assertThat(out.get("passRate")).isEqualTo(95);
        assertThat(out.get("password")).isEqualTo(EventSanitizer.REDACTED);
        assertThat(out.get("passwd")).isEqualTo(EventSanitizer.REDACTED);
        assertThat(out.get("pass")).isEqualTo(EventSanitizer.REDACTED);
        assertThat(out.get("passphrase")).isEqualTo(EventSanitizer.REDACTED);
    }

    @Test
    void keepsTokenCountsAndIdsThatAreNotSecrets() {
        Map<String, Object> out = EventSanitizer.metadata(
            Map.of(
                "totalTokens",
                1200,
                "max_tokens",
                4000,
                "tokenCount",
                7,
                "authProfileId",
                "p-1",
                "token",
                5
            )
        );
        assertThat(out.get("totalTokens")).isEqualTo(1200);
        assertThat(out.get("max_tokens")).isEqualTo(4000);
        assertThat(out.get("tokenCount")).isEqualTo(7);
        assertThat(out.get("authProfileId")).isEqualTo("p-1");
        // A bare "token" is a secret even when numeric.
        assertThat(out.get("token")).isEqualTo(EventSanitizer.REDACTED);
    }

    @Test
    void scrubsSecretPatternsInsideFreeText() {
        String jwt =
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyIn0.c2lnbmF0dXJlLXZhbHVl"; // secret-scan:allow (synthetic redaction fixture)
        String msg = EventSanitizer.message(
            "called with Bearer abcdefghijkl123 and " +
                jwt +
                " key sk-ABCDEFGHIJKLMNOP aws AKIAABCDEFGHIJKLMNOP " + // secret-scan:allow (synthetic redaction fixture)
                "at https://bob:pa55w0rd@host.test/x?password=letmein&page=2"
        );
        assertThat(msg)
            .doesNotContain("abcdefghijkl123")
            .doesNotContain(jwt)
            .doesNotContain("sk-ABCDEFGHIJKLMNOP")
            .doesNotContain("AKIAABCDEFGHIJKLMNOP") // secret-scan:allow (synthetic redaction fixture)
            .doesNotContain("pa55w0rd")
            .doesNotContain("letmein")
            .contains("page=2")
            .contains("Bearer " + EventSanitizer.REDACTED);
    }

    @Test
    void boundsDepthKeysListsAndStrings() {
        Map<String, Object> deep = new LinkedHashMap<>();
        Map<String, Object> cur = deep;
        for (int i = 0; i < 10; i++) {
            Map<String, Object> next = new LinkedHashMap<>();
            cur.put("level" + i, next);
            cur = next;
        }
        Map<String, Object> many = new LinkedHashMap<>();
        for (int i = 0; i < 80; i++) {
            many.put("k" + i, i);
        }
        List<Integer> list = new ArrayList<>();
        for (int i = 0; i < 70; i++) {
            list.add(i);
        }
        Map<String, Object> out = EventSanitizer.metadata(
            Map.of(
                "deep",
                deep,
                "many",
                many,
                "list",
                list,
                "long",
                "x".repeat(5000)
            )
        );
        assertThat(out.toString()).contains("[TRUNCATED]");
        @SuppressWarnings("unchecked")
        Map<String, Object> manyOut = (Map<String, Object>) out.get("many");
        assertThat(manyOut)
            .containsKey("_truncatedKeys")
            .hasSize(EventSanitizer.MAX_KEYS + 1);
        assertThat((List<?>) out.get("list")).hasSize(
            EventSanitizer.MAX_ITEMS + 1
        );
        assertThat(((String) out.get("long")).length()).isEqualTo(
            EventSanitizer.MAX_STRING
        );
        assertThat(EventSanitizer.message("y".repeat(3000))).hasSize(
            EventSanitizer.MAX_MESSAGE
        );
    }

    @Test
    void handlesNullAndEmptyInput() {
        assertThat(EventSanitizer.metadata(null)).isEmpty();
        assertThat(EventSanitizer.metadata(Map.of())).isEmpty();
        assertThat(EventSanitizer.message(null)).isEmpty();
    }

    @Test
    void mapsJobTypesToStages() {
        assertThat(EventStage.forJobType("exploration.run")).isEqualTo(
            EventStage.EXPLORATION
        );
        assertThat(EventStage.forJobType("execution.run")).isEqualTo(
            EventStage.EXECUTION
        );
        assertThat(EventStage.forJobType("generation.design")).isEqualTo(
            EventStage.TEST_DESIGN
        );
        assertThat(EventStage.forJobType("system.echo")).isEqualTo(
            EventStage.SYSTEM
        );
        assertThat(EventStage.forJobType(null)).isEqualTo(EventStage.SYSTEM);
    }
}
