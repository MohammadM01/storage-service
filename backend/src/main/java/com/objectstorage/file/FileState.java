package com.objectstorage.file;

/**
 * Logical file lifecycle states matching {@code chk_files_state} in V3__init_files_and_versions.sql.
 */
enum FileState {
    PENDING_CREATION,
    ACTIVE,
    SOFT_DELETED,
    PENDING_PURGE,
    PURGED,
    FAILED
}
