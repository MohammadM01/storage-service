package com.objectstorage.quota;

import java.time.Instant;

/**
 * Immutable storage quota summary DTO matching docs/06-api-contracts.md Section 3.9.
 * All sizes are exact integer bytes (no floating point, no formatted display strings).
 * Never exposes {@link StorageQuotaEntity} outside the {@code quota} module.
 */
public record QuotaSummary(
        long limitBytes,
        long committedBytes,
        long reservedBytes,
        long availableBytes,
        Instant updatedAt
) {
}
