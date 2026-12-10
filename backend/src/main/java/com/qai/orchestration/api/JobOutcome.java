package com.qai.orchestration.api;

/** Outcome a worker reports when releasing a lease (contract: common.schema.json#/$defs/JobOutcome). */
public enum JobOutcome {
    SUCCEEDED,
    PARTIALLY_SUCCEEDED,
    FAILED,
    CANCELLED,
    PAUSED,
}
