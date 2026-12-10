package com.qai.orchestration;

import java.time.Duration;
import java.util.function.DoubleSupplier;

/**
 * Exponential backoff with "equal jitter": delay = d/2 + random(0, d/2) where d = min(max, base * 2^(attempt-1)).
 * Keeps a guaranteed minimum spacing while de-synchronising retries of many jobs that failed together.
 */
public final class RetryPolicy {

    private final Duration base;
    private final Duration max;
    private final DoubleSupplier random;

    public RetryPolicy(Duration base, Duration max, DoubleSupplier random) {
        if (base.isNegative() || base.isZero() || max.compareTo(base) < 0) {
            throw new IllegalArgumentException("Require 0 < base <= max");
        }
        this.base = base;
        this.max = max;
        this.random = random;
    }

    /** @param attempt the attempt that just failed (1-based) */
    public Duration delayAfter(int attempt) {
        int exponent = Math.max(0, Math.min(attempt - 1, 30));
        long ceilingMillis = Math.min(
            max.toMillis(),
            base.toMillis() * (1L << exponent)
        );
        long half = ceilingMillis / 2;
        return Duration.ofMillis(
            half + (long) (random.getAsDouble() * (ceilingMillis - half))
        );
    }
}
