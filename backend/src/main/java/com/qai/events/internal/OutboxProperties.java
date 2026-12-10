package com.qai.events.internal;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Outbox relay tuning.
 *
 * @param batchSize rows relayed per transaction
 * @param maxStreamLength approximate MAXLEN trim per stream (bounds Redis memory; MySQL keeps the history)
 * @param retryBaseDelay first retry delay after a failed publish (doubles per attempt)
 * @param retryMaxDelay cap for the retry delay
 */
@Validated
@ConfigurationProperties(prefix = "qai.outbox")
public record OutboxProperties(
    boolean relayEnabled,
    @Min(1) @Max(1000) int batchSize,
    @Min(1000) long maxStreamLength,
    @NotNull Duration retryBaseDelay,
    @NotNull Duration retryMaxDelay
) {}
