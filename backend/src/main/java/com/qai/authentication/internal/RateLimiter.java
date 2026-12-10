package com.qai.authentication.internal;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Fixed-window counters in Redis, shared by all backend instances. Redis is not authoritative for anything here:
 * if it is unreachable the limiter fails open (requests pass) and logs a warning at most once a minute, because
 * blocking every login when Redis is down would be worse than temporarily losing rate limiting. Account lockout
 * (stored in MySQL) still protects passwords in that case.
 */
@Component
public class RateLimiter {

    /** Result of one attempt: allowed, or rejected with the seconds until the window resets. */
    public record Decision(boolean allowed, long retryAfterSeconds) {}

    private static final Logger log = LoggerFactory.getLogger(
        RateLimiter.class
    );
    private static final DefaultRedisScript<Long> INCREMENT =
        new DefaultRedisScript<>(
            "local n = redis.call('INCR', KEYS[1]) " +
                "if n == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end " +
                "return n",
            Long.class
        );

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final AtomicLong lastWarning = new AtomicLong();

    public RateLimiter(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    public Decision tryAcquire(String key, int limit, Duration window) {
        long windowMs = window.toMillis();
        long now = clock.millis();
        long windowStart = now - (now % windowMs);
        String redisKey = "qai:ratelimit:" + key + ":" + windowStart;
        try {
            Long count = redis.execute(
                INCREMENT,
                List.of(redisKey),
                String.valueOf(windowMs)
            );
            if (count != null && count > limit) {
                long retryAfter = Math.max(
                    1,
                    (windowStart + windowMs - now + 999) / 1000
                );
                return new Decision(false, retryAfter);
            }
            return new Decision(true, 0);
        } catch (RuntimeException e) {
            if (now - lastWarning.get() > 60_000) {
                lastWarning.set(now);
                log.warn(
                    "Rate limiter unavailable, failing open: {}",
                    e.getMessage()
                );
            }
            return new Decision(true, 0);
        }
    }
}
