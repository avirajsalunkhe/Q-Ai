package com.qai.common.error;

/**
 * Base exception for expected, client-visible failures. The message becomes {@code ApiError.detail}, so it
 * must never contain secrets, stack traces or internal paths.
 */
public class QaiException extends RuntimeException {

    private final ErrorCode code;

    public QaiException(ErrorCode code, String detail) {
        super(detail);
        this.code = code;
    }

    public QaiException(ErrorCode code, String detail, Throwable cause) {
        super(detail, cause);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }

    public static QaiException notFound(String resource, Object id) {
        return new QaiException(
            ErrorCode.NOT_FOUND,
            resource + " " + id + " not found"
        );
    }
}
