-- Prompt 67: Minimal RBAC (USER / ADMIN) on users table (PostgreSQL 17).
-- All existing accounts safely default to USER. Zero automatic promotion or seed credentials.

ALTER TABLE users
    ADD COLUMN role TEXT NOT NULL DEFAULT 'USER';

ALTER TABLE users
    ADD CONSTRAINT chk_users_role CHECK (role IN ('USER', 'ADMIN'));

CREATE INDEX idx_users_role
    ON users (role);

CREATE INDEX idx_users_created_at
    ON users (created_at DESC, user_id);
