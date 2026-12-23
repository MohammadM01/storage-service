package com.objectstorage.identity;

/**
 * Lightweight live account state projection fetched per authenticated request
 * inside {@link SessionValidationFilter}.
 */
public record SessionUserState(
        AccountStatus accountStatus,
        ApprovalStatus approvalStatus,
        UserRole role
) {
    public boolean isFullyActive() {
        return accountStatus == AccountStatus.ACTIVE && approvalStatus == ApprovalStatus.APPROVED;
    }

    public boolean isPendingApproval() {
        return accountStatus == AccountStatus.ACTIVE && approvalStatus == ApprovalStatus.PENDING_APPROVAL;
    }
}
