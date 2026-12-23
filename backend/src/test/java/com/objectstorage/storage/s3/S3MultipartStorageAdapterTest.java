package com.objectstorage.storage.s3;

import com.objectstorage.storage.MultipartStoragePort.CompletedPartSpec;
import com.objectstorage.storage.MultipartStoragePort.MultipartPartInfo;
import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageResult;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.ListPartsRequest;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;
import software.amazon.awssdk.services.s3.model.Part;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.ByteArrayInputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class S3MultipartStorageAdapterTest {

    @Test
    void uploadPartSendsChecksumSha256WithoutChecksumAlgorithm() {
        S3Client client = mock(S3Client.class);
        S3MultipartStorageAdapter adapter = new S3MultipartStorageAdapter(client, "test-bucket");
        final UploadPartRequest[] captured = new UploadPartRequest[1];
        when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class)))
                .thenAnswer(inv -> {
                    captured[0] = inv.getArgument(0);
                    return UploadPartResponse.builder().eTag("\"etag-1\"").build();
                });

        var res = adapter.uploadPart("key-1", "mp-1", 1,
                new ByteArrayInputStream(new byte[]{1, 2, 3}), 3L, "YWJj");

        assertTrue(res.isSuccess());
        assertEquals("\"etag-1\"", res.value().etag());
        assertEquals("YWJj", captured[0].checksumSHA256());
        assertNull(captured[0].checksumAlgorithm(), "Must never combine checksumAlgorithm with checksumSHA256");
    }

    @Test
    void listPartsPaginatesAndSortsAscending() {
        S3Client client = mock(S3Client.class);
        S3MultipartStorageAdapter adapter = new S3MultipartStorageAdapter(client, "test-bucket");
        when(client.listParts(any(ListPartsRequest.class)))
                .thenReturn(ListPartsResponse.builder()
                        .isTruncated(true)
                        .nextPartNumberMarker(2)
                        .parts(Part.builder().partNumber(2).size(100L).eTag("\"e2\"").build())
                        .build())
                .thenReturn(ListPartsResponse.builder()
                        .isTruncated(false)
                        .parts(Part.builder().partNumber(1).size(100L).eTag("\"e1\"").build())
                        .build());

        StorageResult<List<MultipartPartInfo>> res = adapter.listParts("key-1", "mp-1");

        assertTrue(res.isSuccess());
        assertEquals(List.of(1, 2), res.value().stream().map(MultipartPartInfo::partNumber).toList());
    }

    @Test
    void completeMultipartMapsNoSuchUploadToUnknownOutcomeNotConfirmedAbsent() {
        S3Client client = mock(S3Client.class);
        S3MultipartStorageAdapter adapter = new S3MultipartStorageAdapter(client, "test-bucket");
        when(client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class)))
                .thenThrow(NoSuchUploadException.builder().statusCode(404).message("NoSuchUpload").build());

        var res = adapter.completeMultipart("key-1", "mp-1", List.of(new CompletedPartSpec(1, "\"e1\"")));

        assertEquals(StorageOutcome.UNKNOWN_OUTCOME, res.outcome());
        assertFalse(res.isQuotaReleaseSafe(), "NoSuchUpload on Complete must NEVER authorize quota release");
    }

    @Test
    void completeMultipartTreatsEmbeddedProviderErrorExceptionAsFailure() {
        S3Client client = mock(S3Client.class);
        S3MultipartStorageAdapter adapter = new S3MultipartStorageAdapter(client, "test-bucket");
        when(client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class)))
                .thenThrow(S3Exception.builder()
                        .statusCode(200)
                        .awsErrorDetails(AwsErrorDetails.builder()
                                .errorCode("InternalError")
                                .errorMessage("Assembly failed after 200")
                                .build())
                        .build());

        var res = adapter.completeMultipart("key-1", "mp-1", List.of(new CompletedPartSpec(1, "\"e1\"")));

        assertFalse(res.isSuccess());
        assertEquals(StorageOutcome.UNKNOWN_OUTCOME, res.outcome());
    }

    @Test
    void completeMultipartRejectsMissingEtagAsUnknownOutcome() {
        S3Client client = mock(S3Client.class);
        S3MultipartStorageAdapter adapter = new S3MultipartStorageAdapter(client, "test-bucket");
        when(client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class)))
                .thenReturn(CompleteMultipartUploadResponse.builder().eTag("").build());

        var res = adapter.completeMultipart("key-1", "mp-1", List.of(new CompletedPartSpec(1, "\"e1\"")));

        assertEquals(StorageOutcome.UNKNOWN_OUTCOME, res.outcome());
    }

    @Test
    void abortMultipartMapsNoSuchUploadToConfirmedAbsent() {
        S3Client client = mock(S3Client.class);
        S3MultipartStorageAdapter adapter = new S3MultipartStorageAdapter(client, "test-bucket");
        when(client.abortMultipartUpload(any(AbortMultipartUploadRequest.class)))
                .thenThrow(NoSuchUploadException.builder().statusCode(404).message("NoSuchUpload").build());

        var res = adapter.abortMultipart("key-1", "mp-1");

        assertEquals(StorageOutcome.CONFIRMED_ABSENT, res.outcome());
        assertTrue(res.isQuotaReleaseSafe());
    }

    @Test
    void abortMultipartSuccessIsQuotaReleaseSafe() {
        S3Client client = mock(S3Client.class);
        S3MultipartStorageAdapter adapter = new S3MultipartStorageAdapter(client, "test-bucket");
        when(client.abortMultipartUpload(any(AbortMultipartUploadRequest.class)))
                .thenReturn(AbortMultipartUploadResponse.builder().build());

        var res = adapter.abortMultipart("key-1", "mp-1");

        assertTrue(res.isSuccess());
        assertTrue(res.isQuotaReleaseSafe());
    }
}
