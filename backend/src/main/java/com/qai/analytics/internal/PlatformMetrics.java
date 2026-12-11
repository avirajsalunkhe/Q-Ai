package com.qai.analytics.internal;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Platform gauges for Prometheus: open jobs by queue and state, notification outbox by state, workers by service and
 * status. Values are refreshed from MySQL on a fixed delay (not per scrape), so scrapes never load the database.
 * Every query uses an index on its state column and returns a handful of rows.
 */
@Component
public class PlatformMetrics implements MeterBinder {

    private static final Logger log = LoggerFactory.getLogger(
        PlatformMetrics.class
    );

    private final JdbcTemplate jdbc;
    private MultiGauge jobs;
    private MultiGauge deliveries;
    private MultiGauge workers;

    public PlatformMetrics(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        jobs = MultiGauge.builder("qai.jobs.open")
            .description("Jobs not yet finished, by queue and state")
            .register(registry);
        deliveries = MultiGauge.builder("qai.notifications.deliveries")
            .description("Notification outbox rows waiting or dead, by state")
            .register(registry);
        workers = MultiGauge.builder("qai.workers")
            .description("Registered workers by service and heartbeat status")
            .register(registry);
        // First values arrive with the first scheduled refresh (after Flyway has migrated the schema).
    }

    @Scheduled(
        fixedDelayString = "${qai.metrics.refresh-interval:PT30S}",
        initialDelayString = "${qai.metrics.refresh-interval:PT30S}"
    )
    public void refresh() {
        if (jobs == null) return; // not bound to a registry (metrics export disabled)
        try {
            jobs.register(
                rows(
                    "SELECT queue, state, COUNT(*) n FROM jobs WHERE state IN ('QUEUED', 'RUNNING', 'PAUSED', 'CANCELLING') " +
                        "GROUP BY queue, state",
                    "queue",
                    "state"
                ),
                true
            );
            deliveries.register(
                rows(
                    "SELECT state, COUNT(*) n FROM notification_deliveries WHERE state IN ('PENDING', 'RETRYING', 'DEAD') GROUP BY state",
                    "state"
                ),
                true
            );
            workers.register(
                rows(
                    "SELECT service, status, COUNT(*) n FROM workers GROUP BY service, status",
                    "service",
                    "status"
                ),
                true
            );
        } catch (RuntimeException e) {
            // Gauges keep their last values; the next refresh retries.
            log.warn("Platform metrics refresh failed: {}", e.getMessage());
        }
    }

    private List<MultiGauge.Row<?>> rows(String sql, String... tags) {
        List<MultiGauge.Row<?>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(sql)) {
            List<String> kv = new ArrayList<>();
            for (String t : tags) {
                kv.add(t);
                kv.add(String.valueOf(r.get(t)));
            }
            out.add(
                MultiGauge.Row.of(
                    Tags.of(kv.toArray(String[]::new)),
                    ((Number) r.get("n")).doubleValue()
                )
            );
        }
        return out;
    }
}
