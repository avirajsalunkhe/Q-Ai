package com.qai.common.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;

/**
 * Standard error body (contract: packages/contracts/schemas/v1/api-error.schema.json). RFC 9457 problem-details
 * fields plus Q-AI's stable {@code code} and {@code correlationId}.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record ApiError(
    String type,
    String title,
    int status,
    String detail,
    String instance,
    String code,
    String correlationId,
    Instant timestamp,
    List<FieldError> fieldErrors
) {
    public static final String MEDIA_TYPE = "application/problem+json";

    public record FieldError(String field, String message) {}
}
