package com.qai.authentication.internal;

import com.qai.authentication.HttpSecurityProperties;
import com.qai.common.error.ErrorCode;
import com.qai.common.security.CurrentUser;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Per-client request limit on {@code /api/**}: keyed by user id when authenticated, otherwise by client IP.
 * Runs inside the security filter chain after authentication. Not a Spring bean on purpose (it would otherwise
 * also be registered as a plain servlet filter).
 */
public class ApiRateLimitFilter extends OncePerRequestFilter {

    private final RateLimiter limiter;
    private final HttpSecurityProperties properties;
    private final SecurityErrorWriter errors;

    public ApiRateLimitFilter(
        RateLimiter limiter,
        HttpSecurityProperties properties,
        SecurityErrorWriter errors
    ) {
        this.limiter = limiter;
        this.properties = properties;
        this.errors = errors;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return (
            !properties.rateLimitEnabled() ||
            !request.getRequestURI().startsWith("/api/")
        );
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request,
        HttpServletResponse response,
        FilterChain chain
    ) throws ServletException, IOException {
        String key = CurrentUser.get()
            .map(p -> "api-user:" + p.userId())
            .orElseGet(() -> "api-ip:" + request.getRemoteAddr());
        RateLimiter.Decision decision = limiter.tryAcquire(
            key,
            properties.requestsPerMinute(),
            Duration.ofMinutes(1)
        );
        if (!decision.allowed()) {
            response.setHeader(
                "Retry-After",
                Long.toString(decision.retryAfterSeconds())
            );
            errors.write(
                request,
                response,
                ErrorCode.TOO_MANY_REQUESTS,
                "Too many requests; try again later"
            );
            return;
        }
        chain.doFilter(request, response);
    }
}
