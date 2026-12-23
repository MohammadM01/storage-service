package com.objectstorage.storage;

import java.io.InputStream;

/**
 * Segregated storage port for single-object streaming operations (no AWS SDK types exposed).
 *
 * Implementations MUST NOT be invoked while holding an open database transaction or JDBC connection.
 */
public interface ObjectStoragePort {

    StorageResult<PutReceipt> putObject(String objectKey,
                                        InputStream content,
                                        long exactContentLength,
                                        String contentType,
                                        String expectedSha256Base64);

    StorageResult<ObjectStreamHandle> getObject(String objectKey);

    StorageResult<ObjectMetadata> headObject(String objectKey);

    StorageResult<PutReceipt> copyObject(String sourceKey, String destinationKey);

    StorageResult<Void> deleteObject(String objectKey);

    /**
     * Returns {@code true} when the underlying provider retains hidden versions/delete markers
     * on plain {@code DeleteObject}, requiring version-enumerating physical deletion and verification.
     */
    default boolean requiresVersionAwareDeletion() {
        return false;
    }

    /**
     * Verifies physical absence across all versions and delete markers for exact {@code objectKey}.
     * Used instead of plain {@code GET 404} on version-retaining providers (e.g., Backblaze B2).
     */
    default StorageResult<Void> confirmObjectAbsent(String objectKey) {
        return StorageResult.failure(
                StorageOutcome.UNKNOWN_OUTCOME,
                null,
                "ABSENCE_CHECK_UNSUPPORTED",
                "Version-aware physical absence check is not implemented");
    }
}
