package com.objectstorage.storage;

/**
 * Approved RD-05 storage outcome classification.
 *
 * Only {@link #SUCCESS} and {@link #CONFIRMED_ABSENT} permit irreversible quota release
 * during cleanup workflows. Ambiguous errors (including HEAD 404 on SeaweedFS) MUST NOT
 * authorize quota release.
 */
public enum StorageOutcome {
    SUCCESS,
    CONFIRMED_ABSENT,
    MISSING_BUCKET,
    ACCESS_DENIED,
    TRANSIENT_FAILURE,
    UNKNOWN_OUTCOME,
    INTEGRITY_MISMATCH,
    PERMANENT_CONFIG_ERROR
}
