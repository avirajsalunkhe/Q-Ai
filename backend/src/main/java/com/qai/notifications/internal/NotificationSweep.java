package com.qai.notifications.internal;

import com.qai.notifications.NotificationDispatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Turns new project events into notifications and sends due deliveries (idempotent; safe on several instances). */
@Component
public class NotificationSweep {

    private static final Logger log = LoggerFactory.getLogger(NotificationSweep.class);

    private final NotificationDispatcher dispatcher;
    private final int deliveryDays;
    private final int notificationDays;

    public NotificationSweep(
        NotificationDispatcher dispatcher,
        @Value("${qai.notifications.delivery-retention-days:30}") int deliveryDays,
        @Value("${qai.notifications.retention-days:90}") int notificationDays
    ) {
        this.dispatcher = dispatcher;
        this.deliveryDays = deliveryDays;
        this.notificationDays = notificationDays;
    }

    @Scheduled(
        fixedDelayString = "${qai.notifications.retention-interval:PT1H}",
        initialDelayString = "${qai.notifications.retention-initial-delay:PT5M}"
    )
    public void retention() {
        try {
            int removed = dispatcher.purge(deliveryDays, notificationDays);
            if (removed > 0) log.info("Removed {} expired notification row(s)", removed);
        } catch (RuntimeException e) {
            log.warn("Notification retention failed: {}", e.getMessage());
        }
    }

    @Scheduled(
        fixedDelayString = "${qai.notifications.sweep-interval:PT10S}",
        initialDelayString = "${qai.notifications.sweep-initial-delay:PT15S}"
    )
    public void sweep() {
        try {
            dispatcher.ingest();
        } catch (RuntimeException e) {
            log.warn("Notification ingestion failed: {}", e.getMessage());
        }
        try {
            dispatcher.deliver();
        } catch (RuntimeException e) {
            log.warn("Notification delivery failed: {}", e.getMessage());
        }
    }
}
