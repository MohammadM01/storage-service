package com.objectstorage.storage.s3;

import com.objectstorage.common.validation.FilenameSanitizer;
import com.objectstorage.storage.StorageUrlSigner;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedUploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.model.UploadPartPresignRequest;

import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Local AWS SDK v2 {@link S3Presigner} implementation of {@link StorageUrlSigner}.
 *
 * Strictly enforces:
 * - Download TTL <= 5 minutes; UploadPart TTL <= 15 minutes.
 * - Safe attachment Content-Disposition & private, no-store cache headers on pre-signed GET.
 * - Signed {@code contentLength} + optional {@code checksumSHA256} on pre-signed UploadPart
 *   (verified on SeaweedFS 4.58 Stage 0C TEST 08B / TEST 09C).
 * - Never returns forbidden browser headers ({@code Host}, {@code Content-Length}) in {@code requiredHeaders}.
 */
public class S3UrlSignerAdapter implements StorageUrlSigner {

    public static final Duration MAX_DOWNLOAD_TTL = Duration.ofMinutes(5);
    public static final Duration MAX_UPLOAD_PART_TTL = Duration.ofMinutes(15);

    private final S3Presigner presigner;
    private final String bucket;
    private final boolean sendSha256ChecksumHeaders;

    public S3UrlSignerAdapter(S3Presigner presigner, String bucket) {
        this(presigner, bucket, true);
    }

    public S3UrlSignerAdapter(S3Presigner presigner, String bucket, boolean sendSha256ChecksumHeaders) {
        this.presigner = Objects.requireNonNull(presigner, "presigner must not be null");
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalArgumentException("bucket must not be blank");
        }
        this.bucket = bucket;
        this.sendSha256ChecksumHeaders = sendSha256ChecksumHeaders;
    }

    @Override
    public PresignedRequest presignDownload(String objectKey,
                                            String downloadFilename,
                                            String contentType,
                                            Duration ttl) {
        return presignGet(objectKey, downloadFilename, contentType, ttl, false);
    }

    @Override
    public PresignedRequest presignPreview(String objectKey,
                                           String filename,
                                           String contentType,
                                           Duration ttl) {
        return presignGet(objectKey, filename, contentType, ttl, true);
    }

    private PresignedRequest presignGet(String objectKey,
                                        String downloadFilename,
                                        String contentType,
                                        Duration ttl,
                                        boolean inline) {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        Duration effectiveTtl = clampTtl(ttl, MAX_DOWNLOAD_TTL);

        String fallback = FilenameSanitizer.asciiFallback(downloadFilename != null ? downloadFilename : "download");
        String encodedUtf8 = URLEncoder.encode(downloadFilename != null ? downloadFilename : "download",
                StandardCharsets.UTF_8).replace("+", "%20");
        String dispositionType = inline ? "inline" : "attachment";
        String disposition = dispositionType + "; filename=\"" + fallback + "\"; filename*=UTF-8''" + encodedUtf8;

        GetObjectRequest.Builder getBuilder = GetObjectRequest.builder()
                .bucket(bucket)
                .key(objectKey)
                .responseContentDisposition(disposition)
                .responseCacheControl("private, no-store");
        if (contentType != null && !contentType.isBlank()) {
            getBuilder.responseContentType(contentType);
        }

        PresignedGetObjectRequest signed = presigner.presignGetObject(GetObjectPresignRequest.builder()
                .signatureDuration(effectiveTtl)
                .getObjectRequest(getBuilder.build())
                .build());

        try {
            return new PresignedRequest(signed.url().toURI(), "GET", Map.of(), signed.expiration());
        } catch (URISyntaxException ex) {
            throw new IllegalStateException("S3Presigner produced an invalid URI", ex);
        }
    }

    @Override
    public PresignedRequest presignUploadPart(String objectKey,
                                              String providerUploadId,
                                              int partNumber,
                                              long exactContentLength,
                                              String expectedSha256Base64,
                                              Duration ttl) {
        Objects.requireNonNull(objectKey, "objectKey must not be null");
        Objects.requireNonNull(providerUploadId, "providerUploadId must not be null");
        if (partNumber <= 0) {
            throw new IllegalArgumentException("partNumber must be positive");
        }
        if (exactContentLength <= 0L) {
            throw new IllegalArgumentException("exactContentLength must be positive");
        }
        Duration effectiveTtl = clampTtl(ttl, MAX_UPLOAD_PART_TTL);

        UploadPartRequest.Builder partBuilder = UploadPartRequest.builder()
                .bucket(bucket)
                .key(objectKey)
                .uploadId(providerUploadId)
                .partNumber(partNumber)
                .contentLength(exactContentLength);

        Map<String, String> browserHeaders = new LinkedHashMap<>();
        if (sendSha256ChecksumHeaders && expectedSha256Base64 != null && !expectedSha256Base64.isBlank()) {
            // Stage 0 verified: send checksumSHA256 ALONE (never combined with checksumAlgorithm).
            partBuilder.checksumSHA256(expectedSha256Base64);
            browserHeaders.put("x-amz-checksum-sha256", expectedSha256Base64);
        }

        PresignedUploadPartRequest signed = presigner.presignUploadPart(UploadPartPresignRequest.builder()
                .signatureDuration(effectiveTtl)
                .uploadPartRequest(partBuilder.build())
                .build());

        try {
            return new PresignedRequest(
                    signed.url().toURI(),
                    "PUT",
                    Map.copyOf(browserHeaders),
                    signed.expiration());
        } catch (URISyntaxException ex) {
            throw new IllegalStateException("S3Presigner produced an invalid URI", ex);
        }
    }

    private static Duration clampTtl(Duration requested, Duration maxAllowed) {
        if (requested == null || requested.isZero() || requested.isNegative()) {
            return maxAllowed;
        }
        return requested.compareTo(maxAllowed) > 0 ? maxAllowed : requested;
    }
}
