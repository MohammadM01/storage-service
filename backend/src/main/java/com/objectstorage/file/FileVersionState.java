package com.objectstorage.file;

/**
 * Individual immutable version lifecycle states matching {@code chk_file_versions_state}
 * in V3__init_files_and_versions.sql.
 */
enum FileVersionState {
    PENDING,
    ACTIVE,
    SUPERSEDED,
    PENDING_CLEANUP,
    PURGED,
    FAILED
}
