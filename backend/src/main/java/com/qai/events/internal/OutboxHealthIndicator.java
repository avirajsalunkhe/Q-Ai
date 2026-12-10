package com.qai.events.internal;

import com.qai.events.domain.OutboxEventRepository;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/** Reports the outbox backlog. Never DOWN on its own (a backlog drains when Redis returns) but visible to ops. */
@Component("outbox")
public class OutboxHealthIndicator implements HealthIndicator {

    private final OutboxEventRepository repository;

    public OutboxHealthIndicator(OutboxEventRepository repository) {
        this.repository = repository;
    }

    @Override
    public Health health() {
        return Health.up()
            .withDetail("pending", repository.countPending())
            .build();
    }
}
