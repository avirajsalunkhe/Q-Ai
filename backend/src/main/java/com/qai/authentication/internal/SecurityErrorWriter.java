package com.qai.authentication.internal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.common.error.ErrorCode;
import com.qai.common.web.ApiError;
import com.qai.common.web.ApiErrors;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

/** Writes filter-level security rejections (401/403/429) in the same ApiError format as controllers. */
@Component
public class SecurityErrorWriter
    implements AuthenticationEntryPoint, AccessDeniedHandler
{

    private final ObjectMapper objectMapper;

    public SecurityErrorWriter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void commence(
        HttpServletRequest request,
        HttpServletResponse response,
        AuthenticationException ex
    ) throws IOException {
        response.setHeader("WWW-Authenticate", "Bearer");
        write(
            request,
            response,
            ErrorCode.UNAUTHENTICATED,
            "Missing, invalid or expired access token"
        );
    }

    @Override
    public void handle(
        HttpServletRequest request,
        HttpServletResponse response,
        AccessDeniedException ex
    ) throws IOException {
        write(request, response, ErrorCode.FORBIDDEN, "Access denied");
    }

    public void write(
        HttpServletRequest request,
        HttpServletResponse response,
        ErrorCode code,
        String detail
    ) throws IOException {
        ApiError body = ApiErrors.of(code, detail, request.getRequestURI());
        response.setStatus(body.status());
        response.setContentType(ApiError.MEDIA_TYPE);
        objectMapper.writeValue(response.getOutputStream(), body);
    }
}
