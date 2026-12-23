package com.objectstorage.identity;

/**
 * Lightweight live account state projection fetched per authenticated request
 * inside {@link SessionValidationFilter}.
 */
public record SessionUserState(
        AccountStatus accountStatus,
        ApprovalStatus approvalStatus,
        UserRole role,
        boolean emailVerified
) {
    public SessionUserState(AccountStatus accountStatus, ApprovalStatus approvalStatus, UserRole role) {
        this(accountStatus, approvalStatus, role, true);
    }

    public boolean isFullyActive() {
        return accountStatus == AccountStatus.ACTIVE && approvalStatus == ApprovalStatus.APPROVED;
    }

    public boolean isPendingApproval() {
        return accountStatus == AccountStatus.ACTIVE && approvalStatus == ApprovalStatus.PENDING_APPROVAL;
    }
}
