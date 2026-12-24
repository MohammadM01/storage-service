package com.objectstorage.storage.s3;

import com.objectstorage.storage.ObjectMetadata;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.ObjectStreamHandle;
import com.objectstorage.storage.PutReceipt;
import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageResult;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.CopyObjectResponse;
import software.amazon.awssdk.services.s3.model.DeleteMarkerEntry;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectVersion;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * AWS SDK v2 S3-compatible implementation of {@link ObjectStoragePort}.
 *
 * Preserves Stage 0 SeaweedFS 4.58 compatibility defaults ({@code sendSha256ChecksumHeaders=true},
 * {@code versionAwareDeletion=false}), while supporting version-retaining providers such as Backblaze B2:
 * - Captures provider {@code versionId} from {@code PutObject} and {@code CopyObject} receipts.
 * - When {@code versionAwareDeletion=true}, enumerates ALL versions and delete markers strictly
 *   matching exact {@code objectKey} (never prefix siblings), deletes each by {@code versionId},
 *   and re-lists to confirm physical removal before authorizing quota release.
 */
public class S3StorageAdapter implements ObjectStoragePort {

    private static final int MAX_VERSION_LIST_PAGES = 100;

    private final S3Client s3Client;
    private final String bucket;
    private final boolean sendSha256ChecksumHeaders;
    private final boolean versionAwareDeletion;

    public S3StorageAdapter(S3Client s3Client, String bucket) {
        this(s3Client, bucket, true, false);
    }

    public S3StorageAdapter(S3Client s3Client, String bucket, boolean sendSha256ChecksumHeaders) {
        this(s3Client, bucket, sendSha256ChecksumHeaders, false);
    }

    public S3StorageAdapter(S3Client s3Client,
                            String bucket,
                            boolean sendSha256ChecksumHeaders,
                            boolean versionAwareDeletion) {
        this.s3Client = Objects.requireNonNull(s3Client, "s3Client must not be null");
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalArgumentException("bucket must not be blank");
        }
        this.bucket = bucket;
        this.sendSha256ChecksumHeaders = sendSha256ChecksumHeaders;
        this.versionAwareDeletion = versionAwareDeletion;
    }

    @Override
    public boolean requiresVersionAwareDeletion() {
        return versionAwareDeletion;
    }

    @Override
    public StorageResult<PutReceipt> putObject(String objectKey,
                                               InputStream content,
                                               long exactContentLength,
                                               String contentType,
                                               String expectedSha256Base64) {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        Objects.requireNonNull(content, "content must not be null");
        if (exactContentLength <= 0L) {
            throw new IllegalArgumentException("exactContentLength must be positive");
        }

        try {
            PutObjectRequest.Builder builder = PutObjectRequest.builder()
                    .bucket(bucket)
                    .key(objectKey)
                    .contentLength(exactContentLength);
            if (contentType != null && !contentType.isBlank()) {
                builder.contentType(contentType);
            }
            if (sendSha256ChecksumHeaders) {
                if (expectedSha256Base64 != null && !expectedSha256Base64.isBlank()) {
                    // Stage 0 verified: send checksumSHA256 ALONE (never combined with checksumAlgorithm).
                    builder.checksumSHA256(expectedSha256Base64);
                } else {
                    builder.checksumAlgorithm(ChecksumAlgorithm.SHA256);
                }
            }

            PutObjectResponse response = s3Client.putObject(
                    builder.build(),
                    RequestBody.fromInputStream(content, exactContentLength));
            return StorageResult.success(new PutReceipt(
                    response.eTag(),
                    response.checksumSHA256(),
                    normalizeVersionId(response.versionId())));
        } catch (RuntimeException ex) {
            return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.PUT);
        }
    }

    @Override
    public StorageResult<ObjectStreamHandle> getObject(String objectKey) {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        try {
            ResponseInputStream<GetObjectResponse> stream = s3Client.getObject(
                    GetObjectRequest.builder()
                            .bucket(bucket)
                            .key(objectKey)
                            .build());
            GetObjectResponse resp = stream.response();
            long size = resp.contentLength() != null ? resp.contentLength() : -1L;
            ObjectMetadata metadata = new ObjectMetadata(
                    size, resp.eTag(), resp.checksumSHA256(), resp.contentType());
            return StorageResult.success(new ObjectStreamHandle(stream, metadata));
        } catch (RuntimeException ex) {
            return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.GET);
        }
    }

    @Override
    public StorageResult<ObjectStreamHandle> getObjectRange(String objectKey, long start, long endInclusive) {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        if (start < 0L || endInclusive < start) {
            throw new IllegalArgumentException("Invalid byte range: " + start + "-" + endInclusive);
        }
        try {
            ResponseInputStream<GetObjectResponse> stream = s3Client.getObject(
                    GetObjectRequest.builder()
                            .bucket(bucket)
                            .key(objectKey)
                            .range("bytes=" + start + "-" + endInclusive)
                            .build());
            GetObjectResponse resp = stream.response();
            long size = resp.contentLength() != null ? resp.contentLength() : (endInclusive - start + 1L);
            ObjectMetadata metadata = new ObjectMetadata(
                    size, resp.eTag(), resp.checksumSHA256(), resp.contentType());
            return StorageResult.success(new ObjectStreamHandle(stream, metadata));
        } catch (RuntimeException ex) {
            return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.GET);
        }
    }

    @Override
    public StorageResult<ObjectMetadata> headObject(String objectKey) {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        try {
            HeadObjectResponse resp = s3Client.headObject(
                    HeadObjectRequest.builder()
                            .bucket(bucket)
                            .key(objectKey)
                            .build());
            long size = resp.contentLength() != null ? resp.contentLength() : -1L;
            return StorageResult.success(new ObjectMetadata(
                    size, resp.eTag(), resp.checksumSHA256(), resp.contentType()));
        } catch (RuntimeException ex) {
            return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.HEAD);
        }
    }

    @Override
    public StorageResult<PutReceipt> copyObject(String sourceKey, String destinationKey) {
        Objects.requireNonNull(sourceKey, "sourceKey must not be null");
        Objects.requireNonNull(destinationKey, "destinationKey must not be null");
        try {
            CopyObjectResponse resp = s3Client.copyObject(
                    CopyObjectRequest.builder()
                            .sourceBucket(bucket)
                            .sourceKey(sourceKey)
                            .destinationBucket(bucket)
                            .destinationKey(destinationKey)
                            .build());
            String etag = resp.copyObjectResult() != null ? resp.copyObjectResult().eTag() : null;
            String sha256 = resp.copyObjectResult() != null ? resp.copyObjectResult().checksumSHA256() : null;
            return StorageResult.success(new PutReceipt(
                    etag,
                    sha256,
                    normalizeVersionId(resp.versionId())));
        } catch (RuntimeException ex) {
            return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.COPY);
        }
    }

    @Override
    public StorageResult<Void> deleteObject(String objectKey) {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        if (!versionAwareDeletion) {
            // Preserve exact SeaweedFS behavior.
            try {
                s3Client.deleteObject(
                        DeleteObjectRequest.builder()
                                .bucket(bucket)
                                .key(objectKey)
                                .build());
                return StorageResult.success(null);
            } catch (RuntimeException ex) {
                return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.DELETE);
            }
        }
        return deleteAllVersionsForExactKey(objectKey);
    }

    @Override
    public StorageResult<Void> confirmObjectAbsent(String objectKey) {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        if (!versionAwareDeletion) {
            return ObjectStoragePort.super.confirmObjectAbsent(objectKey);
        }
        try {
            ExactKeyVersions found = listExactKeyVersions(objectKey);
            if (found.truncatedOverflow()) {
                return StorageResult.failure(
                        StorageOutcome.UNKNOWN_OUTCOME, null, "LIST_VERSIONS_TRUNCATED",
                        "Version listing exceeded pagination safety limit");
            }
            if (found.isEmpty()) {
                return StorageResult.failure(
                        StorageOutcome.CONFIRMED_ABSENT, 404, "NoSuchKey",
                        "All versions and delete markers confirmed physically absent");
            }
            return StorageResult.failure(
                    StorageOutcome.TRANSIENT_FAILURE, null, "VERSIONS_STILL_PRESENT",
                    "Hidden versions or delete markers still exist for target object key");
        } catch (RuntimeException ex) {
            return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.DELETE);
        }
    }

    /**
     * Deletes every {@link ObjectVersion} and {@link DeleteMarkerEntry} strictly matching {@code objectKey}
     * (never prefix siblings), then re-lists to confirm physical removal before authorizing quota release.
     */
    private StorageResult<Void> deleteAllVersionsForExactKey(String objectKey) {
        try {
            ExactKeyVersions initial = listExactKeyVersions(objectKey);
            if (initial.truncatedOverflow()) {
                return StorageResult.failure(
                        StorageOutcome.UNKNOWN_OUTCOME, null, "LIST_VERSIONS_TRUNCATED",
                        "Version listing exceeded pagination safety limit");
            }
            if (initial.isEmpty()) {
                return StorageResult.failure(
                        StorageOutcome.CONFIRMED_ABSENT, 404, "NoSuchKey",
                        "No versions or delete markers remain for object key");
            }

            // Delete data versions first, then delete markers — idempotent on already-removed versionIds.
            for (String versionId : initial.versionIds()) {
                StorageResult<Void> del = deleteSpecificVersionIdempotent(objectKey, versionId);
                if (!del.isQuotaReleaseSafe()) {
                    return del;
                }
            }
            for (String markerVersionId : initial.deleteMarkerIds()) {
                StorageResult<Void> del = deleteSpecificVersionIdempotent(objectKey, markerVersionId);
                if (!del.isQuotaReleaseSafe()) {
                    return del;
                }
            }

            // Mandatory post-delete verification: a normal 404 GET alone is insufficient on B2.
            ExactKeyVersions remaining = listExactKeyVersions(objectKey);
            if (remaining.truncatedOverflow()) {
                return StorageResult.failure(
                        StorageOutcome.UNKNOWN_OUTCOME, null, "LIST_VERSIONS_TRUNCATED",
                        "Post-delete version verification exceeded pagination safety limit");
            }
            if (!remaining.isEmpty()) {
                return StorageResult.failure(
                        StorageOutcome.TRANSIENT_FAILURE, null, "RESIDUAL_VERSIONS_REMAIN",
                        "Versions or delete markers remained after physical deletion attempt");
            }
            return StorageResult.success(null);
        } catch (RuntimeException ex) {
            return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.DELETE);
        }
    }

    private StorageResult<Void> deleteSpecificVersionIdempotent(String objectKey, String versionId) {
        try {
            DeleteObjectRequest.Builder builder = DeleteObjectRequest.builder()
                    .bucket(bucket)
                    .key(objectKey);
            if (versionId != null && !versionId.isBlank()) {
                builder.versionId(versionId);
            }
            s3Client.deleteObject(builder.build());
            return StorageResult.success(null);
        } catch (NoSuchKeyException ex) {
            return StorageResult.failure(
                    StorageOutcome.CONFIRMED_ABSENT, ex.statusCode(), "NoSuchKey",
                    "Target object version already absent");
        } catch (S3Exception ex) {
            String code = ex.awsErrorDetails() != null ? ex.awsErrorDetails().errorCode() : null;
            if (ex.statusCode() == 404 && ("NoSuchKey".equals(code) || "NoSuchVersion".equals(code))) {
                return StorageResult.failure(
                        StorageOutcome.CONFIRMED_ABSENT, ex.statusCode(), code,
                        "Target object version already absent");
            }
            return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.DELETE);
        } catch (RuntimeException ex) {
            return S3ErrorClassifier.classify(ex, S3ErrorClassifier.Operation.DELETE);
        }
    }

    private ExactKeyVersions listExactKeyVersions(String exactObjectKey) {
        List<String> versionIds = new ArrayList<>();
        List<String> deleteMarkerIds = new ArrayList<>();
        String keyMarker = null;
        String versionIdMarker = null;
        int pages = 0;
        boolean truncated;
        do {
            pages++;
            if (pages > MAX_VERSION_LIST_PAGES) {
                return new ExactKeyVersions(versionIds, deleteMarkerIds, true);
            }
            ListObjectVersionsRequest.Builder req = ListObjectVersionsRequest.builder()
                    .bucket(bucket)
                    .prefix(exactObjectKey);
            if (keyMarker != null) {
                req.keyMarker(keyMarker);
            }
            if (versionIdMarker != null) {
                req.versionIdMarker(versionIdMarker);
            }
            ListObjectVersionsResponse resp = s3Client.listObjectVersions(req.build());
            for (ObjectVersion v : resp.versions()) {
                // STRICT exact-key match: never delete unrelated keys sharing a prefix!
                if (exactObjectKey.equals(v.key())) {
                    versionIds.add(v.versionId());
                }
            }
            for (DeleteMarkerEntry dm : resp.deleteMarkers()) {
                if (exactObjectKey.equals(dm.key())) {
                    deleteMarkerIds.add(dm.versionId());
                }
            }
            truncated = Boolean.TRUE.equals(resp.isTruncated());
            keyMarker = resp.nextKeyMarker();
            versionIdMarker = resp.nextVersionIdMarker();
            if (truncated && (keyMarker == null || keyMarker.isEmpty())
                    && (versionIdMarker == null || versionIdMarker.isEmpty())) {
                return new ExactKeyVersions(versionIds, deleteMarkerIds, true);
            }
        } while (truncated);

        return new ExactKeyVersions(versionIds, deleteMarkerIds, false);
    }

    private record ExactKeyVersions(
            List<String> versionIds,
            List<String> deleteMarkerIds,
            boolean truncatedOverflow
    ) {
        boolean isEmpty() {
            return versionIds.isEmpty() && deleteMarkerIds.isEmpty();
        }
    }

    private static String normalizeVersionId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed) ? null : trimmed;
    }
}
