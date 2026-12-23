package com.objectstorage.storage.s3;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies Backblaze B2-compatible checksum opt-out preserves default SeaweedFS behavior
 * while omitting {@code x-amz-checksum-sha256} / {@code ChecksumAlgorithm.SHA256} when disabled.
 */
class S3B2ChecksumCompatibilityTest {

    private static final String SAMPLE_SHA256_B64 = "uU0nuZNNPgilLlLX2n2r+sSE7+N6U4DukIj3rOLvzek=";

    @Test
    void putObjectOmitsChecksumHeadersWhenDisabledAndSendsWhenEnabled() {
        byte[] data = "hello world".getBytes(StandardCharsets.UTF_8);

        S3Client s3B2 = mock(S3Client.class);
        when(s3B2.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().eTag("etag-1").build());

        S3StorageAdapter b2Adapter = new S3StorageAdapter(s3B2, "obstrix-test-bucket", false);
        assertTrue(b2Adapter.putObject("obj/1", new ByteArrayInputStream(data), data.length, "text/plain", SAMPLE_SHA256_B64).isSuccess());
        ArgumentCaptor<PutObjectRequest> b2Captor = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(s3B2).putObject(b2Captor.capture(), any(RequestBody.class));
        assertNull(b2Captor.getValue().checksumSHA256());
        assertNull(b2Captor.getValue().checksumAlgorithm());

        S3Client s3Default = mock(S3Client.class);
        when(s3Default.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().eTag("etag-2").build());
        S3StorageAdapter defaultAdapter = new S3StorageAdapter(s3Default, "local-bucket");
        assertTrue(defaultAdapter.putObject("obj/2", new ByteArrayInputStream(data), data.length, "text/plain", SAMPLE_SHA256_B64).isSuccess());
        ArgumentCaptor<PutObjectRequest> defCaptor = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(s3Default).putObject(defCaptor.capture(), any(RequestBody.class));
        assertEquals(SAMPLE_SHA256_B64, defCaptor.getValue().checksumSHA256());
    }

    @Test
    void uploadPartOmitsChecksumWhenDisabled() {
        byte[] data = "chunk".getBytes(StandardCharsets.UTF_8);
        S3Client s3 = mock(S3Client.class);
        when(s3.uploadPart(any(UploadPartRequest.class), any(RequestBody.class)))
                .thenReturn(UploadPartResponse.builder().eTag("part-etag").build());

        S3MultipartStorageAdapter adapter = new S3MultipartStorageAdapter(s3, "obstrix-test-bucket", false);
        assertTrue(adapter.uploadPart("obj/m", "upload-id", 1, new ByteArrayInputStream(data), data.length, SAMPLE_SHA256_B64).isSuccess());

        ArgumentCaptor<UploadPartRequest> captor = ArgumentCaptor.forClass(UploadPartRequest.class);
        verify(s3).uploadPart(captor.capture(), any(RequestBody.class));
        assertNull(captor.getValue().checksumSHA256());
    }

    @Test
    void presignUploadPartUsesVirtualHostedStyleAndOmitsChecksumHeaderWhenDisabled() {
        try (S3Presigner presigner = S3Presigner.builder()
                .endpointOverride(URI.create("https://s3.example.test"))
                .region(Region.of("us-east-1"))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("synthetic-test-key", "synthetic-test-secret")))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(false).build())
                .build()) {
            S3UrlSignerAdapter signer = new S3UrlSignerAdapter(presigner, "obstrix-test-bucket", false);
            var req = signer.presignUploadPart("objects/test/1", "up-123", 1, 1024L, SAMPLE_SHA256_B64, Duration.ofMinutes(5));
            assertEquals("obstrix-test-bucket.s3.example.test", req.url().getHost());
            assertFalse(req.requiredHeaders().containsKey("x-amz-checksum-sha256"));
            assertFalse(req.url().getQuery().contains("x-amz-checksum-sha256"));
        }
    }
}
