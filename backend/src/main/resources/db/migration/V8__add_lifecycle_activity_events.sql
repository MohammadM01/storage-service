-- Prompt 70: Extend activity_events event_type check for rename, trash restore, and permanent delete.
-- Existing V1-V7 migrations remain untouched.

ALTER TABLE activity_events
    DROP CONSTRAINT chk_activity_events_type;

ALTER TABLE activity_events
    ADD CONSTRAINT chk_activity_events_type CHECK (
        event_type IN (
            'UPLOAD_ATTEMPT',
            'UPLOAD_SUCCEEDED',
            'UPLOAD_FAILED',
            'DOWNLOAD_REQUESTED',
            'DOWNLOAD_STREAM_COMPLETED',
            'DOWNLOAD_FAILED',
            'FILE_SOFT_DELETED',
            'FILE_RENAMED',
            'FILE_RESTORED',
            'FILE_PERMANENTLY_DELETED'
        )
    );
