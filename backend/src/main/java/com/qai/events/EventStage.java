package com.qai.events;

/** Process stage of a platform event (contract: common.schema.json#/$defs/EventStage). */
public enum EventStage {
    SYSTEM,
    EXPLORATION,
    AGENT_TASK,
    AI_REQUEST,
    TEST_DESIGN,
    SCRIPT_GENERATION,
    VALIDATION,
    PUBLICATION,
    EXECUTION;

    /** Stage implied by a dotted job type (exploration.run → EXPLORATION, …); SYSTEM when unknown. */
    public static EventStage forJobType(String jobType) {
        String family =
            jobType == null
                ? ""
                : jobType.substring(0, Math.max(0, jobType.indexOf('.')));
        return switch (family) {
            case "exploration", "discovery" -> EXPLORATION;
            case "agent" -> AGENT_TASK;
            case "ai" -> AI_REQUEST;
            case "generation" -> TEST_DESIGN;
            case "script" -> SCRIPT_GENERATION;
            case "validation" -> VALIDATION;
            case "publication", "repository" -> PUBLICATION;
            case "execution" -> EXECUTION;
            default -> SYSTEM;
        };
    }
}
