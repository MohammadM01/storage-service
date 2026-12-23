package com.objectstorage.storage;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListBucketsResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stage 0A technical spike verifying basic S3 operations between AWS SDK for Java v2
 * (default checksum behaviour) and a pinned single-node SeaweedFS container.
 *
 * Scope: basic connectivity, bucket creation, PUT, HEAD, GET, round-trip SHA-256,
 * DELETE, missing-object diagnostics (GET/HEAD), and duplicate DELETE behaviour.
 * Multipart uploads and pre-signed URLs are intentionally out of scope for Stage 0A.
 */
@Testcontainers
class SeaweedFsCompatibilityTest {

    private static final Logger log = LoggerFactory.getLogger(SeaweedFsCompatibilityTest.class);

    // Temporary test-only credentials generated per run (never logged).
    private static final String TEST_ACCESS_KEY = SeaweedFsTestFixture.randomCredential("test");
    private static final String TEST_SECRET_KEY = SeaweedFsTestFixture.randomCredential("secret");

    // Expose only the S3 API port on a dynamically assigned host port (no admin ports exposed).
    @Container
    private static final GenericContainer<?> SEAWEEDFS =
            SeaweedFsTestFixture.newSeaweedFsContainer(TEST_ACCESS_KEY, TEST_SECRET_KEY);

    private static S3Client s3Client;

    @BeforeAll
    static void setUpClient() {
        s3Client = SeaweedFsTestFixture.newS3Client(SEAWEEDFS, TEST_ACCESS_KEY, TEST_SECRET_KEY);

        log.info("Initialized S3Client against SeaweedFS {} on mapped S3 port {}",
                SeaweedFsTestFixture.SEAWEEDFS_IMAGE,
                SEAWEEDFS.getMappedPort(SeaweedFsTestFixture.S3_PORT));
    }

    @AfterAll
    static void tearDownClient() {
        if (s3Client != null) {
            s3Client.close();
        }
    }

    // TEST 01 — Container and S3 connectivity
    @Test
    void shouldConnectToSeaweedFsS3Endpoint() {
        // Arrange
        assertTrue(SEAWEEDFS.isRunning(), "SeaweedFS container must be running");

        // Act
        ListBucketsResponse response = s3Client.listBuckets();

        // Assert
        assertNotNull(response);
        assertTrue(response.sdkHttpResponse().isSuccessful(),
                "ListBuckets should return a 2xx HTTP response");
        log.info("TEST 01 ListBuckets status={}, bucketCount={}",
                response.sdkHttpResponse().statusCode(), response.buckets().size());
    }

    // TEST 02 — Bucket creation
    @Test
    void shouldCreateBucketAndConfirmExistence() {
        // Arrange
        String bucket = uniqueBucketName();

        // Act
        s3Client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        HeadBucketResponse head = s3Client.headBucket(HeadBucketRequest.builder().bucket(bucket).build());

        // Assert
        assertTrue(head.sdkHttpResponse().isSuccessful());
        boolean presentInList = s3Client.listBuckets().buckets().stream()
                .anyMatch(b -> bucket.equals(b.name()));
        assertTrue(presentInList, "Created bucket must appear in ListBuckets");
        log.info("TEST 02 CreateBucket/HeadBucket status={}", head.sdkHttpResponse().statusCode());
    }

    // TEST 03 — Object upload
    @Test
    void shouldUploadDeterministicObjectBytes() {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = uniqueObjectKey("upload");
        byte[] payload = deterministicPayload("stage-0a-upload", 1024);

        // Act
        PutObjectResponse response = s3Client.putObject(
                PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .contentType("application/octet-stream")
                        .contentLength((long) payload.length)
                        .build(),
                RequestBody.fromBytes(payload));

        // Assert
        assertTrue(response.sdkHttpResponse().isSuccessful());
        assertNotNull(response.eTag());
        assertFalse(response.eTag().isBlank(), "Uploaded object should return a non-blank ETag");
        log.info("TEST 03 PutObject status={}, eTag={}",
                response.sdkHttpResponse().statusCode(), response.eTag());
    }

    // TEST 04 — Object metadata
    @Test
    void shouldReturnExpectedMetadataViaHeadObject() {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = uniqueObjectKey("metadata");
        byte[] payload = deterministicPayload("stage-0a-metadata", 2048);
        s3Client.putObject(
                PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .contentType("text/plain")
                        .contentLength((long) payload.length)
                        .metadata(Map.of("origin", "stage-0a-test"))
                        .build(),
                RequestBody.fromBytes(payload));

        // Act
        HeadObjectResponse head = s3Client.headObject(
                HeadObjectRequest.builder().bucket(bucket).key(key).build());

        // Assert
        assertTrue(head.sdkHttpResponse().isSuccessful());
        assertEquals((long) payload.length, head.contentLength());
        assertEquals("text/plain", head.contentType());
        assertEquals("stage-0a-test", head.metadata().get("origin"));
        log.info("TEST 04 HeadObject status={}, length={}, contentType={}, metadata={}",
                head.sdkHttpResponse().statusCode(), head.contentLength(),
                head.contentType(), head.metadata());
    }

    // TEST 05 — Object download
    @Test
    void shouldDownloadExactStoredBytes() throws IOException {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = uniqueObjectKey("download");
        byte[] expected = deterministicPayload("stage-0a-download", 4096);
        uploadBytes(bucket, key, expected);

        // Act
        byte[] actual;
        int statusCode;
        try (ResponseInputStream<GetObjectResponse> stream = s3Client.getObject(
                GetObjectRequest.builder().bucket(bucket).key(key).build())) {
            statusCode = stream.response().sdkHttpResponse().statusCode();
            actual = stream.readAllBytes();
        }

        // Assert
        assertEquals(200, statusCode);
        assertArrayEquals(expected, actual);
        log.info("TEST 05 GetObject status={}, bytesRead={}", statusCode, actual.length);
    }

    // TEST 06 — Content integrity (round-trip SHA-256)
    // Note: This verifies client-side round-trip byte equality only; it does NOT independently
    // prove that SeaweedFS enforced server-side checksum validation during PUT.
    @Test
    void shouldPreserveSha256DigestAcrossRoundTrip() throws IOException {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = uniqueObjectKey("integrity");
        byte[] original = deterministicPayload("stage-0a-sha256", 8192);
        String expectedSha256 = sha256Hex(original);
        uploadBytes(bucket, key, original);

        // Act
        byte[] downloaded;
        try (ResponseInputStream<GetObjectResponse> stream = s3Client.getObject(
                GetObjectRequest.builder().bucket(bucket).key(key).build())) {
            downloaded = stream.readAllBytes();
        }
        String actualSha256 = sha256Hex(downloaded);

        // Assert
        assertEquals(expectedSha256, actualSha256);
        log.info("TEST 06 Round-trip SHA-256 matched (digest length={} hex chars)", actualSha256.length());
    }

    // TEST 07 — Object deletion
    @Test
    void shouldDeleteObjectAndConfirmSubsequentHeadFails() {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = uniqueObjectKey("delete");
        uploadBytes(bucket, key, deterministicPayload("stage-0a-delete", 512));

        // Act
        DeleteObjectResponse deleteResponse = s3Client.deleteObject(
                DeleteObjectRequest.builder().bucket(bucket).key(key).build());

        // Assert
        assertTrue(deleteResponse.sdkHttpResponse().isSuccessful());
        S3Exception headException = assertThrows(S3Exception.class, () ->
                s3Client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build()));
        assertEquals(404, headException.statusCode());
        log.info("TEST 07 DeleteObject status={}, post-delete HeadObject exception={}, status={}, errorCode={}",
                deleteResponse.sdkHttpResponse().statusCode(),
                headException.getClass().getSimpleName(),
                headException.statusCode(),
                extractErrorCode(headException));
    }

    // TEST 08 — Missing object behaviour (existing bucket, both GET and HEAD)
    // Intentionally captures exact SDK exception type, HTTP status, and error code without
    // generalizing an observed 404 into a universal confirmed-absence rule (missing buckets,
    // permission errors, and transport failures must remain distinct per RD-05).
    @Test
    void shouldCaptureMissingObjectBehaviourForGetAndHead() {
        // Arrange
        String bucket = createIsolatedBucket();
        String missingKey = uniqueObjectKey("does-not-exist");

        // Act
        S3Exception getException = assertThrows(S3Exception.class, () -> {
            try (ResponseInputStream<GetObjectResponse> ignored = s3Client.getObject(
                    GetObjectRequest.builder().bucket(bucket).key(missingKey).build())) {
                ignored.readAllBytes();
            }
        });
        S3Exception headException = assertThrows(S3Exception.class, () ->
                s3Client.headObject(HeadObjectRequest.builder().bucket(bucket).key(missingKey).build()));

        // Assert
        assertEquals(404, getException.statusCode());
        assertEquals(404, headException.statusCode());
        log.info("TEST 08 Missing GET: exception={}, status={}, errorCode={}",
                getException.getClass().getSimpleName(),
                getException.statusCode(),
                extractErrorCode(getException));
        log.info("TEST 08 Missing HEAD: exception={}, status={}, errorCode={}",
                headException.getClass().getSimpleName(),
                headException.statusCode(),
                extractErrorCode(headException));
    }

    // TEST 09 — Duplicate deletion
    @Test
    void shouldHandleDuplicateDeletionSafely() {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = uniqueObjectKey("duplicate-delete");
        uploadBytes(bucket, key, deterministicPayload("stage-0a-dup-delete", 256));
        DeleteObjectResponse firstDelete = s3Client.deleteObject(
                DeleteObjectRequest.builder().bucket(bucket).key(key).build());

        // Act
        DeleteObjectResponse secondDelete = s3Client.deleteObject(
                DeleteObjectRequest.builder().bucket(bucket).key(key).build());

        // Assert
        assertTrue(firstDelete.sdkHttpResponse().isSuccessful());
        assertTrue(secondDelete.sdkHttpResponse().isSuccessful());
        log.info("TEST 09 Duplicate DeleteObject: firstStatus={}, secondStatus={}",
                firstDelete.sdkHttpResponse().statusCode(),
                secondDelete.sdkHttpResponse().statusCode());
    }

    private static String createIsolatedBucket() {
        String bucket = uniqueBucketName();
        s3Client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        return bucket;
    }

    private static void uploadBytes(String bucket, String key, byte[] payload) {
        s3Client.putObject(
                PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .contentType("application/octet-stream")
                        .contentLength((long) payload.length)
                        .build(),
                RequestBody.fromBytes(payload));
    }

    private static String uniqueBucketName() {
        return SeaweedFsTestFixture.uniqueBucketName("stage0a");
    }

    private static String uniqueObjectKey(String prefix) {
        return SeaweedFsTestFixture.uniqueObjectKey(prefix);
    }

    private static byte[] deterministicPayload(String label, int sizeBytes) {
        return SeaweedFsTestFixture.deterministicPayload(label, sizeBytes);
    }

    private static String sha256Hex(byte[] data) {
        return SeaweedFsTestFixture.sha256Hex(data);
    }

    private static String extractErrorCode(S3Exception exception) {
        return SeaweedFsTestFixture.extractErrorCode(exception);
    }
}
