package com.objectstorage.scanning;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Externalized configuration for malware scanning (ClamAV TCP INSTREAM).
 * Scanner host and port stay configurable for independent cloud hosting.
 */
@ConfigurationProperties(prefix = "malware.scan")
public record ScanProperties(
        Boolean enabled,
        String host,
        Integer port,
        Integer connectTimeoutMs,
        Integer readTimeoutMs,
        Long maxStreamBytes,
        Long maxSignatureAgeHours,
        Integer chunkSizeBytes,
        Boolean workerEnabled,
        Long pollIntervalMs,
        Integer maxConcurrency,
        Long leaseDurationSeconds,
        Long baseBackoffSeconds,
        Long maxBackoffSeconds,
        Integer maxAttempts
) {
    public ScanProperties {
        enabled = enabled != null ? enabled : true;
        host = (host != null && !host.isBlank()) ? host.trim() : "127.0.0.1";
        port = (port != null && port > 0 && port <= 65535) ? port : 3310;
        connectTimeoutMs = (connectTimeoutMs != null && connectTimeoutMs > 0) ? connectTimeoutMs : 5_000;
        readTimeoutMs = (readTimeoutMs != null && readTimeoutMs > 0) ? readTimeoutMs : 300_000;
        maxStreamBytes = (maxStreamBytes != null && maxStreamBytes > 0) ? maxStreamBytes : 1024L * 1024L * 1024L;
        maxSignatureAgeHours = (maxSignatureAgeHours != null && maxSignatureAgeHours > 0) ? maxSignatureAgeHours : 72L;
        chunkSizeBytes = (chunkSizeBytes != null && chunkSizeBytes >= 1024 && chunkSizeBytes <= 1_048_576)
                ? chunkSizeBytes : 65_536;
        workerEnabled = workerEnabled != null ? workerEnabled : true;
        pollIntervalMs = (pollIntervalMs != null && pollIntervalMs >= 500) ? pollIntervalMs : 3_000L;
        maxConcurrency = (maxConcurrency != null && maxConcurrency >= 1 && maxConcurrency <= 16) ? maxConcurrency : 2;
        leaseDurationSeconds = (leaseDurationSeconds != null && leaseDurationSeconds >= 30) ? leaseDurationSeconds : 180L;
        baseBackoffSeconds = (baseBackoffSeconds != null && baseBackoffSeconds >= 1) ? baseBackoffSeconds : 5L;
        maxBackoffSeconds = (maxBackoffSeconds != null && maxBackoffSeconds >= baseBackoffSeconds) ? maxBackoffSeconds : 300L;
        maxAttempts = (maxAttempts != null && maxAttempts >= 1 && maxAttempts <= 10) ? maxAttempts : 3;
    }

    public Duration leaseDuration() {
        return Duration.ofSeconds(leaseDurationSeconds);
    }

    public Duration maxSignatureAge() {
        return Duration.ofHours(maxSignatureAgeHours);
    }
}
