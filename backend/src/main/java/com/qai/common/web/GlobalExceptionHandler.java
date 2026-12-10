package com.qai.common.web;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.error.RateLimitedException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Central exception handling: every error leaves the API as an {@link ApiError} with a stable code and the
 * correlation id. Unexpected exceptions are logged with their stack trace but never leak details to the client.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(
        GlobalExceptionHandler.class
    );
    private static final MediaType PROBLEM_JSON = MediaType.parseMediaType(
        ApiError.MEDIA_TYPE
    );

    @ExceptionHandler(QaiException.class)
    ResponseEntity<ApiError> handleQai(
        QaiException ex,
        HttpServletRequest request
    ) {
        if (ex.code().status().is5xxServerError()) {
            log.error("Request failed: {}", ex.getMessage(), ex);
        } else {
            log.info(
                "Request rejected: code={} detail={}",
                ex.code(),
                ex.getMessage()
            );
        }
        return respond(
            ApiErrors.of(ex.code(), ex.getMessage(), request.getRequestURI())
        );
    }

    @ExceptionHandler(RateLimitedException.class)
    ResponseEntity<ApiError> handleRateLimited(
        RateLimitedException ex,
        HttpServletRequest request
    ) {
        ApiError body = ApiErrors.of(
            ex.code(),
            ex.getMessage(),
            request.getRequestURI()
        );
        return ResponseEntity.status(body.status())
            .header("Retry-After", Long.toString(ex.retryAfterSeconds()))
            .contentType(PROBLEM_JSON)
            .body(body);
    }

    /** Method security (@PreAuthorize) and explicit denials. */
    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<ApiError> handleAccessDenied(
        AccessDeniedException ex,
        HttpServletRequest request
    ) {
        log.info("Access denied: path={}", request.getRequestURI());
        return respond(
            ApiErrors.of(
                ErrorCode.FORBIDDEN,
                "Access denied",
                request.getRequestURI()
            )
        );
    }

    @ExceptionHandler(AuthenticationException.class)
    ResponseEntity<ApiError> handleAuthentication(
        AuthenticationException ex,
        HttpServletRequest request
    ) {
        return respond(
            ApiErrors.of(
                ErrorCode.UNAUTHENTICATED,
                "Authentication required",
                request.getRequestURI()
            )
        );
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ApiError> handleBodyValidation(
        MethodArgumentNotValidException ex,
        HttpServletRequest request
    ) {
        List<ApiError.FieldError> fields = ex
            .getBindingResult()
            .getFieldErrors()
            .stream()
            .map(f ->
                new ApiError.FieldError(f.getField(), f.getDefaultMessage())
            )
            .toList();
        return respond(
            ApiErrors.of(
                ErrorCode.VALIDATION_FAILED,
                "One or more fields are invalid",
                request.getRequestURI(),
                fields
            )
        );
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    ResponseEntity<ApiError> handleParameterValidation(
        HandlerMethodValidationException ex,
        HttpServletRequest request
    ) {
        List<ApiError.FieldError> fields = ex
            .getParameterValidationResults()
            .stream()
            .flatMap(r ->
                r
                    .getResolvableErrors()
                    .stream()
                    .map(e ->
                        new ApiError.FieldError(
                            r.getMethodParameter().getParameterName(),
                            e.getDefaultMessage()
                        )
                    )
            )
            .toList();
        return respond(
            ApiErrors.of(
                ErrorCode.VALIDATION_FAILED,
                "One or more parameters are invalid",
                request.getRequestURI(),
                fields
            )
        );
    }

    @ExceptionHandler(ConstraintViolationException.class)
    ResponseEntity<ApiError> handleConstraint(
        ConstraintViolationException ex,
        HttpServletRequest request
    ) {
        List<ApiError.FieldError> fields = ex
            .getConstraintViolations()
            .stream()
            .map(v ->
                new ApiError.FieldError(
                    v.getPropertyPath().toString(),
                    v.getMessage()
                )
            )
            .toList();
        return respond(
            ApiErrors.of(
                ErrorCode.VALIDATION_FAILED,
                "One or more values are invalid",
                request.getRequestURI(),
                fields
            )
        );
    }

    @ExceptionHandler({
        HttpMessageNotReadableException.class,
        MissingRequestHeaderException.class,
        MethodArgumentTypeMismatchException.class,
    })
    ResponseEntity<ApiError> handleMalformed(
        Exception ex,
        HttpServletRequest request
    ) {
        String detail =
            ex instanceof MissingRequestHeaderException m
                ? "Missing required header " + m.getHeaderName()
                : ex instanceof MethodArgumentTypeMismatchException t
                  ? "Invalid value for parameter " + t.getName()
                  : "Request body is missing or not valid JSON";
        return respond(
            ApiErrors.of(
                ErrorCode.MALFORMED_REQUEST,
                detail,
                request.getRequestURI()
            )
        );
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ApiError> handleNoResource(
        NoResourceFoundException ex,
        HttpServletRequest request
    ) {
        return respond(
            ApiErrors.of(
                ErrorCode.NOT_FOUND,
                "No endpoint at this path",
                request.getRequestURI()
            )
        );
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ApiError> handleMethod(
        HttpRequestMethodNotSupportedException ex,
        HttpServletRequest request
    ) {
        return respond(
            ApiErrors.of(
                ErrorCode.METHOD_NOT_ALLOWED,
                ex.getMethod() + " is not supported here",
                request.getRequestURI()
            )
        );
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ApiError> handleMediaType(
        HttpMediaTypeNotSupportedException ex,
        HttpServletRequest request
    ) {
        return respond(
            ApiErrors.of(
                ErrorCode.UNSUPPORTED_MEDIA_TYPE,
                "Use Content-Type: application/json",
                request.getRequestURI()
            )
        );
    }

    @ExceptionHandler(ObjectOptimisticLockingFailureException.class)
    ResponseEntity<ApiError> handleOptimisticLock(
        ObjectOptimisticLockingFailureException ex,
        HttpServletRequest request
    ) {
        return respond(
            ApiErrors.of(
                ErrorCode.CONFLICT,
                "The resource was modified concurrently; retry",
                request.getRequestURI()
            )
        );
    }

    /**
     * The client went away while a streaming response (SSE, download) was being written: nothing can be sent back,
     * and it is not a server error.
     */
    @ExceptionHandler(org.springframework.web.context.request.async.AsyncRequestNotUsableException.class)
    void handleClientGone(
        org.springframework.web.context.request.async.AsyncRequestNotUsableException ex,
        HttpServletRequest request
    ) {
        log.debug("Client disconnected from {} {}: {}", request.getMethod(), request.getRequestURI(), ex.getMessage());
    }

    @ExceptionHandler(java.io.IOException.class)
    ResponseEntity<ApiError> handleIo(java.io.IOException ex, HttpServletRequest request) {
        if (request.getRequestURI().endsWith("/stream") || request.getRequestURI().endsWith("/export")) {
            log.debug("Client disconnected from {} {}: {}", request.getMethod(), request.getRequestURI(), ex.getMessage());
            return null;
        }
        return handleUnexpected(ex, request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> handleUnexpected(
        Exception ex,
        HttpServletRequest request
    ) {
        log.error(
            "Unhandled exception on {} {}",
            request.getMethod(),
            request.getRequestURI(),
            ex
        );
        return respond(
            ApiErrors.of(
                ErrorCode.INTERNAL_ERROR,
                "An unexpected error occurred",
                request.getRequestURI()
            )
        );
    }

    private static ResponseEntity<ApiError> respond(ApiError body) {
        return ResponseEntity.status(body.status())
            .contentType(PROBLEM_JSON)
            .body(body);
    }
}
