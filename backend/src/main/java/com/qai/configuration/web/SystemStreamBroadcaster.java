package com.qai.configuration.web;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Fan-out for the public system SSE stream. Bounded number of subscribers; dead emitters are dropped on send
 * failure, completion or timeout. Project-scoped event streams (job progress) need user auth and arrive in
 * Phase 2 on the same mechanism.
 */
@Component
public class SystemStreamBroadcaster {

    private static final Logger log = LoggerFactory.getLogger(
        SystemStreamBroadcaster.class
    );
    private static final Duration EMITTER_TIMEOUT = Duration.ofMinutes(30);

    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final int maxSubscribers;
    private final Clock clock;

    public SystemStreamBroadcaster(
        @Value("${qai.sse.max-subscribers:200}") int maxSubscribers,
        Clock clock
    ) {
        this.maxSubscribers = maxSubscribers;
        this.clock = clock;
    }

    public SseEmitter subscribe() {
        if (emitters.size() >= maxSubscribers) {
            throw new QaiException(
                ErrorCode.SERVICE_UNAVAILABLE,
                "Too many stream subscribers; retry later"
            );
        }
        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT.toMillis());
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> emitters.remove(emitter));
        emitter.onError(e -> emitters.remove(emitter));
        emitters.add(emitter);
        send(emitter, heartbeat());
        return emitter;
    }

    @Scheduled(fixedRateString = "${qai.sse.heartbeat-interval:PT15S}")
    public void broadcastHeartbeat() {
        SseEmitter.SseEventBuilder event = heartbeat();
        for (SseEmitter emitter : emitters) {
            send(emitter, event);
        }
    }

    public int subscriberCount() {
        return emitters.size();
    }

    private SseEmitter.SseEventBuilder heartbeat() {
        return SseEmitter.event()
            .name("heartbeat")
            .data(
                Map.of("status", "UP", "serverTime", clock.instant().toString())
            )
            .reconnectTime(5_000);
    }

    private void send(SseEmitter emitter, SseEmitter.SseEventBuilder event) {
        try {
            emitter.send(event);
        } catch (IOException | IllegalStateException e) {
            emitters.remove(emitter);
            log.debug("Dropped SSE subscriber: {}", e.getMessage());
        }
    }
}
