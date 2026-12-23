package com.objectstorage.scanning;

import java.time.Instant;
import java.util.Objects;

/**
 * Result of scanning a single object byte stream through {@link MalwareScanner}.
 */
public record ScanResult(
        ScanOutcome outcome,
        String threatName,
        String engineVersion,
        Instant signatureDate,
        String errorCode,
        long bytesScanned,
        long durationMs
) {
    public ScanResult {
        Objects.requireNonNull(outcome, "outcome must not be null");
    }

    public static ScanResult clean(String engineVersion, Instant signatureDate, long bytesScanned, long durationMs) {
        return new ScanResult(ScanOutcome.CLEAN, null, engineVersion, signatureDate, null, bytesScanned, durationMs);
    }

    public static ScanResult infected(String threatName, String engineVersion, Instant signatureDate, long bytesScanned, long durationMs) {
        return new ScanResult(ScanOutcome.INFECTED, threatName, engineVersion, signatureDate, "MALWARE_DETECTED", bytesScanned, durationMs);
    }

    public static ScanResult failure(ScanOutcome outcome, String errorCode, String engineVersion, Instant signatureDate, long bytesScanned, long durationMs) {
        return new ScanResult(outcome, null, engineVersion, signatureDate, errorCode, bytesScanned, durationMs);
    }
}
