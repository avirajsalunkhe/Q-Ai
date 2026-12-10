package com.qai.authentication;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * HTTP-level protection ({@code qai.security.http.*}).
 *
 * @param allowedOrigins browser origins allowed by CORS (empty = same-origin only, the default behind Nginx)
 * @param rateLimitEnabled per-client request rate limiting on /api (Redis fixed window; fails open if Redis is down)
 * @param requestsPerMinute limit per authenticated user, or per client IP when anonymous
 */
@Validated
@ConfigurationProperties("qai.security.http")
public record HttpSecurityProperties(
    @NotNull List<String> allowedOrigins,
    boolean rateLimitEnabled,
    @Min(1) int requestsPerMinute
) {
    public HttpSecurityProperties {
        allowedOrigins =
            allowedOrigins == null
                ? List.of()
                : allowedOrigins
                      .stream()
                      .map(String::trim)
                      .filter(s -> !s.isEmpty())
                      .toList();
    }
}
