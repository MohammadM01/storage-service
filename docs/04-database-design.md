# Database Design — OBSTRIX (PostgreSQL 17)

> **Document Status:** Implemented — **Migrations `V1`–`V30` (`41` tables: `39` application + `2` Spring Session JDBC)**, verified on local PostgreSQL 17 and Neon PostgreSQL 18.
> **Inputs:** [Requirements](01-requirements.md) · [Capacity Estimation](02-capacity-estimation.md) · [HLD Overview](03-hld.md)
> **Scope:** Sections 1–10 preserve the baseline conceptual and physical PostgreSQL 17 design (`10` core app + `2` Spring Session tables). **[Section 11](#11-obstrix-phase-04--implemented-schema-inventory-v1v14)** documents the exact implemented migration history (`V1`–`V14`: `14` application tables + `2` Spring Session JDBC tables).

**Contents:** [1. Conceptual Refinements](#1-conceptual-model-refinements) · [2. Data Types](#2-data-type-decisions-postgresql-17--java-21) · [3. Physical Data Dictionaries](#3-physical-data-dictionaries-10-application-tables) · [4. Framework Tables](#4-framework-managed-spring-session-jdbc-tables) · [5. Constraints](#5-constraints-and-ownership-enforcement) · [6. Indexing](#6-indexing-strategy) · [7. Transactions & Locking](#7-transactions-isolation-and-locking) · [8. Physical ER Diagrams](#8-physical-er-diagrams) · [9. Flyway Plan](#9-flyway-migration-plan) · [10. Validation & Risks](#10-validation-summary-and-remaining-risks) · [11. Implemented V1–V14](#11-obstrix-phase-04--implemented-schema-inventory-v1v14)

---

## 1. Conceptual Model Refinements

- **Baseline confirmed:** `10` application-owned entities + `2` framework-managed Spring Session JDBC tables (`12` total). No separate `idempotency_keys`, `cleanup_items`, or `restore_operations` tables (YAGNI — existing entities cover them cleanly).
- **`background_jobs` in overview ER diagram:** Included without inventing fake foreign keys. It uses a **polymorphic reference** (`target_type`, `target_id`); each module's job handler validates that the target row exists, matches expected state, and holds the right `fencing_token` inside its claim transaction.
- **Exclusive `quota_reservations` origin:** Every reservation must originate from **exactly one** operation — either an `upload_id` (upload) **or** a `source_version_id` (version restoration) — never both and never neither (`CHECK`: exactly one non-null).
  - **Restore source vs. destination:** `source_version_id` references the historical version being copied (non-unique, allowing **repeated independent restorations** of the same historical version); `destination_version_id` stores the newly created version once allocated. No dedicated `restore_operations` table is needed.
- **Current-version guarantees:**
  - A partial unique index guarantees **at most one** `ACTIVE` version per `file_id`.
  - Transactional business logic guarantees **exactly one** `ACTIVE` version once a logical file is `ACTIVE` (`PENDING_CREATION` may have `0` completed versions; `SOFT_DELETED` retains its existing versions under the soft-deleted file; restore promotes the new version to `ACTIVE` and demotes the prior `ACTIVE → SUPERSEDED` in one atomic transaction).
- **Cross-user ownership enforcement:** Do **not** rely solely on repository `WHERE owner_user_id = ?` filters. Add composite unique constraints (`(file_id, owner_user_id)`, `(version_id, owner_user_id)`, `(version_id, file_id)`) referenced by composite foreign keys on `upload_sessions`, `share_links`, and `file_versions` so mismatched cross-user or cross-file links fail at the database level.
- **Corrected cardinalities:** An `upload_sessions` row may have **`0..N`** `upload_parts` (simple uploads or newly initiated multipart sessions). A `files` row in `PENDING_CREATION` may have **`0..N`** `file_versions`.

### Refined Conceptual Overview ER Diagram

```mermaid
erDiagram
    USERS ||--|| STORAGE_QUOTAS : "has"
    USERS ||--o{ RECOVERY_TOKENS : "requests"
    USERS ||--o{ FILES : "owns"
    USERS ||--o{ UPLOAD_SESSIONS : "initiates"
    USERS ||--o{ SHARE_LINKS : "creates"
    STORAGE_QUOTAS ||--o{ QUOTA_RESERVATIONS : "holds"
    FILES ||--o{ FILE_VERSIONS : "has 0..N versions"
    FILE_VERSIONS ||--o{ SHARE_LINKS : "pinned by"
    UPLOAD_SESSIONS ||--o{ UPLOAD_PARTS : "has 0..N parts"
    UPLOAD_SESSIONS |o--o| FILE_VERSIONS : "produces"
    UPLOAD_SESSIONS |o--o| QUOTA_RESERVATIONS : "upload origin"
    FILE_VERSIONS |o--o{ QUOTA_RESERVATIONS : "restore source"
    FILE_VERSIONS |o--o| QUOTA_RESERVATIONS : "restore destination"
    FILES |o--o{ UPLOAD_SESSIONS : "optional version target"
    BACKGROUND_JOBS {
        uuid job_id PK
        text job_type
        text target_type
        uuid target_id
    }
```

*(Note: `BACKGROUND_JOBS` has no hard domain FKs — polymorphic references validated by domain handlers. `SPRING_SESSION` / `SPRING_SESSION_ATTRIBUTES` remain framework-managed.)*

---

## 2. Data Type Decisions (PostgreSQL 17 & Java 21)

| Decision | Selected Choice | Alternatives | Justification & Compatibility Note |
| --- | --- | --- | --- |
| **UUID version & generation** | **Application-generated UUIDv4** (`UUID.randomUUID()` in Java 21) | DB `gen_random_uuid()`; UUIDv7 | **PostgreSQL 17 has NO native `uuidv7()`** (added in PG 18) and Java 21 stdlib provides UUIDv4 only. App-generated UUIDv4 needs zero extra extensions/libraries and gives unpredictable IDs. Revisit UUIDv7 later if write-heavy B-tree fragmentation is ever measured |
| **Sizes & byte counters** | `BIGINT` (`int64`) | `INTEGER` | Supports files `> 2 GiB` and multi-TiB totals without overflow (`max ~8 ZiB` signed) |
| **Part & version numbers** | `INTEGER` (`int32`) | `SMALLINT` | Safe headroom above `128` parts and `5` visible versions (even unbounded history) |
| **Timestamps** | `TIMESTAMPTZ` (UTC) | `TIMESTAMP` | Avoids DST/timezone bugs across laptop, VPS, and clients |
| **Strings** | `TEXT` + length `CHECK` | `VARCHAR(n)` | Identical storage/performance in PostgreSQL; changing limits later is easier with `CHECK` than altering `VARCHAR` |
| **SHA-256 digests** | `TEXT` (64-char lowercase hex) + regex `CHECK` | `BYTEA` (`32 B`) | Slightly larger (`+32 B/row`) but directly readable in logs/debugging/API mapping without hex encoding overhead |
| **Lifecycle / state enums** | `TEXT` + `CHECK` constraint | PostgreSQL `ENUM` | Much safer to evolve in Flyway migrations (adding/deprecating values without enum-alter friction) |
| **Flexible job payloads** | `JSONB` (only on `background_jobs.payload`) | Flat columns / `TEXT` | Stores minimal handler-specific parameters cleanly while keeping typed columns for status, lease, and retry logic |

---

## 3. Physical Data Dictionaries (`10` Application Tables)

### `users` *(Owner: `Identity & Access`)*
| Column | Type | Null | Default | Key / Constraints | Purpose |
| --- | --- | --- | --- | --- | --- |
| `user_id` | `UUID` | No | App | **PK** | Stable user identity |
| `email` | `TEXT` | No | — | **UNIQUE** (normalized lowercase), length `CHECK` | Login identifier |
| `password_hash` | `TEXT` | No | — | Length `CHECK` | Argon2id encoded hash |
| `account_status` | `TEXT` | No | `'ACTIVE'` | `CHECK` (`ACTIVE`, `DISABLED`, `PURGING`, `PURGED`) | Account lifecycle |
| `disabled_at` | `TIMESTAMPTZ` | Yes | `NULL` | Non-null when `DISABLED` | Start of `7-day` recovery window |
| `purge_after` | `TIMESTAMPTZ` | Yes | `NULL` | `>= disabled_at` when set | Eligible purge timestamp |
| `created_at` / `updated_at` | `TIMESTAMPTZ` | No | `now()` | `updated_at >= created_at` | Audit timestamps |

### `recovery_tokens` *(Owner: `Identity & Access`)*
| Column | Type | Null | Default | Key / Constraints | Purpose |
| --- | --- | --- | --- | --- | --- |
| `token_id` | `UUID` | No | App | **PK** | Token row ID |
| `user_id` | `UUID` | No | — | **FK** → `users(user_id)` (`RESTRICT`) | Target account |
| `token_hash` | `TEXT` | No | — | **UNIQUE**, 64-char hex `CHECK` | SHA-256 digest (never raw token) |
| `expires_at` | `TIMESTAMPTZ` | No | — | `> created_at` | `15-minute` token TTL |
| `consumed_at` | `TIMESTAMPTZ` | Yes | `NULL` | Single-use guard | Non-null once redeemed |
| `invalidated_at` | `TIMESTAMPTZ` | Yes | `NULL` | — | Invalidated by newer token / disable |
| `created_at` | `TIMESTAMPTZ` | No | `now()` | — | Issuance timestamp |

### `storage_quotas` *(Owner: `Quota Management`)*
| Column | Type | Null | Default | Key / Constraints | Purpose |
| --- | --- | --- | --- | --- | --- |
| `user_id` | `UUID` | No | — | **PK**, **FK** → `users(user_id)` (`RESTRICT`) | `1:1` lockable quota row |
| `max_quota_bytes` | `BIGINT` | No | `2147483648` | `> 0` (`2 GiB` default) | Configurable user limit |
| `active_bytes` | `BIGINT` | No | `0` | `>= 0` | Current `ACTIVE` versions |
| `historical_bytes` | `BIGINT` | No | `0` | `>= 0` | Retained `SUPERSEDED` versions |
| `recycle_bin_bytes` | `BIGINT` | No | `0` | `>= 0` | Versions under `SOFT_DELETED` files |
| `pending_cleanup_bytes` | `BIGINT` | No | `0` | `>= 0` | Versions in `PENDING_CLEANUP` |
| `reserved_bytes` | `BIGINT` | No | `0` | `>= 0` | Active `HELD` reservations |
| *(quota cap check)* | — | — | — | `CHECK`: sum of 5 buckets `<= max_quota_bytes` | Hard DB backstop against overcommit |
| `updated_at` | `TIMESTAMPTZ` | No | `now()` | — | Last accounting update |

### `files` *(Owner: `File & Version Management`)*
| Column | Type | Null | Default | Key / Constraints | Purpose |
| --- | --- | --- | --- | --- | --- |
| `file_id` | `UUID` | No | App | **PK**; **UNIQUE** `(file_id, owner_user_id)` | Logical file identity |
| `owner_user_id` | `UUID` | No | — | **FK** → `users(user_id)` (`RESTRICT`) | Tenant isolation owner |
| `display_name` | `TEXT` | No | — | Non-empty, length `CHECK` | Sanitized original filename |
| `file_state` | `TEXT` | No | `'PENDING_CREATION'` | `CHECK` (`PENDING_CREATION`, `ACTIVE`, `SOFT_DELETED`, `PENDING_PURGE`, `PURGED`, `FAILED`) | Logical file lifecycle |
| `deleted_at` | `TIMESTAMPTZ` | Yes | `NULL` | Non-null when `SOFT_DELETED` | Soft-delete start |
| `purge_after` | `TIMESTAMPTZ` | Yes | `NULL` | `>= deleted_at` when set | `7-day` trash expiry |
| `lock_version` | `BIGINT` | No | `0` | `>= 0` | Optimistic concurrency counter |
| `created_at` / `updated_at` | `TIMESTAMPTZ` | No | `now()` | `updated_at >= created_at` | Audit timestamps |

### `file_versions` *(Owner: `File & Version Management`)*
| Column | Type | Null | Default | Key / Constraints | Purpose |
| --- | --- | --- | --- | --- | --- |
| `version_id` | `UUID` | No | App | **PK**; **UNIQUE** `(version_id, file_id)`; **UNIQUE** `(version_id, owner_user_id)` | Immutable version identity |
| `file_id` | `UUID` | No | — | **FK** `(file_id, owner_user_id)` → `files(file_id, owner_user_id)` (`RESTRICT`) | Parent logical file (same owner!) |
| `owner_user_id` | `UUID` | No | — | **FK** → `users(user_id)` (`RESTRICT`) | Immutable tenant owner |
| `version_number` | `INTEGER` | No | — | `> 0`; **UNIQUE** `(file_id, version_number)` | Monotonic sequence (`V1, V2...`) |
| `object_key` | `TEXT` | No | — | **UNIQUE**, non-empty | Immutable internal storage key |
| `size_bytes` | `BIGINT` | No | — | `> 0` | Verified exact byte count |
| `content_type` | `TEXT` | No | — | Non-empty | Server-validated MIME type |
| `sha256_hex` | `TEXT` | Yes | `NULL` | 64-char hex `CHECK` when non-null | Verified content digest |
| `version_state` | `TEXT` | No | `'PENDING'` | `CHECK` (`PENDING`, `ACTIVE`, `SUPERSEDED`, `PENDING_CLEANUP`, `PURGED`, `FAILED`) | Version & cleanup state |
| `fencing_token` | `BIGINT` | No | `0` | `>= 0` | Cleanup / recovery ownership guard |
| `created_at` / `purged_at` | `TIMESTAMPTZ` | No / Yes | `now()` / `NULL` | `purged_at >= created_at` | Audit timestamps |

### `upload_sessions` *(Owner: `Upload Management`)*
| Column | Type | Null | Default | Key / Constraints | Purpose |
| --- | --- | --- | --- | --- | --- |
| `upload_id` | `UUID` | No | App | **PK**; **UNIQUE** `(upload_id, owner_user_id)` | App upload handle |
| `owner_user_id` | `UUID` | No | — | **FK** → `users(user_id)` (`RESTRICT`) | Upload owner |
| `target_file_id` | `UUID` | Yes | `NULL` | **FK** `(target_file_id, owner_user_id)` → `files(file_id, owner_user_id)` (`RESTRICT`) | Set for "new version" uploads |
| `target_version_id` | `UUID` | Yes | `NULL` | **FK** `(target_version_id, owner_user_id)` → `file_versions(version_id, owner_user_id)` (`RESTRICT`) | Created version on finalize |
| `provider_upload_id` | `TEXT` | Yes | `NULL` | Non-empty when set | Opaque S3 multipart upload ID |
| `object_key` | `TEXT` | No | — | **UNIQUE** | Immutable generated storage key |
| `upload_mode` | `TEXT` | No | — | `CHECK` (`SIMPLE`, `MULTIPART`) | Transfer mode |
| `expected_size_bytes` | `BIGINT` | No | — | `> 0` (`<= 1 GiB` app limit) | Explicit upfront expected size |
| `part_size_bytes` | `INTEGER` | Yes | `NULL` | `> 0` when `MULTIPART` | Default `8 MiB` |
| `expected_sha256_hex` | `TEXT` | Yes | `NULL` | 64-char hex `CHECK` when set | Expected digest for verify |
| `duplicate_policy` | `TEXT` | No | — | `CHECK` (`KEEP_BOTH`, `NEW_VERSION`, `CANCEL`) | Chosen collision rule |
| `declared_filename` | `TEXT` | No | — | Non-empty, length `CHECK` | Sanitized original filename |
| `idempotency_key` | `TEXT` | No | — | **UNIQUE** `(owner_user_id, idempotency_key)` | User-scoped retry safety |
| `request_fingerprint` | `TEXT` | No | — | 64-char hex `CHECK` | SHA-256 of normalized request metadata (detects key reuse with conflicting attrs) |
| `session_state` | `TEXT` | No | `'INITIATING'` | `CHECK` (8 persistent HLD states) | Upload state machine |
| `fencing_token` | `BIGINT` | No | `1` | `> 0` | Prevents stale worker commits |
| `lease_expires_at` | `TIMESTAMPTZ` | Yes | `NULL` | — | Active worker lease expiry |
| `last_activity_at` | `TIMESTAMPTZ` | No | `now()` | — | Provider-verified activity (`24h` idle) |
| `expires_at` | `TIMESTAMPTZ` | No | — | `> created_at` | Inactivity expiry deadline |
| `created_at` / `updated_at` | `TIMESTAMPTZ` | No | `now()` | `updated_at >= created_at` | Audit timestamps |

### `upload_parts` *(Owner: `Upload Management`)*
| Column | Type | Null | Default | Key / Constraints | Purpose |
| --- | --- | --- | --- | --- | --- |
| `upload_id` | `UUID` | No | — | **PK (1)**, **FK** → `upload_sessions(upload_id)` (`RESTRICT` until abort/purge) | Parent upload session |
| `part_number` | `INTEGER` | No | — | **PK (2)**, `> 0` | `1`-indexed chunk number |
| `size_bytes` | `BIGINT` | No | — | `> 0` | Recorded chunk byte size |
| `etag` | `TEXT` | No | — | Non-empty | Provider ETag (manifest entry) |
| `verification_state` | `TEXT` | No | `'TENTATIVE'` | `CHECK` (`TENTATIVE`, `VERIFIED`, `INVALID`) | Confirmed via provider / proxy |
| `updated_at` | `TIMESTAMPTZ` | No | `now()` | — | Last update time |

### `quota_reservations` *(Owner: `Quota Management`)*
| Column | Type | Null | Default | Key / Constraints | Purpose |
| --- | --- | --- | --- | --- | --- |
| `reservation_id` | `UUID` | No | App | **PK** | Reservation identity |
| `user_id` | `UUID` | No | — | **FK** → `storage_quotas(user_id)` (`RESTRICT`) | Charged quota owner |
| `upload_id` | `UUID` | Yes | `NULL` | **FK** `(upload_id, user_id)` → `upload_sessions(upload_id, owner_user_id)` (`RESTRICT`); **UNIQUE** when non-null | Upload origin *(mutually exclusive)* |
| `source_version_id` | `UUID` | Yes | `NULL` | **FK** `(source_version_id, user_id)` → `file_versions(version_id, owner_user_id)` (`RESTRICT`) | Restore source *(non-unique — allows repeat restores!)* |
| `destination_version_id` | `UUID` | Yes | `NULL` | **FK** `(destination_version_id, user_id)` → `file_versions(version_id, owner_user_id)` (`RESTRICT`); **UNIQUE** when non-null | Created version on restore |
| *(exclusive origin)* | — | — | — | `CHECK`: `num_nonnulls(upload_id, source_version_id) = 1` | Exactly one origin (never both/neither) |
| `reserved_bytes` | `BIGINT` | No | — | `> 0` | Held byte count |
| `reservation_state` | `TEXT` | No | `'HELD'` | `CHECK` (`HELD`, `CONVERTED`, `RELEASED`) | One-way single-release lifecycle |
| `resolved_at` | `TIMESTAMPTZ` | Yes | `NULL` | Non-null when `CONVERTED`/`RELEASED` | Audit timestamp |
| `created_at` | `TIMESTAMPTZ` | No | `now()` | — | Reservation timestamp |

### `share_links` *(Owner: `Sharing`)*
| Column | Type | Null | Default | Key / Constraints | Purpose |
| --- | --- | --- | --- | --- | --- |
| `share_link_id` | `UUID` | No | App | **PK** | Internal link ID (safe to log) |
| `owner_user_id` | `UUID` | No | — | **FK** → `users(user_id)` (`RESTRICT`) | Link creator |
| `file_version_id` | `UUID` | No | — | **FK** `(file_version_id, owner_user_id)` → `file_versions(version_id, owner_user_id)` (`RESTRICT`) | Pinned immutable version (same owner!) |
| `token_hash` | `TEXT` | No | — | **UNIQUE**, 64-char hex `CHECK` | SHA-256 digest (never raw token) |
| `expires_at` | `TIMESTAMPTZ` | No | — | `> created_at` | `1h` / `24h` / `7d` expiry |
| `revoked_at` | `TIMESTAMPTZ` | Yes | `NULL` | — | Immediate revocation marker |
| `created_at` | `TIMESTAMPTZ` | No | `now()` | — | Creation timestamp |

### `background_jobs` *(Owner: `Background Job Infrastructure`)*
| Column | Type | Null | Default | Key / Constraints | Purpose |
| --- | --- | --- | --- | --- | --- |
| `job_id` | `UUID` | No | App | **PK** | Durable job identity |
| `job_type` | `TEXT` | No | — | Non-empty | Handler routing key |
| `target_type` | `TEXT` | No | — | Non-empty | Polymorphic entity class label |
| `target_id` | `UUID` | No | — | — | Polymorphic entity UUID (handler-validated) |
| `payload` | `JSONB` | No | `'{}'` | — | Minimal handler params |
| `job_state` | `TEXT` | No | `'PENDING'` | `CHECK` (`PENDING`, `CLAIMED`, `SUCCEEDED`, `FAILED`) | Durable execution state |
| `fencing_token` | `BIGINT` | No | `0` | `>= 0` | Blocks stale worker updates |
| `lease_expires_at` | `TIMESTAMPTZ` | Yes | `NULL` | — | Worker lease timeout |
| `attempts` / `max_attempts` | `INTEGER` | No | `0` / `3` | `attempts >= 0`, `max_attempts > 0` | Retry tracking |
| `next_run_at` | `TIMESTAMPTZ` | No | `now()` | — | Backoff / scheduled trigger |
| `last_error` | `TEXT` | Yes | `NULL` | Redacted summary | Diagnostics (no secrets!) |
| `created_at` / `updated_at` | `TIMESTAMPTZ` | No | `now()` | `updated_at >= created_at` | Audit timestamps |

---

## 4. Framework-Managed Spring Session JDBC Tables

Do **not** redesign or hand-maintain these tables — use Spring Session JDBC's official PostgreSQL schema script (`schema-postgresql.sql`):
- **`SPRING_SESSION`**: `PRIMARY_ID` (PK), `SESSION_ID` (unique), `CREATION_TIME`, `LAST_ACCESS_TIME`, `MAX_INACTIVE_INTERVAL`, `EXPIRY_TIME`, `PRINCIPAL_NAME`.
- **`SPRING_SESSION_ATTRIBUTES`**: `(SESSION_PRIMARY_ID, ATTRIBUTE_NAME)` (PK), `ATTRIBUTE_BYTES` (FK → `SPRING_SESSION` with framework-defined `ON DELETE CASCADE`).

---

## 5. Constraints and Ownership Enforcement

| Guarantee | Mechanism | Enforced By |
| --- | --- | --- |
| Unique normalized email | `UNIQUE (email)` + lowercase `CHECK` | **DB** |
| Unique immutable object key | `UNIQUE (object_key)` on `file_versions` & `upload_sessions` | **DB** |
| Unique version number per file | `UNIQUE (file_id, version_number)` | **DB** |
| **At most one** `ACTIVE` version per file | Partial unique index on `file_versions (file_id) WHERE version_state = 'ACTIVE'` | **DB** |
| **Exactly one** `ACTIVE` version for `ACTIVE` file | Atomic finalization/swap transaction | **App (Tx)** *(CHECK cannot span tables)* |
| Active filename collision rule | Optional partial unique index on `files (owner_user_id, display_name) WHERE file_state = 'ACTIVE'` *(supports auto-suffix cleanly)* | **DB + App** |
| Unique part number per session | Composite PK `(upload_id, part_number)` | **DB** |
| User-scoped upload idempotency | `UNIQUE (owner_user_id, idempotency_key)` | **DB** |
| Non-negative counters & no quota overcommit | `>= 0` + `sum(5 buckets) <= max_quota_bytes` `CHECK` on `storage_quotas` | **DB** *(cross-table match = **reconciliation**)* |
| Exclusive reservation origin | `CHECK (num_nonnulls(upload_id, source_version_id) = 1)` | **DB** |
| Unique sharing & recovery token digests | `UNIQUE (token_hash)` + 64-char hex `CHECK` | **DB** |
| Single-use recovery tokens | Conditional update `WHERE consumed_at IS NULL AND invalidated_at IS NULL AND expires_at > now()` | **App (Tx)** |
| Cross-user / cross-file isolation | Composite FKs `(file_id, owner_user_id)`, `(version_id, owner_user_id)` | **DB** |
| Safe referential actions | **`RESTRICT`** on all domain ownership FKs; `CASCADE` **only** on `SPRING_SESSION_ATTRIBUTES` | **DB** |

*Important honesty:* Ordinary PostgreSQL `CHECK` constraints operate on a **single row** — they cannot verify sums across `file_versions` or `quota_reservations`. Cross-table consistency relies on short local transactions plus periodic reconciliation.

---

## 6. Indexing Strategy

All indexes use default PostgreSQL **B-tree** (no extra extensions like `pg_trgm` until real search scale warrants them). PK and `UNIQUE` constraints already create indexes — do **not** duplicate them.

| Query Pattern | Columns & Order | Unique / Partial | Priority | Overhead Note |
| --- | --- | --- | --- | --- |
| Login by normalized email | `users (email)` | *Covered by `UNIQUE`* | Initial | None extra |
| Active file listing + sort/page by owner | `files (owner_user_id, updated_at DESC, file_id)` | Partial: `WHERE file_state = 'ACTIVE'` | **Initial** | Low (active rows only) |
| Recycle bin listing by owner | `files (owner_user_id, purge_after)` | Partial: `WHERE file_state = 'SOFT_DELETED'` | **Initial** | Tiny |
| Active filename collision check | `files (owner_user_id, lower(display_name))` | Partial: `WHERE file_state = 'ACTIVE'` | **Initial** | Low |
| Version history & current version | `file_versions (file_id, version_number DESC)` + partial `(file_id) WHERE version_state = 'ACTIVE'` | Unique on active | **Initial** | Low |
| Pending physical cleanup lookup | `file_versions (version_state, created_at)` | Partial: `WHERE version_state = 'PENDING_CLEANUP'` | **Initial** | Tiny |
| Active upload sessions per user | `upload_sessions (owner_user_id, created_at DESC)` | Partial: `WHERE session_state IN ('INITIATING','UPLOADING','COMPLETING','PENDING_VERIFICATION')` | **Initial** | Tiny |
| Expired / stale upload discovery | `upload_sessions (expires_at)` | Partial: active non-terminal states | **Initial** | Tiny |
| Multipart part lookup | `upload_parts (upload_id, part_number)` | *Covered by composite PK* | Initial | None extra |
| Sharing token lookup | `share_links (token_hash)` | *Covered by `UNIQUE`* | Initial | None extra |
| Expired recovery token cleanup | `recovery_tokens (expires_at)` | Partial: `WHERE consumed_at IS NULL AND invalidated_at IS NULL` | **Initial** | Tiny |
| Quota reservation reconciliation | `quota_reservations (user_id)` | Partial: `WHERE reservation_state = 'HELD'` | **Initial** | Tiny |
| Background job claiming | `background_jobs (next_run_at)` | Partial: `WHERE job_state = 'PENDING'` | **Initial** | Tiny |
| File search (substring/fuzzy) | Add `pg_trgm` GIN on `display_name` | — | **After measurement** | Higher write cost |
| Sort by file size across large catalogs | Add only if measured slow | — | **After measurement** | Modest |

---

## 7. Transactions, Isolation and Locking

- **Default isolation:** PostgreSQL **`READ COMMITTED`** (paired with explicit row locks and conditional updates — simpler and avoids broad `SERIALIZABLE` retry overhead).
- **Concurrency primitives:**
  - *Pessimistic `SELECT ... FOR UPDATE`:* Single per-user `storage_quotas` row during check-and-reserve / convert / release (milliseconds only, **never** held during S3 I/O).
  - *Optimistic conditional updates:* `file_versions`, `files.lock_version`, `upload_sessions.fencing_token`, and single-use `recovery_tokens`.
  - *`FOR UPDATE SKIP LOCKED`:* `background_jobs` claiming so multiple future app instances pick distinct due jobs without blocking each other.
- **Consistent lock acquisition order (deadlock prevention):** Always lock rows in a fixed global hierarchy when a transaction touches multiple entities:
  `users` → `storage_quotas` → `files` → `file_versions` → `upload_sessions` → `quota_reservations` → `share_links` → `background_jobs`
  (within the same table, lock by ascending PK UUID).
- **Bounded transaction retries:** Wrap short local transactions in `1–3` retries with brief jittered backoff *only* on transient deadlock (`40P01`) or serialization conflicts — never retry S3 calls inside a DB transaction.

---

## 8. Physical ER Diagrams

### A. Users, Authentication & Recovery
```mermaid
erDiagram
    USERS {
        uuid user_id PK
        text email UK
        text password_hash
        text account_status
        timestamptz disabled_at
        timestamptz purge_after
    }
    RECOVERY_TOKENS {
        uuid token_id PK
        uuid user_id FK
        text token_hash UK
        timestamptz expires_at
        timestamptz consumed_at
    }
    STORAGE_QUOTAS {
        uuid user_id PK,FK
        bigint max_quota_bytes
        bigint active_bytes
        bigint historical_bytes
        bigint recycle_bin_bytes
        bigint pending_cleanup_bytes
        bigint reserved_bytes
    }
    USERS ||--|| STORAGE_QUOTAS : "1:1"
    USERS ||--o{ RECOVERY_TOKENS : "0..N"
```

### B. Files, Versions & Sharing
```mermaid
erDiagram
    FILES {
        uuid file_id PK
        uuid owner_user_id FK
        text display_name
        text file_state
        bigint lock_version
        timestamptz purge_after
    }
    FILE_VERSIONS {
        uuid version_id PK
        uuid file_id FK
        uuid owner_user_id FK
        integer version_number
        text object_key UK
        bigint size_bytes
        text sha256_hex
        text version_state
        bigint fencing_token
    }
    SHARE_LINKS {
        uuid share_link_id PK
        uuid owner_user_id FK
        uuid file_version_id FK
        text token_hash UK
        timestamptz expires_at
        timestamptz revoked_at
    }
    FILES ||--o{ FILE_VERSIONS : "0..N"
    FILE_VERSIONS ||--o{ SHARE_LINKS : "0..N"
```

### C. Upload Sessions, Parts & Quota Reservations
```mermaid
erDiagram
    UPLOAD_SESSIONS {
        uuid upload_id PK
        uuid owner_user_id FK
        uuid target_file_id FK
        uuid target_version_id FK
        text provider_upload_id
        text object_key UK
        bigint expected_size_bytes
        text idempotency_key
        text request_fingerprint
        text session_state
        bigint fencing_token
        timestamptz lease_expires_at
    }
    UPLOAD_PARTS {
        uuid upload_id PK,FK
        integer part_number PK
        bigint size_bytes
        text etag
        text verification_state
    }
    QUOTA_RESERVATIONS {
        uuid reservation_id PK
        uuid user_id FK
        uuid upload_id FK
        uuid source_version_id FK
        uuid destination_version_id FK
        bigint reserved_bytes
        text reservation_state
    }
    UPLOAD_SESSIONS ||--o{ UPLOAD_PARTS : "0..N"
    UPLOAD_SESSIONS |o--o| QUOTA_RESERVATIONS : "upload origin"
```

### D. Background Jobs & Cleanup Responsibilities
```mermaid
erDiagram
    BACKGROUND_JOBS {
        uuid job_id PK
        text job_type
        text target_type
        uuid target_id
        jsonb payload
        text job_state
        bigint fencing_token
        timestamptz lease_expires_at
        integer attempts
        timestamptz next_run_at
    }
    FILE_VERSIONS {
        uuid version_id PK
        text object_key UK
        text version_state
        bigint fencing_token
    }
    UPLOAD_SESSIONS {
        uuid upload_id PK
        text provider_upload_id
        text session_state
        bigint fencing_token
    }
```

*(Handlers read `target_type` + `target_id` and validate against `file_versions`, `upload_sessions`, `files`, or `users` with matching `fencing_token` — no fake DB FK.)*

---

## 9. Flyway Migration Plan

*Planning only — no executable SQL migration files exist yet.*

| Version | File Name | Purpose & Dependency Order |
| --- | --- | --- |
| **`V1`** | `V1__init_identity_and_quota.sql` | `users`, `recovery_tokens`, `storage_quotas` (no outward deps) |
| **`V2`** | `V2__init_spring_session.sql` | Official Spring Session JDBC PostgreSQL schema (`SPRING_SESSION`, `SPRING_SESSION_ATTRIBUTES`) |
| **`V3`** | `V3__init_files_and_versions.sql` | `files`, `file_versions`, composite ownership FKs, partial unique `ACTIVE` version index |
| **`V4`** | `V4__init_uploads_and_reservations.sql` | `upload_sessions`, `upload_parts`, `quota_reservations` (exclusive-origin `CHECK`) |
| **`V5`** | `V5__init_sharing_and_jobs.sql` | `share_links`, `background_jobs`, partial query/claiming indexes |

- **Immutability rule:** Never edit an already-applied versioned migration (`V1`–`V5`) in shared environments — always add a new `V6__...` migration so Flyway checksums remain valid across environments.
- **Schema evolution:** Keep changes additive first (expand → migrate data → contract) so rollbacks and restarts remain safe.

---

## 10. Validation Summary and Remaining Risks

- **Static review passed (NOT yet executed against PostgreSQL 17!):**
  - Data types verified compatible with **PostgreSQL 17** and **Java 21** (explicitly avoided PG 18-only `uuidv7()`).
  - Zero circular FKs (`files ↔ file_versions` cycle eliminated via single `ACTIVE` row rule).
  - Strict cross-user isolation backed by composite FKs (`owner_user_id`).
  - Mutually exclusive quota counters + `sum <= max_quota_bytes` `CHECK` + exclusive-origin reservation `CHECK`.
  - No dangerous `ON DELETE CASCADE` on domain ownership chains; no redundant indexes on PK/UNIQUE columns.
- **Limitations & remaining risks:**
  1. **Unverified runtime SQL/JPA mapping:** No DDL or migrations have been executed yet against real PostgreSQL 17 (Testcontainers will validate them during backend setup).
  2. **Polymorphic `background_jobs`:** Application handlers must guard target existence and fencing strictly.
  3. **Rate-limit persistence:** Decision deferred between single-node in-memory vs. optional DB table.
  4. **UUIDv4 fragmentation:** Acceptable initially; revisit UUIDv7 if write volume later proves index bloat.
  5. **Visual Mermaid rendering:** Checked statically (`5` ER diagrams in this doc); rendered output remains **`UNVERIFIED`** (`mmdc` absent).

---

## 11. OBSTRIX Phase 04 — Implemented Schema Inventory (`V1`–`V14`)

All `14` Flyway migrations under `backend/src/main/resources/db/migration/` are applied and verified against PostgreSQL `17.12-alpine` (`ddl-auto: validate`, `flyway_schema_history` checksums immutable). Total implemented schema: **`16` tables** (`14` application tables + `2` Spring Session JDBC tables, excluding Flyway's internal `flyway_schema_history`).

| Migration | File | Key Additions |
| --- | --- | --- |
| **`V1`** | `V1__init_identity_and_quota.sql` | `users`, `recovery_tokens`, `storage_quotas` (overflow-safe `NUMERIC` quota `CHECK`) |
| **`V2`** | `V2__init_spring_session.sql` | `SPRING_SESSION`, `SPRING_SESSION_ATTRIBUTES` |
| **`V3`** | `V3__init_files_and_versions.sql` | `files`, `file_versions`, composite ownership FKs, partial unique `ACTIVE` version index |
| **`V4`** | `V4__init_uploads_and_reservations.sql` | `upload_sessions`, `upload_parts`, `quota_reservations` (exclusive-origin `CHECK`) |
| **`V5`** | `V5__init_sharing_and_jobs.sql` | `share_links`, `background_jobs`, partial claiming/dedup indexes |
| **`V6`** | `V6__add_activity_events.sql` | `activity_events`, `analytics_metadata` (real upload/download telemetry) |
| **`V7`** | `V7__add_user_role.sql` | `users.role` (`USER`/`ADMIN`, default `USER`) |
| **`V8`** | `V8__add_lifecycle_activity_events.sql` | Rename, recycle-bin, restore, and permanent-delete activity event types |
| **`V9`** | `V9__add_version_and_share_events.sql` | Versioning and revocable-sharing activity event types |
| **`V10`** | `V10__add_multipart_upload_support.sql` | Multipart resumable columns (`total_parts`, `chunk_size_bytes`, session progress) |
| **`V11`** | `V11__add_presigned_transfer_events.sql` | Pre-signed upload/download activity event types |
| **`V12`** | `V12__add_approval_and_admin_audit.sql` | `admin_audit_logs`, `platform_storage_config`, user `approval_status`/`account_status` |
| **`V13`** | `V13__add_provider_version_id.sql` | Optional `provider_version_id` on `file_versions` for object-versioned S3 providers *(immutable checksum)* |
| **`V14`** | `V14__add_malware_scanning.sql` | Malware scan metadata on `file_versions` (`scan_status`, `scan_attempts`, `scan_requested_at`, `scan_started_at`, `scan_completed_at`, `scan_engine_version`, `scan_signature_date`, `scan_threat_name`, `scan_error_code`), `chk_file_versions_scan_*` constraints, `idx_file_versions_scan_status`, `PENDING_SCAN` upload state, `MALWARE_SCAN` job type, and scan activity events |
| **`V15`** | `V15__add_email_verification.sql` | `users.email_verified` (`DEFAULT FALSE`), `users.email_verified_at` + consistency `CHECK`, `email_verification_tokens` (SHA-256 `token_hash` unique, `expires_at`, `consumed_at`, `invalidated_at`, resend cooldown & active expiry indexes). Existing accounts safely remain unverified. |
| **`V16`** | `V16__add_password_reset_tokens.sql` | Dedicated `password_reset_tokens` table physically separating forgot-password tokens from `recovery_tokens` (account deletion recovery) and `email_verification_tokens` (email verification/claim). SHA-256 `token_hash` unique + regex `CHECK`, cooldown & active expiry indexes. |
| **`V17`** | `V17__add_totp_mfa.sql` | Optional RFC 6238 TOTP MFA tables: `user_mfa_totp` (AES-256-GCM ciphertext, 12B `nonce`, `encryption_key_id`, `enrollment_expires_at`, `last_used_time_step` for atomic replay prevention), `mfa_recovery_codes` (SHA-256 hashed 80-bit single-use codes), `mfa_challenges` (session- & user-bound 5m login challenge with attempt cap), and `mfa_audit_events` (secret-free audit trail). |
| **`V18`** | `V18__add_device_sessions_and_login_history.sql` | `user_sessions` (opaque `public_session_id` PK, unique `spring_session_id` internal ref, parsed browser/OS/device category, masked IP, auth method, throttled `last_activity_at`, `expires_at`, `revoked_at`, `revocation_reason`) and `login_history_events` (bounded 30d retention history for success/failure/revocation/logout/reset/expiry events). |
| **`V19`** | `V19__add_distributed_rate_limiting.sql` | `rate_limit_windows` (strict atomic windows + login `in_flight` admission permits, `CHAR(64)` HMAC-SHA256 digest PK, non-negative `CHECK`, partial expiry index) and `rate_limit_buckets` (atomic token buckets with continuous `clock_timestamp()` refill, `tokens >= 0` `CHECK`, expiry index). Zero PII stored. |
| **`V20`** | `V20__add_security_monitoring_and_notifications.sql` | `security_events` (deduped events & incident states), `user_notifications` (owner-scoped Notification Centre), `notification_preferences` (optional email flags; essential security alerts mandatory), and `security_email_outbox` (`SKIP LOCKED` durable retries). |
| **`V21`** | `V21__add_account_deletion_lifecycle.sql` | Extends `users` with durable purge execution metadata (`purge_started_at`, `purge_completed_at`, `purge_lease_expires_at`, `purge_fencing_token`, `purge_attempts`, `purge_last_error`), non-negative checks, partial indexes on `DISABLED`/`PURGING` states, and `recovery_tokens(user_id, created_at DESC)` cooldown index. Zero destructive cascades before storage cleanup. |
| **`V22`** | `V22__add_nested_folders.sql` | Adjacency-list `folders` table with composite owner self-FK, `deleted_by_folder_id` deletion provenance, dual partial unique indexes (`NULL` root vs non-null parent), `files.folder_id` + `files.deleted_by_folder_id` replacing global `uq_files_active_owner_lower_name` with directory-scoped uniqueness, `upload_sessions.destination_folder_id`, and folder activity event types. |
| **`V23`** | `V23__add_bulk_file_operations.sql` | `bulk_operations` (move/copy/delete/restore lifecycle, `destination_folder_id` composite owner FK, `conflict_policy`, partial unique `(owner_user_id, idempotency_key)`, progress counters) and `bulk_operation_items` (per-item status, source/result IDs and names, safe error codes/messages). |
| **`V24`** | `V24__async_bulk_operations.sql` | Extends `background_jobs` (`BULK_OPERATION` job/target type), adds `execution_mode`/`cancelled_items` + active index to `bulk_operations`, and extends `bulk_operation_items` with topological `seq_no`/`depends_on_item_id`, `fencing_token`/`lease_expires_at`/`attempts`/`max_attempts`/`next_run_at`, and crash-recovery `pending_*` copy pointers. |
| **`V25`** | `V25__track_folder_upload_batches.sql` | Authoritative upload-batch provenance: `folder_upload_batches` (`batch_id` PK, `owner_user_id`, composite owner FK `destination_folder_id`, `conflict_policy`, `cancelled_at`) and `folder_upload_batch_folders` (`(batch_id, normalized_path)` PK, `folder_id`, `was_created`, `was_skipped`, partial index on `was_created = TRUE`). Enables consistent `KEEP_BOTH`/`MERGE`/`SKIP` resolution across `>500` paths and prevents `cleanup-empty` from deleting pre-existing empty folders. |
| **`V26`** | `V26__add_personal_navigation.sql` | Phase 15 personalised navigation: `user_stars` (polymorphic `(user_id, item_type, item_id)` unique, never grants access), `user_recent_files` (`(user_id, file_id)` PK, latest meaningful access source & UTC timestamp, 90d retention index), `user_pinned_folders` (`(user_id, folder_id)` PK, manual `sort_order`), and `user_navigation_preferences` (`recent_tracking_enabled`, `quick_access_visible`, `quick_access_collapsed`). Zero quota impact. |
| **`V27`** | `V27__add_global_search_indexes.sql` | Phase 18 global search: installs `pg_trgm` extension and four trigram/btree indexes for fast owner-scoped search across files and folders. *(Applied on Neon `obstrix`.)* |
| **`V28`** | `V28__enhance_share_links.sql` | Phase 19/19.1/19.2 advanced sharing: extends `share_links` with `password_hash` (Argon2id), `access_mode` (`PREVIEW_AND_DOWNLOAD`/`PREVIEW_ONLY`/`DOWNLOAD_ONLY`), `max_downloads`, `downloads_consumed`, `view_count`, `policy_revision`, `last_accessed_at` + CHECK constraints, and adds `share_download_redemptions(share_link_id, idempotency_key, created_at)` for bounded (`5m` replay window, `>= 1h` retention floor, `FOR UPDATE SKIP LOCKED` cleanup) idempotent download retries (zero PII). **Applied and verified on Neon `obstrix` (PostgreSQL 18.7) and Testcontainers PostgreSQL 17.12.** |
| **`V29`** | `V29__add_private_resource_sharing.sql` | Phase 20.1 private user-to-user collaboration (separate from Phase 19 public `share_links`): adds `resource_shares` with nullable `file_id` / `folder_id`, enforceable composite owner FKs `(file_id, owner_user_id)` and `(folder_id, owner_user_id)`, type XOR `CHECK`, no-self-share `CHECK`, `permission IN ('VIEWER', 'DOWNLOADER')`, `message <= 280` chars, `revision >= 0`, partial unique active indexes per resource/recipient, and lookup indexes. **Applied and verified on Neon `obstrix` (PostgreSQL 18.7) and Testcontainers PostgreSQL 17.12.** |
| **`V30`** | `V30__add_editor_collaboration.sql` | Phase 20.2 editor collaboration: extends `resource_shares.chk_resource_shares_permission` to `('VIEWER', 'DOWNLOADER', 'EDITOR')`; adds nullable contributor attribution columns (`ON DELETE SET NULL`) on `files` (`created_by_user_id`, `last_modified_by_user_id`), `file_versions` (`uploaded_by_user_id`), `folders` (`created_by_user_id`, `last_modified_by_user_id`), `upload_sessions` (`actor_user_id`, `collaborative_upload BOOLEAN NOT NULL DEFAULT FALSE`), and `activity_events` (`actor_user_id`); adds partial indexes `idx_upload_sessions_actor_active`, `idx_files_created_by`, and `idx_file_versions_uploaded_by`. **Applied and verified on Neon `obstrix` (PostgreSQL 18.7) and Testcontainers PostgreSQL 17.12.** |

> **Total implemented tables (`V1`–`V30` live on Neon):** `41` tables (`39` application tables + `2` Spring Session JDBC tables, excluding `flyway_schema_history`). *`V30` is additive-only (`0` new tables).*

> **Quarantine enforcement:** Every newly uploaded or assembled version starts outside active downloadable/shareable visibility until `MalwareScanWorker` persists `scan_status = 'CLEAN'`. `INFECTED` versions transition to `PENDING_CLEANUP` so `ObjectCleanupWorker` physically deletes object bytes before held quota is released.
