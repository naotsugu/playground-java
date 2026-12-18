package com.mammb.code.cs;

/**
 * Status returned by a detection session indicating how the caller's scanning loop should proceed.
 */
public enum DetectionStatus {
    /** Multiple candidates remain; continue scanning under the single-byte newline assumption. */
    CONTINUE,
    /** Resolved to a single-byte-unit charset (e.g., UTF-8, Windows-31J); detection can stop. */
    RESOLVED_SINGLE_BYTE,
    /** Resolved to a multi-byte-unit charset (e.g., UTF-16, UTF-32); abort single-byte scanning and restart. */
    ABORT_AND_RESTART_MULTI_BYTE
}
