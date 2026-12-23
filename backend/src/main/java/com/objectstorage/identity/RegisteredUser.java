package com.objectstorage.identity;

import java.time.Instant;
import java.util.UUID;

/**
 * Immutable cross-module summary of a newly persisted user account.
 * Never exposes {@link UserEntity} or password hash material outside {@code identity}.
 */
public record RegisteredUser(
        UUID userId,
        String email,
        String accountStatus,
        String approvalStatus,
        String role,
        boolean emailVerified,
        Instant emailVerifiedAt,
        Instant createdAt
) {
    public RegisteredUser(UUID userId,
                          String email,
                          String accountStatus,
                          String approvalStatus,
                          String role,
                          Instant createdAt) {
        this(userId, email, accountStatus, approvalStatus, role, false, null, createdAt);
    }

    public RegisteredUser(UUID userId, String email, String accountStatus, String role, Instant createdAt) {
        this(userId, email, accountStatus, ApprovalStatus.APPROVED.name(), role, false, null, createdAt);
    }

    public RegisteredUser(UUID userId, String email, String accountStatus, Instant createdAt) {
        this(userId, email, accountStatus, ApprovalStatus.APPROVED.name(), UserRole.USER.name(), false, null, createdAt);
    }
}
