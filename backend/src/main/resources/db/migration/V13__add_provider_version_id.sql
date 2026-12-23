-- Store optional provider object version ID returned by versioned S3-compatible providers
-- (e.g., Backblaze B2, AWS S3) for exact version tracking and cleanup auditing.
-- Nullable so SeaweedFS and pre-existing rows remain unaffected.

ALTER TABLE file_versions
    ADD COLUMN provider_version_id TEXT;

ALTER TABLE file_versions
    ADD CONSTRAINT chk_file_versions_provider_version_id_length CHECK (
        provider_version_id IS NULL
        OR (char_length(btrim(provider_version_id)) > 0
            AND btrim(provider_version_id) = provider_version_id
            AND char_length(provider_version_id) <= 1024)
    );
