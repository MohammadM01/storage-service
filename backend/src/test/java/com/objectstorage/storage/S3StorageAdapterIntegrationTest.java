package com.objectstorage.storage;

import com.objectstorage.storage.s3.S3StorageAdapter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

import java.io.ByteArrayInputStream;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real SeaweedFS 4.58 integration tests for the production {@link S3StorageAdapter}.
 */
@Testcontainers
class S3StorageAdapterIntegrationTest {

    private static final String ACCESS_KEY = SeaweedFsTestFixture.randomCredential("adp-acc");
    private static final String SECRET_KEY = SeaweedFsTestFixture.randomCredential("adp-sec");

    @Container
    private static final GenericContainer<?> SEAWEEDFS =
            SeaweedFsTestFixture.newSeaweedFsContainer(ACCESS_KEY, SECRET_KEY);

    private static S3Client s3Client;
    private static String bucket;
    private static ObjectStoragePort storage;

    @BeforeAll
    static void setUp() {
        s3Client = SeaweedFsTestFixture.newS3Client(SEAWEEDFS, ACCESS_KEY, SECRET_KEY);
        bucket = SeaweedFsTestFixture.uniqueBucketName("adapter");
        s3Client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        storage = new S3StorageAdapter(s3Client, bucket);
    }

    @AfterAll
    static void tearDown() {
        if (s3Client != null) {
            s3Client.close();
        }
    }

    @Test
    void shouldPutHeadGetCopyDeleteAndVerifyChecksumIntegrity() throws Exception {
        byte[] payload = SeaweedFsTestFixture.deterministicPayload("adapter-roundtrip", 16_384);
        String expectedBase64 = SeaweedFsTestFixture.sha256Base64(payload);
        String key = "files/" + UUID.randomUUID() + ".bin";
        String copyKey = "files/" + UUID.randomUUID() + "-copy.bin";

        // PUT with explicit SHA-256 (checksumSHA256 only, never combined with checksumAlgorithm)
        StorageResult<PutReceipt> put = storage.putObject(
                key, new ByteArrayInputStream(payload), payload.length, "application/octet-stream", expectedBase64);
        assertTrue(put.isSuccess());
        assertEquals(expectedBase64, put.value().sha256Base64());

        // HEAD returns exact size and metadata
        StorageResult<ObjectMetadata> head = storage.headObject(key);
        assertTrue(head.isSuccess());
        assertEquals(payload.length, head.value().sizeBytes());

        // GET streams identical bytes and closes cleanly via try-with-resources
        StorageResult<ObjectStreamHandle> get = storage.getObject(key);
        assertTrue(get.isSuccess());
        byte[] downloaded;
        try (ObjectStreamHandle handle = get.value()) {
            downloaded = handle.inputStream().readAllBytes();
        }
        assertArrayEquals(payload, downloaded);

        // COPY to a distinct key preserves exact bytes
        StorageResult<PutReceipt> copied = storage.copyObject(key, copyKey);
        assertTrue(copied.isSuccess());
        try (ObjectStreamHandle copyHandle = storage.getObject(copyKey).value()) {
            assertArrayEquals(payload, copyHandle.inputStream().readAllBytes());
        }

        // DELETE removes original; subsequent GET returns CONFIRMED_ABSENT, HEAD returns UNKNOWN_OUTCOME
        StorageResult<Void> deleted = storage.deleteObject(key);
        assertTrue(deleted.isSuccess());
        assertTrue(deleted.isQuotaReleaseSafe());

        StorageResult<ObjectStreamHandle> missingGet = storage.getObject(key);
        assertEquals(StorageOutcome.CONFIRMED_ABSENT, missingGet.outcome());
        assertTrue(missingGet.isQuotaReleaseSafe());

        StorageResult<ObjectMetadata> missingHead = storage.headObject(key);
        assertEquals(StorageOutcome.UNKNOWN_OUTCOME, missingHead.outcome());
        assertFalse(missingHead.isQuotaReleaseSafe());
    }

    @Test
    void shouldClassifyBadChecksumMissingBucketAndAccessDenied() {
        byte[] payload = SeaweedFsTestFixture.deterministicPayload("bad-sum", 1024);
        byte[] different = SeaweedFsTestFixture.deterministicPayload("other-sum", 1024);
        String wrongBase64 = SeaweedFsTestFixture.sha256Base64(different);

        StorageResult<PutReceipt> badPut = storage.putObject(
                "files/" + UUID.randomUUID(),
                new ByteArrayInputStream(payload),
                payload.length,
                "application/octet-stream",
                wrongBase64);
        assertEquals(StorageOutcome.INTEGRITY_MISMATCH, badPut.outcome());

        // Missing bucket on GET -> MISSING_BUCKET (never safe for quota release)
        ObjectStoragePort missingBucketPort = new S3StorageAdapter(s3Client, "no-such-bucket-" + UUID.randomUUID());
        StorageResult<ObjectStreamHandle> missingBucket = missingBucketPort.getObject("any-key");
        assertEquals(StorageOutcome.MISSING_BUCKET, missingBucket.outcome());
        assertFalse(missingBucket.isQuotaReleaseSafe());

        // Invalid secret -> ACCESS_DENIED
        try (S3Client badClient = SeaweedFsTestFixture.newS3Client(
                SEAWEEDFS, ACCESS_KEY, SeaweedFsTestFixture.randomCredential("wrong"))) {
            ObjectStoragePort badAuthPort = new S3StorageAdapter(badClient, bucket);
            StorageResult<ObjectMetadata> denied = badAuthPort.headObject("any-key");
            assertEquals(StorageOutcome.ACCESS_DENIED, denied.outcome());
            assertFalse(denied.isQuotaReleaseSafe());
        }
    }
}
