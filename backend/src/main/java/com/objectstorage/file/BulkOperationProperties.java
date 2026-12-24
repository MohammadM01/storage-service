package com.objectstorage.file;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for Phase 13.1 durable asynchronous bulk file/folder operations.
 */
@ConfigurationProperties(prefix = "app.bulk")
public record BulkOperationProperties(
        boolean workerEnabled,
        long pollIntervalMs,
        int syncMaxItems,
        int maxItems,
        int maxExpandedItems,
        int batchSize,
        int leaseDurationSeconds,
        int maxAttempts,
        int baseBackoffSeconds,
        int maxBackoffSeconds
) {
    public BulkOperationProperties {
        if (pollIntervalMs < 250L) {
            pollIntervalMs = 2_000L;
        }
        if (syncMaxItems < 0) {
            syncMaxItems = 10;
        }
        if (maxItems < 1) {
            maxItems = 100;
        }
        if (maxExpandedItems < maxItems) {
            maxExpandedItems = Math.max(5_000, maxItems);
        }
        if (batchSize < 1 || batchSize > 200) {
            batchSize = 20;
        }
        if (leaseDurationSeconds < 5) {
            leaseDurationSeconds = 60;
        }
        if (maxAttempts < 1 || maxAttempts > 10) {
            maxAttempts = 3;
        }
        if (baseBackoffSeconds < 1) {
            baseBackoffSeconds = 2;
        }
        if (maxBackoffSeconds < baseBackoffSeconds) {
            maxBackoffSeconds = 120;
        }
    }
}
