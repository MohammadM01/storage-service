-- Prompt 66: Persistent real-data transfer and file activity tracking (PostgreSQL 17).
-- Never stores secrets, tokens, signed URLs, internal object keys, or file contents.
-- file_id / version_id / upload_id intentionally omit rigid FKs so historical analytics
-- survive future physical purges (matching the background_jobs polymorphic reference pattern).

CREATE TABLE analytics_metadata (
    id                    SMALLINT    NOT NULL,
    collection_started_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_analytics_metadata PRIMARY KEY (id),
    CONSTRAINT chk_analytics_metadata_singleton CHECK (id = 1)
);

-- Records the exact timestamp when persistent activity tracking began (no invented history).
INSERT INTO analytics_metadata (id, collection_started_at) VALUES (1, now());

CREATE TABLE activity_events (
    event_id          UUID        NOT NULL,
    owner_user_id     UUID        NOT NULL,
    file_id           UUID,
    version_id        UUID,
    upload_id         UUID,
    display_name      TEXT,
    event_type        TEXT        NOT NULL,
    bytes_transferred BIGINT,
    duration_ms       BIGINT,
    error_code        TEXT,
    occurred_at       TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_activity_events PRIMARY KEY (event_id),
    CONSTRAINT fk_activity_events_owner FOREIGN KEY (owner_user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_activity_events_type CHECK (
        event_type IN (
            'UPLOAD_ATTEMPT',
            'UPLOAD_SUCCEEDED',
            'UPLOAD_FAILED',
            'DOWNLOAD_REQUESTED',
            'DOWNLOAD_STREAM_COMPLETED',
            'DOWNLOAD_FAILED',
            'FILE_SOFT_DELETED'
        )
    ),
    CONSTRAINT chk_activity_events_display_name_length CHECK (
        display_name IS NULL OR char_length(display_name) <= 255
    ),
    CONSTRAINT chk_activity_events_bytes_non_negative CHECK (
        bytes_transferred IS NULL OR bytes_transferred >= 0
    ),
    CONSTRAINT chk_activity_events_duration_non_negative CHECK (
        duration_ms IS NULL OR duration_ms >= 0
    ),
    CONSTRAINT chk_activity_events_error_code_length CHECK (
        error_code IS NULL OR char_length(error_code) <= 64
    )
);

-- Guarantees idempotent upload replays can never create duplicate UPLOAD_SUCCEEDED metrics.
CREATE UNIQUE INDEX uq_activity_events_upload_succeeded
    ON activity_events (upload_id)
    WHERE event_type = 'UPLOAD_SUCCEEDED' AND upload_id IS NOT NULL;

-- Owner-scoped personal activity feed (newest first, deterministic tie-breaker).
CREATE INDEX idx_activity_events_owner_occurred_at
    ON activity_events (owner_user_id, occurred_at DESC, event_id);

-- Admin time-window transfer analytics aggregations.
CREATE INDEX idx_activity_events_occurred_at_type
    ON activity_events (occurred_at, event_type);
