package com.qai.events.internal;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Project event stream (SSE) tuning.
 *
 * @param maxStreams open streams per backend instance
 * @param maxStreamsPerUser open streams per user per instance (tabs)
 * @param pollInterval fallback poll for new events when no notification arrives (other instance, lost pub/sub)
 * @param heartbeatInterval SSE comment sent to keep proxies and clients from timing out idle streams
 * @param accessRecheckInterval how often an open stream re-validates the session and project permission
 * @param streamTimeout maximum lifetime of one stream; the client reconnects with Last-Event-ID
 * @param maxReplay most events replayed on (re)connect; older gaps must be read through the history API
 * @param batchSize events read per project per delivery round
 */
@Validated
@ConfigurationProperties(prefix = "qai.events.stream")
public record EventStreamProperties(
    @Min(1) @Max(10000) int maxStreams,
    @Min(1) @Max(100) int maxStreamsPerUser,
    @NotNull Duration pollInterval,
    @NotNull Duration heartbeatInterval,
    @NotNull Duration accessRecheckInterval,
    @NotNull Duration streamTimeout,
    @Min(1) @Max(100000) int maxReplay,
    @Min(1) @Max(1000) int batchSize
) {}
