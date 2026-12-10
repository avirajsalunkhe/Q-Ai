package com.qai.credentials;

import com.qai.credentials.internal.EnvelopeCipher;
import java.nio.charset.StandardCharsets;
import org.springframework.stereotype.Service;

/**
 * Envelope encryption (vault keys) for small server-side secrets that are not project credentials, such as webhook
 * signing secrets. The associated data binds a sealed value to its owner, so it cannot be moved to another row.
 */
@Service
public class SecretSealer {

    /** A sealed value: ciphertext, wrapped data key and the vault key id. */
    public record Sealed(byte[] ciphertext, byte[] wrappedKey, String keyId) {}

    private final EnvelopeCipher cipher;

    public SecretSealer(EnvelopeCipher cipher) {
        this.cipher = cipher;
    }

    public Sealed seal(String plaintext, String associatedData) {
        EnvelopeCipher.Sealed s = cipher.seal(
            plaintext.getBytes(StandardCharsets.UTF_8),
            associatedData
        );
        return new Sealed(s.secretCiphertext(), s.wrappedDataKey(), s.keyId());
    }

    public String open(Sealed sealed, String associatedData) {
        return new String(
            cipher.open(
                sealed.ciphertext(),
                sealed.wrappedKey(),
                sealed.keyId(),
                associatedData
            ),
            StandardCharsets.UTF_8
        );
    }
}
