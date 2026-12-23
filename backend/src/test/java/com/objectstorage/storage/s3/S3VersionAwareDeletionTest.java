package com.objectstorage.storage.s3;

import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageResult;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.CopyObjectResponse;
import software.amazon.awssdk.services.s3.model.CopyObjectResult;
import software.amazon.awssdk.services.s3.model.DeleteMarkerEntry;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse;
import software.amazon.awssdk.services.s3.model.ObjectVersion;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;

import com.objectstorage.storage.MultipartStoragePort.CompletedPartSpec;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression tests for Backblaze B2-style version-aware physical deletion, exact-key safety,
 * pagination, delete-marker cleanup, retry safety, and provider versionId capture.
 */
class S3VersionAwareDeletionTest {

    @Test
    void capturesProviderVersionIdsAcrossPutCopyAndMultipartComplete() {
        S3Client s3 = mock(S3Client.class);
        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().eTag("e1").versionId("v-put-1").build())
                .thenReturn(PutObjectResponse.builder().eTag("e2").versionId("null").build());
        when(s3.copyObject(any(CopyObjectRequest.class)))
                .thenReturn(CopyObjectResponse.builder()
                        .versionId("v-copy-1")
                        .copyObjectResult(CopyObjectResult.builder().eTag("e3").build())
                        .build());
        when(s3.completeMultipartUpload(any(CompleteMultipartUploadRequest.class)))
                .thenReturn(CompleteMultipartUploadResponse.builder().eTag("e4").versionId("v-mp-1").build());

        S3StorageAdapter adapter = new S3StorageAdapter(s3, "b2-bucket", false, true);
        byte[] payload = "abc".getBytes(StandardCharsets.UTF_8);

        assertEquals("v-put-1",
                adapter.putObject("k/1", new ByteArrayInputStream(payload), payload.length, "text/plain", null)
                        .value().versionId());
        assertNull(
                adapter.putObject("k/2", new ByteArrayInputStream(payload), payload.length, "text/plain", null)
                        .value().versionId());
        assertEquals("v-copy-1", adapter.copyObject("k/1", "k/3").value().versionId());

        S3MultipartStorageAdapter mp = new S3MultipartStorageAdapter(s3, "b2-bucket", false);
        assertEquals("v-mp-1",
                mp.completeMultipart("k/4", "up-1", List.of(new CompletedPartSpec(1, "etag-p1")))
                        .value().versionId());
    }

    @Test
    void deletesOnlyExactKeyVersionsAndDeleteMarkersAcrossPagesThenVerifiesEmpty() {
        String target = "objects/u1/f1/v1";
        String sibling = "objects/u1/f1/v1-sibling";
        S3Client s3 = mock(S3Client.class);

        ListObjectVersionsResponse page1 = ListObjectVersionsResponse.builder()
                .isTruncated(true)
                .nextKeyMarker(target)
                .nextVersionIdMarker("ver-old")
                .versions(
                        ObjectVersion.builder().key(target).versionId("ver-old").build(),
                        ObjectVersion.builder().key(sibling).versionId("ver-sibling-MUST-SURVIVE").build())
                .build();
        ListObjectVersionsResponse page2 = ListObjectVersionsResponse.builder()
                .isTruncated(false)
                .versions(ObjectVersion.builder().key(target).versionId("ver-hidden").build())
                .deleteMarkers(DeleteMarkerEntry.builder().key(target).versionId("dm-1").build())
                .build();
        ListObjectVersionsResponse verifiedEmpty = ListObjectVersionsResponse.builder()
                .isTruncated(false)
                .versions(ObjectVersion.builder().key(sibling).versionId("ver-sibling-MUST-SURVIVE").build())
                .build();

        when(s3.listObjectVersions(any(ListObjectVersionsRequest.class)))
                .thenReturn(page1, page2, verifiedEmpty);
        when(s3.deleteObject(any(DeleteObjectRequest.class)))
                .thenReturn(DeleteObjectResponse.builder().build());

        S3StorageAdapter adapter = new S3StorageAdapter(s3, "b2-bucket", false, true);
        StorageResult<Void> res = adapter.deleteObject(target);

        assertTrue(res.isSuccess());
        assertTrue(res.isQuotaReleaseSafe());

        ArgumentCaptor<DeleteObjectRequest> captor = ArgumentCaptor.forClass(DeleteObjectRequest.class);
        verify(s3, times(3)).deleteObject(captor.capture());
        List<DeleteObjectRequest> deleted = captor.getAllValues();
        assertTrue(deleted.stream().allMatch(r -> target.equals(r.key())),
                "Must never delete sibling keys sharing a prefix!");
        assertEquals(List.of("ver-old", "ver-hidden", "dm-1"),
                deleted.stream().map(DeleteObjectRequest::versionId).toList());
    }

    @Test
    void doesNotAuthorizeQuotaReleaseWhenResidualVersionRemainsOrDeleteFails() {
        String target = "objects/u1/f1/v2";
        S3Client s3 = mock(S3Client.class);

        // Residual version remains after delete -> must return TRANSIENT_FAILURE (unsafe to release quota).
        when(s3.listObjectVersions(any(ListObjectVersionsRequest.class)))
                .thenReturn(
                        ListObjectVersionsResponse.builder()
                                .isTruncated(false)
                                .versions(ObjectVersion.builder().key(target).versionId("ver-1").build())
                                .build(),
                        ListObjectVersionsResponse.builder()
                                .isTruncated(false)
                                .versions(ObjectVersion.builder().key(target).versionId("ver-late").build())
                                .build());
        when(s3.deleteObject(any(DeleteObjectRequest.class)))
                .thenReturn(DeleteObjectResponse.builder().build());

        S3StorageAdapter adapter = new S3StorageAdapter(s3, "b2-bucket", false, true);
        StorageResult<Void> residualRes = adapter.deleteObject(target);
        assertFalse(residualRes.isQuotaReleaseSafe());
        assertEquals(StorageOutcome.TRANSIENT_FAILURE, residualRes.outcome());

        // Provider 503 during delete -> must return TRANSIENT_FAILURE (unsafe to release quota).
        S3Client s3Err = mock(S3Client.class);
        when(s3Err.listObjectVersions(any(ListObjectVersionsRequest.class)))
                .thenReturn(ListObjectVersionsResponse.builder()
                        .isTruncated(false)
                        .versions(ObjectVersion.builder().key(target).versionId("ver-1").build())
                        .build());
        when(s3Err.deleteObject(any(DeleteObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(503)
                        .awsErrorDetails(AwsErrorDetails.builder().errorCode("SlowDown").build())
                        .build());

        StorageResult<Void> errRes = new S3StorageAdapter(s3Err, "b2-bucket", false, true).deleteObject(target);
        assertFalse(errRes.isQuotaReleaseSafe());
        assertEquals(StorageOutcome.TRANSIENT_FAILURE, errRes.outcome());
    }

    @Test
    void retrySucceedsIdempotentlyWhenVersionAlreadyGoneAndConfirmObjectAbsentChecksVersions() {
        String target = "objects/u1/f1/v3";
        S3Client s3 = mock(S3Client.class);

        when(s3.listObjectVersions(any(ListObjectVersionsRequest.class)))
                .thenReturn(
                        ListObjectVersionsResponse.builder()
                                .isTruncated(false)
                                .versions(ObjectVersion.builder().key(target).versionId("ver-gone").build())
                                .build(),
                        ListObjectVersionsResponse.builder().isTruncated(false).build(),
                        ListObjectVersionsResponse.builder()
                                .isTruncated(false)
                                .versions(ObjectVersion.builder().key(target).versionId("ver-hidden").build())
                                .build(),
                        ListObjectVersionsResponse.builder().isTruncated(false).build());
        when(s3.deleteObject(any(DeleteObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(404)
                        .awsErrorDetails(AwsErrorDetails.builder().errorCode("NoSuchVersion").build())
                        .build());

        S3StorageAdapter adapter = new S3StorageAdapter(s3, "b2-bucket", false, true);
        assertTrue(adapter.deleteObject(target).isSuccess());

        // confirmObjectAbsent refuses when hidden version exists, succeeds when empty.
        assertEquals(StorageOutcome.TRANSIENT_FAILURE, adapter.confirmObjectAbsent(target).outcome());
        assertEquals(StorageOutcome.CONFIRMED_ABSENT, adapter.confirmObjectAbsent(target).outcome());
    }

    @Test
    void preservesPlainDeleteForSeaweedFsWhenVersionAwareDeletionDisabled() {
        S3Client s3 = mock(S3Client.class);
        when(s3.deleteObject(any(DeleteObjectRequest.class)))
                .thenReturn(DeleteObjectResponse.builder().build());

        S3StorageAdapter seaweed = new S3StorageAdapter(s3, "local-bucket");
        assertFalse(seaweed.requiresVersionAwareDeletion());
        assertTrue(seaweed.deleteObject("objects/u1/f1/v1").isSuccess());
        verify(s3, never()).listObjectVersions(any(ListObjectVersionsRequest.class));
        verify(s3).deleteObject(any(DeleteObjectRequest.class));
    }
}
