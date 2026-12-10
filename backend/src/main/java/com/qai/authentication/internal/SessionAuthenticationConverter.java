package com.qai.authentication.internal;

import com.qai.authentication.AuthService;
import com.qai.authorization.AuthorizationService;
import com.qai.common.security.QaiPrincipal;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.stereotype.Component;

/**
 * Turns a signature-verified access token into a {@link QaiPrincipal}, after checking that its session is still
 * active. Logout, session revocation, password changes and deactivation therefore take effect on the next
 * request instead of when the token expires.
 */
@Component
public class SessionAuthenticationConverter
    implements Converter<Jwt, AbstractAuthenticationToken>
{

    private final AuthService auth;
    private final AuthorizationService authorization;

    public SessionAuthenticationConverter(
        AuthService auth,
        AuthorizationService authorization
    ) {
        this.auth = auth;
        this.authorization = authorization;
    }

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        UUID userId;
        UUID sessionId;
        try {
            userId = UUID.fromString(jwt.getSubject());
            sessionId = UUID.fromString(
                jwt.getClaimAsString(AccessTokenService.SESSION_CLAIM)
            );
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new InvalidBearerTokenException("Malformed access token");
        }
        if (!auth.isSessionActive(sessionId, userId)) {
            throw new InvalidBearerTokenException("Session expired or revoked");
        }
        Set<String> roles = authorization.globalRoles(userId);
        QaiPrincipal principal = new QaiPrincipal(userId, sessionId, roles);
        List<SimpleGrantedAuthority> authorities = roles
            .stream()
            .map(r -> new SimpleGrantedAuthority("ROLE_" + r))
            .toList();
        return new UsernamePasswordAuthenticationToken(
            principal,
            jwt,
            authorities
        );
    }
}
