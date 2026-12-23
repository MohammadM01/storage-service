package com.objectstorage.storage;

/**
 * Provider-agnostic object metadata snapshot.
 */
public record ObjectMetadata(
        long sizeBytes,
        String etag,
        String sha256Base64,
        String contentType
) {
}
