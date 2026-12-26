# Requirements Specification — OBSTRIX

> **Document Status:** Implemented Baseline — **Live on Vercel (`https://obstrix.vercel.app`)** in restricted-upload mode (`MALWARE_SCAN_RESTRICTED_MODE=true`); full ClamAV scanning verified locally. Current schema: `V1`–`V30` (`41` tables).
> **Architecture Direction:** Modular monolith (single monorepo `storage-service`)
> **Verified Technology Stack:** Java `21` LTS, Spring Boot `4.2.1`, Maven Wrapper, PostgreSQL `17.12`, Spring Security `7.2.1` (server-side JDBC sessions), Spring Data JPA, Spring Mail, Flyway (`V1`–`V16`), SeaweedFS `4.58`, AWS SDK for Java v2 `2.61.4`, Apache Tika Core `4.3.0`, ClamAV `1.5.5`, Mailpit `v1.35.1` (dev SMTP), React `19.3.1`, TypeScript `5.9.3`, Vite `8.4.4`, Tailwind CSS `4.3.5`, Docker Compose.

---

## 1. Project Overview

**OBSTRIX** is an independent, full-stack, S3-inspired object storage web application that stores file metadata in PostgreSQL and file content in an S3-compatible object storage engine. Users authenticate with server-side sessions to upload, download, organize, version, share, validate, quarantine-scan, and manage private files under enforced storage quotas and integrity checks.

> *Note:* Original planning sections below retain full traceability. Implemented additions beyond the initial baseline include registration approval & admin audit history (`V12`), provider version tracking (`V13`), byte-only Apache Tika / bounded OOXML / image-dimension validation (Phase 03), ClamAV `1.5.5` malware quarantine scanning (`V14`, Phase 04), email-first passwordless registration with `#token=` verification links and Mailpit dev SMTP (`V15`, Phase 05 / 05.2), and purpose-separated forgot-password recovery with session revocation and change notifications (`V16`, Phase 06). Production SMTP provider configuration, MFA, account-deletion recovery endpoints, CI/CD, and public cloud deployment remain **deferred**.

---

## 2. Problem Statement

General-purpose file upload handlers frequently buffer entire files in application memory, break during interrupted transfers, leave orphaned storage objects when errors occur, allow silent overwrites, neglect quota enforcement, and expose weak authorization boundaries. Applications storing binary payloads directly inside relational databases also suffer from bloated backups, memory pressure, and poor transfer scaling.

This project addresses those problems by separating metadata management from object byte storage while enforcing clear lifecycle states, ownership, integrity verification, quota reservations, and failure-recovery requirements.

---

## 3. Project Objectives

1. Provide secure, user-isolated file storage with private-by-default access and server-side session authentication.
2. Support reliable small- and large-file transfers via streaming, multipart uploads, resumption, cancellation, and progress tracking.
3. Enforce storage quotas safely under concurrent requests using explicit atomic reservations.
4. Preserve file history through bounded versioning and reversible deletion via a `7-day` recycle bin.
5. Support controlled external sharing via revocable application links distinct from short-lived storage pre-signed URLs.
6. Handle partial failures, retries, duplicate submissions, asynchronous cleanup, and orphaned storage objects predictably without assuming relational transactions cover external object storage.
7. Maintain clean separation from the storage engine behind a `StorageProvider` abstraction to avoid vendor lock-in.

---

## 4. Target Users

| User Group | Primary Needs |
| --- | --- |
| **Authenticated User** | Upload, download, search, version, share, restore, and delete private files within a storage quota |
| **Link Recipient (Anonymous or Authenticated)** | Download a specific shared file via a valid, unexpired, non-revoked application sharing link |
| **Operator / Evaluator** | Deploy locally or on limited-budget infrastructure via Docker Compose, monitor health, and inspect documented behaviour |

---

## 5. Scope

- User registration, login, logout, session management, account deletion with `7-day` recovery window, and scheduled purge.
- Strict per-user ownership and authorization across files, versions, uploads, recycle bin items, and sharing links.
- Streaming simple uploads and multipart uploads (moving later to direct browser-to-storage pre-signed uploads with server-side streaming verification).
- Resumable, cancellable, retryable uploads with real progress reporting.
- SHA-256 content integrity verification.
- Duplicate filename handling (active files only), bounded file versioning (max `5` visible retained versions), and version restoration.
- Soft deletion (`7-day` recycle bin), conflict-safe restoration, manual permanent deletion, and confirmed-deletion purge.
- Per-user storage quota enforcement (`2 GiB` default) with separate atomic active upload reservations and safe single-release accounting.
- Search, sorting, pagination, metadata retrieval, and real storage usage summary.
- Application-managed revocable sharing links and short-lived storage pre-signed URLs (`5 min` download / `15 min` multipart part).
- Partial-failure recovery, idempotency guards, concurrency safety, asynchronous cleanup, and orphaned-object removal.

---

## 6. Out-of-Scope Features

- Building a custom object storage engine from scratch.
- High availability, multi-region replication, or enterprise SLA guarantees (single-node storage is **not** highly available).
- Real-time collaborative document editing or rich media transcoding.
- Full malware/antivirus scanning pipelines beyond configurable allow-listing and content validation.
- Billing, subscriptions, or payment processing.
- Introducing microservices, Kafka, Redis, or Kubernetes without a demonstrated requirement and explicit approval.
- Client-side end-to-end encryption (zero-knowledge storage).

---

## 7. Functional Requirements

> All functional requirements are **Planned (Not Implemented)**. Priorities use MoSCoW: **Must** (Phase 1 core), **Should** (Phases 2–3), **Could** (Phase 4 / polish).

| ID | Requirement | Description | Priority | Phase |
| --- | --- | --- | --- | --- |
| `FR-01` | User Registration & Authentication | Register with unique email and password, sign in, and sign out using Spring Security server-side sessions | Must | 1 |
| `FR-02` | Ownership & Authorization | Enforce per-user ownership on every file, version, upload, recycle bin, and sharing operation | Must | 1 |
| `FR-03` | Simple File Upload | Stream files up to `100 MiB` through Spring Boot to object storage without buffering full files in JVM memory | Must | 1 |
| `FR-04` | File Download | Stream authorized file content back as attachments by default with safe sanitized filenames matching stored bytes | Must | 1 |
| `FR-05` | File Listing | List active (non-deleted, verified) files owned by the authenticated user | Must | 1 |
| `FR-06` | File Metadata Retrieval | Return logical file UUID, original filename, size, validated content type, SHA-256 digest, timestamps, and visible version count | Must | 1 |
| `FR-07` | Duplicate Filename Handling | Check collisions against **active files only** (soft-deleted files do not block names). Offer: (a) keep both with auto-suffix, (b) upload as new version, or (c) cancel — never silently overwrite | Must | 1 |
| `FR-08` | Soft Deletion (Recycle Bin) | Move deleted files into a recycle bin for `7 days`, block normal access, and revoke application sharing links immediately | Must | 1 |
| `FR-09` | Recycle Bin Restoration | Restore soft-deleted files within `7 days`; if an active file shares the name, auto-append a unique numeric suffix (never overwrite) | Should | 2 |
| `FR-10` | Permanent Deletion | Immediately remove user access on manual permanent delete (or after `7-day` retention); track pending physical cleanup, retry failures safely, and release charged quota only once after confirmed deletion or confirmed absence | Should | 2 |
| `FR-11` | Search, Sorting & Pagination | Filter files by name/type, sort by name/size/date, and return deterministic paginated results | Should | 2 |
| `FR-12` | Multipart File Upload | Support uploads up to `1 GiB` using `8 MiB` default chunks (final chunk may be smaller), finalizing into one stored object | Should | 2 |
| `FR-13` | Resumable Uploads | Persist confirmed chunk progress so interrupted uploads resume without re-uploading completed chunks | Should | 2 |
| `FR-14` | Upload Cancellation | Abort active uploads, prevent subsequent finalization, schedule cleanup of incomplete parts, and release quota reservations | Should | 2 |
| `FR-15` | Upload Progress Tracking | Report real bytes and chunks transferred relative to total file size (never simulated progress) | Should | 2 |
| `FR-16` | Direct Pre-signed Multipart Uploads | Future phase: issue scoped `15-minute` pre-signed part URLs (renewable while authorized) while preserving app authz, atomic quota reservation, completion validation, and server-side `Pending Verification` SHA-256 check | Could | 3–4 |
| `FR-17` | Failed Upload Retry & Recovery | Retry transient failures up to `3` times with exponential backoff, transition unrecoverable uploads to a failed state, clean partial data, and release reservations | Should | 3 |
| `FR-18` | Duplicate Finalization Prevention | Ensure upload initiation, finalization, and quota release operations are idempotent and cannot produce duplicate versions or double-charged/double-released quota | Must | 1 / 3 |
| `FR-19` | Application Sharing Links | Create revocable, read-only sharing links with expiration options of `1 hour`, `24 hours`, or `7 days` | Should | 2 |
| `FR-20` | Sharing Link Revocation | Allow owners to immediately revoke active application sharing links; auto-revoke on file deletion or account deletion (never auto-restored on account recovery) | Should | 2 |
| `FR-21` | Short-Lived Storage Pre-signed URLs | Issue single-object storage pre-signed URLs (`5 min` download, `15 min` multipart part); permit renewal only while authorized; clearly distinguish from revocable app links | Should | 2 |
| `FR-22` | File Versioning | Maintain up to `5` **visible** retained versions per logical file (including current); prune oldest eligible version asynchronously **only after** replacement creation and integrity verification succeed; track pending physical cleanup separately | Should | 2 |
| `FR-23` | Version Restoration | Restore historical content by creating a **new** version (requiring quota reservation for the incoming copy first); verify creation and integrity before pruning oldest eligible version; reject concurrent conflicts cleanly | Should | 2 |
| `FR-24` | Content Integrity (SHA-256) | Compute and verify SHA-256 checksums; for direct multipart uploads, hold files in `Pending Verification` during trusted server-side streaming verification from storage and block normal download/sharing until verified; never treat multipart ETags as SHA-256 | Must | 1 / 3 |
| `FR-25` | Storage Quotas & Reservations | Enforce configurable `2 GiB` default quota atomically counting retained versions, pending-cleanup bytes, recycle bin items, and active upload reservations; require sufficient quota for incoming versions/restores before accepting; release only on confirmed deletion/absence, cancel, failure, or expiry without duplicate release | Must | 1 / 3 |
| `FR-26` | Storage Usage Summary | Display real storage usage (active, version history, pending cleanup, recycle bin, reserved, available) derived from persisted metadata | Could | 4 |
| `FR-27` | Concurrent Operation Safety | Safely handle parallel uploads, quota checks, deletes, restoration, account deletion during upload, and version updates without corrupted state or quota overrun | Must | 1 / 3 |
| `FR-28` | Orphaned Object Cleanup | Detect and asynchronously remove unreferenced stored objects, failed verifications, cancelled/expired incomplete uploads, and pending-cleanup versions after safety checks | Should | 3 |
| `FR-29` | Account Deletion & Recovery | Immediately disable account, invalidate sessions and app sharing links, reject new operations, cancel in-flight uploads and block finalization; allow identity-verified recovery within `7 days` (without restoring revoked links); permanently purge after `7 days` | Should | 3 |

---

## 8. Non-Functional Requirements

> **All numeric targets below are planning assumptions** for a `16 GiB` RAM development laptop (Docker Desktop) and limited-budget single-node deployment — **not verified performance, availability, or durability claims**.

| ID | Category | Requirement & Target (Assumption) | Verification Method |
| --- | --- | --- | --- |
| `NFR-01` | **Performance** | Metadata queries p95 `< 300 ms` locally; `≤ 10 MiB` local upload/download `< 3 s`; streaming (including background SHA-256 verification reads) keeps memory growth independent of file size | Local timing checks + JVM memory observation |
| `NFR-02` | **Scalability** | Single-node modular monolith targets `10–25` concurrent users locally; backend avoids storing file state on local disk to preserve future scaling options | Concurrent request test suite |
| `NFR-03` | **Availability** | Best-effort single-node availability (no HA claimed); health endpoints reflect DB and storage readiness accurately | Health check & restart tests |
| `NFR-04` | **Reliability** | Zero silent loss of confirmed uploads; partial failures leave explicit, recoverable states (`Pending Cleanup`, `Failed`, `Pending Verification`) rather than corrupt metadata | Failure-injection integration tests |
| `NFR-05` | **Security** | Prefer same-origin reverse-proxy deployment; secure server-side sessions (`HttpOnly`, `Secure`, `SameSite`), CSRF, CORS (separately specified for direct uploads), HTTPS, rate limiting, configurable allow-list + content validation, strict ownership checks, zero leaked credentials | Negative auth/authz, path-traversal, cookie/CSRF, and header tests |
| `NFR-06` | **Data Consistency** | Strong consistency inside PostgreSQL (ACID); **eventual consistency** between PostgreSQL and object storage via explicit lifecycle states, idempotent release guards, and asynchronous cleanup | Partial-failure, quota-release & orphan-cleanup tests |
| `NFR-07` | **Durability** | Confirmed metadata and objects survive container/service restarts using persistent Docker volumes (*single-node only; no multi-region durability claimed*) | Restart persistence test |
| `NFR-08` | **Maintainability** | Clear modular monolith boundaries, isolated `StorageProvider` adapter, versioned Flyway migrations, externalized configurable limits (quotas, allow-list, rate limits, TTLs) | Code review & module dependency review |
| `NFR-09` | **Observability** | Structured logs with request correlation identifiers, health/readiness endpoints, and logging for failed verifications/cleanups/rate-limit events without logging secrets or file contents | Log inspection during error tests |
| `NFR-10` | **Testability** | Unit tests for domain rules + integration tests using real PostgreSQL and S3-compatible storage containers (no reliance on mocked DB/storage alone) | Automated JUnit/Mockito/Testcontainers runs |
| `NFR-11` | **Fault Tolerance** | Bounded timeouts on storage/DB operations, capped exponential-backoff retries (`3` max) for transient errors, graceful degradation during outages, safe retry of cleanup tasks | Simulated timeout/outage tests |
| `NFR-12` | **Resource Efficiency** | Core local containers (DB + object storage) target `< 2–4 GiB` RAM combined inside Docker Desktop; max `3` concurrent uploads per user; bounded background verification reads | Container memory/CPU observation |

---

## 9. Business Rules

| Domain | Approved Rule | Configurable? |
| --- | --- | --- |
| **File Identity** | Every logical file has a unique UUID; every stored version has a unique internal identity; original filenames are metadata only and never used as storage keys; users are strictly isolated | No |
| **Duplicate Filenames** | Checked against **active files only** (recycle bin items do not block active names). Choices: keep both (auto-suffix), upload as new version, or cancel. Restoring a deleted file whose name conflicts with an active file auto-appends a unique numeric suffix. Silent overwrite is prohibited | No |
| **Versioning** | Max `5` **visible** retained versions per logical file (including current); restore creates a new version; existing versions remain intact on failure; oldest eligible version moves to pending physical cleanup **only after** replacement creation and integrity verification succeed; concurrent conflicts rejected cleanly | Max count configurable |
| **Soft Deletion** | Deleted files enter a recycle bin for `7 days`, cannot be accessed normally, can be restored or manually permanently deleted, and immediately lose active application sharing links; expired items purge asynchronously | Retention configurable |
| **Permanent Deletion & Quota Release** | User access ends immediately on permanent deletion; charged storage is released **only once**, strictly after confirmed physical deletion or confirmed object absence; failed deletions stay in pending cleanup for safe retry | No |
| **Storage Quotas** | Default `2 GiB` per user; atomic check & reservation required for incoming versions/restores before accepting (never assume an older version will be freed first); counts retained versions, pending cleanup, recycle bin contents, and active upload reservations | Yes |
| **Upload Limits** | Simple upload max: `100 MiB`; multipart max: `1 GiB`; default chunk size: `8 MiB` (last chunk may be smaller); max `3` concurrent uploads per user | Yes |
| **Upload Recovery & Expiry** | Incomplete uploads expire after `24 hours` of inactivity; max `3` automatic retries with exponential backoff for transient errors; duplicate finalization prevented | Yes |
| **Integrity & Direct Uploads** | SHA-256 required; direct multipart uploads enter `Pending Verification` for trusted server-side streaming verification from storage and stay hidden from download/sharing until verified; multipart ETags are never accepted as SHA-256 | No |
| **Pre-signed URLs vs Sharing Links** | App sharing links (`1h`, `24h`, `7d`) are revocable. Storage pre-signed URLs expire after `5 minutes` (download) and `15 minutes` (multipart part); renewal permitted only while authorized; previously issued storage URLs may remain usable until expiry | Yes (TTL bounds) |
| **File Type Allow-List** | Initial allow-list: `PDF`, `TXT`, `CSV`, `PNG`, `JPG/JPEG`, `WEBP`, `DOCX`, `XLSX`, `PPTX`, `MP4`. Validate actual content alongside extensions; reject executables/unsupported content; serve downloads as attachments by default | Yes |
| **Rate Limits (Initial Assumptions)** | Login failures: `5 / 15 min` per account (+ IP protection); upload initiation: `20 / min` per user; download initiation: `60 / min` per user; metadata reads: `120 / min` per user; sharing link creation: `10 / min` per user. Multipart chunk traffic uses separate limits allowing legitimate large uploads | Yes |
| **Deployment & Sessions** | Prefer same-origin frontend and backend via reverse proxy; server-side sessions with `HttpOnly`, `Secure`, `SameSite` cookies, CSRF protection, and HTTPS; document cross-origin requirements separately when direct uploads are enabled | Config-driven |
| **Account Deletion & Recovery** | Disable account immediately; invalidate sessions and app sharing links; reject new operations and block in-flight upload finalization; cancel active uploads and clean incomplete objects; allow identity-verified recovery within `7 days` (**without** restoring revoked sharing links); purge permanently after `7 days` | Retention configurable |

---

## 10. File Lifecycle Requirements

Logical files and their versions transition through explicit, persisted states:

1. **Pending / Reserved:** Upload initiated; atomic quota reservation held; file is not visible or downloadable.
2. **Pending Verification:** *(Direct multipart uploads)* Raw upload finalized at storage, but file remains blocked from normal download and sharing while the server streams it from object storage to verify SHA-256 against the expected checksum.
3. **Active:** Upload (and verification) succeeded; visible in listings; downloadable by owner; eligible for versioning and sharing.
4. **Version Superseded (Retained):** Older version kept in visible history (up to `5` total including current). Downloadable/restorable by owner; counts toward quota.
5. **Pending Physical Cleanup:** Used for (a) versions displaced beyond the `5`-version cap *after* replacement creation and integrity verification succeed, (b) manually permanently deleted items, (c) expired recycle bin items, and (d) failed-verification objects. User access is revoked immediately; charged quota remains held until physical deletion or object absence is confirmed.
6. **Soft-Deleted (Recycle Bin):** Hidden from active listings; does **not** block active filenames; normal downloads blocked; active application sharing links revoked immediately; still counts toward quota for `7 days`.
7. **Restored:** Returned from recycle bin to **Active** within `7 days`, auto-appending a unique numeric suffix if an active file already uses that name.
8. **Purged (Removed):** Physical deletion (or confirmed absence) succeeded; quota released once; lifecycle closed.

---

## 11. Upload Lifecycle Requirements

1. **Initiated:** Validates auth, active (non-disabled) account, ownership, allow-list, size limit, concurrent upload cap (`3`), active-file duplicate choice, and **atomic quota reservation** (including full incoming bytes for new versions/restores). Unique internal upload ID created.
2. **In Progress:** Bytes streamed through Spring Boot (simple upload) or chunks tracked (`8 MiB` default, final chunk may be smaller). Pre-signed part URLs (future direct upload) expire in `15 minutes` and are renewable only while authorized and account remains active.
3. **Interrupted / Paused (Resumable):** Confirmed chunks persist across disconnects or restarts until `24-hour` inactivity expiry.
4. **Completing (Finalizing):** Rejects duplicate finalization and rejects finalization if account deletion was requested. Verifies completeness and expected size.
   - *Spring Boot streamed path:* Computes SHA-256 during streaming; mismatches fail completion immediately.
   - *Direct pre-signed multipart path:* Transitions to **Pending Verification**; server streams stored object back to compute trusted SHA-256 and compare against expected checksum. Multipart ETags are **never** accepted as SHA-256.
5. **Completed:** Verified file/version becomes **Active**; reservation converts to committed usage; for versioned updates/restores exceeding `5` visible versions, oldest eligible version moves to **Pending Physical Cleanup**.
6. **Failed / Verification Failed:** Exhausted retries (`3` max with exponential backoff) or SHA-256 mismatch. File never becomes **Active**; object/parts scheduled for **Pending Physical Cleanup**; reservation/charge released safely once cleanup confirms removal/absence (or upon no stored object written).
7. **Cancelled:** Owner cancels or account deletion occurs. No new parts accepted, finalization blocked, incomplete parts scheduled for cleanup, reservation released safely.
8. **Expired:** No activity for `24 hours`. Transitions to expired state; incomplete parts queued for cleanup; reservation released safely.

---

## 12. Failure Scenarios and Expected Behaviour

| Scenario | Expected System Behaviour |
| --- | --- |
| **Internet disconnects during upload** | Upload stays incomplete/resumable with confirmed chunks preserved until `24h` inactivity expiry; existing active files remain untouched |
| **Browser closes during upload** | Half-uploaded file never appears as active; reopening shows resumable session or clean cancellation/expiration path |
| **Duplicate upload / finalization request** | Handled idempotently: at most one finalized file/version is created and quota is charged once |
| **Two simultaneous uploads exceed quota** | Atomic reservation allows only uploads fitting within remaining quota; excess request is rejected cleanly without committed orphan data |
| **Two simultaneous version updates / restores** | History is never corrupted or interleaved; conflicting update is rejected cleanly with a conflict error; existing versions stay intact |
| **Restore at 5 versions with insufficient quota** | Rejected upfront because incoming replacement version must fit inside available quota before any older version is pruned |
| **Database succeeds, object storage fails** | File never transitions to active; upload records failure, releases reservation (no bytes written), and shows a retryable error |
| **Object storage succeeds, database fails** | Upload is not falsely reported as saved; unreferenced object becomes eligible for compensating removal or orphaned-object cleanup |
| **Checksum mismatch in direct upload verification** | File remains blocked in `Pending Verification` → transitions to failed verification, schedules physical cleanup, and releases quota only after confirmed removal/absence |
| **File deleted during active download** | In-flight download completes safely or terminates cleanly; subsequent downloads and renewals are denied; previously issued `5-min` pre-signed URL may remain usable until expiry |
| **Permanent deletion fails in object storage** | User access stays revoked immediately; item remains in `Pending Physical Cleanup`; quota stays held and is released only once after confirmed removal or confirmed absence |
| **Duplicate cleanup / quota-release execution** | Idempotent guard ensures charged storage is released **exactly once** per object version |
| **Expired or revoked sharing link accessed** | Access denied cleanly with non-sensitive message; no metadata or storage details leaked |
| **Account deletion requested during active upload** | New operations denied immediately; active uploads cancelled and prevented from finalizing; late pre-signed part/completion attempts rejected safely and orphaned parts queued for cleanup |
| **Account recovered within 7-day window** | Identity verified before re-enabling login; retained files restored to account access, **revoked sharing links remain revoked**, cancelled uploads remain cancelled |
| **Unauthorized access to another user's resource** | Denied without disclosing resource existence, filename, size, or internal keys |
| **Server restart during multipart upload** | Persisted session state, confirmed chunks, and `Pending Verification` / `Pending Physical Cleanup` jobs remain recoverable after restart |
| **Storage or database temporarily unavailable** | Storage outage fails transfers fast while metadata stays readable; DB outage rejects requests fast without accepting untracked uploads |

---

## 13. Security Requirements

- **Authentication & Sessions:** Spring Security with server-side sessions, strong password hashing, and immediate session invalidation on logout or account deletion. Optional RFC 6238 TOTP two-factor authentication (Phase 07) enforces a server-side 5-minute session-bound challenge before issuing any authenticated session, preserves MFA across password resets, and requires password + second factor (or single-use recovery code) to disable. Device & session management (Phase 08) tracks authenticated sessions with opaque public IDs, sanitized browser/OS/device labels, masked IPs, single/bulk remote revocation with MFA re-auth, and 30-day login history.
- **Deployment & Cookie Security:** Prefer same-origin frontend and backend via reverse proxy; enforce `HttpOnly`, `Secure`, and appropriate `SameSite` cookie attributes, CSRF protection for state-changing requests, and HTTPS in deployment. Document cross-origin/CORS requirements separately if direct browser-to-storage uploads are enabled.
- **Authorization:** Private by default; verify ownership on every file, version, upload, recycle bin, pre-signed URL renewal, and sharing-link action.
- **File Validation & Safe Serving:** Enforce configurable allow-list (`PDF`, `TXT`, `CSV`, `PNG`, `JPG/JPEG`, `WEBP`, `DOCX`, `XLSX`, `PPTX`, `MP4`), inspect actual content alongside extensions (note Office formats use ZIP containers internally), reject executables/unsupported content, sanitize filenames (prevent path traversal, control characters, length abuse), and serve downloads as `Content-Disposition: attachment` with `X-Content-Type-Options: nosniff`.
- **Rate Limiting (Phase 09 Distributed Default):** Enforced via interchangeable `RateLimiter` backed by PostgreSQL (`V19`, atomic strict windows + token buckets, DB `clock_timestamp()`, `REQUIRES_NEW` rollback isolation, HMAC-SHA256 keys, trusted-proxy IP resolution via `SESSION_TRUSTED_PROXIES`). Limits cover registration (`10/15m/IP`), failed logins (`5/15m` IP+email), email verify (`30/15m`, resend `20/hr` + DB cooldowns), password reset (`20/hr`, confirm `30/15m`), MFA, session revocation, public share downloads (`30/min/IP` bucket), share creation (`10/min/user`), upload init (`20/min/user`), multipart part signing (`240/min/user`), verify polls (`60/min/user`), and admin mutations (`60/min/actor`). Fails closed with `503 RATE_LIMITER_UNAVAILABLE` on DB outage.
- **Storage Isolation & Secrets:** Never use user filenames as storage keys; never expose internal storage credentials, bucket names, or private paths.
- **Pre-signed URL & Integrity Safety:** Short TTLs (`5 min` download, `15 min` multipart part); renew only while authorized; never treat multipart ETags or unverified client claims as proof of integrity; document that previously issued storage URLs may remain usable until expiry.
- **Account Recovery Verification:** Require identity verification before reactivating a soft-deleted account inside the `7-day` window.

---

## 14. Acceptance Criteria (Traceability Matrix)

| AC ID | Covers | Testable Acceptance Criterion |
| --- | --- | --- |
| `AC-01` | `FR-01`, `NFR-05` | User registers with unique email, signs in with server-side session cookie (`HttpOnly`, `Secure`, `SameSite` in HTTPS env), passes CSRF-protected writes, and loses access on logout; duplicate email & bad password rejected |
| `AC-02` | `FR-02`, `NFR-05` | User B requesting User A's file, version, upload, recycle bin item, URL renewal, or sharing link management is denied without disclosing existence or metadata |
| `AC-03` | `FR-03`, `FR-24`, `NFR-01` | Streaming upload `≤ 100 MiB` of an allow-listed file succeeds with verified SHA-256 and flat heap usage; `> 100 MiB`, executables, or spoofed extensions are rejected |
| `AC-04` | `FR-04`, `NFR-05` | Authorized download streams bytes matching stored SHA-256 as `attachment` with `nosniff` and sanitized filename |
| `AC-05` | `FR-05`, `FR-06` | Listing shows only the caller's active, verified files (excluding `Pending Verification`, `Pending Physical Cleanup`, and recycle bin items); metadata matches persisted UUID, filename, size, type, SHA-256, timestamps, and visible version count |
| `AC-06` | `FR-07` | Uploading a duplicate active filename offers keep-both (auto-suffix), new version, or cancel; no silent overwrite ever occurs |
| `AC-07` | `FR-08`, `FR-09`, `FR-10`, `FR-20` | Soft-deleted file moves to recycle bin, revokes app sharing links, stays in quota, restores within `7 days`, and purges after manual delete or expiry |
| `AC-08` | `FR-11` | Combined search/filter, sort, and pagination queries return deterministic, non-overlapping pages matching persisted metadata |
| `AC-09` | `FR-12`, `FR-13`, `FR-14`, `FR-15` | File `≤ 1 GiB` uploads in `8 MiB` chunks (smaller final chunk allowed); interrupted upload resumes without re-sending confirmed parts; cancel aborts, schedules cleanup, and frees reservation; progress reflects real bytes/chunks |
| `AC-10` | `FR-16` | *(Future phase)* Direct pre-signed multipart upload enforces authz, atomic quota reservation, `15-min` renewable part URLs, and server-side completion validation |
| `AC-11` | `FR-17`, `FR-18`, `NFR-11` | Transient upload failures retry up to `3` times with exponential backoff; unrecoverable failure marks failed & releases reservation; duplicate finalization yields at most one active file/version |
| `AC-12` | `FR-19`, `FR-20`, `FR-21` | App share links support `1h / 6h / 24h / 3d / 7d / 30d` (or custom UTC date `<= 30d`), optional Argon2id password protection (zero metadata leaked before unlock), `PREVIEW_AND_DOWNLOAD` / `PREVIEW_ONLY` / `DOWNLOAD_ONLY` modes, and atomic download limits (`1` one-time to unlimited). Links stay pinned to their immutable `file_version_id` when new versions are uploaded (revoked only if pruned past 5 versions, deleted, or expired). Stop working immediately upon revocation, policy change (invalidates grants), file/folder delete, quarantine, suspension, or account delete *(Phase 19/19.1/19.2 — `V28` applied and verified on Neon `obstrix` + private Backblaze B2 + ClamAV).* |
| `AC-13` | `FR-22`, `FR-23`, `FR-27` | At `5` visible versions, uploading or restoring a replacement requires quota for the incoming version, verifies creation/integrity **before** moving the oldest eligible version to `Pending Physical Cleanup`, keeps existing versions intact on failure, and rejects concurrent conflicts cleanly |
| `AC-14` | `FR-24` | Tampered/truncated content with mismatched SHA-256 is rejected or flagged as failed verification; multipart ETag is never stored as SHA-256 |
| `AC-15` | `FR-25`, `FR-27` | Concurrent uploads exceeding `2 GiB` (including retained versions, pending cleanup, recycle bin, and active reservations) fail cleanly without overrun; cancel/fail/expire release reservations |
| `AC-16` | `FR-26` | Usage summary equals the exact sum of active, retained version, pending cleanup, recycle bin, and reserved bytes persisted in PostgreSQL |
| `AC-17` | `FR-28`, `NFR-04`, `NFR-06` | Simulated orphan object, failed-verification blob, or expired incomplete upload is removed asynchronously; active/referenced objects are untouched; partial-failure tests pass |
| `AC-18` | `FR-29`, `NFR-05` | Confirmed account deletion disables login, invalidates sessions & sharing links, and purges data after `7 days` (retrying safely on cleanup failure) |
| `AC-19` | `NFR-02`, `NFR-03`, `NFR-07`, `NFR-08`, `NFR-09`, `NFR-10`, `NFR-12` | Integration tests pass against real PostgreSQL and S3-compatible containers; data survives restarts; health/log checks work; local containers fit within `2–4 GiB` assumption |
| `AC-20` | `FR-07`, `FR-09` | A soft-deleted file does not block uploading a new active file with the same name; restoring the deleted file auto-appends a unique numeric suffix without overwriting |
| `AC-21` | `FR-16`, `FR-24`, `FR-25` | Direct multipart upload stays in `Pending Verification` (blocked from download/sharing) until background streaming SHA-256 verification matches expected checksum; mismatch triggers cleanup and single quota release after removal/absence |
| `AC-22` | `FR-21`, `FR-20`, `NFR-05` | Pre-signed download URLs expire at `5 min` and multipart part URLs at `15 min`; renewal is denied after authorization/account expires; app sharing links revoke independently |
| `AC-23` | `FR-10`, `FR-25`, `FR-28`, `NFR-06` | Permanent delete revokes user access immediately, releases charged quota **exactly once** after confirmed physical deletion or object absence, and keeps `Pending Physical Cleanup` for safe retry on storage error |
| `AC-24` | `FR-29`, `FR-27`, `NFR-05` | Account deletion during upload rejects new actions, cancels active sessions, blocks finalization (including late pre-signed completions), allows identity-verified recovery within `7 days` without restoring revoked sharing links, and purges permanently after expiry |

---

## 15. Development Phases

| Phase | Scope | Primary Focus |
| --- | --- | --- |
| **Phase 1 — Essential MVP** | `FR-01`–`FR-08`, `FR-18` (basic), `FR-24` (basic), `FR-25` (basic), `FR-27` (basic), core security (`NFR-05`) | SeaweedFS + AWS SDK v2 compatibility test, auth/sessions, ownership, streaming upload/download, allow-list, active-only duplicate prompt, recycle bin entry, quota, basic UI |
| **Phase 2 — Advanced Storage Features** | `FR-09`–`FR-15`, `FR-19`–`FR-23` | Conflict-safe restore & permanent delete, search/sort/pagination, multipart/resumable/cancel/progress, share links & revocation, `5 min`/`15 min` pre-signed URLs, versioning (`5` visible max) & restore |
| **Phase 3 — Reliability, Concurrency & Direct Uploads** | `FR-16`, `FR-17`, `FR-18` (full), `FR-24` (full), `FR-25` (full), `FR-27` (full), `FR-28`, `FR-29` | Retries/backoff, full concurrency & single-release quota tests, partial-failure recovery, async cleanup, account deletion/recovery/purge, direct pre-signed multipart with `Pending Verification` |
| **Phase 4 — Usage Summary, Deployment & Polish** | `FR-26`, UI/accessibility polish, `NFR-01`–`NFR-12` verification | Real usage dashboard, same-origin reverse-proxy Docker Compose deployment, TLS, rate-limit tuning, honest benchmark verification, documentation |

---

## 16. Assumptions, Limitations, Resolved Rules, and Remaining Decisions

### Resolved Edge Cases (Approved Decisions)

| ID | Topic | Approved Resolution | Integrated In |
| --- | --- | --- | --- |
| `OE-01` | Versioning & quota | Require atomic quota reservation for incoming version/restore upfront; never assume old version frees space early; keep existing versions on failure | `FR-23`, `FR-25`, `AC-13`, `AC-15` |
| `OE-02` | Duplicates & recycle bin | Soft-deleted files do not block active names; restoring a conflicting name auto-appends a unique numeric suffix; never overwrite | `FR-07`, `FR-09`, `AC-20` |
| `OE-03` | Version restoration | Restore as new version; verify creation & integrity before moving oldest eligible version to `Pending Physical Cleanup`; keep `5` visible retained versions | `FR-22`, `FR-23`, `AC-13` |
| `OE-04` | Direct upload integrity | `Pending Verification` state + trusted server-side streaming SHA-256 read-back from storage against expected checksum; blocked from download/sharing until verified; never trust multipart ETags | `FR-16`, `FR-24`, `AC-21` |
| `OE-05` | Pre-signed URL TTLs | `5 min` download, `15 min` multipart part; renewal only while authorized; app share links stay independently revocable; pre-issued URLs may remain usable until expiry | `FR-21`, `AC-22` |
| `OE-06` | Allow-list & rate limits | `PDF`, `TXT`, `CSV`, `PNG`, `JPG/JPEG`, `WEBP`, `DOCX`, `XLSX`, `PPTX`, `MP4` + content validation + attachment downloads; initial rate limits defined as tuning assumptions; separate multipart limits | `FR-03`, `FR-04`, `NFR-05`, Sec. 9 & 13 |
| `OE-07` | Account recovery | Recoverable within `7 days` after identity verification; sessions & sharing links stay invalidated/revoked; permanent purge after `7 days` | `FR-29`, `AC-24` |
| `OE-08` | Session deployment security | Prefer same-origin frontend/backend via reverse proxy; `HttpOnly`, `Secure`, `SameSite`, CSRF, HTTPS; document direct-upload CORS separately | `NFR-05`, Sec. 9 & 13 |
| `OE-09` | Account deletion during upload | Immediately reject new ops, block in-flight finalization, cancel active uploads & clean incomplete parts; handle pre-issued URLs and concurrent completions safely | `FR-27`, `FR-29`, `AC-24` |
| `OE-10` | Quota release timing | Immediately revoke user access on permanent delete; release charged quota **once** only after confirmed physical deletion or confirmed absence; retry failed cleanups safely | `FR-10`, `FR-25`, `FR-28`, `AC-23` |

### Key Assumptions & Limitations
- All NFR numeric targets and initial rate-limit values are **unverified planning assumptions** until measured against the running application.
- Single-node SeaweedFS on a budget VPS provides **no high availability or multi-region durability**; backups of both PostgreSQL and object volumes are required.
- **SeaweedFS + AWS SDK for Java v2 compatibility** (multipart uploads, pre-signed URLs, versioning, checksum defaults) is **unverified** and must be validated with real integration tests before finalizing storage configuration.
- Previously issued storage pre-signed URLs (`5 min` / `15 min`) **cannot** be immediately revoked once issued.

### Remaining Unresolved Decisions (To Resolve in HLD)

| ID | Remaining Question / Tension | Impact |
| --- | --- | --- |
| `RD-01` | **Vercel vs. same-origin reverse proxy (`OE-08`):** Serving frontend on Vercel and backend on a VPS creates separate origins unless routed through a single domain/reverse proxy. Confirm whether production will serve both under one reverse proxy domain or configure proxy rewrites | High — affects cookie `SameSite`/`Domain`, CSRF, and hosting cost |
| `RD-02` | **Identity verification mechanism for account recovery (`OE-07`):** No email/SMTP service is currently in the approved technology stack. Decide between password + recovery flow, external email service, or deferring email-based recovery until later | Medium — affects `FR-29` UX & dependencies |
| `RD-03` | **Exact multipart chunk & anonymous share-link rate limits (`OE-06`):** Numeric values for separate multipart part requests and anonymous share-link download throttling are not yet chosen | Medium — finalize as configurable properties in HLD |
| `RD-04` | **Expected SHA-256 trustworthiness on direct uploads (`OE-04`):** Server-side read-back detects corruption/mismatch against the client-supplied SHA-256, and verifies content type/size — confirm maximum time/retry budget for the `Pending Verification` background worker | Low–Medium — affects upload UX latency & failure cleanup |
| `RD-05` | **Confirmed object absence vs. transient storage error (`OE-10`):** Define the exact distinction in `StorageProvider` between "object genuinely does not exist" (safe to release quota) and transient connectivity/auth errors (must retry, do not release quota) | High — prevents premature quota release or stuck cleanup |

## Phase 20.1 Requirements Addendum — Private User-to-User Collaboration (`V29` pending Neon)
- **Roles:** `VIEWER` (metadata, browse shared folders, sandboxed preview; download strictly blocked `403`) and `DOWNLOADER` (+ authorized downloads). Platform `ADMIN` grants zero implicit access to private user files. Editor role deferred.
- **Anti-enumeration & privacy:** Exact normalized email invites only (no directory/autocomplete); identical safe outcomes for unknown, ineligible, and duplicate addresses; private ancestor names and breadcrumbs strictly redacted outside the authorized shared root; browser-rendered previews cannot be guaranteed impossible to copy.
- **Quota & lifecycle:** Metadata-only (zero storage duplication, zero recipient quota charge). Soft/permanent delete and account deletion revoke/clean grants; permanent account purge leaves zero orphan grants.

## Phase 20.2 / 20.2.1 / 20.2.2 — Editor Collaboration Requirements (`V30`, live on Neon)
- **Permission hierarchy:** `EDITOR > DOWNLOADER > VIEWER`. Editors may view, preview, download, upload files and nested folders into authorized shared folders, upload new versions (`If-Match`), and rename permitted files and **non-root** subfolders inside the shared boundary.
- **Strict exclusions:** Editors cannot delete, permanently delete, restore, move, bulk-modify, rename the shared root folder (`403 CANNOT_RENAME_SHARED_ROOT`), transfer ownership, change quotas, manage collaborators, reshare, create/regenerate public links, view historical versions, or access private parents/siblings.
- **Quota & privacy:** Collaborative writes charge the resource **owner's** quota atomically while leaving contributors' personal quotas unchanged. Owner `QUOTA_EXCEEDED` translates to `409 SHARED_STORAGE_FULL` without disclosing byte caps or usage.
- **Deferred intentionally:** Real-time document content co-editing and per-grant storage budgets remain out of scope.
