package com.qai.credentials.internal;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Envelope encryption with AES-256-GCM (authenticated encryption):
 * <ol>
 *   <li>a fresh random 256-bit data key encrypts the secret;
 *   <li>the data key is encrypted ("wrapped") with the master key identified by {@code keyId}.
 * </ol>
 * Both encryptions bind associated data (project id, credential id, secret version), so a ciphertext copied to
 * another credential or project fails authentication instead of decrypting. Layout of each blob:
 * {@code [1 byte format=1][12 byte IV][ciphertext+16 byte tag]}. Plaintext buffers are wiped after use where
 * the API allows it.
 */
public final class EnvelopeCipher {

    /** Encrypted secret plus its wrapped data key. */
    public record Sealed(
        byte[] secretCiphertext,
        byte[] wrappedDataKey,
        String keyId
    ) {}

    private static final byte FORMAT = 1;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String currentKeyId;
    private final Map<String, SecretKey> keys = new HashMap<>();

    public EnvelopeCipher(
        String currentKeyId,
        String currentKeyBase64,
        Map<String, String> previousKeysBase64
    ) {
        this.currentKeyId = currentKeyId;
        keys.put(currentKeyId, decodeKey(currentKeyId, currentKeyBase64));
        previousKeysBase64.forEach((id, value) ->
            keys.putIfAbsent(id, decodeKey(id, value))
        );
    }

    public String currentKeyId() {
        return currentKeyId;
    }

    public Sealed seal(byte[] plaintext, String associatedData) {
        byte[] dataKey = new byte[32];
        RANDOM.nextBytes(dataKey);
        try {
            byte[] aad = associatedData.getBytes(StandardCharsets.UTF_8);
            byte[] secret = encrypt(
                new SecretKeySpec(dataKey, "AES"),
                plaintext,
                aad
            );
            byte[] wrapped = encrypt(
                keys.get(currentKeyId),
                dataKey,
                wrapAad(currentKeyId, aad)
            );
            return new Sealed(secret, wrapped, currentKeyId);
        } finally {
            Arrays.fill(dataKey, (byte) 0);
        }
    }

    /** Decrypts; throws {@link VaultIntegrityException} if the key is unknown or any data was tampered with. */
    public byte[] open(
        byte[] secretCiphertext,
        byte[] wrappedDataKey,
        String keyId,
        String associatedData
    ) {
        SecretKey master = keys.get(keyId);
        if (master == null) {
            throw new VaultIntegrityException("Unknown vault key id " + keyId);
        }
        byte[] aad = associatedData.getBytes(StandardCharsets.UTF_8);
        byte[] dataKey = decrypt(master, wrappedDataKey, wrapAad(keyId, aad));
        try {
            return decrypt(
                new SecretKeySpec(dataKey, "AES"),
                secretCiphertext,
                aad
            );
        } finally {
            Arrays.fill(dataKey, (byte) 0);
        }
    }

    private static byte[] wrapAad(String keyId, byte[] aad) {
        byte[] prefix = ("qai-kek:" + keyId + ":").getBytes(
            StandardCharsets.UTF_8
        );
        return ByteBuffer.allocate(prefix.length + aad.length)
            .put(prefix)
            .put(aad)
            .array();
    }

    private static byte[] encrypt(SecretKey key, byte[] plaintext, byte[] aad) {
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                Cipher.ENCRYPT_MODE,
                key,
                new GCMParameterSpec(TAG_BITS, iv)
            );
            cipher.updateAAD(aad);
            byte[] ct = cipher.doFinal(plaintext);
            return ByteBuffer.allocate(1 + IV_BYTES + ct.length)
                .put(FORMAT)
                .put(iv)
                .put(ct)
                .array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM encryption failed", e);
        }
    }

    private static byte[] decrypt(SecretKey key, byte[] blob, byte[] aad) {
        if (
            blob == null ||
            blob.length < 1 + IV_BYTES + TAG_BITS / 8 ||
            blob[0] != FORMAT
        ) {
            throw new VaultIntegrityException("Malformed ciphertext");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                new GCMParameterSpec(TAG_BITS, blob, 1, IV_BYTES)
            );
            cipher.updateAAD(aad);
            return cipher.doFinal(
                blob,
                1 + IV_BYTES,
                blob.length - 1 - IV_BYTES
            );
        } catch (javax.crypto.AEADBadTagException e) {
            throw new VaultIntegrityException(
                "Ciphertext failed authentication (tampered, wrong key or wrong binding)"
            );
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM decryption failed", e);
        }
    }

    private static SecretKey decodeKey(String id, String base64) {
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(base64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                "Vault key " + id + " is not valid base64"
            );
        }
        if (raw.length != 32) {
            throw new IllegalStateException(
                "Vault key " +
                    id +
                    " must be 32 bytes (AES-256), got " +
                    raw.length
            );
        }
        return new SecretKeySpec(raw, "AES");
    }

    /** Integrity failure: never includes secret material. */
    public static final class VaultIntegrityException extends RuntimeException {

        public VaultIntegrityException(String message) {
            super(message);
        }
    }
}
