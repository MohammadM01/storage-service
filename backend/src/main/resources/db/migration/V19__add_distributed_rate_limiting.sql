-- OBSTRIX Phase 09: PostgreSQL-backed Distributed Rate Limiting
-- Stores ONLY HMAC-SHA256 hex digests (never plaintext emails, raw IPs, session IDs, or credentials).
-- Uses PostgreSQL database clock (clock_timestamp()) for cross-JVM consistency.

CREATE TABLE rate_limit_windows (
    bucket_key         CHAR(64)    NOT NULL,
    policy_scope       VARCHAR(64) NOT NULL,
    failures           INTEGER     NOT NULL DEFAULT 0,
    in_flight          INTEGER     NOT NULL DEFAULT 0,
    window_expires_at  TIMESTAMPTZ NOT NULL,
    updated_at         TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_rate_limit_windows PRIMARY KEY (bucket_key),
    CONSTRAINT chk_rl_windows_key_hex CHECK (bucket_key ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_rl_windows_non_negative CHECK (failures >= 0 AND in_flight >= 0)
);

CREATE INDEX idx_rate_limit_windows_expiry
    ON rate_limit_windows (window_expires_at ASC)
    WHERE in_flight = 0;

CREATE TABLE rate_limit_buckets (
    bucket_key         CHAR(64)         NOT NULL,
    policy_scope       VARCHAR(64)      NOT NULL,
    tokens             DOUBLE PRECISION NOT NULL,
    capacity           INTEGER          NOT NULL,
    refill_per_second  DOUBLE PRECISION NOT NULL,
    last_refill_at     TIMESTAMPTZ      NOT NULL,
    expires_at         TIMESTAMPTZ      NOT NULL,

    CONSTRAINT pk_rate_limit_buckets PRIMARY KEY (bucket_key),
    CONSTRAINT chk_rl_buckets_key_hex CHECK (bucket_key ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_rl_buckets_non_negative CHECK (tokens >= 0 AND capacity > 0 AND refill_per_second > 0)
);

CREATE INDEX idx_rate_limit_buckets_expiry
    ON rate_limit_buckets (expires_at ASC);
