package com.qai.it;

import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/** Rebuilds the schema from the migrations at context start, refusing to clean anything that is not an *_it database. */
@TestConfiguration
class ItCleanDatabase {

    @Bean
    FlywayMigrationStrategy cleanThenMigrate() {
        return (Flyway flyway) -> {
            if (!ItEnv.dbUrl().contains("/qai_it?")) {
                throw new IllegalStateException(
                    "Refusing to clean a non-test database"
                );
            }
            flyway.clean();
            flyway.migrate();
        };
    }
}
