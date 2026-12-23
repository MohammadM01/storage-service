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
import software.amazon.awssdk.services.s3.model.CORSConfiguration;
import software.amazon.awssdk.services.s3.model.CORSRule;
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListPartsRequest;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;
import software.amazon.awssdk.services.s3.model.Part;
import software.amazon.awssdk.services.s3.model.PutBucketCorsRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedUploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.UploadPartPresignRequest;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stage 0C compatibility spike verifying credentials, missing bucket vs. missing object
 * error semantics, SigV4 pre-signed GET/PUT/UploadPart URLs, expiry, content-length signing,
 * explicit SHA-256 checksum enforcement, and HTTP-level CORS preflight behaviour against
 * chrislusf/seaweedfs:4.58 via Testcontainers.
 *
 * Security rule: never log complete pre-signed URLs, credentials, or Authorization headers.
 */
@Testcontainers
class SeaweedFsSignedUrlCompatibilityTest {

    private static final Logger log = LoggerFactory.getLogger(SeaweedFsSignedUrlCompatibilityTest.class);
    private static final Pattern XML_CODE_PATTERN = Pattern.compile("<Code>([^<]+)</Code>");

    // Temporary test-only credentials generated per run (never printed).
    private static final String TEST_ACCESS_KEY = SeaweedFsTestFixture.randomCredential("sig-test");
    private static final String TEST_SECRET_KEY = SeaweedFsTestFixture.randomCredential("sig-secret");

    @Container
    private static final GenericContainer<?> SEAWEEDFS =
            SeaweedFsTestFixture.newSeaweedFsContainer(TEST_ACCESS_KEY, TEST_SECRET_KEY);

    private static S3Client s3Client;
    private static S3Presigner s3Presigner;
    private static HttpClient httpClient;

    @BeforeAll
    static void setUp() {
        s3Client = SeaweedFsTestFixture.newS3Client(SEAWEEDFS, TEST_ACCESS_KEY, TEST_SECRET_KEY);
        s3Presigner = SeaweedFsTestFixture.newS3Presigner(SEAWEEDFS, TEST_ACCESS_KEY, TEST_SECRET_KEY);
        httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        log.info("Initialized Stage 0C S3Client, S3Presigner, and HttpClient against {} on mapped port {}",
                SeaweedFsTestFixture.SEAWEEDFS_IMAGE,
                SEAWEEDFS.getMappedPort(SeaweedFsTestFixture.S3_PORT));
    }

    @AfterAll
    static void tearDown() {
        if (s3Presigner != null) {
            s3Presigner.close();
        }
        if (s3Client != null) {
            s3Client.close();
        }
    }

    // TEST 01 — Valid credentials
    @Test
    void shouldAcceptConfiguredValidCredentials() {
        // Arrange
        String bucket = createIsolatedBucket();

        // Act
        HeadBucketResponse response = s3Client.headBucket(
                HeadBucketRequest.builder().bucket(bucket).build());

        // Assert
        assertTrue(response.sdkHttpResponse().isSuccessful());
        assertEquals(200, response.sdkHttpResponse().statusCode());
        log.info("TEST 01 Valid credentials HeadBucket status={}", response.sdkHttpResponse().statusCode());
    }

    // TEST 02 — Invalid credentials
    @Test
    void shouldRejectInvalidSecretCredential() {
        // Arrange
        String bucket = createIsolatedBucket();
        String wrongSecret = SeaweedFsTestFixture.randomCredential("wrong-secret");

        // Act & Assert
        try (S3Client badClient = SeaweedFsTestFixture.newS3Client(SEAWEEDFS, TEST_ACCESS_KEY, wrongSecret)) {
            S3Exception ex = assertThrows(S3Exception.class, () ->
                    badClient.headBucket(HeadBucketRequest.builder().bucket(bucket).build()));

            log.info("TEST 02 Invalid credentials rejected: exception={}, status={}, errorCode={}",
                    ex.getClass().getSimpleName(), ex.statusCode(),
                    SeaweedFsTestFixture.extractErrorCode(ex));
            assertTrue(ex.statusCode() == 403 || ex.statusCode() == 401,
                    "Expected HTTP 401/403 for invalid secret, got " + ex.statusCode());
        }
    }

    // TEST 03 — Missing bucket vs. missing object (GET and HEAD)
    @Test
    void shouldCompareMissingObjectVsMissingBucketForGetAndHead() {
        // Arrange
        String existingBucket = createIsolatedBucket();
        String missingBucket = SeaweedFsTestFixture.uniqueBucketName("nonexistent");
        String missingKey = SeaweedFsTestFixture.uniqueObjectKey("missing");

        // Act
        S3Exception missingObjGet = assertThrows(S3Exception.class, () -> {
            try (ResponseInputStream<GetObjectResponse> ignored = s3Client.getObject(
                    GetObjectRequest.builder().bucket(existingBucket).key(missingKey).build())) {
                ignored.readAllBytes();
            }
        });
        S3Exception missingObjHead = assertThrows(S3Exception.class, () ->
                s3Client.headObject(HeadObjectRequest.builder().bucket(existingBucket).key(missingKey).build()));

        S3Exception missingBucketGet = assertThrows(S3Exception.class, () -> {
            try (ResponseInputStream<GetObjectResponse> ignored = s3Client.getObject(
                    GetObjectRequest.builder().bucket(missingBucket).key(missingKey).build())) {
                ignored.readAllBytes();
            }
        });
        S3Exception missingBucketHead = assertThrows(S3Exception.class, () ->
                s3Client.headObject(HeadObjectRequest.builder().bucket(missingBucket).key(missingKey).build()));

        // Assert exact RD-05 distinguishing semantics:
        // GET carries an XML error body and reliably distinguishes missing object vs. missing bucket.
        assertEquals(NoSuchKeyException.class, missingObjGet.getClass());
        assertEquals(404, missingObjGet.statusCode());
        assertEquals("NoSuchKey", SeaweedFsTestFixture.extractErrorCode(missingObjGet));

        assertEquals(NoSuchBucketException.class, missingBucketGet.getClass());
        assertEquals(404, missingBucketGet.statusCode());
        assertEquals("NoSuchBucket", SeaweedFsTestFixture.extractErrorCode(missingBucketGet));

        // HEAD has no response body; SeaweedFS 4.58 surfaces both cases as NoSuchKey/404.
        // Do NOT treat HEAD 404 alone as sufficient to distinguish missing bucket vs. object
        // or to authorize irreversible quota release.
        assertEquals(NoSuchKeyException.class, missingObjHead.getClass());
        assertEquals(404, missingObjHead.statusCode());
        assertEquals("NoSuchKey", SeaweedFsTestFixture.extractErrorCode(missingObjHead));

        assertEquals(NoSuchKeyException.class, missingBucketHead.getClass());
        assertEquals(404, missingBucketHead.statusCode());
        assertEquals("NoSuchKey", SeaweedFsTestFixture.extractErrorCode(missingBucketHead));

        log.info("TEST 03 Missing object GET: exception={}, status={}, errorCode={}",
                missingObjGet.getClass().getSimpleName(), missingObjGet.statusCode(),
                SeaweedFsTestFixture.extractErrorCode(missingObjGet));
        log.info("TEST 03 Missing object HEAD: exception={}, status={}, errorCode={}",
                missingObjHead.getClass().getSimpleName(), missingObjHead.statusCode(),
                SeaweedFsTestFixture.extractErrorCode(missingObjHead));
        log.info("TEST 03 Missing bucket GET: exception={}, status={}, errorCode={}",
                missingBucketGet.getClass().getSimpleName(), missingBucketGet.statusCode(),
                SeaweedFsTestFixture.extractErrorCode(missingBucketGet));
        log.info("TEST 03 Missing bucket HEAD: exception={}, status={}, errorCode={}",
                missingBucketHead.getClass().getSimpleName(), missingBucketHead.statusCode(),
                SeaweedFsTestFixture.extractErrorCode(missingBucketHead));
    }

    // TEST 04 — Pre-signed GET via Java HttpClient (no AWS credentials supplied on request)
    @Test
    void shouldDownloadObjectUsingPresignedGetUrl() throws Exception {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("presign-get");
        byte[] expected = SeaweedFsTestFixture.deterministicPayload("stage-0c-get", 4096);
        uploadBytes(bucket, key, expected);

        PresignedGetObjectRequest presigned = s3Presigner.presignGetObject(GetObjectPresignRequest.builder()
                .signatureDuration(Duration.ofMinutes(2))
                .getObjectRequest(GetObjectRequest.builder().bucket(bucket).key(key).build())
                .build());

        // Act (never log full presigned URL)
        HttpRequest request = HttpRequest.newBuilder(presigned.url().toURI())
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();
        HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());

        // Assert
        assertEquals(200, response.statusCode());
        assertArrayEquals(expected, response.body());
        log.info("TEST 04 Pre-signed GET status={}, bytesReceived={}, signedQueryPresent={}",
                response.statusCode(), response.body().length,
                presigned.url().getQuery() != null && !presigned.url().getQuery().isBlank());
    }

    // TEST 05 — Pre-signed PUT via Java HttpClient
    @Test
    void shouldUploadObjectUsingPresignedPutUrl() throws Exception {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("presign-put");
        byte[] payload = SeaweedFsTestFixture.deterministicPayload("stage-0c-put", 8192);

        PresignedPutObjectRequest presigned = s3Presigner.presignPutObject(PutObjectPresignRequest.builder()
                .signatureDuration(Duration.ofMinutes(2))
                .putObjectRequest(PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .contentType("application/octet-stream")
                        .build())
                .build());

        // Act (never log full presigned URL)
        HttpRequest request = HttpRequest.newBuilder(presigned.url().toURI())
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(payload))
                .build();
        HttpResponse<String> putResponse = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        // Assert
        assertTrue(putResponse.statusCode() >= 200 && putResponse.statusCode() < 300,
                "Expected 2xx from pre-signed PUT, got " + putResponse.statusCode());
        byte[] stored = downloadBytes(bucket, key);
        assertArrayEquals(payload, stored);
        log.info("TEST 05 Pre-signed PUT status={}, eTagPresent={}, verifiedBytes={}",
                putResponse.statusCode(),
                putResponse.headers().firstValue("etag").isPresent(),
                stored.length);
    }

    // TEST 06 — Pre-signed multipart UploadPart via Java HttpClient
    @Test
    void shouldUploadMultipartPartUsingPresignedUrlAndComplete() throws Exception {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("presign-mp");
        byte[] payload = SeaweedFsTestFixture.deterministicPayload("stage-0c-mp-part", 512 * 1024);
        String uploadId = s3Client.createMultipartUpload(CreateMultipartUploadRequest.builder()
                .bucket(bucket)
                .key(key)
                .contentType("application/octet-stream")
                .build()).uploadId();
        boolean completed = false;

        try {
            PresignedUploadPartRequest presigned = s3Presigner.presignUploadPart(UploadPartPresignRequest.builder()
                    .signatureDuration(Duration.ofMinutes(2))
                    .uploadPartRequest(UploadPartRequest.builder()
                            .bucket(bucket)
                            .key(key)
                            .uploadId(uploadId)
                            .partNumber(1)
                            .build())
                    .build());

            // Act: upload part via HttpClient without AWS credentials
            HttpRequest request = HttpRequest.newBuilder(presigned.url().toURI())
                    .timeout(Duration.ofSeconds(20))
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(payload))
                    .build();
            HttpResponse<String> partResponse = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            assertTrue(partResponse.statusCode() >= 200 && partResponse.statusCode() < 300,
                    "Expected 2xx from pre-signed UploadPart, got " + partResponse.statusCode());
            String eTag = partResponse.headers().firstValue("etag")
                    .orElseThrow(() -> new AssertionError("Missing ETag header on pre-signed UploadPart response"));

            CompleteMultipartUploadResponse completeResponse = s3Client.completeMultipartUpload(
                    CompleteMultipartUploadRequest.builder()
                            .bucket(bucket)
                            .key(key)
                            .uploadId(uploadId)
                            .multipartUpload(CompletedMultipartUpload.builder()
                                    .parts(CompletedPart.builder().partNumber(1).eTag(eTag).build())
                                    .build())
                            .build());
            completed = true;

            // Assert
            assertTrue(completeResponse.sdkHttpResponse().isSuccessful());
            byte[] stored = downloadBytes(bucket, key);
            assertArrayEquals(payload, stored);
            log.info("TEST 06 Pre-signed UploadPart status={}, completeStatus={}, finalBytes={}",
                    partResponse.statusCode(),
                    completeResponse.sdkHttpResponse().statusCode(),
                    stored.length);
        } finally {
            if (!completed) {
                abortQuietly(bucket, key, uploadId);
            }
        }
    }

    // TEST 07 — Signed URL expiration (short-lived 2s TTL)
    @Test
    void shouldRejectPresignedUrlAfterExpiration() throws Exception {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("presign-expire");
        byte[] payload = SeaweedFsTestFixture.deterministicPayload("stage-0c-expire", 1024);
        uploadBytes(bucket, key, payload);

        PresignedGetObjectRequest presigned = s3Presigner.presignGetObject(GetObjectPresignRequest.builder()
                .signatureDuration(Duration.ofSeconds(2))
                .getObjectRequest(GetObjectRequest.builder().bucket(bucket).key(key).build())
                .build());
        URI signedUri = presigned.url().toURI();

        // Act 1: succeeds before expiration
        HttpResponse<byte[]> beforeExpiry = httpClient.send(
                HttpRequest.newBuilder(signedUri).timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, beforeExpiry.statusCode());
        assertArrayEquals(payload, beforeExpiry.body());

        // Bounded time-aware wait past expiration (+1.5s margin for second-granularity timestamps)
        Instant deadline = presigned.expiration().plusMillis(1500);
        parkUntilDeadline(deadline);

        // Act 2: must be rejected after expiration
        HttpResponse<String> afterExpiry = httpClient.send(
                HttpRequest.newBuilder(signedUri).timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        // Assert
        String xmlCode = extractXmlErrorCode(afterExpiry.body());
        log.info("TEST 07 Signed URL expiry: beforeStatus={}, afterStatus={}, xmlErrorCode={}",
                beforeExpiry.statusCode(), afterExpiry.statusCode(), xmlCode);
        assertEquals(403, afterExpiry.statusCode(),
                "Expected HTTP 403 after signed URL expiration, got " + afterExpiry.statusCode());
    }

    // TEST 08A — Signed PutObject Content-Length enforcement (positive + negative, independent keys)
    @Test
    void shouldEnforceSignedPutObjectContentLength() throws Exception {
        // Arrange
        String bucket = createIsolatedBucket();
        byte[] exactPayload = SeaweedFsTestFixture.deterministicPayload("stage-0c-exact-len", 1024);
        byte[] wrongSizePayload = SeaweedFsTestFixture.deterministicPayload("stage-0c-wrong-len", 2048);
        long signedLength = exactPayload.length;

        // Positive case: independent key, exact matching byte length succeeds and stores exact bytes.
        String okKey = SeaweedFsTestFixture.uniqueObjectKey("presign-len-ok");
        PresignedPutObjectRequest okPresigned = s3Presigner.presignPutObject(PutObjectPresignRequest.builder()
                .signatureDuration(Duration.ofMinutes(2))
                .putObjectRequest(PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(okKey)
                        .contentLength(signedLength)
                        .build())
                .build());
        assertTrue(okPresigned.signedHeaders().keySet().stream()
                        .anyMatch(h -> h.equalsIgnoreCase("content-length")),
                "Expected S3Presigner to sign content-length when explicitly provided");

        HttpResponse<String> okResponse = httpClient.send(
                HttpRequest.newBuilder(okPresigned.url().toURI())
                        .timeout(Duration.ofSeconds(15))
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(exactPayload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, okResponse.statusCode(), "Matching-length signed PUT should succeed");
        assertArrayEquals(exactPayload, downloadBytes(bucket, okKey));

        // Negative case: independent key, mismatched byte length is rejected and stores NO object.
        String badKey = SeaweedFsTestFixture.uniqueObjectKey("presign-len-bad");
        PresignedPutObjectRequest badPresigned = s3Presigner.presignPutObject(PutObjectPresignRequest.builder()
                .signatureDuration(Duration.ofMinutes(2))
                .putObjectRequest(PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(badKey)
                        .contentLength(signedLength)
                        .build())
                .build());

        HttpResponse<String> badResponse = httpClient.send(
                HttpRequest.newBuilder(badPresigned.url().toURI())
                        .timeout(Duration.ofSeconds(15))
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(wrongSizePayload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        String badXmlCode = extractXmlErrorCode(badResponse.body());
        log.info("TEST 08A Signed PutObject Content-Length: okStatus={}, badStatus={}, badErrorCode={}, signedHeaders={}",
                okResponse.statusCode(), badResponse.statusCode(), badXmlCode, badPresigned.signedHeaders().keySet());

        assertEquals(403, badResponse.statusCode());
        assertEquals("SignatureDoesNotMatch", badXmlCode);

        S3Exception headEx = assertThrows(NoSuchKeyException.class, () ->
                s3Client.headObject(HeadObjectRequest.builder().bucket(bucket).key(badKey).build()));
        assertEquals(404, headEx.statusCode());
    }

    // TEST 08B — Signed UploadPart Content-Length enforcement (do not assume PutObject proves UploadPart)
    @Test
    void shouldEnforceSignedUploadPartContentLength() throws Exception {
        // Arrange
        String bucket = createIsolatedBucket();
        String key = SeaweedFsTestFixture.uniqueObjectKey("presign-part-len");
        byte[] exactPart = SeaweedFsTestFixture.deterministicPayload("stage-0c-part-ok", 1024);
        byte[] wrongSizePart = SeaweedFsTestFixture.deterministicPayload("stage-0c-part-bad", 2048);
        String uploadId = s3Client.createMultipartUpload(CreateMultipartUploadRequest.builder()
                .bucket(bucket)
                .key(key)
                .contentType("application/octet-stream")
                .build()).uploadId();

        try {
            // Positive part 1: exact signed length succeeds.
            PresignedUploadPartRequest okPartReq = s3Presigner.presignUploadPart(UploadPartPresignRequest.builder()
                    .signatureDuration(Duration.ofMinutes(2))
                    .uploadPartRequest(UploadPartRequest.builder()
                            .bucket(bucket)
                            .key(key)
                            .uploadId(uploadId)
                            .partNumber(1)
                            .contentLength((long) exactPart.length)
                            .build())
                    .build());
            assertTrue(okPartReq.signedHeaders().keySet().stream()
                            .anyMatch(h -> h.equalsIgnoreCase("content-length")),
                    "Expected S3Presigner to sign UploadPart content-length");

            HttpResponse<String> okPartResp = httpClient.send(
                    HttpRequest.newBuilder(okPartReq.url().toURI())
                            .timeout(Duration.ofSeconds(15))
                            .PUT(HttpRequest.BodyPublishers.ofByteArray(exactPart))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, okPartResp.statusCode(), "Matching-length signed UploadPart should succeed");

            // Negative part 2: mismatched byte length must be rejected and NOT appear in ListParts.
            PresignedUploadPartRequest badPartReq = s3Presigner.presignUploadPart(UploadPartPresignRequest.builder()
                    .signatureDuration(Duration.ofMinutes(2))
                    .uploadPartRequest(UploadPartRequest.builder()
                            .bucket(bucket)
                            .key(key)
                            .uploadId(uploadId)
                            .partNumber(2)
                            .contentLength((long) exactPart.length)
                            .build())
                    .build());

            HttpResponse<String> badPartResp = httpClient.send(
                    HttpRequest.newBuilder(badPartReq.url().toURI())
                            .timeout(Duration.ofSeconds(15))
                            .PUT(HttpRequest.BodyPublishers.ofByteArray(wrongSizePart))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            String badXmlCode = extractXmlErrorCode(badPartResp.body());

            ListPartsResponse listed = s3Client.listParts(ListPartsRequest.builder()
                    .bucket(bucket).key(key).uploadId(uploadId).build());
            List<Integer> storedPartNumbers = listed.parts().stream().map(Part::partNumber).toList();

            log.info("TEST 08B Signed UploadPart Content-Length: okStatus={}, badStatus={}, badErrorCode={}, storedParts={}, signedHeaders={}",
                    okPartResp.statusCode(), badPartResp.statusCode(), badXmlCode,
                    storedPartNumbers, badPartReq.signedHeaders().keySet());

            assertEquals(403, badPartResp.statusCode());
            assertEquals("SignatureDoesNotMatch", badXmlCode);
            assertEquals(List.of(1), storedPartNumbers, "Rejected part 2 must not exist in ListParts");
        } finally {
            abortQuietly(bucket, key, uploadId);
        }
    }

    // TEST 09 — Controlled SHA-256 experiments (one variable at a time) + server-side rejection
    @Test
    void shouldEnforceServerSideSha256ChecksumValidation() throws Exception {
        // Arrange
        String bucket = createIsolatedBucket();
        byte[] payload = SeaweedFsTestFixture.deterministicPayload("stage-0c-checksum", 4096);
        String validSha256 = SeaweedFsTestFixture.sha256Base64(payload);
        String wrongSha256 = SeaweedFsTestFixture.sha256Base64(
                SeaweedFsTestFixture.deterministicPayload("stage-0c-different", 4096));

        // Controlled matrix varying ONLY (checksumAlgorithm, checksumSHA256, contentLength):
        runChecksumExperiment("EXP-1 alg+digest (no len)", bucket, payload, validSha256, true, true, false);
        runChecksumExperiment("EXP-2 alg+digest+len", bucket, payload, validSha256, true, true, true);
        runChecksumExperiment("EXP-3 digest only (no alg, no len)", bucket, payload, validSha256, false, true, false);
        runChecksumExperiment("EXP-4 digest+len (no alg)", bucket, payload, validSha256, false, true, true);
        runChecksumExperiment("EXP-5 alg+len (no explicit digest)", bucket, payload, validSha256, true, false, true);

        // Strict assertions on supported explicit header + fixed length path (no checksums disabled).
        String validKey = SeaweedFsTestFixture.uniqueObjectKey("checksum-valid-exact");
        PutObjectResponse validResponse = s3Client.putObject(
                PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(validKey)
                        .contentLength((long) payload.length)
                        .checksumSHA256(validSha256)
                        .build(),
                RequestBody.fromBytes(payload));
        assertTrue(validResponse.sdkHttpResponse().isSuccessful());
        assertEquals(validSha256, validResponse.checksumSHA256(),
                "Returned checksumSHA256 must exactly match expected Base64 SHA-256");

        // Invalid explicit SHA-256 via S3Client must be rejected SERVER-SIDE (400 BadDigest).
        String badSdkKey = SeaweedFsTestFixture.uniqueObjectKey("checksum-bad-sdk");
        S3Exception badSdkEx = assertThrows(S3Exception.class, () ->
                s3Client.putObject(
                        PutObjectRequest.builder()
                                .bucket(bucket)
                                .key(badSdkKey)
                                .contentLength((long) payload.length)
                                .checksumSHA256(wrongSha256)
                                .build(),
                        RequestBody.fromBytes(payload)));
        assertEquals(400, badSdkEx.statusCode());
        assertEquals("BadDigest", SeaweedFsTestFixture.extractErrorCode(badSdkEx));
        log.info("TEST 09B Invalid SHA-256 rejected SERVER-SIDE via S3Client: status={}, errorCode={}",
                badSdkEx.statusCode(), SeaweedFsTestFixture.extractErrorCode(badSdkEx));

        // Bypass SDK completely via presigned PUT carrying wrong x-amz-checksum-sha256.
        String badWireKey = SeaweedFsTestFixture.uniqueObjectKey("checksum-bad-wire");
        PresignedPutObjectRequest presignedBad = s3Presigner.presignPutObject(PutObjectPresignRequest.builder()
                .signatureDuration(Duration.ofMinutes(2))
                .putObjectRequest(PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(badWireKey)
                        .checksumSHA256(wrongSha256)
                        .build())
                .build());
        HttpResponse<String> wireResponse = httpClient.send(
                HttpRequest.newBuilder(presignedBad.url().toURI())
                        .timeout(Duration.ofSeconds(15))
                        .header("x-amz-checksum-sha256", wrongSha256)
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(payload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        String wireErrorCode = extractXmlErrorCode(wireResponse.body());
        assertEquals(400, wireResponse.statusCode());
        assertEquals("BadDigest", wireErrorCode);
        log.info("TEST 09C Raw wire PUT with wrong x-amz-checksum-sha256: status={}, xmlErrorCode={}, signedHeaders={}",
                wireResponse.statusCode(), wireErrorCode, presignedBad.signedHeaders().keySet());

        // Verify invalid content was NOT stored.
        S3Exception headEx = assertThrows(NoSuchKeyException.class, () ->
                s3Client.headObject(HeadObjectRequest.builder().bucket(bucket).key(badWireKey).build()));
        assertEquals(404, headEx.statusCode());
    }

    // TEST 10 — CORS preflight AND actual signed PUT with Origin header (HTTP-level, NOT real browser)
    @Test
    void shouldVerifyCorsPreflightAndActualSignedPutHeaders() throws Exception {
        // Arrange
        String bucket = createIsolatedBucket();
        String origin = "http://localhost:5173";
        String key = SeaweedFsTestFixture.uniqueObjectKey("cors-actual-put");
        byte[] payload = SeaweedFsTestFixture.deterministicPayload("stage-0c-cors", 2048);

        s3Client.putBucketCors(PutBucketCorsRequest.builder()
                .bucket(bucket)
                .corsConfiguration(CORSConfiguration.builder()
                        .corsRules(CORSRule.builder()
                                .allowedOrigins(origin)
                                .allowedMethods("GET", "PUT", "HEAD")
                                .allowedHeaders("Content-Type", "x-amz-checksum-sha256")
                                .exposeHeaders("ETag")
                                .maxAgeSeconds(300)
                                .build())
                        .build())
                .build());

        URI targetUri = URI.create("http://" + SEAWEEDFS.getHost() + ":"
                + SEAWEEDFS.getMappedPort(SeaweedFsTestFixture.S3_PORT) + "/" + bucket + "/" + key);

        // Act 1: OPTIONS preflights for PUT and GET
        HttpResponse<String> putPreflight = sendOptionsPreflight(targetUri, origin, "PUT", "content-type");
        HttpResponse<String> getPreflight = sendOptionsPreflight(targetUri, origin, "GET", "content-type");

        log.info("TEST 10 OPTIONS PUT: status={}, allowOrigin={}, allowMethods={}, allowHeaders={}, exposeHeaders={}",
                putPreflight.statusCode(),
                putPreflight.headers().firstValue("access-control-allow-origin").orElse("<absent>"),
                putPreflight.headers().firstValue("access-control-allow-methods").orElse("<absent>"),
                putPreflight.headers().firstValue("access-control-allow-headers").orElse("<absent>"),
                putPreflight.headers().firstValue("access-control-expose-headers").orElse("<absent>"));

        assertTrue(putPreflight.statusCode() == 200 || putPreflight.statusCode() == 204,
                "PUT preflight should return 200/204, got " + putPreflight.statusCode());
        assertEquals(origin, putPreflight.headers().firstValue("access-control-allow-origin").orElse(null),
                "Exact allowed origin must match (case-sensitive per CORS spec)");
        assertTrue(headerTokenSet(putPreflight, "access-control-allow-methods").contains("put"),
                "PUT preflight must allow PUT method");
        assertTrue(headerTokenSet(putPreflight, "access-control-allow-headers").contains("content-type"),
                "PUT preflight must allow content-type header");
        assertTrue(headerTokenSet(putPreflight, "access-control-expose-headers").contains("etag"),
                "PUT preflight must expose ETag header");

        assertTrue(getPreflight.statusCode() == 200 || getPreflight.statusCode() == 204,
                "GET preflight should return 200/204, got " + getPreflight.statusCode());
        assertEquals(origin, getPreflight.headers().firstValue("access-control-allow-origin").orElse(null));
        assertTrue(headerTokenSet(getPreflight, "access-control-allow-methods").contains("get"),
                "GET preflight must allow GET method");

        // Act 2: Actual pre-signed PUT WITH Origin header (verifying real response exposes ETag)
        PresignedPutObjectRequest presignedPut = s3Presigner.presignPutObject(PutObjectPresignRequest.builder()
                .signatureDuration(Duration.ofMinutes(2))
                .putObjectRequest(PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .contentType("application/octet-stream")
                        .build())
                .build());

        HttpResponse<String> actualPut = httpClient.send(
                HttpRequest.newBuilder(presignedPut.url().toURI())
                        .timeout(Duration.ofSeconds(15))
                        .header("Origin", origin)
                        .header("Content-Type", "application/octet-stream")
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(payload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        log.info("TEST 10 Actual signed PUT with Origin: status={}, allowOrigin={}, exposeHeaders={}, eTagPresent={}",
                actualPut.statusCode(),
                actualPut.headers().firstValue("access-control-allow-origin").orElse("<absent>"),
                actualPut.headers().firstValue("access-control-expose-headers").orElse("<absent>"),
                actualPut.headers().firstValue("etag").isPresent());

        // Assert standards-aware headers on actual response (HTTP-level only; browser test still pending)
        assertEquals(200, actualPut.statusCode());
        assertTrue(actualPut.headers().firstValue("etag").isPresent(), "Actual PUT response must include ETag");
        assertEquals(origin, actualPut.headers().firstValue("access-control-allow-origin").orElse(null),
                "Actual PUT response must echo exact allowed Origin");
        assertTrue(headerTokenSet(actualPut, "access-control-expose-headers").contains("etag"),
                "Actual PUT response must expose ETag via Access-Control-Expose-Headers");
    }

    private static void runChecksumExperiment(String label,
                                              String bucket,
                                              byte[] payload,
                                              String expectedSha256,
                                              boolean setAlgorithm,
                                              boolean setDigest,
                                              boolean setContentLength) {
        String key = SeaweedFsTestFixture.uniqueObjectKey("checksum-exp");
        PutObjectRequest.Builder builder = PutObjectRequest.builder().bucket(bucket).key(key);
        if (setAlgorithm) {
            builder.checksumAlgorithm(ChecksumAlgorithm.SHA256);
        }
        if (setDigest) {
            builder.checksumSHA256(expectedSha256);
        }
        if (setContentLength) {
            builder.contentLength((long) payload.length);
        }
        try {
            PutObjectResponse resp = s3Client.putObject(builder.build(), RequestBody.fromBytes(payload));
            boolean exactMatch = expectedSha256.equals(resp.checksumSHA256());
            log.info("TEST 09 {} -> SUCCESS status={}, returnedMatchesExpected={}, returnedNull={}",
                    label, resp.sdkHttpResponse().statusCode(), exactMatch, resp.checksumSHA256() == null);
        } catch (S3Exception ex) {
            log.info("TEST 09 {} -> S3Exception status={}, errorCode={}",
                    label, ex.statusCode(), SeaweedFsTestFixture.extractErrorCode(ex));
        }
    }

    private static Set<String> headerTokenSet(HttpResponse<?> response, String headerName) {
        return response.headers().allValues(headerName).stream()
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(String::toLowerCase)
                .collect(Collectors.toSet());
    }

    private static HttpResponse<String> sendOptionsPreflight(URI target,
                                                             String origin,
                                                             String requestedMethod,
                                                             String requestedHeaders) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(target)
                .timeout(Duration.ofSeconds(10))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", origin)
                .header("Access-Control-Request-Method", requestedMethod)
                .header("Access-Control-Request-Headers", requestedHeaders)
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String createIsolatedBucket() {
        String bucket = SeaweedFsTestFixture.uniqueBucketName("stage0c");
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

    private static byte[] downloadBytes(String bucket, String key) throws IOException {
        try (ResponseInputStream<GetObjectResponse> stream = s3Client.getObject(
                GetObjectRequest.builder().bucket(bucket).key(key).build())) {
            return stream.readAllBytes();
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
            log.warn("Unexpected cleanup failure during AbortMultipartUpload: bucket={}, status={}, errorCode={}",
                    bucket, ex.statusCode(), SeaweedFsTestFixture.extractErrorCode(ex), ex);
        } catch (RuntimeException ex) {
            log.warn("Unexpected runtime failure during AbortMultipartUpload cleanup: bucket={}", bucket, ex);
        }
    }

    private static void parkUntilDeadline(Instant deadline) {
        while (Instant.now().isBefore(deadline)) {
            long remainingMs = Duration.between(Instant.now(), deadline).toMillis();
            if (remainingMs <= 0) {
                break;
            }
            LockSupport.parkNanos(Duration.ofMillis(Math.min(remainingMs, 250)).toNanos());
            if (Thread.interrupted()) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for signed URL expiration");
            }
        }
    }

    private static String extractXmlErrorCode(String body) {
        if (body == null || body.isBlank()) {
            return "<empty>";
        }
        Matcher matcher = XML_CODE_PATTERN.matcher(body);
        return matcher.find() ? matcher.group(1) : "<none>";
    }
}
