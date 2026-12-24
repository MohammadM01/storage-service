-- OBSTRIX Phase 15: Personalised navigation — Starred items, Recent file access, Pinned folders,
-- and user navigation preferences.
-- Preserves V1-V25 unchanged. Zero storage quota impact, zero changes to physical storage keys.

-- 1. Per-user starred files and folders.
--    Polymorphic (item_type, item_id) cleanly supports FILE, FOLDER, and future explicitly shared items.
--    A star record NEVER grants access; all reads join strictly against authorized active items.
CREATE TABLE user_stars (
    star_id     UUID        NOT NULL,
    user_id     UUID        NOT NULL,
    item_type   TEXT        NOT NULL,
    item_id     UUID        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_user_stars PRIMARY KEY (star_id),
    CONSTRAINT fk_user_stars_user FOREIGN KEY (user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_user_stars_item_type CHECK (item_type IN ('FILE', 'FOLDER')),
    CONSTRAINT uq_user_stars_user_item UNIQUE (user_id, item_type, item_id)
);

CREATE INDEX idx_user_stars_user_created
    ON user_stars (user_id, created_at DESC, star_id ASC);

-- 2. Per-user recently accessed files (latest meaningful user access per user+file only).
CREATE TABLE user_recent_files (
    user_id             UUID        NOT NULL,
    file_id             UUID        NOT NULL,
    last_accessed_at    TIMESTAMPTZ NOT NULL,
    last_access_source  TEXT        NOT NULL,

    CONSTRAINT pk_user_recent_files PRIMARY KEY (user_id, file_id),
    CONSTRAINT fk_user_recent_user FOREIGN KEY (user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_user_recent_file FOREIGN KEY (file_id)
        REFERENCES files (file_id) ON DELETE CASCADE,
    CONSTRAINT chk_user_recent_source CHECK (
        last_access_source IN ('DOWNLOAD_REQUEST', 'DOWNLOAD_URL', 'DETAILS_VIEW', 'VERSION_ACCESS')
    )
);

CREATE INDEX idx_user_recent_user_time
    ON user_recent_files (user_id, last_accessed_at DESC, file_id ASC);

CREATE INDEX idx_user_recent_time
    ON user_recent_files (last_accessed_at ASC);

-- 3. Per-user pinned folders (strictly separate from starred folders; ordered manually across devices).
CREATE TABLE user_pinned_folders (
    user_id     UUID        NOT NULL,
    folder_id   UUID        NOT NULL,
    sort_order  INTEGER     NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_user_pinned_folders PRIMARY KEY (user_id, folder_id),
    CONSTRAINT fk_user_pinned_user FOREIGN KEY (user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_user_pinned_folder FOREIGN KEY (folder_id)
        REFERENCES folders (folder_id) ON DELETE CASCADE,
    CONSTRAINT chk_user_pinned_sort_order CHECK (sort_order >= 0)
);

CREATE INDEX idx_user_pinned_user_order
    ON user_pinned_folders (user_id, sort_order ASC, folder_id ASC);

-- 4. Per-user navigation preferences (separate from mandatory security/email preferences).
CREATE TABLE user_navigation_preferences (
    user_id                  UUID        NOT NULL,
    recent_tracking_enabled  BOOLEAN     NOT NULL DEFAULT TRUE,
    quick_access_visible     BOOLEAN     NOT NULL DEFAULT TRUE,
    quick_access_collapsed   BOOLEAN     NOT NULL DEFAULT FALSE,
    updated_at               TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_user_navigation_preferences PRIMARY KEY (user_id),
    CONSTRAINT fk_user_nav_prefs_user FOREIGN KEY (user_id)
        REFERENCES users (user_id) ON DELETE RESTRICT
);
