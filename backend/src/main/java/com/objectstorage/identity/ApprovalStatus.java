package com.objectstorage.identity;

/**
 * Administrator-controlled approval state for a user account.
 *
 * Kept strictly independent from {@link AccountStatus} (deletion lifecycle)
 * and {@link UserRole} (USER / ADMIN authorization).
 */
public enum ApprovalStatus {
    PENDING_APPROVAL,
    APPROVED,
    REJECTED,
    SUSPENDED
}
