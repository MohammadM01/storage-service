package com.objectstorage.storage;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * Segregated storage port for generating short-lived SigV4 pre-signed transfer URLs locally
 * (no AWS SDK types exposed outside infrastructure adapters).
 *
 * Security invariants:
 * - Signs against the configured browser-reachable {@code publicEndpoint} (never internal Docker hostnames).
 * - Never exposes permanent credentials.
 * - {@link PresignedRequest#toString()} redacts the signed URL and headers so they cannot leak into logs.
 */
public interface StorageUrlSigner {

    PresignedRequest presignDownload(String objectKey,
                                     String downloadFilename,
                                     String contentType,
                                     Duration ttl);

    /**
     * Issues a short-lived SigV4 pre-signed GET URL with {@code Content-Disposition: inline}
     * strictly for server-validated safe preview MIME types (never HTML/SVG/JS/unknown).
     */
    default PresignedRequest presignPreview(String objectKey,
                                            String filename,
                                            String contentType,
                                            Duration ttl) {
        return presignDownload(objectKey, filename, contentType, ttl);
    }

    PresignedRequest presignUploadPart(String objectKey,
                                       String providerUploadId,
                                       int partNumber,
                                       long exactContentLength,
                                       String expectedSha256Base64,
                                       Duration ttl);

    record PresignedRequest(
            URI url,
            String method,
            Map<String, String> requiredHeaders,
            Instant expiresAt
    ) {
        @Override
        public String toString() {
            return "PresignedRequest{method='" + method + "', expiresAt=" + expiresAt + ", url=[REDACTED]}";
        }
    }
}
