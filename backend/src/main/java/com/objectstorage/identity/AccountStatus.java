package com.objectstorage.identity;

/**
 * Persisted account lifecycle states matching V1__init_identity_and_quota.sql
 * ({@code chk_users_account_status}). Mapped with {@code EnumType.STRING}.
 */
enum AccountStatus {
    ACTIVE,
    DISABLED,
    PURGING,
    PURGED
}
