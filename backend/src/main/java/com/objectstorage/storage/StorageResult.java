package com.objectstorage.storage;

import java.util.Objects;

/**
 * Storage-provider-agnostic result envelope carrying an {@link StorageOutcome} and optional value.
 * Never exposes AWS SDK exceptions or provider credentials.
 */
public record StorageResult<T>(
        StorageOutcome outcome,
        T value,
        Integer statusCode,
        String providerErrorCode,
        String message
) {
    public StorageResult {
        Objects.requireNonNull(outcome, "outcome must not be null");
    }

    public static <T> StorageResult<T> success(T value) {
        return new StorageResult<>(StorageOutcome.SUCCESS, value, null, null, null);
    }

    public static <T> StorageResult<T> failure(StorageOutcome outcome,
                                               Integer statusCode,
                                               String providerErrorCode,
                                               String message) {
        if (outcome == StorageOutcome.SUCCESS) {
            throw new IllegalArgumentException("Use success() for StorageOutcome.SUCCESS");
        }
        return new StorageResult<>(outcome, null, statusCode, providerErrorCode, message);
    }

    public boolean isSuccess() {
        return outcome == StorageOutcome.SUCCESS;
    }

    /**
     * Returns {@code true} only when the outcome strictly authorizes irreversible quota release
     * under RD-05 (confirmed deletion or confirmed object absence via GET/explicit error).
     */
    public boolean isQuotaReleaseSafe() {
        return outcome == StorageOutcome.SUCCESS || outcome == StorageOutcome.CONFIRMED_ABSENT;
    }
}
