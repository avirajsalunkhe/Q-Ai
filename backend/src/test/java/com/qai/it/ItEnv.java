package com.qai.it;

/** Integration-test settings, read from the environment (scripts/verify loads .env). No credentials in code. */
final class ItEnv {

    /** Redis logical database used by tests, so they never touch the streams the dev workers consume (db 0). */
    static final int REDIS_TEST_DATABASE = 15;

    private ItEnv() {}

    static String get(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    static String dbHost() {
        return get("QAI_IT_DB_HOST", "localhost");
    }

    static int dbPort() {
        return Integer.parseInt(get("QAI_DB_HOST_PORT", "3307"));
    }

    /** The test database name must end in _it: Flyway clean is only ever run against such a database. */
    static String dbUrl() {
        return (
            "jdbc:mysql://" +
            dbHost() +
            ":" +
            dbPort() +
            "/qai_it?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&characterEncoding=utf8"
        );
    }

    static String redisHost() {
        return get("QAI_REDIS_HOST", "localhost");
    }

    static int redisPort() {
        return Integer.parseInt(get("QAI_REDIS_PORT", "6379"));
    }
}
