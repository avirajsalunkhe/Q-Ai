package com.qai.common.error;

import org.springframework.http.HttpStatus;

/** Stable, machine-readable error codes returned in {@code ApiError.code}. Never rename a published code. */
public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "Request validation failed"),
    MALFORMED_REQUEST(HttpStatus.BAD_REQUEST, "Malformed request"),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "Authentication required"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "Access denied"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "Resource not found"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed"),
    UNSUPPORTED_MEDIA_TYPE(
        HttpStatus.UNSUPPORTED_MEDIA_TYPE,
        "Unsupported media type"
    ),
    CONFLICT(HttpStatus.CONFLICT, "Conflict"),
    INVALID_STATE_TRANSITION(HttpStatus.CONFLICT, "Invalid state transition"),
    JOB_NOT_LEASABLE(HttpStatus.CONFLICT, "Job cannot be leased"),
    LEASE_NOT_HELD(HttpStatus.CONFLICT, "Lease not held by this worker"),
    PAYLOAD_TOO_LARGE(HttpStatus.PAYLOAD_TOO_LARGE, "Payload too large"),
    STORAGE_PATH_REJECTED(HttpStatus.BAD_REQUEST, "Storage path rejected"),
    STORAGE_CONFLICT(HttpStatus.CONFLICT, "Storage location already exists"),
    STORAGE_FAILURE(HttpStatus.INTERNAL_SERVER_ERROR, "Storage failure"),
    SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "Service unavailable"),
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "Invalid credentials"),
    TOO_MANY_REQUESTS(HttpStatus.TOO_MANY_REQUESTS, "Too many requests"),
    CSRF_REJECTED(HttpStatus.FORBIDDEN, "CSRF token missing or invalid"),
    URL_REJECTED(HttpStatus.BAD_REQUEST, "URL rejected by network policy"),
    PROJECT_ARCHIVED(HttpStatus.CONFLICT, "Project is archived"),
    AI_BUDGET_EXHAUSTED(HttpStatus.CONFLICT, "AI budget exhausted"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error");

    private final HttpStatus status;
    private final String title;

    ErrorCode(HttpStatus status, String title) {
        this.status = status;
        this.title = title;
    }

    public HttpStatus status() {
        return status;
    }

    public String title() {
        return title;
    }
}
