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

    // Per-run random secrets: generated, never hardcoded, never written anywhere.
    static final String INTERNAL_TOKEN = randomHex(32);
    static final String JWT_SECRET = randomHex(32);
    static final String MASTER_KEY =
        java.util.Base64.getEncoder().encodeToString(randomBytes(32));
    static final String ADMIN_EMAIL = "it-admin-" + randomHex(4) + "@qai.test";
    static final String ADMIN_PASSWORD = "It-" + randomHex(16);

    static byte[] randomBytes(int n) {
        byte[] bytes = new byte[n];
        new java.security.SecureRandom().nextBytes(bytes);
        return bytes;
    }

    static String randomHex(int bytes) {
        return java.util.HexFormat.of().formatHex(randomBytes(bytes));
    }

    /** Connection settings and required secrets shared by every integration test context. */
    static void registerCommon(
        org.springframework.test.context.DynamicPropertyRegistry registry
    ) throws java.io.IOException {
        registry.add("spring.datasource.url", ItEnv::dbUrl);
        registry.add("spring.datasource.username", () ->
            get("QAI_DB_USERNAME", "qai")
        );
        registry.add("spring.datasource.password", () ->
            get("QAI_DB_PASSWORD", "")
        );
        registry.add("spring.flyway.clean-disabled", () -> "false");
        registry.add("spring.data.redis.host", ItEnv::redisHost);
        registry.add("spring.data.redis.port", ItEnv::redisPort);
        registry.add("spring.data.redis.password", () ->
            get("QAI_REDIS_PASSWORD", "")
        );
        registry.add("spring.data.redis.database", () -> REDIS_TEST_DATABASE);
        registry.add("qai.security.internal.token", () -> INTERNAL_TOKEN);
        registry.add("qai.auth.jwt-secret", () -> JWT_SECRET);
        registry.add("qai.vault.master-key", () -> MASTER_KEY);
        registry.add("qai.auth.bootstrap.email", () -> ADMIN_EMAIL);
        registry.add("qai.auth.bootstrap.password", () -> ADMIN_PASSWORD);
        registry.add("qai.jobs.maintenance-enabled", () -> "false");
        // Under target/ so `mvnw clean` removes it; no leftovers in the system temp folder.
        java.nio.file.Path storage = java.nio.file.Files.createDirectories(
            java.nio.file.Path.of("target", "it-storage")
        ).toAbsolutePath();
        registry.add("qai.storage.root", storage::toString);
        registry.add("qai.storage.repositories-root", () ->
            storage.resolve("workspace-projects").toString()
        );
        registry.add("qai.storage.temporary-root", () ->
            storage.resolve("workspace-temporary").toString()
        );
    }
}
