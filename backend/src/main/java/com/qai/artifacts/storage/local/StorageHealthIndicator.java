package com.qai.artifacts.storage.local;

import com.qai.artifacts.storage.StorageService;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/** Readiness contributor: the instance is not ready if it cannot write to its storage backend. */
@Component("storage")
public class StorageHealthIndicator implements HealthIndicator {

    private final StorageService storage;

    public StorageHealthIndicator(StorageService storage) {
        this.storage = storage;
    }

    @Override
    public Health health() {
        try {
            storage.probe();
            return Health.up().build();
        } catch (RuntimeException e) {
            return Health.down()
                .withDetail("error", "storage not writable")
                .build();
        }
    }
}
