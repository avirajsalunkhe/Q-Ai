package com.qai.events.internal;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Signals "project X has new events" after commit: to local listeners directly and to other backend instances
 * through the Redis pub/sub channel {@value #CHANNEL}. The message carries only ids; subscribers read the events
 * from MySQL (authoritative). A failed publish is logged and tolerated: streams poll as a fallback.
 */
@Component
public class EventNotifier {

    public static final String CHANNEL = "qai:events:live";
    private static final Logger log = LoggerFactory.getLogger(
        EventNotifier.class
    );

    private final StringRedisTemplate redis;
    private final List<Consumer<UUID>> listeners = new CopyOnWriteArrayList<>();

    public EventNotifier(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void addListener(Consumer<UUID> listener) {
        listeners.add(listener);
    }

    public void committed(UUID projectId, long sequence) {
        wakeLocal(projectId);
        try {
            redis.convertAndSend(CHANNEL, projectId + ":" + sequence);
        } catch (DataAccessException e) {
            log.warn(
                "Event notification not published (streams fall back to polling): {}",
                e.getMessage()
            );
        }
    }

    /** Called for notifications received from Redis (including this instance's own). */
    void wakeLocal(UUID projectId) {
        for (Consumer<UUID> l : listeners) {
            l.accept(projectId);
        }
    }

    /** Parses a channel message ({@code projectId:sequence}); null if malformed. */
    static UUID projectOf(String message) {
        if (message == null) {
            return null;
        }
        int i = message.indexOf(':');
        try {
            return UUID.fromString(i < 0 ? message : message.substring(0, i));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
