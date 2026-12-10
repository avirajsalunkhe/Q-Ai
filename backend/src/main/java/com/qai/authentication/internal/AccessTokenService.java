package com.qai.authentication.internal;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.qai.authentication.AuthProperties;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Component;

/**
 * Short-lived HS256 access tokens. Claims: iss, sub (user id), sid (session id), iat, exp. Deliberately no
 * roles or permissions: those are resolved server-side on every request, so changes apply immediately.
 */
@Component
public class AccessTokenService {

    public static final String SESSION_CLAIM = "sid";

    public record IssuedToken(String value, Instant expiresAt) {}

    private final AuthProperties properties;
    private final JwtEncoder encoder;
    private final NimbusJwtDecoder decoder;

    public AccessTokenService(AuthProperties properties) {
        this.properties = properties;
        SecretKey key = new SecretKeySpec(
            properties.jwtSecret().getBytes(StandardCharsets.UTF_8),
            "HmacSHA256"
        );
        this.encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
        this.decoder = NimbusJwtDecoder.withSecretKey(key)
            .macAlgorithm(MacAlgorithm.HS256)
            .build();
        this.decoder.setJwtValidator(
            JwtValidators.createDefaultWithIssuer(properties.issuer())
        );
    }

    public IssuedToken issue(UUID userId, UUID sessionId, Instant now) {
        Instant expiresAt = now.plus(properties.accessTokenTtl());
        JwtClaimsSet claims = JwtClaimsSet.builder()
            .issuer(properties.issuer())
            .subject(userId.toString())
            .claim(SESSION_CLAIM, sessionId.toString())
            .issuedAt(now)
            .expiresAt(expiresAt)
            .build();
        String value = encoder
            .encode(
                JwtEncoderParameters.from(
                    JwsHeader.with(MacAlgorithm.HS256).build(),
                    claims
                )
            )
            .getTokenValue();
        return new IssuedToken(value, expiresAt);
    }

    public JwtDecoder decoder() {
        return decoder;
    }
}
