package com.qai.common.error;

/** 429 TOO_MANY_REQUESTS; the API response carries a Retry-After header. */
public class RateLimitedException extends QaiException {

    private final long retryAfterSeconds;

    public RateLimitedException(long retryAfterSeconds) {
        super(
            ErrorCode.TOO_MANY_REQUESTS,
            "Too many requests; try again later"
        );
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
