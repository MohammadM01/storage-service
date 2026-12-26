package com.objectstorage.scanning;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.time.Duration;

/**
 * Externalized configuration for malware scanning (local ClamAV TCP {@code zINSTREAM} or
 * ephemeral Vercel Sandbox ClamAV via REST API).
 * Scanner host/port and sandbox coordinates stay configurable for independent cloud hosting.
 */
@ConfigurationProperties(prefix = "malware.scan")
public record ScanProperties(
        Boolean enabled,
        String provider,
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
        Integer maxAttempts,
        String sandboxApiBaseUrl,
        String sandboxToken,
        String vercelOidcToken,
        String sandboxTeamId,
        String sandboxProjectId,
        String sandboxSnapshotId,
        String sandboxSnapshotName,
        Integer sandboxVcpus,
        Integer sandboxTimeoutMs,
        String sandboxAllowedDomain
) {
    public ScanProperties(Boolean enabled,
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
                          Integer maxAttempts) {
        this(enabled, "clamav", host, port, connectTimeoutMs, readTimeoutMs, maxStreamBytes,
                maxSignatureAgeHours, chunkSizeBytes, workerEnabled, pollIntervalMs, maxConcurrency,
                leaseDurationSeconds, baseBackoffSeconds, maxBackoffSeconds, maxAttempts,
                "https://api.vercel.com", "", "", "", "", "", "obstrix-clamav", 2, 180_000, "");
    }

    @ConstructorBinding
    public ScanProperties {
        enabled = enabled != null ? enabled : true;
        provider = (provider != null && !provider.isBlank()) ? provider.trim().toLowerCase() : "clamav";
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
        sandboxApiBaseUrl = (sandboxApiBaseUrl != null && !sandboxApiBaseUrl.isBlank())
                ? sandboxApiBaseUrl.trim().replaceAll("/+$", "") : "https://api.vercel.com";
        sandboxToken = sandboxToken != null ? sandboxToken.trim() : "";
        vercelOidcToken = vercelOidcToken != null ? vercelOidcToken.trim() : "";
        sandboxTeamId = sandboxTeamId != null ? sandboxTeamId.trim() : "";
        sandboxProjectId = sandboxProjectId != null ? sandboxProjectId.trim() : "";
        sandboxSnapshotId = sandboxSnapshotId != null ? sandboxSnapshotId.trim() : "";
        sandboxSnapshotName = (sandboxSnapshotName != null && !sandboxSnapshotName.isBlank())
                ? sandboxSnapshotName.trim() : "obstrix-clamav";
        sandboxVcpus = (sandboxVcpus != null && sandboxVcpus >= 1 && sandboxVcpus <= 4) ? sandboxVcpus : 2;
        sandboxTimeoutMs = (sandboxTimeoutMs != null && sandboxTimeoutMs >= 30_000 && sandboxTimeoutMs <= 600_000)
                ? sandboxTimeoutMs : 180_000;
        sandboxAllowedDomain = sandboxAllowedDomain != null ? sandboxAllowedDomain.trim() : "";
    }

    /**
     * Prefers Vercel's auto-rotated {@code VERCEL_OIDC_TOKEN} when present, falling back to
     * {@code OBSTRIX_SANDBOX_TOKEN}. Never log or expose the returned value.
     */
    public String effectiveSandboxToken() {
        return !vercelOidcToken.isBlank() ? vercelOidcToken : sandboxToken;
    }

    public boolean usesOidcToken() {
        return !vercelOidcToken.isBlank();
    }

    public Duration leaseDuration() {
        return Duration.ofSeconds(leaseDurationSeconds);
    }

    public Duration maxSignatureAge() {
        return Duration.ofHours(maxSignatureAgeHours);
    }
}
