package com.qai.authentication;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.common.error.ErrorCode;
import com.qai.common.web.ApiError;
import com.qai.common.web.ApiErrors;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates service-to-service calls to {@code /internal/**} with the shared token header. Uses a
 * constant-time comparison. The internal API is additionally never routed by the public Nginx proxy.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class InternalApiTokenFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Qai-Internal-Token";
    private static final Logger log = LoggerFactory.getLogger(
        InternalApiTokenFilter.class
    );

    private final byte[] expected;
    private final ObjectMapper objectMapper;

    public InternalApiTokenFilter(
        InternalApiProperties properties,
        ObjectMapper objectMapper
    ) {
        this.expected = properties.token().getBytes(StandardCharsets.UTF_8);
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/internal/");
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request,
        HttpServletResponse response,
        FilterChain chain
    ) throws ServletException, IOException {
        String provided = request.getHeader(HEADER);
        if (
            provided == null ||
            !MessageDigest.isEqual(
                expected,
                provided.getBytes(StandardCharsets.UTF_8)
            )
        ) {
            log.warn(
                "Rejected internal API call: path={} remote={}",
                request.getRequestURI(),
                request.getRemoteAddr()
            );
            ApiError body = ApiErrors.of(
                ErrorCode.UNAUTHENTICATED,
                "Missing or invalid internal service token",
                request.getRequestURI()
            );
            response.setStatus(body.status());
            response.setContentType(ApiError.MEDIA_TYPE);
            objectMapper.writeValue(response.getOutputStream(), body);
            return;
        }
        chain.doFilter(request, response);
    }
}
