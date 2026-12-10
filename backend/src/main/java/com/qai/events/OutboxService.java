package com.qai.events;

import com.qai.common.ids.Ids;
import com.qai.common.web.CorrelationId;
import com.qai.events.domain.OutboxEventEntity;
import com.qai.events.domain.OutboxEventRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Transactional outbox. Messages are stored in the caller's transaction, so they are published if and only if
 * the surrounding state change commits. Delivery to Redis is asynchronous and at-least-once.
 */
@Service
public class OutboxService {

    private final OutboxEventRepository repository;
    private final Clock clock;

    public OutboxService(OutboxEventRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    /**
     * @param messageId becomes the outbox row id; callers embed it in the message for consumer de-duplication
     * @return the stored message id
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID enqueue(
        UUID messageId,
        String stream,
        String messageType,
        String aggregateType,
        String aggregateId,
        Map<String, Object> message
    ) {
        Instant now = clock.instant();
        repository.save(
            new OutboxEventEntity(
                messageId,
                stream,
                messageType,
                aggregateType,
                aggregateId,
                message,
                CorrelationId.current(),
                now
            )
        );
        return messageId;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID enqueue(
        String stream,
        String messageType,
        String aggregateType,
        String aggregateId,
        Map<String, Object> message
    ) {
        return enqueue(
            Ids.newId(),
            stream,
            messageType,
            aggregateType,
            aggregateId,
            message
        );
    }
}
