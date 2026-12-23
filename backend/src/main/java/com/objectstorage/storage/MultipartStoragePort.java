package com.objectstorage.storage;

import java.io.InputStream;
import java.util.List;

/**
 * Segregated storage port for multipart upload operations (no AWS SDK types exposed).
 *
 * Implementations MUST NOT be called while holding an open database transaction or JDBC connection.
 * {@code completeMultipart} MUST rely on the provider SDK's parsed completion result — never raw HTTP 200 alone.
 */
public interface MultipartStoragePort {

    StorageResult<MultipartInitReceipt> createMultipart(String objectKey, String contentType);

    StorageResult<PutReceipt> uploadPart(String objectKey,
                                         String providerUploadId,
                                         int partNumber,
                                         InputStream content,
                                         long exactContentLength,
                                         String expectedSha256Base64);

    /**
     * Returns all parts currently persisted on the storage provider across all pagination pages,
     * sorted by ascending {@code partNumber}.
     */
    StorageResult<List<MultipartPartInfo>> listParts(String objectKey, String providerUploadId);

    StorageResult<MultipartCompleteReceipt> completeMultipart(String objectKey,
                                                              String providerUploadId,
                                                              List<CompletedPartSpec> orderedParts);

    StorageResult<Void> abortMultipart(String objectKey, String providerUploadId);

    record MultipartInitReceipt(String providerUploadId) {
        @Override
        public String toString() {
            return "MultipartInitReceipt{providerUploadId=[REDACTED]}";
        }
    }

    record MultipartPartInfo(int partNumber, long sizeBytes, String eTag) {
    }

    record CompletedPartSpec(int partNumber, String eTag) {
    }

    record MultipartCompleteReceipt(String eTag, String checksumSha256Base64, String versionId) {
        public MultipartCompleteReceipt(String eTag, String checksumSha256Base64) {
            this(eTag, checksumSha256Base64, null);
        }
    }
}
