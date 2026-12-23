package com.objectstorage.scanning;

import java.time.Instant;

/**
 * Live health and signature freshness snapshot reported by {@link MalwareScanner#checkHealth()}.
 */
public record ScannerHealth(
        String status,
        String summary,
        Long latencyMs,
        String engineVersion,
        String signatureVersion,
        Instant signatureDate,
        Long signatureAgeHours,
        boolean signaturesFresh
) {
}
