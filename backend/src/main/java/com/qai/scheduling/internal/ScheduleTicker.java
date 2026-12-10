package com.qai.scheduling.internal;

import com.qai.scheduling.ScheduleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Starts due scheduled runs. */
@Component
public class ScheduleTicker {

    private static final Logger log = LoggerFactory.getLogger(ScheduleTicker.class);

    private final ScheduleService schedules;

    public ScheduleTicker(ScheduleService schedules) {
        this.schedules = schedules;
    }

    @Scheduled(
        fixedDelayString = "${qai.schedules.tick-interval:PT30S}",
        initialDelayString = "${qai.schedules.tick-initial-delay:PT30S}"
    )
    public void tick() {
        try {
            int started = schedules.tick();
            if (started > 0) log.info("Started {} scheduled run(s)", started);
        } catch (RuntimeException e) {
            log.error("Schedule tick failed; will retry next cycle", e);
        }
    }
}
