package com.objectstorage;

import java.time.Instant;
import java.util.UUID;

/**
 * Immutable summary returned after atomic user + default quota registration commits.
 * Contains no credentials, raw verification tokens, or persistence entities.
 */
public record RegistrationResult(
        UUID userId,
        String email,
        String accountStatus,
        String approvalStatus,
        boolean emailVerified,
        boolean verificationEmailSent,
        long maxQuotaBytes,
        Instant createdAt
) {
    public RegistrationResult(UUID userId,
                              String email,
                              String accountStatus,
                              String approvalStatus,
                              long maxQuotaBytes,
                              Instant createdAt) {
        this(userId, email, accountStatus, approvalStatus, false, false, maxQuotaBytes, createdAt);
    }

    public RegistrationResult(UUID userId, String email, String accountStatus, long maxQuotaBytes, Instant createdAt) {
        this(userId, email, accountStatus, "APPROVED", false, false, maxQuotaBytes, createdAt);
    }
}
