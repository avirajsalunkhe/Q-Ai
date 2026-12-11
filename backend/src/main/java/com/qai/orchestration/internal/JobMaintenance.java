package com.qai.orchestration.internal;

import com.qai.orchestration.JobService;
import com.qai.orchestration.OrchestrationProperties;
import com.qai.orchestration.WorkerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic recovery: reap expired leases, (re)dispatch due jobs, mark silent workers stale. Each step is its own
 * transaction using SKIP LOCKED, so any number of backend instances can run it concurrently.
 */
@Component
public class JobMaintenance {

    private static final Logger log = LoggerFactory.getLogger(
        JobMaintenance.class
    );
    private static final int MAX_BATCHES_PER_RUN = 20;

    private final JobService jobService;
    private final WorkerRegistry workerRegistry;
    private final OrchestrationProperties properties;

    public JobMaintenance(
        JobService jobService,
        WorkerRegistry workerRegistry,
        OrchestrationProperties properties
    ) {
        this.jobService = jobService;
        this.workerRegistry = workerRegistry;
        this.properties = properties;
    }

    @Scheduled(
        fixedDelayString = "${qai.jobs.maintenance-interval:PT5S}",
        initialDelayString = "${qai.jobs.maintenance-initial-delay:PT10S}"
    )
    public void run() {
        if (!properties.maintenanceEnabled()) {
            return;
        }
        try {
            int batch = properties.maintenanceBatchSize();
            int reaped = drain(
                () -> jobService.reapExpiredLeases(batch),
                batch
            );
            int dispatched = drain(
                () -> jobService.dispatchDueJobs(batch),
                batch
            );
            int stale = workerRegistry.markStaleWorkers();
            int purged = workerRegistry.purgeStaleWorkers();
            if (reaped + dispatched + stale + purged > 0) {
                log.info(
                    "Job maintenance: reaped={} dispatched={} staleWorkers={} purgedWorkers={}",
                    reaped,
                    dispatched,
                    stale,
                    purged
                );
            }
        } catch (RuntimeException e) {
            log.error("Job maintenance cycle failed; will retry next cycle", e);
        }
    }

    private static int drain(java.util.function.IntSupplier step, int batch) {
        int total = 0;
        for (int i = 0; i < MAX_BATCHES_PER_RUN; i++) {
            int handled = step.getAsInt();
            total += handled;
            if (handled < batch) {
                break;
            }
        }
        return total;
    }
}
