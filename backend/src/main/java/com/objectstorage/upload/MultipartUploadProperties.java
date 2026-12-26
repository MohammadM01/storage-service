package com.objectstorage.upload;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Configuration properties for application-proxied multipart uploads, background SHA-256
 * verification, and inactive session expiry/abort cleanup.
 */
@ConfigurationProperties(prefix = "app.multipart")
public record MultipartUploadProperties(
        int defaultPartSizeBytes,
        boolean workerEnabled,
        long verificationPollIntervalMs,
        long expiryPollIntervalMs,
        int batchSize,
        long leaseDurationSeconds,
        long baseBackoffSeconds,
        long maxBackoffSeconds,
        long inactivityExpiryHours
) {
    public static final int EIGHT_MIB = 8 * 1024 * 1024;
    public static final int FIVE_MIB = 5 * 1024 * 1024;
    public static final int MAX_PART_SIZE_BYTES = 32 * 1024 * 1024;
    public static final long SIMPLE_MAX_BYTES = 100L * 1024 * 1024;
    public static final long MULTIPART_MAX_BYTES = 1024L * 1024 * 1024;
    public static final int MAX_CONCURRENT_UPLOADS = 3;

    public MultipartUploadProperties {
        if (defaultPartSizeBytes < FIVE_MIB || defaultPartSizeBytes > MAX_PART_SIZE_BYTES) {
            defaultPartSizeBytes = EIGHT_MIB;
        }
        if (verificationPollIntervalMs <= 0L) {
            verificationPollIntervalMs = 5_000L;
        }
        if (expiryPollIntervalMs <= 0L) {
            expiryPollIntervalMs = 60_000L;
        }
        if (batchSize <= 0) {
            batchSize = 4;
        }
        if (leaseDurationSeconds <= 0L) {
            leaseDurationSeconds = 120L;
        }
        if (baseBackoffSeconds <= 0L) {
            baseBackoffSeconds = 5L;
        }
        if (maxBackoffSeconds < baseBackoffSeconds) {
            maxBackoffSeconds = 300L;
        }
        if (inactivityExpiryHours <= 0L) {
            inactivityExpiryHours = 24L;
        }
    }

    public Duration inactivityExpiry() {
        return Duration.ofHours(inactivityExpiryHours);
    }

    public Duration leaseDuration() {
        return Duration.ofSeconds(leaseDurationSeconds);
    }
}
