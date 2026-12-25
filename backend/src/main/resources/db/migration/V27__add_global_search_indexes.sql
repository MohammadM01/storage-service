-- OBSTRIX Phase 18: Advanced Global Search & Intelligent Filtering indexes (PostgreSQL 17/18).
-- Preserves V1-V26 unchanged. Additive indexes and pg_trgm extension only; zero data mutations.
-- NOTE: Do NOT apply to Neon until approved by the developer; runtime SearchService detects
-- pg_trgm availability automatically and falls back safely to indexed ILIKE when absent.

CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- Trigram GIN indexes for partial, substring, prefix, and typo-tolerant active name matching.
CREATE INDEX idx_files_active_display_name_trgm
    ON files USING gin (lower(display_name) gin_trgm_ops)
    WHERE file_state = 'ACTIVE';

CREATE INDEX idx_folders_active_normalized_name_trgm
    ON folders USING gin (normalized_name gin_trgm_ops)
    WHERE folder_state = 'ACTIVE';

-- Owner-scoped case-insensitive name ordering index for deterministic global active file sorting.
CREATE INDEX idx_files_active_owner_lower_name
    ON files (owner_user_id, lower(display_name), file_id)
    WHERE file_state = 'ACTIVE';

-- Covering partial index for active, clean version filtering by MIME type and size.
CREATE INDEX idx_file_versions_active_clean_filter
    ON file_versions (owner_user_id, file_id, content_type, size_bytes)
    WHERE version_state = 'ACTIVE' AND scan_status = 'CLEAN';
