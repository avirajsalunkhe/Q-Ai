package com.qai.common.error;

/** Raised when a state machine rejects a transition (e.g. SUCCEEDED -> RUNNING). Maps to HTTP 409. */
public class InvalidStateTransitionException extends QaiException {

    public InvalidStateTransitionException(
        String entity,
        Object id,
        Enum<?> from,
        Enum<?> to
    ) {
        super(
            ErrorCode.INVALID_STATE_TRANSITION,
            entity + " " + id + " cannot move from " + from + " to " + to
        );
    }
}
