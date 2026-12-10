package com.qai.events;

/** Severity of a platform event (contract: common.schema.json#/$defs/EventSeverity). Ordered, lowest first. */
public enum EventSeverity {
    DEBUG,
    INFO,
    WARN,
    ERROR,
}
