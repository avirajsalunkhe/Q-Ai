package com.qai.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class EvidenceRedactorTest {

    @Test
    void redactsSecrets() {
        String jwt =
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTYifQ.c2lnbmF0dXJlLXZhbHVl"; // secret-scan:allow synthetic
        String out = EvidenceRedactor.redact(
            "Authorization: Bearer abcdefghijklmnop token=" +
                jwt +
                " <input value=x> password=hunter22 " + // secret-scan:allow synthetic
                "https://admin:pw123@internal.example/x"
        );
        assertThat(out)
            .doesNotContain("abcdefghijklmnop")
            .doesNotContain(jwt)
            .doesNotContain("hunter22")
            .doesNotContain("pw123")
            .contains("Bearer [REDACTED]");
    }

    @Test
    void redactsPersonalData() {
        String out = EvidenceRedactor.redact(
            "Contact jane.doe@example.com, card 4111 1111 1111 1111, account 123456789012, " +
                "IBAN DE89 3704 0044 0532 0130 00, phone +1 415-555-0132"
        );
        assertThat(out)
            .doesNotContain("jane.doe@example.com")
            .doesNotContain("4111 1111")
            .doesNotContain("123456789012")
            .doesNotContain("DE89")
            .doesNotContain("555-0132")
            .contains("[EMAIL]");
    }

    @Test
    void keepsOrdinaryText() {
        String text =
            "Products (12) updated 2026-12-10 on page 3 of 7, version 1.4.2";
        assertThat(EvidenceRedactor.redact(text)).isEqualTo(text);
    }
}
