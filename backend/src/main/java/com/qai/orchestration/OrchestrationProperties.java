package com.qai.orchestration;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Job framework tuning ({@code qai.jobs.*}).
 *
 * @param queues accepted queue names (each must exist in streams.json)
 * @param defaultLease lease granted when the worker does not ask for one
 * @param maxLease upper bound for any lease
 * @param retryBaseDelay first retry delay; doubles per attempt with jitter
 * @param retryMaxDelay cap for retry delays
 * @param redispatchAfter a QUEUED job not leased within this time is dispatched again (lost-message recovery)
 * @param workerStaleAfter a worker without heartbeat for this long is marked STALE
 * @param maintenanceEnabled run lease reaping / re-dispatch / worker sweeps on this instance
 * @param maintenanceBatchSize rows handled per maintenance transaction
 * @param maxPayloadBytes maximum serialized payload size accepted on submission
 */
@Validated
@ConfigurationProperties(prefix = "qai.jobs")
public record OrchestrationProperties(
    @NotEmpty Set<String> queues,
    @NotNull Duration defaultLease,
    @NotNull Duration maxLease,
    @NotNull Duration retryBaseDelay,
    @NotNull Duration retryMaxDelay,
    @NotNull Duration redispatchAfter,
    @NotNull Duration workerStaleAfter,
    boolean maintenanceEnabled,
    @Min(1) int maintenanceBatchSize,
    @Min(1024) int maxPayloadBytes
) {
    public Duration leaseFor(Integer requestedSeconds) {
        if (requestedSeconds == null) {
            return defaultLease;
        }
        Duration requested = Duration.ofSeconds(requestedSeconds);
        return requested.compareTo(maxLease) > 0 ? maxLease : requested;
    }
}
