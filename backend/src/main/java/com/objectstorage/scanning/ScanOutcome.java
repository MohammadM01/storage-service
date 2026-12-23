package com.objectstorage.scanning;

/**
 * Conservative malware scan outcome taxonomy.
 * Only {@link #CLEAN} permits file activation, download, preview, restore, or sharing.
 */
public enum ScanOutcome {
    CLEAN,
    INFECTED,
    SCAN_LIMIT_EXCEEDED,
    SCANNER_UNAVAILABLE,
    SCAN_TIMEOUT,
    SIGNATURES_STALE,
    INCONCLUSIVE_RESULT;

    public boolean isClean() {
        return this == CLEAN;
    }

    public boolean isPermanentRejection() {
        return this == INFECTED || this == SCAN_LIMIT_EXCEEDED;
    }

    public boolean isRetryable() {
        return this == SCANNER_UNAVAILABLE
                || this == SCAN_TIMEOUT
                || this == SIGNATURES_STALE
                || this == INCONCLUSIVE_RESULT;
    }
}
