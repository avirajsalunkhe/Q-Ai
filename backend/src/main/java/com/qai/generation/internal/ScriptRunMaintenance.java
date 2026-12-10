package com.qai.generation.internal;

import com.qai.generation.ScriptRunService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Ends script runs whose job finished without a result, or whose publication was interrupted. */
@Component
public class ScriptRunMaintenance {

    private static final Logger log = LoggerFactory.getLogger(ScriptRunMaintenance.class);

    private final ScriptRunService runs;

    public ScriptRunMaintenance(ScriptRunService runs) {
        this.runs = runs;
    }

    @Scheduled(
        fixedDelayString = "${qai.script-runs.reconcile-interval:PT15S}",
        initialDelayString = "${qai.script-runs.reconcile-initial-delay:PT20S}"
    )
    public void run() {
        try {
            int ended = runs.reconcile();
            if (ended > 0) log.warn("Script run reconcile ended {} runs", ended);
        } catch (RuntimeException e) {
            log.error("Script run reconcile failed; will retry next cycle", e);
        }
    }
}
