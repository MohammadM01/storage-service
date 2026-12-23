package com.objectstorage.storage.s3;

import com.objectstorage.storage.StorageUrlSigner;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3UrlSignerAdapterTest {

    private static S3Presigner newPresigner(String endpoint) {
        return S3Presigner.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("AKIAEXAMPLETEST", "SECRETEXAMPLETESTKEY12345")))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

    @Test
    void presignDownloadUsesPublicEndpointClampsTtlTo5MinAndRedactsToString() {
        try (S3Presigner presigner = newPresigner("https://storage.example.test")) {
            StorageUrlSigner signer = new S3UrlSignerAdapter(presigner, "obstrix-private");
            Instant before = Instant.now();

            StorageUrlSigner.PresignedRequest req = signer.presignDownload(
                    "objects/u/f/v1", "quarterly report.pdf", "application/pdf", Duration.ofHours(2));

            assertEquals("GET", req.method());
            assertEquals("storage.example.test", req.url().getHost());
            assertEquals("https", req.url().getScheme());
            assertTrue(req.url().getPath().startsWith("/obstrix-private/objects/u/f/v1"));
            assertTrue(req.url().getQuery().contains("X-Amz-Signature="));
            assertTrue(req.url().getQuery().contains("response-content-disposition=attachment"));
            assertFalse(req.expiresAt().isAfter(before.plus(Duration.ofMinutes(5)).plusSeconds(2)));
            assertFalse(req.toString().contains("X-Amz-Signature"));
            assertTrue(req.toString().contains("[REDACTED]"));
        }
    }

    @Test
    void presignUploadPartClampsTtlTo15MinAndExposesOnlyAllowedBrowserHeaders() {
        try (S3Presigner presigner = newPresigner("http://127.0.0.1:8333")) {
            StorageUrlSigner signer = new S3UrlSignerAdapter(presigner, "obstrix-private");
            String shaB64 = Base64.getEncoder().encodeToString(HexFormat.of().parseHex("a".repeat(64)));
            Instant before = Instant.now();

            StorageUrlSigner.PresignedRequest req = signer.presignUploadPart(
                    "objects/u/f/v1", "mp-123", 3, 8 * 1024 * 1024L, shaB64, Duration.ofHours(1));

            assertEquals("PUT", req.method());
            assertEquals("127.0.0.1", req.url().getHost());
            assertEquals(8333, req.url().getPort());
            assertFalse(req.expiresAt().isAfter(before.plus(Duration.ofMinutes(15)).plusSeconds(2)));
            assertEquals(shaB64, req.requiredHeaders().get("x-amz-checksum-sha256"));
            assertFalse(req.requiredHeaders().containsKey("Content-Length"),
                    "Must never ask browsers to manually set forbidden Content-Length header");
            assertFalse(req.requiredHeaders().containsKey("Host"),
                    "Must never ask browsers to manually set forbidden Host header");
            assertFalse(req.url().toString().contains("SECRETEXAMPLETESTKEY12345"),
                    "Permanent secret key must never appear in signed URL");
        }
    }
}
