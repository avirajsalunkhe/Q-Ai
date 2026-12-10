package com.qai.events;

import java.util.Map;

/**
 * Redis Streams topology. Mirrors packages/contracts/schemas/v1/streams.json; a contract test fails the build if
 * the two drift apart.
 */
public final class StreamNames {

    public static final String EVENT_STREAM = "qai:events";
    public static final String DEAD_LETTER_STREAM = "qai:jobs:dead-letter";
    public static final String MESSAGE_FIELD = "envelope";

    /** queue -> stream */
    public static final Map<String, String> QUEUE_STREAMS = Map.of(
        "ai",
        "qai:jobs:ai",
        "automation",
        "qai:jobs:automation"
    );

    /** queue -> consumer group */
    public static final Map<String, String> QUEUE_GROUPS = Map.of(
        "ai",
        "qai-ai-workers",
        "automation",
        "qai-automation-workers"
    );

    private StreamNames() {}

    public static String streamForQueue(String queue) {
        String stream = QUEUE_STREAMS.get(queue);
        if (stream == null) {
            throw new IllegalArgumentException("Unknown queue: " + queue);
        }
        return stream;
    }
}
