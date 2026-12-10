package com.qai.execution.internal;

import com.qai.audit.AuditService.Actor;
import com.qai.common.error.QaiException;
import com.qai.execution.ExecutionRuntimeService;
import com.qai.execution.ExecutionService;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Keeps runs consistent with their jobs: shards whose worker died go back to the queue (the job lease reaper re-queues
 * the job), shards whose job ended without reporting are failed, runs past their run timeout are cancelled, finished
 * runs are finalized, and expired artifacts are removed (retention).
 */
@Component
public class ExecutionMaintenance {

    private static final Logger log = LoggerFactory.getLogger(
        ExecutionMaintenance.class
    );

    private final ExecutionRuntimeService runtime;
    private final ExecutionService executions;

    public ExecutionMaintenance(
        ExecutionRuntimeService runtime,
        ExecutionService executions
    ) {
        this.runtime = runtime;
        this.executions = executions;
    }

    @Scheduled(
        fixedDelayString = "${qai.executions.reconcile-interval:PT10S}",
        initialDelayString = "${qai.executions.reconcile-initial-delay:PT15S}"
    )
    public void reconcile() {
        try {
            for (Map<String, Object> row : runtime.overdue()) {
                UUID projectId = UUID.fromString(
                    String.valueOf(row.get("project_id"))
                );
                UUID runId = UUID.fromString(String.valueOf(row.get("id")));
                try {
                    executions.cancelRun(
                        projectId,
                        runId,
                        Actor.system("executions"),
                        "The run exceeded its run timeout"
                    );
                } catch (QaiException e) {
                    log.info(
                        "Run {} could not be timed out: {}",
                        runId,
                        e.getMessage()
                    );
                }
            }
            int changed = runtime.reconcile();
            if (changed > 0) log.info(
                "Execution reconcile changed {} shard(s)/run(s)",
                changed
            );
        } catch (RuntimeException e) {
            log.error("Execution reconcile failed; will retry next cycle", e);
        }
    }

    @Scheduled(
        fixedDelayString = "${qai.executions.retention-interval:PT1H}",
        initialDelayString = "${qai.executions.retention-initial-delay:PT2M}"
    )
    public void retention() {
        try {
            int removed = runtime.purgeExpired(500);
            if (removed > 0) log.info(
                "Removed {} expired execution artifact(s)",
                removed
            );
        } catch (RuntimeException e) {
            log.error(
                "Execution artifact retention failed; will retry next cycle",
                e
            );
        }
    }
}
