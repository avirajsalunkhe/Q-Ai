package com.qai.common.web;

import com.qai.common.error.ErrorCode;
import java.time.Instant;
import java.util.List;

/** Factory for {@link ApiError} bodies so controllers, filters and the exception handler render errors identically. */
public final class ApiErrors {

    private static final String TYPE_BASE =
        "https://docs.q-ai.internal/errors/";

    private ApiErrors() {}

    public static ApiError of(ErrorCode code, String detail, String path) {
        return of(code, detail, path, List.of());
    }

    public static ApiError of(
        ErrorCode code,
        String detail,
        String path,
        List<ApiError.FieldError> fieldErrors
    ) {
        return new ApiError(
            TYPE_BASE + code.name().toLowerCase().replace('_', '-'),
            code.title(),
            code.status().value(),
            detail,
            path,
            code.name(),
            CorrelationId.current(),
            Instant.now(),
            fieldErrors
        );
    }
}
