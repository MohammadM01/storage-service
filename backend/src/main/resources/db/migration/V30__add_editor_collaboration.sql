-- OBSTRIX Phase 20.2: Editor Permissions & Secure Collaborative Uploads (PostgreSQL 17/18).
-- Preserves V1-V29 unchanged. Strictly additive columns, indexes, and permission CHECK update.
-- Existing VIEWER/DOWNLOADER grants, files, folders, versions, and upload sessions stay valid.
-- NOTE: Do NOT apply to Neon until explicitly approved by the developer.

-- 1. Extend resource_shares permission CHECK to include EDITOR (EDITOR > DOWNLOADER > VIEWER).
ALTER TABLE resource_shares
    DROP CONSTRAINT chk_resource_shares_permission;

ALTER TABLE resource_shares
    ADD CONSTRAINT chk_resource_shares_permission CHECK (
        permission IN ('VIEWER', 'DOWNLOADER', 'EDITOR')
    );

-- 2. Contributor attribution columns (ON DELETE SET NULL ensures deleting/purging a contributor
--    NEVER deletes another owner's files, folders, versions, or activity records).
ALTER TABLE files
    ADD COLUMN created_by_user_id       UUID NULL REFERENCES users (user_id) ON DELETE SET NULL,
    ADD COLUMN last_modified_by_user_id UUID NULL REFERENCES users (user_id) ON DELETE SET NULL;

ALTER TABLE file_versions
    ADD COLUMN uploaded_by_user_id UUID NULL REFERENCES users (user_id) ON DELETE SET NULL;

ALTER TABLE folders
    ADD COLUMN created_by_user_id       UUID NULL REFERENCES users (user_id) ON DELETE SET NULL,
    ADD COLUMN last_modified_by_user_id UUID NULL REFERENCES users (user_id) ON DELETE SET NULL;

-- 3. Distinguish acting collaborative uploader from resource owner on upload_sessions.
--    actor_user_id IS NULL denotes legacy owner-initiated uploads; owner_user_id remains quota owner.
ALTER TABLE upload_sessions
    ADD COLUMN actor_user_id        UUID    NULL REFERENCES users (user_id) ON DELETE SET NULL,
    ADD COLUMN collaborative_upload BOOLEAN NOT NULL DEFAULT FALSE;

-- 4. Distinguish acting user from resource owner in activity_events.
ALTER TABLE activity_events
    ADD COLUMN actor_user_id UUID NULL REFERENCES users (user_id) ON DELETE SET NULL;

-- 5. Targeted lookup indexes for per-editor concurrency enforcement & attribution queries.
CREATE INDEX idx_upload_sessions_actor_active
    ON upload_sessions (actor_user_id, session_state)
    WHERE actor_user_id IS NOT NULL
      AND session_state IN ('INITIATING', 'UPLOADING', 'COMPLETING', 'PENDING_VERIFICATION', 'PENDING_SCAN');

CREATE INDEX idx_files_created_by
    ON files (created_by_user_id)
    WHERE created_by_user_id IS NOT NULL;

CREATE INDEX idx_file_versions_uploaded_by
    ON file_versions (uploaded_by_user_id)
    WHERE uploaded_by_user_id IS NOT NULL;
