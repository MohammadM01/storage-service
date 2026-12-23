package com.objectstorage.file;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Lightweight, laptop-friendly configuration for the durable cleanup worker and trash expiry sweep.
 */
@ConfigurationProperties(prefix = "app.cleanup")
public record CleanupWorkerProperties(
        boolean enabled,
        long pollIntervalMs,
        long trashSweepIntervalMs,
        int batchSize,
        int leaseDurationSeconds,
        int baseBackoffSeconds,
        int maxBackoffSeconds
) {
    public CleanupWorkerProperties {
        if (pollIntervalMs < 1_000L) {
            pollIntervalMs = 10_000L;
        }
        if (trashSweepIntervalMs < 5_000L) {
            trashSweepIntervalMs = 60_000L;
        }
        if (batchSize < 1 || batchSize > 25) {
            batchSize = 5;
        }
        if (leaseDurationSeconds < 10) {
            leaseDurationSeconds = 60;
        }
        if (baseBackoffSeconds < 1) {
            baseBackoffSeconds = 5;
        }
        if (maxBackoffSeconds < baseBackoffSeconds) {
            maxBackoffSeconds = 300;
        }
    }
}
