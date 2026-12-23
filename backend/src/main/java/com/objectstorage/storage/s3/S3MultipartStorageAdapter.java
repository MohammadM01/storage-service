package com.objectstorage.storage.s3;

import com.objectstorage.storage.MultipartStoragePort;
import com.objectstorage.storage.PutReceipt;
import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageResult;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.ListPartsRequest;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;
import software.amazon.awssdk.services.s3.model.Part;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * AWS SDK v2 implementation of {@link MultipartStoragePort}.
 *
 * Preserves Stage 0B/0C SeaweedFS 4.58 findings:
 * - Never combines {@code checksumAlgorithm(SHA256)} and {@code checksumSHA256(...)} together.
 * - Paginates {@code ListParts} cleanly via {@code isTruncated}/{@code nextPartNumberMarker}.
 * - Relies strictly on AWS SDK's parsed {@link CompleteMultipartUploadResponse} (guarding against
 *   S3 HTTP 200 responses with embedded XML errors).
 * - Maps {@code NoSuchUpload} on {@code abortMultipart} / {@code listParts} to {@link StorageOutcome#CONFIRMED_ABSENT}.
 */
public class S3MultipartStorageAdapter implements MultipartStoragePort {

    private static final int MAX_LIST_PARTS_PAGES = 100;

    private final S3Client s3Client;
    private final String bucket;
    private final boolean sendSha256ChecksumHeaders;

    public S3MultipartStorageAdapter(S3Client s3Client, String bucket) {
        this(s3Client, bucket, true);
    }

    public S3MultipartStorageAdapter(S3Client s3Client, String bucket, boolean sendSha256ChecksumHeaders) {
        this.s3Client = Objects.requireNonNull(s3Client, "s3Client must not be null");
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalArgumentException("bucket must not be blank");
        }
        this.bucket = bucket;
        this.sendSha256ChecksumHeaders = sendSha256ChecksumHeaders;
    }

    @Override
    public StorageResult<MultipartInitReceipt> createMultipart(String objectKey, String contentType) {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        try {
            CreateMultipartUploadRequest.Builder builder = CreateMultipartUploadRequest.builder()
                    .bucket(bucket)
                    .key(objectKey);
            if (contentType != null && !contentType.isBlank()) {
                builder.contentType(contentType);
            }
            CreateMultipartUploadResponse resp = s3Client.createMultipartUpload(builder.build());
            if (resp.uploadId() == null || resp.uploadId().isBlank()) {
                return StorageResult.failure(
                        StorageOutcome.UNKNOWN_OUTCOME, null, "MISSING_UPLOAD_ID",
                        "Provider returned empty multipart upload ID");
            }
            return StorageResult.success(new MultipartInitReceipt(resp.uploadId()));
        } catch (RuntimeException ex) {
            return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.MULTIPART_INIT);
        }
    }

    @Override
    public StorageResult<PutReceipt> uploadPart(String objectKey,
                                                String providerUploadId,
                                                int partNumber,
                                                InputStream content,
                                                long exactContentLength,
                                                String expectedSha256Base64) {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        Objects.requireNonNull(providerUploadId, "providerUploadId must not be null");
        Objects.requireNonNull(content, "content must not be null");
        if (partNumber <= 0) {
            throw new IllegalArgumentException("partNumber must be positive");
        }
        if (exactContentLength <= 0L) {
            throw new IllegalArgumentException("exactContentLength must be positive");
        }
        try {
            UploadPartRequest.Builder builder = UploadPartRequest.builder()
                    .bucket(bucket)
                    .key(objectKey)
                    .uploadId(providerUploadId)
                    .partNumber(partNumber)
                    .contentLength(exactContentLength);
            if (sendSha256ChecksumHeaders && expectedSha256Base64 != null && !expectedSha256Base64.isBlank()) {
                // Stage 0 verified: send checksumSHA256 ALONE (never combined with checksumAlgorithm).
                builder.checksumSHA256(expectedSha256Base64);
            }
            UploadPartResponse resp = s3Client.uploadPart(
                    builder.build(),
                    RequestBody.fromInputStream(content, exactContentLength));
            if (resp.eTag() == null || resp.eTag().isBlank()) {
                return StorageResult.failure(
                        StorageOutcome.UNKNOWN_OUTCOME, null, "MISSING_PART_ETAG",
                        "Provider did not return an ETag for uploaded part");
            }
            return StorageResult.success(new PutReceipt(resp.eTag(), resp.checksumSHA256()));
        } catch (NoSuchUploadException ex) {
            return StorageResult.failure(
                    StorageOutcome.CONFIRMED_ABSENT, ex.statusCode(), "NoSuchUpload",
                    "Multipart upload session no longer exists on provider");
        } catch (RuntimeException ex) {
            return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.UPLOAD_PART);
        }
    }

    @Override
    public StorageResult<List<MultipartPartInfo>> listParts(String objectKey, String providerUploadId) {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        Objects.requireNonNull(providerUploadId, "providerUploadId must not be null");
        try {
            List<MultipartPartInfo> collected = new ArrayList<>();
            Integer marker = null;
            int pages = 0;
            boolean truncated;
            do {
                ListPartsRequest.Builder req = ListPartsRequest.builder()
                        .bucket(bucket)
                        .key(objectKey)
                        .uploadId(providerUploadId);
                if (marker != null) {
                    req.partNumberMarker(marker);
                }
                ListPartsResponse resp = s3Client.listParts(req.build());
                pages++;
                if (resp.parts() != null) {
                    for (Part p : resp.parts()) {
                        collected.add(new MultipartPartInfo(
                                p.partNumber(),
                                p.size() != null ? p.size() : 0L,
                                p.eTag()));
                    }
                }
                truncated = Boolean.TRUE.equals(resp.isTruncated());
                marker = resp.nextPartNumberMarker();
            } while (truncated && pages < MAX_LIST_PARTS_PAGES);

            if (truncated) {
                return StorageResult.failure(
                        StorageOutcome.UNKNOWN_OUTCOME, null, "LIST_PARTS_TRUNCATED",
                        "ListParts exceeded maximum pagination limit");
            }
            collected.sort(Comparator.comparingInt(MultipartPartInfo::partNumber));
            return StorageResult.success(List.copyOf(collected));
        } catch (NoSuchUploadException ex) {
            return StorageResult.failure(
                    StorageOutcome.CONFIRMED_ABSENT, ex.statusCode(), "NoSuchUpload",
                    "Multipart upload session does not exist on provider");
        } catch (RuntimeException ex) {
            return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.LIST_PARTS);
        }
    }

    @Override
    public StorageResult<MultipartCompleteReceipt> completeMultipart(String objectKey,
                                                                     String providerUploadId,
                                                                     List<CompletedPartSpec> orderedParts) {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        Objects.requireNonNull(providerUploadId, "providerUploadId must not be null");
        Objects.requireNonNull(orderedParts, "orderedParts must not be null");
        if (orderedParts.isEmpty()) {
            throw new IllegalArgumentException("orderedParts must not be empty");
        }
        try {
            List<CompletedPart> sdkParts = orderedParts.stream()
                    .sorted(Comparator.comparingInt(CompletedPartSpec::partNumber))
                    .map(p -> CompletedPart.builder()
                            .partNumber(p.partNumber())
                            .eTag(p.eTag())
                            .build())
                    .toList();

            // Relies on AWS SDK parsed response (throws S3Exception on HTTP 200 embedded XML errors).
            CompleteMultipartUploadResponse resp = s3Client.completeMultipartUpload(
                    CompleteMultipartUploadRequest.builder()
                            .bucket(bucket)
                            .key(objectKey)
                            .uploadId(providerUploadId)
                            .multipartUpload(CompletedMultipartUpload.builder().parts(sdkParts).build())
                            .build());
            if (resp.eTag() == null || resp.eTag().isBlank()) {
                // Treat missing ETag on CompleteMultipartUpload as uncertain (reconcile via GET).
                return StorageResult.failure(
                        StorageOutcome.UNKNOWN_OUTCOME, null, "MISSING_COMPLETE_ETAG",
                        "CompleteMultipartUpload response lacked an ETag");
            }
            String versionId = resp.versionId() != null && !resp.versionId().trim().isEmpty()
                    && !"null".equalsIgnoreCase(resp.versionId().trim())
                    ? resp.versionId().trim()
                    : null;
            return StorageResult.success(new MultipartCompleteReceipt(resp.eTag(), resp.checksumSHA256(), versionId));
        } catch (NoSuchUploadException ex) {
            // IMPORTANT: Do NOT map NoSuchUpload on Complete to CONFIRMED_ABSENT for quota release —
            // the upload may already have assembled or been aborted concurrently!
            return StorageResult.failure(
                    StorageOutcome.UNKNOWN_OUTCOME, ex.statusCode(), "NoSuchUpload",
                    "Multipart upload missing during completion; reconcile object state");
        } catch (RuntimeException ex) {
            return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.COMPLETE_MULTIPART);
        }
    }

    @Override
    public StorageResult<Void> abortMultipart(String objectKey, String providerUploadId) {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        Objects.requireNonNull(providerUploadId, "providerUploadId must not be null");
        try {
            s3Client.abortMultipartUpload(AbortMultipartUploadRequest.builder()
                    .bucket(bucket)
                    .key(objectKey)
                    .uploadId(providerUploadId)
                    .build());
            return StorageResult.success(null);
        } catch (NoSuchUploadException ex) {
            return StorageResult.failure(
                    StorageOutcome.CONFIRMED_ABSENT, ex.statusCode(), "NoSuchUpload",
                    "Multipart upload already absent on provider");
        } catch (RuntimeException ex) {
            return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.ABORT_MULTIPART);
        }
    }
}
