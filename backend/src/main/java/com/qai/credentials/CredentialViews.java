package com.qai.credentials;

import java.time.Instant;
import java.util.UUID;

/** Public shapes of the credentials module. None of them can carry a secret value except {@link RevealedSecret}. */
public final class CredentialViews {

    private CredentialViews() {}

    /** contract: credential.schema.json. {@code maskedSecret} is a display string such as "••••••••abcd". */
    public record CredentialView(
        UUID id,
        UUID projectId,
        UUID environmentId,
        String name,
        String kind,
        String provider,
        String username,
        String maskedSecret,
        int secretVersion,
        String status,
        String encryptionKeyId,
        Instant createdAt,
        Instant updatedAt,
        Instant rotatedAt,
        Instant revokedAt
    ) {}

    /** Only returned on the internal worker API, for a leased running job. */
    public record RevealedSecret(
        UUID credentialId,
        String kind,
        String username,
        String secret,
        int secretVersion
    ) {
        @Override
        public String toString() {
            return (
                "RevealedSecret[credentialId=" +
                credentialId +
                ", kind=" +
                kind +
                "]"
            );
        }
    }
}
