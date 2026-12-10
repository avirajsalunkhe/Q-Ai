package com.qai.credentials.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EnvelopeCipherTest {

    private static String randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private final String k1 = randomKey();
    private final EnvelopeCipher cipher = new EnvelopeCipher(
        "k1",
        k1,
        Map.of()
    );
    private final byte[] secret = "s3cr3t-value-for-tests".getBytes(
        StandardCharsets.UTF_8
    );

    @Test
    void roundTripAndCiphertextNeverContainsPlaintext() {
        EnvelopeCipher.Sealed sealed = cipher.seal(secret, "p1:c1:1");
        assertThat(sealed.keyId()).isEqualTo("k1");
        assertThat(
            new String(sealed.secretCiphertext(), StandardCharsets.ISO_8859_1)
        ).doesNotContain("s3cr3t");
        assertThat(
            cipher.open(
                sealed.secretCiphertext(),
                sealed.wrappedDataKey(),
                "k1",
                "p1:c1:1"
            )
        ).isEqualTo(secret);
    }

    @Test
    void sameSecretEncryptsDifferentlyEachTime() {
        EnvelopeCipher.Sealed a = cipher.seal(secret, "aad");
        EnvelopeCipher.Sealed b = cipher.seal(secret, "aad");
        assertThat(a.secretCiphertext()).isNotEqualTo(b.secretCiphertext());
        assertThat(a.wrappedDataKey()).isNotEqualTo(b.wrappedDataKey());
    }

    @Test
    void tamperedCiphertextOrKeyFailsAuthentication() {
        EnvelopeCipher.Sealed sealed = cipher.seal(secret, "aad");
        byte[] ct = sealed.secretCiphertext().clone();
        ct[ct.length - 1] ^= 1;
        assertThatThrownBy(() ->
            cipher.open(ct, sealed.wrappedDataKey(), "k1", "aad")
        ).isInstanceOf(EnvelopeCipher.VaultIntegrityException.class);
        byte[] wrapped = sealed.wrappedDataKey().clone();
        wrapped[20] ^= 1;
        assertThatThrownBy(() ->
            cipher.open(sealed.secretCiphertext(), wrapped, "k1", "aad")
        ).isInstanceOf(EnvelopeCipher.VaultIntegrityException.class);
    }

    @Test
    void ciphertextIsBoundToItsProjectAndCredential() {
        EnvelopeCipher.Sealed sealed = cipher.seal(
            secret,
            "qai:credential:v1:projectA:cred1:1"
        );
        assertThatThrownBy(() ->
            cipher.open(
                sealed.secretCiphertext(),
                sealed.wrappedDataKey(),
                "k1",
                "qai:credential:v1:projectB:cred1:1"
            )
        ).isInstanceOf(EnvelopeCipher.VaultIntegrityException.class);
    }

    @Test
    void wrongOrUnknownMasterKeyFails() {
        EnvelopeCipher.Sealed sealed = cipher.seal(secret, "aad");
        EnvelopeCipher other = new EnvelopeCipher("k1", randomKey(), Map.of());
        assertThatThrownBy(() ->
            other.open(
                sealed.secretCiphertext(),
                sealed.wrappedDataKey(),
                "k1",
                "aad"
            )
        ).isInstanceOf(EnvelopeCipher.VaultIntegrityException.class);
        assertThatThrownBy(() ->
            cipher.open(
                sealed.secretCiphertext(),
                sealed.wrappedDataKey(),
                "k9",
                "aad"
            )
        ).isInstanceOf(EnvelopeCipher.VaultIntegrityException.class);
    }

    @Test
    void previousKeysStillDecryptAfterRotation() {
        EnvelopeCipher.Sealed old = cipher.seal(secret, "aad");
        EnvelopeCipher rotated = new EnvelopeCipher(
            "k2",
            randomKey(),
            Map.of("k1", k1)
        );
        assertThat(
            rotated.open(
                old.secretCiphertext(),
                old.wrappedDataKey(),
                "k1",
                "aad"
            )
        ).isEqualTo(secret);
        assertThat(rotated.seal(secret, "aad").keyId()).isEqualTo("k2");
    }

    @Test
    void rejectsKeysThatAreNot256Bit() {
        String shortKey = Base64.getEncoder().encodeToString(new byte[16]);
        assertThatThrownBy(() ->
            new EnvelopeCipher("k1", shortKey, Map.of())
        ).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() ->
            new EnvelopeCipher("k1", "%%%", Map.of())
        ).isInstanceOf(IllegalStateException.class);
    }
}
