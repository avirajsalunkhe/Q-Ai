package com.qai.credentials;

import static org.assertj.core.api.Assertions.assertThat;

import com.qai.common.security.SecureTokens;
import org.junit.jupiter.api.Test;

class CredentialMaskingTest {

    @Test
    void hintsOnlyForLongTokenLikeSecrets() {
        assertThat(
            CredentialService.hint("API_KEY", "sk-test-0123456789abcdef")
        ).isEqualTo("cdef");
        assertThat(CredentialService.hint("API_KEY", "short")).isNull();
        assertThat(
            CredentialService.hint(
                "USERNAME_PASSWORD",
                "a-very-long-password-123"
            )
        ).isNull();
        assertThat(
            CredentialService.hint("TOTP_SEED", "JBSWY3DPEHPK3PXPJBSWY3DP")
        ).isNull();
        assertThat(
            CredentialService.hint(
                "STORAGE_STATE",
                "{\"cookies\":[],\"origins\":[]}"
            )
        ).isNull();
    }

    @Test
    void maskNeverRevealsMoreThanTheHint() {
        assertThat(CredentialService.mask(null)).isEqualTo("••••••••");
        assertThat(CredentialService.mask("cdef")).isEqualTo("••••••••cdef");
    }

    @Test
    void secureTokensAreRandomUrlSafeAndHashedDeterministically() {
        String a = SecureTokens.generate();
        String b = SecureTokens.generate();
        assertThat(a).hasSize(43).matches("^[A-Za-z0-9_-]+$").isNotEqualTo(b);
        assertThat(SecureTokens.sha256Hex(a))
            .hasSize(64)
            .isEqualTo(SecureTokens.sha256Hex(a))
            .isNotEqualTo(SecureTokens.sha256Hex(b));
        assertThat(SecureTokens.constantTimeEquals(a, a)).isTrue();
        assertThat(SecureTokens.constantTimeEquals(a, b)).isFalse();
        assertThat(SecureTokens.constantTimeEquals(null, a)).isFalse();
    }
}
