package com.objectstorage.storage.s3;

import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageResult;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3ErrorClassifierTest {

    @Test
    void shouldClassifyRd05OutcomesAndProtectQuotaRelease() {
        NoSuchKeyException noKey = (NoSuchKeyException) NoSuchKeyException.builder()
                .statusCode(404)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("NoSuchKey").build())
                .build();
        NoSuchBucketException noBucket = (NoSuchBucketException) NoSuchBucketException.builder()
                .statusCode(404)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("NoSuchBucket").build())
                .build();

        StorageResult<Void> getMissing = S3ErrorClassifier.classify(noKey, S3ErrorClassifier.Operation.GET);
        assertEquals(StorageOutcome.CONFIRMED_ABSENT, getMissing.outcome());
        assertTrue(getMissing.isQuotaReleaseSafe());

        // HEAD 404 is ambiguous on SeaweedFS 4.58 -> NEVER authorize quota release
        StorageResult<Void> headMissing = S3ErrorClassifier.classify(noKey, S3ErrorClassifier.Operation.HEAD);
        assertEquals(StorageOutcome.UNKNOWN_OUTCOME, headMissing.outcome());
        assertFalse(headMissing.isQuotaReleaseSafe());

        StorageResult<Void> missingBucket = S3ErrorClassifier.classify(noBucket, S3ErrorClassifier.Operation.GET);
        assertEquals(StorageOutcome.MISSING_BUCKET, missingBucket.outcome());
        assertFalse(missingBucket.isQuotaReleaseSafe());

        S3Exception denied = (S3Exception) S3Exception.builder()
                .statusCode(403)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDenied").build())
                .build();
        assertEquals(StorageOutcome.ACCESS_DENIED,
                S3ErrorClassifier.classify(denied, S3ErrorClassifier.Operation.DELETE).outcome());
        assertFalse(S3ErrorClassifier.classify(denied, S3ErrorClassifier.Operation.DELETE).isQuotaReleaseSafe());

        // Backblaze B2 daily download bandwidth / Class B cap returns HTTP 403 AccessDenied.
        S3Exception b2Cap = (S3Exception) S3Exception.builder()
                .statusCode(403)
                .awsErrorDetails(AwsErrorDetails.builder()
                        .errorCode("AccessDenied")
                        .errorMessage("Cannot download file, download bandwidth or transaction (Class B) cap exceeded.")
                        .build())
                .build();
        StorageResult<Void> capRes = S3ErrorClassifier.classify(b2Cap, S3ErrorClassifier.Operation.GET);
        assertEquals(StorageOutcome.TRANSIENT_FAILURE, capRes.outcome());
        assertEquals("STORAGE_CAP_EXCEEDED", capRes.providerErrorCode());
        assertFalse(capRes.isQuotaReleaseSafe());

        S3Exception badDigest = (S3Exception) S3Exception.builder()
                .statusCode(400)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("BadDigest").build())
                .build();
        assertEquals(StorageOutcome.INTEGRITY_MISMATCH,
                S3ErrorClassifier.classify(badDigest, S3ErrorClassifier.Operation.PUT).outcome());

        S3Exception throttled = (S3Exception) S3Exception.builder().statusCode(429).build();
        assertEquals(StorageOutcome.TRANSIENT_FAILURE,
                S3ErrorClassifier.classify(throttled, S3ErrorClassifier.Operation.GET).outcome());

        S3Exception serverErr = (S3Exception) S3Exception.builder().statusCode(503).build();
        assertEquals(StorageOutcome.TRANSIENT_FAILURE,
                S3ErrorClassifier.classify(serverErr, S3ErrorClassifier.Operation.DELETE).outcome());

        SdkClientException timeout = SdkClientException.create("Connection timed out");
        assertEquals(StorageOutcome.TRANSIENT_FAILURE,
                S3ErrorClassifier.classify(timeout, S3ErrorClassifier.Operation.PUT).outcome());
    }
}
