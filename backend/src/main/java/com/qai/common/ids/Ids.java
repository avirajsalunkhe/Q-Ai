package com.qai.common.ids;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Identifier helpers. New ids are RFC 9562 UUIDv7: time-ordered (good B-tree locality for CHAR(36) primary
 * keys) with 74 random bits. Ids are always rendered lower-case canonical, matching the contracts' Uuid pattern.
 */
public final class Ids {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern CANONICAL = Pattern.compile(
        "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"
    );

    private Ids() {}

    public static UUID newId() {
        return uuidV7(Clock.systemUTC().millis());
    }

    static UUID uuidV7(long epochMillis) {
        long randA = RANDOM.nextInt(1 << 12);
        long randB = RANDOM.nextLong();
        long msb = ((epochMillis & 0xFFFF_FFFF_FFFFL) << 16) | 0x7000L | randA;
        long lsb = (randB & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L;
        return new UUID(msb, lsb);
    }

    /** True when the value is a canonical lower-case UUID string. */
    public static boolean isCanonical(String value) {
        return value != null && CANONICAL.matcher(value).matches();
    }
}
