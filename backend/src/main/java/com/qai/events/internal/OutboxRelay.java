package com.qai.events.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.events.StreamNames;
import com.qai.events.domain.OutboxEventEntity;
import com.qai.events.domain.OutboxEventRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Relays committed outbox rows to Redis Streams. At-least-once: if Redis accepts a message but the DB commit
 * fails, the message is sent again later, so every consumer de-duplicates (job leases are conditional, events
 * carry eventId). A failed publish is retried with capped exponential backoff; the row is never dropped.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(
        OutboxRelay.class
    );

    private final OutboxEventRepository repository;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactions;
    private final OutboxProperties properties;
    private final Clock clock;

    public OutboxRelay(
        OutboxEventRepository repository,
        StringRedisTemplate redis,
        ObjectMapper objectMapper,
        TransactionTemplate transactions,
        OutboxProperties properties,
        Clock clock
    ) {
        this.repository = repository;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.transactions = transactions;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${qai.outbox.relay-interval:PT0.5S}")
    public void relayPending() {
        if (!properties.relayEnabled()) {
            return;
        }
        try {
            int relayed;
            do {
                Integer count = transactions.execute(status -> relayBatch());
                relayed = count == null ? 0 : count;
            } while (relayed == properties.batchSize());
        } catch (RuntimeException e) {
            log.error("Outbox relay cycle failed; will retry on next cycle", e);
        }
    }

    /** Relays one batch inside the current transaction. Returns the number of rows processed. */
    int relayBatch() {
        Instant now = clock.instant();
        List<UUID> ids = repository
            .lockDueIds(now, properties.batchSize())
            .stream()
            .map(UUID::fromString)
            .toList();
        if (ids.isEmpty()) {
            return 0;
        }
        List<OutboxEventEntity> rows = repository
            .findAllById(ids)
            .stream()
            .sorted(Comparator.comparing(OutboxEventEntity::getCreatedAt))
            .toList();
        for (OutboxEventEntity row : rows) {
            MDC.put("correlationId", row.getCorrelationId());
            try {
                String json = objectMapper.writeValueAsString(row.getPayload());
                redis.opsForStream().add(
                    StreamRecords.newRecord()
                        .in(row.getStream())
                        .ofMap(
                            Map.of(
                                StreamNames.MESSAGE_FIELD,
                                json,
                                "messageType",
                                row.getMessageType()
                            )
                        ),
                    XAddOptions.maxlen(
                        properties.maxStreamLength()
                    ).approximateTrimming(true)
                );
                row.markPublished(now);
            } catch (JsonProcessingException | RuntimeException e) {
                Instant retryAt = now.plus(backoff(row.getAttempts()));
                row.markFailed(
                    e.getClass().getSimpleName() + ": " + e.getMessage(),
                    retryAt
                );
                log.warn(
                    "Outbox publish failed: id={} stream={} attempts={} retryAt={}",
                    row.getId(),
                    row.getStream(),
                    row.getAttempts(),
                    retryAt,
                    e
                );
            } finally {
                MDC.remove("correlationId");
            }
        }
        return ids.size();
    }

    private Duration backoff(int attempts) {
        long factor = 1L << Math.min(attempts, 16);
        Duration delay = properties.retryBaseDelay().multipliedBy(factor);
        return delay.compareTo(properties.retryMaxDelay()) > 0
            ? properties.retryMaxDelay()
            : delay;
    }
}
