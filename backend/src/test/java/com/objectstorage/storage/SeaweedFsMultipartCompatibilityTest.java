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
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListPartsRequest;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;
import software.amazon.awssdk.services.s3.model.Part;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stage 0B technical spike verifying multipart upload compatibility between AWS SDK for Java v2
 * (default checksum behaviour) and chrislusf/seaweedfs:4.58 via Testcontainers.
 *
 * Note on memory vs. production streaming:
 * These tests construct deterministic in-memory byte arrays and slice them via zero-copy
 * ByteArrayInputStream offsets so assertions stay simple and repeatable. Production code must
 * stream directly from HTTP/storage without buffering entire 100 MiB–1 GiB files in JVM heap.
 */
@Testcontainers
class SeaweedFsMultipartCompatibilityTest {

    private static final Logger log = LoggerFactory.getLogger(SeaweedFsMultipartCompatibilityTest.class);

    private static final int MIB = 1024 * 1024;
    private static final int KIB = 1024;
    private static final int PART_SIZE_8_MIB = 8 * MIB;
    private static final int MIN_NON_FINAL_PART_SIZE = 5 * MIB;

    // Temporary test-only credentials generated per run (never printed).
    private static final String TEST_ACCESS_KEY = SeaweedFsTestFixture.randomCredential("mp-test");
    private static final String TEST_SECRET_KEY = SeaweedFsTestFixture.randomCredential("mp-secret");

    @Container
    private static final GenericContainer<?> SEAWEEDFS =
            SeaweedFsTestFixture.newSeaweedFsContainer(TEST_ACCESS_KEY, TEST_SECRET_KEY);

    private static S3Client s3Client;

    @BeforeAll
    static void setUpClient() {
        s3Client = SeaweedFsTestFixture.newS3Client(SEAWEEDFS, TEST_ACCESS_KEY, TEST_SECRET_KEY);
        log.info("Initialized multipart S3Client against {} on mapped port {}",
                SeaweedFsTestFixture.SEAWEEDFS_IMAGE,
                SEAWEEDFS.getMappedPort(SeaweedFsTestFixture.S3_PORT));
    }

    @AfterAll
    static void tearDownClient() {
        if (s3Client != null) {
            s3Client.close();
        }
    }

    // TEST 01 — Multipart initiation
    @Test
    void shouldInitiateMultipartUploadAndReturnProviderUploadId() {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("mp-init");
        String uploadId = null;

        try {
            // Act
            CreateMultipartUploadResponse response = initiateMultipart(bucket, key);
            uploadId = response.uploadId();

            // Assert
            assertTrue(response.sdkHttpResponse().isSuccessful());
            assertNotNull(uploadId);
            assertFalse(uploadId.isBlank(), "Provider upload ID must not be blank");
            log.info("TEST 01 CreateMultipartUpload status={}, uploadIdLength={}",
                    response.sdkHttpResponse().statusCode(), uploadId.length());
        } finally {
            abortQuietly(bucket, key, uploadId);
        }
    }

    // TEST 02 — Multipart upload and completion (20 MiB = 8 MiB + 8 MiB + 4 MiB)
    @Test
    void shouldUploadCompleteAndVerify20MiBMultipartObject() throws IOException {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("mp-20mib");
        byte[] payload = SeaweedFsTestFixture.deterministicPayload("stage-0b-20mib", 20 * MIB);
        String expectedSha256 = SeaweedFsTestFixture.sha256Hex(payload);
        String uploadId = initiateMultipart(bucket, key).uploadId();
        boolean completed = false;

        try {
            // Act: upload 8 MiB, 8 MiB, 4 MiB and record ETags in an application-owned manifest
            List<CompletedPart> manifest = new ArrayList<>();
            manifest.add(uploadSlice(s3Client, bucket, key, uploadId, 1, payload, 0, PART_SIZE_8_MIB));
            manifest.add(uploadSlice(s3Client, bucket, key, uploadId, 2, payload, PART_SIZE_8_MIB, PART_SIZE_8_MIB));
            manifest.add(uploadSlice(s3Client, bucket, key, uploadId, 3, payload, 2 * PART_SIZE_8_MIB, 4 * MIB));

            CompleteMultipartUploadResponse completeResponse = completeUpload(bucket, key, uploadId, manifest);
            completed = true;

            // Assert
            assertTrue(completeResponse.sdkHttpResponse().isSuccessful());
            verifyDownloadedMatches(bucket, key, payload, expectedSha256);
            log.info("TEST 02 CompleteMultipartUpload (20 MiB) status={}, eTag={}",
                    completeResponse.sdkHttpResponse().statusCode(), completeResponse.eTag());
        } finally {
            if (!completed) {
                abortQuietly(bucket, key, uploadId);
            }
        }
    }

    // TEST 03 — ListParts verification (used for verification, not manifest construction)
    @Test
    void shouldVerifyUploadedPartsViaListParts() {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("mp-listparts");
        byte[] part1Bytes = SeaweedFsTestFixture.deterministicPayload("mp-lp-1", MIN_NON_FINAL_PART_SIZE);
        byte[] part2Bytes = SeaweedFsTestFixture.deterministicPayload("mp-lp-2", 256 * KIB);
        String uploadId = initiateMultipart(bucket, key).uploadId();

        try {
            CompletedPart recorded1 = uploadSlice(s3Client, bucket, key, uploadId, 1, part1Bytes, 0, part1Bytes.length);
            CompletedPart recorded2 = uploadSlice(s3Client, bucket, key, uploadId, 2, part2Bytes, 0, part2Bytes.length);
            List<CompletedPart> appManifest = List.of(recorded1, recorded2);

            // Act
            ListPartsResponse listResponse = s3Client.listParts(ListPartsRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .uploadId(uploadId)
                    .build());

            // Assert: cross-check provider inventory against our application-owned manifest
            assertTrue(listResponse.sdkHttpResponse().isSuccessful());
            assertEquals(appManifest.size(), listResponse.parts().size());
            for (int i = 0; i < appManifest.size(); i++) {
                CompletedPart expected = appManifest.get(i);
                Part actual = listResponse.parts().get(i);
                long expectedSize = (i == 0) ? part1Bytes.length : part2Bytes.length;

                assertEquals(expected.partNumber(), actual.partNumber());
                assertEquals(expectedSize, actual.size());
                assertEquals(expected.eTag(), actual.eTag());
            }
            log.info("TEST 03 ListParts verified {} parts against application manifest (status={})",
                    listResponse.parts().size(), listResponse.sdkHttpResponse().statusCode());
        } finally {
            abortQuietly(bucket, key, uploadId);
        }
    }

    // TEST 04 — Out-of-order uploads (3, 1, 2) completed in ascending order (1, 2, 3)
    @Test
    void shouldCompleteOutOfOrderUploadedParts() throws IOException {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("mp-ooo");
        int totalSize = (2 * MIN_NON_FINAL_PART_SIZE) + (512 * KIB);
        byte[] payload = SeaweedFsTestFixture.deterministicPayload("stage-0b-ooo", totalSize);
        String expectedSha256 = SeaweedFsTestFixture.sha256Hex(payload);
        String uploadId = initiateMultipart(bucket, key).uploadId();
        boolean completed = false;

        try {
            // Act: upload parts in order 3 -> 1 -> 2
            CompletedPart p3 = uploadSlice(s3Client, bucket, key, uploadId, 3,
                    payload, 2 * MIN_NON_FINAL_PART_SIZE, 512 * KIB);
            CompletedPart p1 = uploadSlice(s3Client, bucket, key, uploadId, 1,
                    payload, 0, MIN_NON_FINAL_PART_SIZE);
            CompletedPart p2 = uploadSlice(s3Client, bucket, key, uploadId, 2,
                    payload, MIN_NON_FINAL_PART_SIZE, MIN_NON_FINAL_PART_SIZE);

            List<CompletedPart> orderedManifest = List.of(p1, p2, p3);
            CompleteMultipartUploadResponse response = completeUpload(bucket, key, uploadId, orderedManifest);
            completed = true;

            // Assert
            assertTrue(response.sdkHttpResponse().isSuccessful());
            verifyDownloadedMatches(bucket, key, payload, expectedSha256);
            log.info("TEST 04 Out-of-order (3,1,2) completed cleanly, status={}, eTag={}",
                    response.sdkHttpResponse().statusCode(), response.eTag());
        } finally {
            if (!completed) {
                abortQuietly(bucket, key, uploadId);
            }
        }
    }

    // TEST 05 — Resumable upload across closed/fresh S3Client without re-uploading parts 1 & 2
    @Test
    void shouldResumeMultipartUploadWithFreshClient() throws IOException {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("mp-resume");
        int totalSize = (2 * MIN_NON_FINAL_PART_SIZE) + (1 * MIB);
        byte[] payload = SeaweedFsTestFixture.deterministicPayload("stage-0b-resume", totalSize);
        String expectedSha256 = SeaweedFsTestFixture.sha256Hex(payload);

        String uploadId;
        List<CompletedPart> manifest = new ArrayList<>();
        try (S3Client initialClient = SeaweedFsTestFixture.newS3Client(SEAWEEDFS, TEST_ACCESS_KEY, TEST_SECRET_KEY)) {
            uploadId = initialClient.createMultipartUpload(CreateMultipartUploadRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .contentType("application/octet-stream")
                    .build()).uploadId();
            manifest.add(uploadSlice(initialClient, bucket, key, uploadId, 1,
                    payload, 0, MIN_NON_FINAL_PART_SIZE));
            manifest.add(uploadSlice(initialClient, bucket, key, uploadId, 2,
                    payload, MIN_NON_FINAL_PART_SIZE, MIN_NON_FINAL_PART_SIZE));
        } // Original client closed to simulate disconnect/restart

        // Act: fresh client checks provider inventory and uploads ONLY missing part 3
        boolean completed = false;
        try (S3Client resumedClient = SeaweedFsTestFixture.newS3Client(SEAWEEDFS, TEST_ACCESS_KEY, TEST_SECRET_KEY)) {
            try {
                ListPartsResponse existing = resumedClient.listParts(ListPartsRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .uploadId(uploadId)
                        .build());

                Set<Integer> confirmedPartNumbers = new HashSet<>();
                for (Part part : existing.parts()) {
                    confirmedPartNumbers.add(part.partNumber());
                }
                assertEquals(Set.of(1, 2), confirmedPartNumbers, "Only parts 1 and 2 should exist before resume");

                if (!confirmedPartNumbers.contains(3)) {
                    manifest.add(uploadSlice(resumedClient, bucket, key, uploadId, 3,
                            payload, 2 * MIN_NON_FINAL_PART_SIZE, 1 * MIB));
                }
                manifest.sort(Comparator.comparingInt(CompletedPart::partNumber));

                CompleteMultipartUploadResponse response = resumedClient.completeMultipartUpload(
                        CompleteMultipartUploadRequest.builder()
                                .bucket(bucket)
                                .key(key)
                                .uploadId(uploadId)
                                .multipartUpload(CompletedMultipartUpload.builder().parts(manifest).build())
                                .build());
                completed = true;

                // Assert
                assertTrue(response.sdkHttpResponse().isSuccessful());
                verifyDownloadedMatches(bucket, key, payload, expectedSha256);
                log.info("TEST 05 Resumed upload completed with fresh client, status={}, eTag={}",
                        response.sdkHttpResponse().statusCode(), response.eTag());
            } finally {
                if (!completed) {
                    resumedClient.abortMultipartUpload(AbortMultipartUploadRequest.builder()
                            .bucket(bucket).key(key).uploadId(uploadId).build());
                }
            }
        }
    }

    // TEST 06 — Part replacement (overwrite same part number before completion)
    @Test
    void shouldReplaceUploadedPartWithUpdatedContent() throws IOException {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("mp-replace");
        byte[] part1Old = SeaweedFsTestFixture.deterministicPayload("part1-OLD", MIN_NON_FINAL_PART_SIZE);
        byte[] part1New = SeaweedFsTestFixture.deterministicPayload("part1-NEW", MIN_NON_FINAL_PART_SIZE);
        byte[] part2 = SeaweedFsTestFixture.deterministicPayload("part2-FINAL", 128 * KIB);

        byte[] expectedCombined = new byte[part1New.length + part2.length];
        System.arraycopy(part1New, 0, expectedCombined, 0, part1New.length);
        System.arraycopy(part2, 0, expectedCombined, part1New.length, part2.length);
        String expectedSha256 = SeaweedFsTestFixture.sha256Hex(expectedCombined);

        String uploadId = initiateMultipart(bucket, key).uploadId();
        boolean completed = false;

        try {
            // Act: upload part 1 twice with different content, plus part 2
            CompletedPart oldPart1 = uploadSlice(s3Client, bucket, key, uploadId, 1, part1Old, 0, part1Old.length);
            CompletedPart newPart1 = uploadSlice(s3Client, bucket, key, uploadId, 1, part1New, 0, part1New.length);
            CompletedPart finalPart2 = uploadSlice(s3Client, bucket, key, uploadId, 2, part2, 0, part2.length);

            log.info("TEST 06 Part 1 replacement ETags: old={}, new={}", oldPart1.eTag(), newPart1.eTag());

            CompleteMultipartUploadResponse response = completeUpload(
                    bucket, key, uploadId, List.of(newPart1, finalPart2));
            completed = true;

            // Assert
            assertTrue(response.sdkHttpResponse().isSuccessful());
            verifyDownloadedMatches(bucket, key, expectedCombined, expectedSha256);
            log.info("TEST 06 Completed with replaced part 1, status={}, eTag={}",
                    response.sdkHttpResponse().statusCode(), response.eTag());
        } finally {
            if (!completed) {
                abortQuietly(bucket, key, uploadId);
            }
        }
    }

    // TEST 07 — Abort multipart upload
    @Test
    void shouldAbortMultipartUploadAndHideObject() {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("mp-abort");
        byte[] part1 = SeaweedFsTestFixture.deterministicPayload("mp-abort-part1", 256 * KIB);
        String uploadId = initiateMultipart(bucket, key).uploadId();
        uploadSlice(s3Client, bucket, key, uploadId, 1, part1, 0, part1.length);

        // Act
        var abortResponse = s3Client.abortMultipartUpload(AbortMultipartUploadRequest.builder()
                .bucket(bucket)
                .key(key)
                .uploadId(uploadId)
                .build());

        // Assert: object must not be visible, and capture exact ListParts error after abort
        assertTrue(abortResponse.sdkHttpResponse().isSuccessful());

        S3Exception headEx = assertThrows(S3Exception.class, () ->
                s3Client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build()));
        assertEquals(404, headEx.statusCode());

        S3Exception listPartsEx = assertThrows(S3Exception.class, () ->
                s3Client.listParts(ListPartsRequest.builder()
                        .bucket(bucket).key(key).uploadId(uploadId).build()));
        assertEquals(404, listPartsEx.statusCode(), "Expected HTTP 404 from ListParts after abort");
        assertEquals("NoSuchUpload", SeaweedFsTestFixture.extractErrorCode(listPartsEx),
                "Expected NoSuchUpload error code from ListParts after abort");

        log.info("TEST 07 Abort status={}, post-abort HeadObject={}/{}, post-abort ListParts={}/{}/{}",
                abortResponse.sdkHttpResponse().statusCode(),
                headEx.statusCode(), SeaweedFsTestFixture.extractErrorCode(headEx),
                listPartsEx.getClass().getSimpleName(), listPartsEx.statusCode(),
                SeaweedFsTestFixture.extractErrorCode(listPartsEx));
    }

    // TEST 08 — Invalid completion manifest (incorrect/stale ETag)
    @Test
    void shouldCaptureInvalidCompletionManifestBehaviour() {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("mp-bad-etag");
        byte[] part1 = SeaweedFsTestFixture.deterministicPayload("mp-bad-etag", 256 * KIB);
        String uploadId = initiateMultipart(bucket, key).uploadId();
        boolean completedUnexpectedly = false;

        try {
            CompletedPart validPart = uploadSlice(s3Client, bucket, key, uploadId, 1, part1, 0, part1.length);
            CompletedPart tamperedPart = CompletedPart.builder()
                    .partNumber(1)
                    .eTag("\"00000000000000000000000000000000\"")
                    .build();

            // Act & Assert: AWS S3 rejects mismatched ETags with an S3Exception (InvalidPart).
            // Do not weaken this assertion if SeaweedFS fails to reject it.
            try {
                CompleteMultipartUploadResponse response = completeUpload(
                        bucket, key, uploadId, List.of(tamperedPart));
                completedUnexpectedly = true;
                log.error("TEST 08 INCOMPATIBILITY: SeaweedFS ACCEPTED bogus ETag! status={}, validETag={}, returnedETag={}",
                        response.sdkHttpResponse().statusCode(), validPart.eTag(), response.eTag());
                throw new AssertionError("Expected S3Exception for invalid ETag, but CompleteMultipartUpload succeeded with HTTP "
                        + response.sdkHttpResponse().statusCode());
            } catch (S3Exception ex) {
                log.info("TEST 08 Invalid ETag rejected: exception={}, status={}, errorCode={}, validETag={}",
                        ex.getClass().getSimpleName(), ex.statusCode(),
                        SeaweedFsTestFixture.extractErrorCode(ex), validPart.eTag());
                assertEquals(400, ex.statusCode(), "Expected HTTP 400 for invalid ETag");
                assertEquals("InvalidPart", SeaweedFsTestFixture.extractErrorCode(ex),
                        "Expected InvalidPart error code for invalid ETag");
            }
        } finally {
            if (!completedUnexpectedly) {
                abortQuietly(bucket, key, uploadId);
            }
        }
    }

    // TEST 09 — Small final part (< 5 MiB) after a valid 5 MiB non-final part
    @Test
    void shouldAllowSmallFinalPartBelow5MiB() throws IOException {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("mp-small-final");
        int finalPartSize = 128 * KIB;
        byte[] payload = SeaweedFsTestFixture.deterministicPayload("stage-0b-small-final",
                MIN_NON_FINAL_PART_SIZE + finalPartSize);
        String expectedSha256 = SeaweedFsTestFixture.sha256Hex(payload);
        String uploadId = initiateMultipart(bucket, key).uploadId();
        boolean completed = false;

        try {
            // Act
            CompletedPart p1 = uploadSlice(s3Client, bucket, key, uploadId, 1, payload, 0, MIN_NON_FINAL_PART_SIZE);
            CompletedPart p2 = uploadSlice(s3Client, bucket, key, uploadId, 2, payload,
                    MIN_NON_FINAL_PART_SIZE, finalPartSize);
            CompleteMultipartUploadResponse response = completeUpload(bucket, key, uploadId, List.of(p1, p2));
            completed = true;

            // Assert
            assertTrue(response.sdkHttpResponse().isSuccessful());
            verifyDownloadedMatches(bucket, key, payload, expectedSha256);
            log.info("TEST 09 Small final part ({} KiB) completed, status={}",
                    finalPartSize / KIB, response.sdkHttpResponse().statusCode());
        } finally {
            if (!completed) {
                abortQuietly(bucket, key, uploadId);
            }
        }
    }

    // TEST 10 — ListParts pagination with maxParts=2 across 4 uploaded parts
    @Test
    void shouldPaginateListPartsWithoutGapsOrDuplicates() {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("mp-pagination");
        byte[] fullPart = SeaweedFsTestFixture.deterministicPayload("mp-page-nonfinal", MIN_NON_FINAL_PART_SIZE);
        byte[] lastPart = SeaweedFsTestFixture.deterministicPayload("mp-page-final", 64 * KIB);
        String uploadId = initiateMultipart(bucket, key).uploadId();

        try {
            uploadSlice(s3Client, bucket, key, uploadId, 1, fullPart, 0, fullPart.length);
            uploadSlice(s3Client, bucket, key, uploadId, 2, fullPart, 0, fullPart.length);
            uploadSlice(s3Client, bucket, key, uploadId, 3, fullPart, 0, fullPart.length);
            uploadSlice(s3Client, bucket, key, uploadId, 4, lastPart, 0, lastPart.length);

            // Act: fetch page by page using maxParts=2
            List<Integer> collectedPartNumbers = new ArrayList<>();
            int pageCount = 0;
            Integer marker = null;
            boolean truncated;
            do {
                ListPartsRequest.Builder req = ListPartsRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .uploadId(uploadId)
                        .maxParts(2);
                if (marker != null) {
                    req.partNumberMarker(marker);
                }
                ListPartsResponse page = s3Client.listParts(req.build());
                pageCount++;
                for (Part part : page.parts()) {
                    collectedPartNumbers.add(part.partNumber());
                }
                truncated = Boolean.TRUE.equals(page.isTruncated());
                marker = page.nextPartNumberMarker();
                log.info("TEST 10 Page {}: count={}, isTruncated={}, nextMarker={}",
                        pageCount, page.parts().size(), truncated, marker);
            } while (truncated && pageCount < 10);

            // Assert: strictly 4 unique ordered parts across >= 2 pages
            assertFalse(truncated, "Pagination should terminate before safety limit");
            assertEquals(List.of(1, 2, 3, 4), collectedPartNumbers);
            assertTrue(pageCount >= 2, "Expected at least 2 pages with maxParts=2 across 4 parts");
        } finally {
            abortQuietly(bucket, key, uploadId);
        }
    }

    // TEST 11 — Parallel multipart upload using bounded 4-thread ExecutorService
    @Test
    void shouldUploadMultipartPartsInParallelWithBoundedExecutor() throws Exception {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("mp-parallel");
        int totalSize = (3 * MIN_NON_FINAL_PART_SIZE) + (1 * MIB);
        byte[] payload = SeaweedFsTestFixture.deterministicPayload("stage-0b-parallel", totalSize);
        String expectedSha256 = SeaweedFsTestFixture.sha256Hex(payload);
        String uploadId = initiateMultipart(bucket, key).uploadId();
        boolean completed = false;

        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            List<Callable<CompletedPart>> tasks = List.of(
                    () -> uploadSlice(s3Client, bucket, key, uploadId, 1, payload, 0, MIN_NON_FINAL_PART_SIZE),
                    () -> uploadSlice(s3Client, bucket, key, uploadId, 2, payload, MIN_NON_FINAL_PART_SIZE, MIN_NON_FINAL_PART_SIZE),
                    () -> uploadSlice(s3Client, bucket, key, uploadId, 3, payload, 2 * MIN_NON_FINAL_PART_SIZE, MIN_NON_FINAL_PART_SIZE),
                    () -> uploadSlice(s3Client, bucket, key, uploadId, 4, payload, 3 * MIN_NON_FINAL_PART_SIZE, 1 * MIB)
            );

            // Act: submit concurrently, collect Futures safely (propagating failures), sort manifest
            List<Future<CompletedPart>> futures = new ArrayList<>();
            for (Callable<CompletedPart> task : tasks) {
                futures.add(executor.submit(task));
            }
            List<CompletedPart> manifest = new ArrayList<>();
            for (Future<CompletedPart> future : futures) {
                try {
                    manifest.add(future.get(60, TimeUnit.SECONDS));
                } catch (ExecutionException e) {
                    cancelRemaining(futures);
                    Throwable cause = e.getCause();
                    if (cause instanceof Exception ex) {
                        throw ex;
                    }
                    throw new RuntimeException(cause);
                } catch (Exception e) {
                    cancelRemaining(futures);
                    throw e;
                }
            }
            manifest.sort(Comparator.comparingInt(CompletedPart::partNumber));

            CompleteMultipartUploadResponse response = completeUpload(bucket, key, uploadId, manifest);
            completed = true;

            // Assert
            assertTrue(response.sdkHttpResponse().isSuccessful());
            verifyDownloadedMatches(bucket, key, payload, expectedSha256);
            log.info("TEST 11 Parallel upload (4 threads) completed cleanly, status={}, eTag={}",
                    response.sdkHttpResponse().statusCode(), response.eTag());
        } finally {
            shutdownExecutor(executor);
            if (!completed) {
                abortQuietly(bucket, key, uploadId);
            }
        }
    }

    private static String createIsolatedBucket() {
        String bucket = SeaweedFsTestFixture.uniqueBucketName("stage0b");
        s3Client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        return bucket;
    }

    private static CreateMultipartUploadResponse initiateMultipart(String bucket, String key) {
        return s3Client.createMultipartUpload(CreateMultipartUploadRequest.builder()
                .bucket(bucket)
                .key(key)
                .contentType("application/octet-stream")
                .build());
    }

    private static CompletedPart uploadSlice(S3Client client,
                                             String bucket,
                                             String key,
                                             String uploadId,
                                             int partNumber,
                                             byte[] source,
                                             int offset,
                                             int length) {
        // Zero-copy slice over deterministic test array; production uses live streaming InputStream.
        UploadPartResponse response = client.uploadPart(
                UploadPartRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .uploadId(uploadId)
                        .partNumber(partNumber)
                        .contentLength((long) length)
                        .build(),
                RequestBody.fromInputStream(new ByteArrayInputStream(source, offset, length), length));

        assertTrue(response.sdkHttpResponse().isSuccessful(),
                "UploadPart " + partNumber + " should return 2xx");
        assertNotNull(response.eTag());
        assertFalse(response.eTag().isBlank(), "UploadPart " + partNumber + " ETag must not be blank");

        return CompletedPart.builder()
                .partNumber(partNumber)
                .eTag(response.eTag())
                .build();
    }

    private static CompleteMultipartUploadResponse completeUpload(String bucket,
                                                                    String key,
                                                                    String uploadId,
                                                                    List<CompletedPart> orderedManifest) {
        return s3Client.completeMultipartUpload(CompleteMultipartUploadRequest.builder()
                .bucket(bucket)
                .key(key)
                .uploadId(uploadId)
                .multipartUpload(CompletedMultipartUpload.builder()
                        .parts(orderedManifest)
                        .build())
                .build());
    }

    private static void verifyDownloadedMatches(String bucket,
                                                String key,
                                                byte[] expected,
                                                String expectedSha256) throws IOException {
        HeadObjectResponse head = s3Client.headObject(HeadObjectRequest.builder()
                .bucket(bucket)
                .key(key)
                .build());
        assertEquals((long) expected.length, head.contentLength(), "Final object size mismatch");

        // Compare bytes incrementally in 64 KiB chunks while hashing to avoid duplicating the full array.
        MessageDigest digest = sha256Digest();
        byte[] buffer = new byte[64 * KIB];
        int offset = 0;

        try (ResponseInputStream<GetObjectResponse> stream = s3Client.getObject(
                GetObjectRequest.builder().bucket(bucket).key(key).build())) {
            int read;
            while ((read = stream.read(buffer)) != -1) {
                for (int i = 0; i < read; i++) {
                    if (offset + i >= expected.length || buffer[i] != expected[offset + i]) {
                        throw new AssertionError("Byte mismatch at offset " + (offset + i));
                    }
                }
                digest.update(buffer, 0, read);
                offset += read;
            }
        }

        assertEquals(expected.length, offset, "Downloaded byte count mismatch");
        assertEquals(expectedSha256, HexFormat.of().formatHex(digest.digest()), "SHA-256 mismatch");
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable in JDK 21", e);
        }
    }

    private static void abortQuietly(String bucket, String key, String uploadId) {
        if (uploadId == null || uploadId.isBlank()) {
            return;
        }
        try {
            s3Client.abortMultipartUpload(AbortMultipartUploadRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .uploadId(uploadId)
                    .build());
        } catch (NoSuchUploadException ignored) {
            // Expected when the upload was already aborted or completed.
        } catch (S3Exception ex) {
            if (ex.statusCode() == 404 && "NoSuchUpload".equals(SeaweedFsTestFixture.extractErrorCode(ex))) {
                return;
            }
            // Report unexpected cleanup failures without masking any original test failure.
            log.warn("Unexpected cleanup failure during AbortMultipartUpload: bucket={}, status={}, errorCode={}",
                    bucket, ex.statusCode(), SeaweedFsTestFixture.extractErrorCode(ex), ex);
        } catch (RuntimeException ex) {
            log.warn("Unexpected runtime failure during AbortMultipartUpload cleanup: bucket={}", bucket, ex);
        }
    }

    private static void cancelRemaining(List<Future<CompletedPart>> futures) {
        for (Future<CompletedPart> future : futures) {
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
    }

    private static void shutdownExecutor(ExecutorService executor) {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(15, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
