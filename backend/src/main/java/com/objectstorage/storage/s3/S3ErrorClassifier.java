package com.objectstorage.storage.s3;

import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageResult;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.util.Set;

/**
 * Translates AWS SDK v2 exceptions into the approved RD-05 {@link StorageOutcome} taxonomy,
 * preserving Stage 0 SeaweedFS 4.58 findings:
 * - GET distinguishes NoSuchKey (CONFIRMED_ABSENT) vs NoSuchBucket (MISSING_BUCKET).
 * - HEAD 404 has no XML body on SeaweedFS 4.58 and returns NoSuchKey for missing buckets too,
 *   so HEAD 404 is classified conservatively as UNKNOWN_OUTCOME (never authorizes quota release).
 */
final class S3ErrorClassifier {

    private static final Set<String> INTEGRITY_ERROR_CODES = Set.of(
            "BadDigest",
            "InvalidDigest",
            "XAmzContentSHA256Mismatch"
    );

    private static final Set<String> CONFIG_ERROR_CODES = Set.of(
            "InvalidBucketName",
            "InvalidArgument",
            "MalformedXML",
            "MethodNotAllowed"
    );

    enum Operation {
        PUT, GET, HEAD, COPY, DELETE,
        MULTIPART_INIT, UPLOAD_PART, LIST_PARTS, COMPLETE_MULTIPART, ABORT_MULTIPART
    }

    private S3ErrorClassifier() {
    }

    static <T> StorageResult<T> classify(Throwable error, Operation operation) {
        if (error instanceof NoSuchBucketException ex) {
            return StorageResult.failure(
                    StorageOutcome.MISSING_BUCKET,
                    ex.statusCode(),
                    errorCode(ex),
                    "Configured storage bucket does not exist");
        }
        if (error instanceof NoSuchKeyException ex) {
            if (operation == Operation.HEAD) {
                return StorageResult.failure(
                        StorageOutcome.UNKNOWN_OUTCOME,
                        ex.statusCode(),
                        errorCode(ex),
                        "HEAD 404 cannot distinguish missing object from missing bucket on S3-compatible provider");
            }
            return StorageResult.failure(
                    StorageOutcome.CONFIRMED_ABSENT,
                    ex.statusCode(),
                    errorCode(ex),
                    "Object does not exist in storage");
        }
        if (error instanceof S3Exception ex) {
            int status = ex.statusCode();
            String code = errorCode(ex);
            if (status == 401 || status == 403 || "AccessDenied".equals(code)
                    || "SignatureDoesNotMatch".equals(code) || "InvalidAccessKeyId".equals(code)) {
                String msg = errorMessage(ex);
                String lowerMsg = msg != null ? msg.toLowerCase(java.util.Locale.ROOT) : "";
                // Backblaze B2 returns HTTP 403 AccessDenied when free-tier daily Class B download
                // bandwidth or transaction cap is exhausted. Classify as TRANSIENT_FAILURE rather
                // than permanent credential denial so operators see the true cause and never lose
                // track of cap resets (00:00 UTC).
                if (lowerMsg.contains("cap exceeded") || lowerMsg.contains("bandwidth")
                        || lowerMsg.contains("class b")) {
                    return StorageResult.failure(
                            StorageOutcome.TRANSIENT_FAILURE,
                            status,
                            "STORAGE_CAP_EXCEEDED",
                            "Storage provider daily download bandwidth or transaction cap exceeded");
                }
                return StorageResult.failure(
                        StorageOutcome.ACCESS_DENIED, status, code, "Storage access denied");
            }
            if (code != null && INTEGRITY_ERROR_CODES.contains(code)) {
                return StorageResult.failure(
                        StorageOutcome.INTEGRITY_MISMATCH, status, code, "Storage checksum validation failed");
            }
            if (status == 404) {
                if ((operation == Operation.ABORT_MULTIPART || operation == Operation.LIST_PARTS)
                        && "NoSuchUpload".equals(code)) {
                    return StorageResult.failure(
                            StorageOutcome.CONFIRMED_ABSENT, status, code, "Multipart upload does not exist");
                }
                if (operation == Operation.GET && "NoSuchBucket".equals(code)) {
                    return StorageResult.failure(
                            StorageOutcome.MISSING_BUCKET, status, code, "Storage bucket does not exist");
                }
                if (operation == Operation.GET && "NoSuchKey".equals(code)) {
                    return StorageResult.failure(
                            StorageOutcome.CONFIRMED_ABSENT, status, code, "Object does not exist in storage");
                }
                return StorageResult.failure(
                        StorageOutcome.UNKNOWN_OUTCOME, status, code, "Ambiguous HTTP 404 from storage provider");
            }
            if (status == 408 || status == 429 || status == 500 || status == 502 || status == 503 || status == 504) {
                return StorageResult.failure(
                        StorageOutcome.TRANSIENT_FAILURE, status, code, "Temporary storage provider failure");
            }
            if (status == 400 && code != null && CONFIG_ERROR_CODES.contains(code)) {
                return StorageResult.failure(
                        StorageOutcome.PERMANENT_CONFIG_ERROR, status, code, "Permanent storage configuration error");
            }
            return StorageResult.failure(
                    StorageOutcome.UNKNOWN_OUTCOME, status, code, "Unclassified storage error");
        }
        if (error instanceof SdkClientException) {
            return StorageResult.failure(
                    StorageOutcome.TRANSIENT_FAILURE, null, null, "Storage network or timeout failure");
        }
        return StorageResult.failure(
                StorageOutcome.UNKNOWN_OUTCOME, null, null, "Unexpected storage error");
    }

    private static String errorCode(S3Exception ex) {
        if (ex.awsErrorDetails() == null || ex.awsErrorDetails().errorCode() == null) {
            return null;
        }
        return ex.awsErrorDetails().errorCode();
    }

    private static String errorMessage(S3Exception ex) {
        if (ex.awsErrorDetails() == null || ex.awsErrorDetails().errorMessage() == null) {
            return null;
        }
        return ex.awsErrorDetails().errorMessage();
    }
}
