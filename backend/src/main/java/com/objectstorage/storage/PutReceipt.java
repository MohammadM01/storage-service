package com.objectstorage.storage;

/**
 * Confirmation receipt returned after a successful object put or copy.
 * Note: S3 ETags are opaque provider strings and must never be treated as whole-file SHA-256 digests.
 * {@code versionId} is populated when returned by versioned S3-compatible providers (e.g., Backblaze B2).
 */
public record PutReceipt(
        String etag,
        String sha256Base64,
        String versionId
) {
    public PutReceipt(String etag, String sha256Base64) {
        this(etag, sha256Base64, null);
    }
}
