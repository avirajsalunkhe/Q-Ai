package com.qai.orchestration.api;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Job lifecycle states and their valid transitions. Mirrors packages/contracts/schemas/v1/job-states.json; the
 * JobStateContractTest fails the build if they drift.
 */
public enum JobState {
    QUEUED,
    RUNNING,
    PAUSED,
    CANCELLING,
    CANCELLED,
    SUCCEEDED,
    PARTIALLY_SUCCEEDED,
    FAILED;

    private static final Map<JobState, Set<JobState>> TRANSITIONS =
        new EnumMap<>(JobState.class);

    static {
        TRANSITIONS.put(QUEUED, EnumSet.of(RUNNING, PAUSED, CANCELLED));
        TRANSITIONS.put(
            RUNNING,
            EnumSet.of(
                QUEUED,
                PAUSED,
                CANCELLING,
                SUCCEEDED,
                PARTIALLY_SUCCEEDED,
                FAILED
            )
        );
        TRANSITIONS.put(PAUSED, EnumSet.of(QUEUED, CANCELLED));
        TRANSITIONS.put(
            CANCELLING,
            EnumSet.of(CANCELLED, SUCCEEDED, PARTIALLY_SUCCEEDED, FAILED)
        );
        for (JobState terminal : EnumSet.of(
            CANCELLED,
            SUCCEEDED,
            PARTIALLY_SUCCEEDED,
            FAILED
        )) {
            TRANSITIONS.put(terminal, EnumSet.noneOf(JobState.class));
        }
    }

    public boolean canTransitionTo(JobState next) {
        return TRANSITIONS.get(this).contains(next);
    }

    public Set<JobState> allowedTransitions() {
        return Collections.unmodifiableSet(TRANSITIONS.get(this));
    }

    public boolean isTerminal() {
        return TRANSITIONS.get(this).isEmpty();
    }

    /** States in which a worker holds a lease. */
    public boolean isLeased() {
        return this == RUNNING || this == CANCELLING;
    }
}
