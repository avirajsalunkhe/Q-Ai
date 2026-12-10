package com.qai.credentials;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Credential vault keys ({@code qai.vault.*}). The master key (key-encryption key) is supplied from outside the
 * database (QAI_MASTER_KEY: base64 of 32 random bytes) and never stored with the data.
 *
 * @param masterKey current key-encryption key, base64; new secrets are always wrapped with it
 * @param keyId identifier stored with each secret ({@code encryption_key_id}), so keys can be rotated
 * @param previousKeys older keys by id, still accepted for decryption until all secrets are re-wrapped
 */
@Validated
@ConfigurationProperties("qai.vault")
public record VaultProperties(
    @NotBlank String masterKey,
    @NotBlank @Pattern(regexp = "^[A-Za-z0-9._-]{1,64}$") String keyId,
    Map<String, String> previousKeys
) {
    public VaultProperties {
        previousKeys =
            previousKeys == null ? Map.of() : Map.copyOf(previousKeys);
    }

    @Override
    public String toString() {
        return (
            "VaultProperties[keyId=" +
            keyId +
            ", previousKeys=" +
            previousKeys.keySet() +
            "]"
        );
    }
}
