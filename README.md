<div align="center">
  <img src="docs/assets/obstrix-logo.svg" alt="OBSTRIX logo" width="64" height="64" />
  <h1>OBSTRIX</h1>
  <p><strong>An independent, self-hosted object storage application layer with resumable multipart uploads, multi-stage content validation, ClamAV quarantine scanning, versioning, revocable sharing, and SHA-256 integrity verification.</strong></p>

  <p>
    <img src="https://img.shields.io/badge/Java-21%20LTS-3B1D2A?style=flat-square&logo=openjdk&logoColor=white" alt="Java 21 LTS" />
    <img src="https://img.shields.io/badge/Spring%20Boot-4.2.1-3B1D2A?style=flat-square&logo=springboot&logoColor=white" alt="Spring Boot 4.2.1" />
    <img src="https://img.shields.io/badge/PostgreSQL-17.12-27272a?style=flat-square&logo=postgresql&logoColor=white" alt="PostgreSQL 17.12" />
    <img src="https://img.shields.io/badge/ClamAV-1.5.5-27272a?style=flat-square" alt="ClamAV 1.5.5" />
    <img src="https://img.shields.io/badge/React-19.3.1-27272a?style=flat-square&logo=react&logoColor=61dafb" alt="React 19.3.1" />
    <img src="https://img.shields.io/badge/TypeScript-5.9.3-27272a?style=flat-square&logo=typescript&logoColor=3178c6" alt="TypeScript 5.9.3" />
    <img src="https://img.shields.io/badge/License-MIT-3f3f46?style=flat-square" alt="MIT License" />
  </p>

  <p>
    <a href="#overview">Overview</a> ·
    <a href="#architecture">Architecture</a> ·
    <a href="#features">Features</a> ·
    <a href="#security--quarantine-pipeline">Security Pipeline</a> ·
    <a href="#engineering-decisions">Decisions</a> ·
    <a href="#local-development">Local Setup</a> ·
    <a href="#testing">Testing</a> ·
    <a href="#documentation">Docs</a>
  </p>
</div>

> **Project status:** OBSTRIX is verified locally via automated tests and isolated Docker Compose stacks. It is **not** publicly deployed and is **not** claimed to be a certified, highly available, or commercially production-ready cloud service. Screenshots will be added after the planned frontend visual redesign.

---

## Overview

OBSTRIX (`storage-service`) is an independent, full-stack, S3-inspired object storage **application layer**. It sits above an S3-compatible object store (**SeaweedFS**) and focuses on the reliability, security, concurrency, and metadata guarantees that raw blob engines do not provide on their own:

- **Strict separation of metadata and object bytes:** Relational state (users, server-side sessions, versions, atomic quota ledgers, hashed share tokens, scan results, audit logs, durable jobs) lives in **PostgreSQL 17**. Immutable binary objects live in a private S3-compatible bucket under generated UUID keys — never user-supplied filenames.
- **Resumable multipart & direct pre-signed transfers:** Files `> 100 MiB` up to `1 GiB` split into `8 MiB` chunks, hash incrementally in a browser Web Worker (`@noble/hashes`), upload directly to storage via short-lived SigV4 pre-signed URLs (or fall back through the app proxy), pause/resume safely across interruptions, and verify full-file SHA-256 before activation.
- **Defense-in-depth upload security & quarantine:** Every simple, new-version, multipart, and direct upload passes filename sanitization, extension allow-listing, byte-only **Apache Tika Core** magic detection, bounded **OOXML** archive inspection, metadata-only **image dimension** limits, and **ClamAV 1.5.5** `zINSTREAM` malware scanning. Files remain quarantined (`PENDING_SCAN`) and blocked from download, preview, restore, sharing, and signed GET issuance until scanned `CLEAN`.
- **Fail-closed partial-failure recovery:** Object storage and ClamAV do not participate in PostgreSQL transactions. Short database transactions coordinate streaming I/O with upfront quota reservations, `FOR UPDATE SKIP LOCKED` workers, expiring leases, monotonic fencing tokens, and physical-deletion verification before releasing quota.
- **Modular monolith:** A single deployable Spring Boot 4 / Java 21 backend organized into focused feature packages (`identity`, `quota`, `file`, `upload`, `sharing`, `scanning`, `activity`, `admin`, `job`, `maintenance`, `storage`, `common`).

---

## Architecture

Control-plane requests (authentication, metadata, quotas, URL signing, sharing rules, admin analytics) remain separate from large object transfers. Internal databases, SeaweedFS, and ClamAV stay on private networks.

```mermaid
flowchart LR
    Browser["Browser (React 19 SPA)"]

    subgraph Edge["Edge / Dev Proxy"]
        AppProxy["Vite Dev Proxy (:5174)\nor Nginx App Proxy (:8188)"]
        S3Gateway["SeaweedFS (:9333 dev)\nor Nginx S3 Gateway (:9334 deploy)\nGET / PUT / HEAD / OPTIONS only"]
    end

    subgraph Internal["Private Docker Network (obstrix-dev / obstrix-deploy)"]
        Backend["Spring Boot 4 API (Java 21)\nModular Monolith + S3Presigner\n(:8081 dev / internal deploy)"]
        Workers["Durable Workers\nVerify · MalwareScan · Cleanup · Expiry"]
        PG[("PostgreSQL 17.12 / 18.7\nFlyway V1–V30\n39 app + 2 session tables")]
        S3[("SeaweedFS 4.58\nPrivate S3 Bucket\nUUID Object Keys")]
        ClamAV[("ClamAV 1.5.5\nclamd + FreshClam\nzINSTREAM :3310")]
    end

    Browser -->|"SPA, Auth, CSRF, Metadata,\nURL Signing, Proxied Uploads"| AppProxy
    AppProxy -->|"HTTP/1.1 streaming"| Backend
    Browser -->|"Direct Signed GET / PUT\n(no cookies, no CSRF)"| S3Gateway
    S3Gateway -->|"SigV4 preserved"| S3
    Backend -->|"ACID Tx, Row Locks,\nSpring Session JDBC"| PG
    Backend -->|"Internal S3 API"| S3
    Workers -->|"SKIP LOCKED\nleases + fencing"| PG
    Workers -->|"Read-back verify\n& confirmed delete"| S3
    Workers -->|"64 KiB zINSTREAM chunks\n& version freshness"| ClamAV
```

---

## Security & Quarantine Pipeline

Every upload (`POST /api/v1/files`, `POST /api/v1/files/{id}/versions`, proxied multipart, and direct pre-signed multipart) flows through the same fail-closed pipeline before any byte is exposed:

```mermaid
sequenceDiagram
    actor User
    participant API as Spring Boot API
    participant DB as PostgreSQL
    participant S3 as SeaweedFS
    participant AV as ClamAV 1.5.5

    User->>API: Upload file (simple or multipart)
    API->>API: Sanitize filename, allow-list & MIME check
    API->>DB: Reserve full quota atomically (row lock)
    API->>S3: Stream bytes + inline SHA-256 & text NUL guard
    API->>API: Tika byte-only magic, MP4 box, image dims, OOXML inspection
    API->>DB: Keep PENDING_SCAN + enqueue MALWARE_SCAN job
    API-->>User: 202 Accepted (quarantined — download/share/signed GET return 404)

    API->>S3: Worker streams object (no DB tx held)
    API->>AV: zVERSION freshness check + 64 KiB zINSTREAM frames
    alt CLEAN & fresh signatures & exact byte count
        API->>DB: Mark CLEAN, activate file/version, convert quota -> ACTIVE
    else INFECTED / SCAN_LIMIT_EXCEEDED / retries exhausted
        API->>DB: Mark INFECTED/SCAN_FAILED, transition PENDING_CLEANUP, hold quota
        API->>S3: ObjectCleanupWorker deletes & confirms removal -> release quota once
    end
```

### Multi-Layer Controls

- **Content allow-list (`10` formats):** `pdf`, `txt`, `csv`, `png`, `jpg`/`jpeg`, `webp`, `docx`, `xlsx`, `pptx`, `mp4`.
- **Apache Tika Core (`4.3.0`, byte-only):** Detects MIME from raw bytes only (never trusts filenames or declared headers); `tika-parsers` is intentionally excluded to minimize attack surface and memory overhead.
- **Explicit active/executable rejection:** Blocks PE (`MZ`), ELF, Mach-O, Java class, shell shebangs, Windows `.lnk`, HTML, SVG, and XML (including UTF-8 BOM-prefixed markup). Scans `.txt`/`.csv` streams for NUL bytes **inline** during upload with zero extra S3 read-back.
- **Bounded OOXML archive validation (`OoxmlArchiveValidator`):** Verifies `[Content_Types].xml`, `_rels/.rels`, and type-specific main parts (`word/document.xml`, `xl/workbook.xml`, `ppt/presentation.xml`). Rejects generic ZIPs, cross-type spoofing, macros (`vbaProject.bin`, `vbaData.xml`), zip-slip/traversal/duplicate entries, nested archives (`recursion = 0`), active executable/script entries, `<!DOCTYPE`/`<!ENTITY` (XXE), and zip bombs (`5,000` max entries, `100 MiB`/entry, `512 MiB` simple / `1,200 MiB` multipart total, `100:1` max ratio past `1 MiB`).
- **Metadata-only image dimension limits (`ImageDimensionValidator`):** Parses PNG (`IHDR`), WEBP (`VP8X`/`VP8`/`VP8L`), and JPEG (`SOF0`–`SOF15`) headers without decoding pixel buffers (`MAX_WIDTH = 16,384`, `MAX_HEIGHT = 16,384`, `MAX_TOTAL_PIXELS = 64,000,000`, JPEG metadata scan cap `2 MiB`).
- **ClamAV `1.5.5` quarantine (`ClamAvTcpScanner` + `MalwareScanWorker`):** Isolated container (`clamav/clamav:1.5.5-debian-unprivileged`) with persistent `/var/lib/clamav` volume and FreshClam updates (`12` checks/day). Limits match `1 GiB` uploads (`StreamMaxLength=1100M`, `MaxFileSize=1100M`, `MaxScanSize=1200M`, `AlertExceedsMax=yes`). Fails closed on outage, timeout, stale signatures (`> 72h`), exceeded limits, truncated scans, or inconclusive replies.
- **Session, CSRF & authorization:** Spring Session JDBC (`HttpOnly; SameSite=Lax; Secure` in HTTPS), Argon2id password hashing, CSRF token rotation on login/logout, registration approval gating (`PENDING_APPROVAL` → `APPROVED` by `ADMIN`), strict owner-scoping (foreign IDs return `404`), and `ROLE_ADMIN` read-only analytics without file-content access.
- **Revocable sharing:** 256-bit `SecureRandom` tokens stored strictly as SHA-256 hex digests, returned once with `Cache-Control: no-store`, pinned to immutable `CLEAN` versions, IP rate-limited, and returning non-disclosing `410 Gone` when revoked/expired/pruned.

---

## Features

| Area | Status | Implementation Highlights |
| :--- | :---: | :--- |
| Authentication, CSRF & Approval | Implemented | Spring Session JDBC, Argon2id, optional `REGISTRATION_APPROVAL_REQUIRED`, opt-in `ADMIN_BOOTSTRAP_EMAIL` |
| Simple & New-Version Uploads | Implemented | Bounded streaming (`1 B`–`100 MiB`), `Idempotency-Key` + `request_fingerprint`, duplicate policies (`KEEP_BOTH`, `NEW_VERSION`, `CANCEL`) |
| Multipart & Resumable Uploads | Implemented | `> 100 MiB`–`1 GiB`, `8 MiB` chunks, Web Worker SHA-256, pause/resume/cancel, `ListParts` reconciliation, `UPLOAD_VERIFICATION` worker |
| Direct Pre-Signed Transfers | Implemented | Local `S3Presigner` (`<= 5 min` GET, `<= 15 min` PUT part), isolated `storageClient` (`withCredentials: false`), strict explicit CORS |
| Advanced File Validation | Implemented | Apache Tika Core `4.3.0` byte-only detection, MP4 `ftyp` check, inline text NUL scan, bounded OOXML & image-dimension validators |
| Malware Scanning & Quarantine | Implemented | Official ClamAV `1.5.5` `zINSTREAM`, FreshClam updates, fail-closed quarantine, durable retry worker, admin health & real stats |
| Email Ownership Verification | Implemented | Spring Mail + Mailpit dev SMTP (`:1025`/`:8025`), email-first passwordless registration (`!UNSET!` until verified), `#token=` URL fragment links, 256-bit SHA-256 single-use tokens (`30m` TTL), `60s` cooldown + hourly/IP limits, atomic claim + session invalidation, admin approval gate |
| Forgot Password & Recovery | Implemented | Purpose-separated `password_reset_tokens` (`V16`), verified/active accounts only, async anti-enumeration `202` + `15m` TTL + `#token=` fragment links, `60s` cooldown + hourly/IP limits, atomic reset + full session revocation + security notification email |
| TOTP Two-Factor Auth (2FA) | Implemented | Optional RFC 6238 TOTP (`java-otp:1.0.0`, 6 digits, 30s, `±1` step), local browser QR (`qrcode`), AES-256-GCM encrypted secrets with user-bound AAD & key rotation (`MFA_ENCRYPTION_KEY`), atomic replay prevention, 10 single-use recovery codes, 5m session-bound challenges, audit trail (`V17`) |
| Device & Session Management | Implemented | Opaque public session IDs (`V18`), local `uap-java` browser/OS/device parsing, trusted-proxy IP masking (`/24` & `/48`), remote revocation & bulk sign-out with MFA re-auth, anti-resurrection check, throttled activity timestamps, 30d paginated login history, deduplicated async sign-in/revocation emails |
| Distributed Rate Limiting | Implemented | Interchangeable `RateLimiter` port backed by PostgreSQL (`V19`, atomic windows + token buckets, DB `clock_timestamp()`, `REQUIRES_NEW` rollback isolation, HMAC-SHA256 privacy-preserving keys, trusted-proxy IP resolution, fail-closed `503`, Micrometer metrics) |
| Security Alerts & Notification Centre | Implemented | Centralised `security_events` + `user_notifications` + durable `security_email_outbox` (`V20`), deterministic detection rules, header notification bell & preferences, admin Security tab with 7d/30d trends & incident lifecycle (`OPEN`/`INVESTIGATING`/`RESOLVED`/`FALSE_POSITIVE`) |
| Versioning & Recycle Bin | Implemented | Up to `5` retained immutable versions, `ETag`/`If-Match` (`412`), `7d` soft-delete retention, idempotent async purge (`202`) |
| Account Deletion & 7d Recovery | Implemented | Password + MFA + `"DELETE"` gate, last-admin guard, `DISABLED` 7-day window, single-use `#token=` recovery preserving role/MFA/files/quota, durable purge engine verifying physical S3 deletion (`V21`) |
| Nested Folders & File Operations | Implemented | Adjacency-list hierarchy + recursive CTEs (`V22`), cross-table directory advisory locks, metadata-only move, independent S3 `CopyObject` & durable async recursive folder copy (`V23`–`V24`, `202` + `background_jobs` leases/fencing + crash recovery + retry/cancel), paginated destination picker, multi-select, in-memory user-scoped clipboard, keyboard shortcuts, **Ops** progress tab |
| Drag-and-Drop Folder Uploads | Implemented | Upload Files/Folder dropdown, recursive drop (`getAsFileSystemHandle` -> multi-batch `webkitGetAsEntry` -> `webkitdirectory` fallback), async non-blocking discovery & preview dialog, batch `ensure-batch`/`cleanup-empty` APIs with authoritative `batchId` provenance (`V25`), conflict rules (`MERGE`/`KEEP_BOTH`/`SKIP` folders; `KEEP_BOTH`/`SKIP`/`NEW_VERSION` files), bounded concurrency (`3` files, `4` global multipart parts), refresh recovery banner, grouped progress UI (never 100% while verifying/scanning) |
| Starred, Recent, Pinned & Quick Access | Implemented | Personalised navigation (`V26`): idempotent stars for files/folders (`user_stars`, never grants access), latest meaningful file access (`user_recent_files`, stale-timestamp guard, 90d / 500 cap, pause/clear controls keeping security audits intact), manually ordered pinned folders (`user_pinned_folders`, max `10` under advisory lock), collapsible root Quick Access |
| Secure Online File Preview | Implemented | Fullscreen Zinc overlay, lazy viewers: images (zoom/pan/rotate), multi-page PDF (`pdfjs-dist` local worker, zero CDN), MP4 video (HTTP `206` Range seeking, speed, PiP), TXT (bounded escaped), CSV (sticky table, inert cells), read-only DOCX/XLSX (bounded `jszip` + `DOMParser`, zero `innerHTML`/formula eval), honest PPTX fallback; `nosniff`, `no-store`, `no-referrer`, `sandbox` CSP |
| Interactive Guest Demo (`/demo`) | Implemented | Browser-local IndexedDB workspace (`10 MB = 10,000,000 B` atomic multi-tab quota), zero `/api/v1/*` auth/CSRF/cloud traffic, full file/folder/trash/star/recent/pin/preview UX, limit-reached dialog, optional post-approval explicit cloud import |
| Admin Approval & Custom Quotas | Implemented | Transactional `POST /api/v1/admin/users/{userId}/approve` supporting optional `maxQuotaBytes` presets (`100 MiB`–`5 GiB`) and Custom values with dual `APPROVE` + `QUOTA_UPDATE` audit entries |
| Quotas & Platform Budget | Implemented | `2 GiB` default per user, pessimistic row locks (`FOR NO KEY UPDATE`), disjoint 5-bucket accounting, global `platform_storage_config` cap |
| Sharing & Activity Telemetry | Implemented *(V28 on Neon)* | Branded `/s/:token` page (`noindex, nofollow`, `/s/REDACTED` log redaction), Argon2id password protection (metadata hidden until unlocked, `policy_revision` session grants), expiration presets (`1h`–`30d`/custom), version-pinned links (stay pinned on new upload; revoked on prune/delete), atomic download limits (`1` one-time–`∞`, `5m` idempotency replay cap, `FOR UPDATE SKIP LOCKED` cleanup, signing-failure rollback), backend-enforced permissions (`PREVIEW_AND_DOWNLOAD`/`PREVIEW_ONLY`/`DOWNLOAD_ONLY`), local QR (`qrcode`), edit/regenerate/filter/sort UI, owner-scoped `My Activity`, admin analytics + append-only `admin_audit_logs` |
| Local Windows Dev Automation | Implemented | `scripts/dev/*.ps1` reusable PowerShell launchers, reuse guards, RAM/health `status.ps1`, non-destructive `stop-all.ps1` |
| Account Deletion Recovery Email | Deferred | `recovery_tokens` schema table exists; SMTP delivery for 7-day deletion recovery is not wired yet |
| High Availability / Redis Limiter | Deferred | Single-server Compose topology; future Redis adapter can implement the `RateLimiter` port if DB QPS warrants it |

---

## Database & Storage Architecture

- **Flyway migrations:** `V1`–`V28` applied and validated on both local PostgreSQL 17.12 and Neon PostgreSQL 18.7 (`pg_trgm 1.6` active with all 4 search indexes valid; `V28__enhance_share_links.sql` applied on Neon `obstrix` with all 9 `share_links` CHECK constraints and `share_download_redemptions` indexes verified; runtime still falls back safely to parameterized `ILIKE` if `pg_trgm` is absent).
- **Schema (`39` tables total):**
  - `37` application tables: `users`, `recovery_tokens`, `email_verification_tokens`, `password_reset_tokens`, `user_mfa_totp`, `mfa_recovery_codes`, `mfa_challenges`, `mfa_audit_events`, `user_sessions`, `login_history_events`, `rate_limit_windows`, `rate_limit_buckets`, `security_events`, `user_notifications`, `notification_preferences`, `security_email_outbox`, `storage_quotas`, `files`, `file_versions`, `folders`, `folder_upload_batches`, `folder_upload_batch_folders`, `bulk_operations`, `bulk_operation_items`, `user_stars`, `user_recent_files`, `user_pinned_folders`, `user_navigation_preferences`, `upload_sessions`, `upload_parts`, `quota_reservations`, `share_links`, `background_jobs`, `analytics_metadata`, `activity_events`, `admin_audit_logs`, `platform_storage_config`.
  - `2` Spring Session JDBC tables: `SPRING_SESSION`, `SPRING_SESSION_ATTRIBUTES`.
- **REST API surface:** `119` endpoints across `27` controllers (`118` under `/api/v1/**` + `1` secret-protected `/api/internal/maintenance`), including privacy-preserving `POST /api/v1/search` and `POST /api/v1/search/suggest`.
- **Storage layout:** Generated immutable keys (`objects/{ownerUserId}/{fileId}/{versionId}`) in a private S3-compatible bucket. Zero anonymous bucket access.

---

## Engineering Decisions

| Concern | Decision | Trade-off |
| :--- | :--- | :--- |
| Architecture | Modular monolith with package-by-feature boundaries | Shared JVM deployment; eliminates distributed sagas for ACID metadata |
| Storage & Scanner Ports | Segregated `ObjectStoragePort`, `MultipartStoragePort`, `StorageUrlSigner`, `MalwareScanner` | Small adapter layer keeps AWS SDK v2 and ClamAV TCP sockets isolated |
| `tika-core` vs `tika-parsers` | `tika-core:4.3.0` + custom bounded OOXML/image validators | Avoids massive transitive parser deps and XML/PDF parser CVEs |
| Quarantine Before Activation | Keep `PENDING_CREATION` / `PENDING` / `PENDING_SCAN` until `CLEAN` | Async delay (typically `< 1–2 s` for small files) prevents exposing unscanned bytes |
| Quota Concurrency | Pessimistic row lock on `storage_quotas` during short tx only | Brief per-user serialization prevents over-allocation races |
| Background Reliability | PostgreSQL `background_jobs` (`SKIP LOCKED`, leases, fencing tokens) | Polling latency (`3–10 s`) avoids Kafka/Redis ops overhead |
| ClamAV Hosting | Isolated container with persistent `/var/lib/clamav` & FreshClam | Full signatures use `~1 GiB` RAM; host configurable via `CLAMAV_HOST`/`CLAMAV_PORT` |

---

## Technology Stack

Verified directly from `backend/pom.xml`, `frontend/package.json`, and `compose.yaml`:

| Layer | Technologies & Versions |
| :--- | :--- |
| **Backend** | Java `21` LTS (Eclipse Temurin), Spring Boot `4.2.1`, Spring Security `7.2.1`, Spring Session JDBC, Spring Data JPA, Flyway, AWS SDK for Java v2 `2.61.4` (`s3`, `apache5-client`), BouncyCastle `1.87` (Argon2id), Apache Tika Core `4.3.0`, `java-otp` `1.0.0` (RFC 6238 TOTP), `uap-java` `1.6.1` (local UA parsing) |
| **Frontend** | React `19.3.1`, TypeScript `5.9.3`, Vite `8.4.4`, Tailwind CSS `4.3.5`, Radix UI primitives, TanStack Query `5.108.9`, Axios `1.22.0`, Recharts `3.11.3`, `@noble/hashes` `2.5.1`, `qrcode` `1.5.4`, `pdfjs-dist` `6.5.438`, `jszip` `3.10.2`, Sonner `2.0.8`, Lucide React `1.94.0` |
| **Data & Security Infra** | PostgreSQL `17.12-alpine` (`V1`–`V20`), SeaweedFS `4.58`, ClamAV `1.5.5-debian-unprivileged`, Mailpit `v1.35.1` (dev SMTP `:1025` / UI `:8025`) |
| **Packaging & Proxy** | Docker Compose (`compose.yaml`, `compose.deploy.yaml`, `compose.demo.yaml`, `compose.https.yaml`), `nginx/nginx-unprivileged:1.30.9-alpine` |
| **Testing** | JUnit Jupiter, Mockito, Testcontainers `2.0.5` (PostgreSQL + SeaweedFS) |

---

## Local Development

### Prerequisites

- **Docker Desktop** (Linux containers / WSL 2 on Windows)
- **Eclipse Temurin JDK 21** (on Windows, expected at `%LOCALAPPDATA%\Programs\Java\temurin-21`)
- **Node.js 24+** & npm

### 1. Configure Environment (`.env`)

Copy the sanitized template (`.env` is gitignored — never commit real secrets):

```powershell
Copy-Item .env.example .env
```

Generate independent random values locally for `POSTGRES_PASSWORD`, `S3_ACCESS_KEY`, and `S3_SECRET_KEY`:

```powershell
function New-RandomHex([int]$Bytes = 24) {
    $buf = New-Object byte[] $Bytes
    [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($buf)
    ($buf | ForEach-Object { $_.ToString("x2") }) -join ""
}
"POSTGRES_PASSWORD=$(New-RandomHex 24)"
"S3_ACCESS_KEY=$(New-RandomHex 16)"
"S3_SECRET_KEY=$(New-RandomHex 32)"
```

### 2. Start / Manage OBSTRIX (Windows PowerShell)

Reusable scripts launch backend and frontend in independent terminal windows, reuse running services/caches, preserve Docker volumes, and never print secrets:

```powershell
.\scripts\dev\start-all.ps1            # Start/reuse Postgres, SeaweedFS, ClamAV, Mailpit, Backend, Frontend
.\scripts\dev\status.ps1               # Check health, ports, containers, and RAM usage
.\scripts\dev\stop-all.ps1 -KeepInfra  # Stop app processes only (fast restarts)
.\scripts\dev\stop-all.ps1             # Stop OBSTRIX app + containers (volumes preserved)
```

Individual launchers are also available: `start-infra.ps1`, `start-backend.ps1`, `start-frontend.ps1`.

### Local Service Ports

| Environment | Frontend / Edge | Backend API | PostgreSQL | SeaweedFS S3 | ClamAV |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Local Dev** (`compose.yaml`) | `http://localhost:5174` | `http://127.0.0.1:8081` | `127.0.0.1:5442` | `http://127.0.0.1:9333` | `127.0.0.1:3310` |
| **Packaged Deploy** (`compose.deploy.yaml`) | `http://127.0.0.1:8188` | *(internal only)* | *(internal only)* | Nginx `http://127.0.0.1:9334` | *(internal only)* |
| **Demo Stack** (`compose.demo.yaml`) | `http://127.0.0.1:8190` | *(internal only)* | *(internal only)* | *(internal only)* | *(internal only)* |

### First Local Administrator

OBSTRIX never auto-creates default admin accounts. When `REGISTRATION_APPROVAL_REQUIRED=true`:

1. Register at `http://localhost:5174/register`.
2. Approve your account once in `obstrix-dev` PostgreSQL (`approval_status='APPROVED', approval_updated_at=NOW()`).
3. Restart the backend once with `ADMIN_BOOTSTRAP_EMAIL=<your-email>` in the process environment, verify access to `/admin`, then clear `ADMIN_BOOTSTRAP_EMAIL`.

---

## Testing

Latest milestone verification (**Phase 04**, Eclipse Temurin JDK `21.0.13.1`, Testcontainers `2.0.5`, live ClamAV `1.5.5`):

- **Backend suite (`.\mvnw.cmd -B clean verify`):** `347 / 347` tests passed (`0` failures, `0` errors, `0` skipped) covering PostgreSQL constraints, Flyway `V1`–`V14`, auth/RBAC/approval/audit, versioning, sharing, cleanup lease recovery, SeaweedFS compatibility, multipart/direct transfers, Apache Tika/OOXML/image validation, and ClamAV quarantine/outage/retry flows.
- **Frontend checks (`npm run typecheck`, `npm run lint`, `npm run build`):** `0` errors, `0` warnings.
- **Live ClamAV `1.5.5` clean-file check:** Upload returned `202 PENDING_SCAN`, blocked `content`/`download-url`/`share` (`404`), scanned `CLEAN` via `ClamAV 1.5.5/28220` (`3,628,217` signatures), and served exact SHA-256 bytes via direct `downloadUrl`.
- **Measured `obstrix-dev` container RAM (`docker stats --no-stream`):** ClamAV `~1003 MiB`, SeaweedFS `~174 MiB`, PostgreSQL `~41 MiB` (plus backend JVM `~399 MiB` and Vite `~171 MiB`).

Run checks manually:

```powershell
# Backend (requires JDK 21 and Docker running for Testcontainers)
cd backend
.\mvnw.cmd -B clean verify              # Full suite (use -Dtest=... for targeted runs)

# Frontend
cd frontend
npm run typecheck; npm run lint; npm run build
```

---

## Documentation

| Document | Scope |
| :--- | :--- |
| [01-requirements.md](docs/01-requirements.md) | Problem statement, functional/non-functional requirements, edge cases |
| [02-capacity-estimation.md](docs/02-capacity-estimation.md) | Illustrative traffic, storage, database, and bandwidth modeling |
| [03-hld.md](docs/03-hld.md) | High-level system architecture and module boundaries |
| [hld/01-core-file-flows.md](docs/hld/01-core-file-flows.md) | Simple uploads, downloads, leases, and crash recovery |
| [hld/02-multipart-uploads.md](docs/hld/02-multipart-uploads.md) | Multipart/resumable design, manifests, retries, and verification |
| [hld/03-security-sharing.md](docs/hld/03-security-sharing.md) | Authentication, sessions, CSRF, RBAC, and revocable sharing |
| [hld/04-file-lifecycle.md](docs/hld/04-file-lifecycle.md) | Versioning, recycle bin, quota accounting, and cleanup gates |
| [hld/05-reliability-deployment.md](docs/hld/05-reliability-deployment.md) | Reliability, backups, monitoring, and deployment topology |
| [04-database-design.md](docs/04-database-design.md) | PostgreSQL 17 schema design (`V1`–`V26`, `39` tables) |
| [05-low-level-design.md](docs/05-low-level-design.md) | Package structure, interfaces, validation & quarantine LLD |
| [06-api-contracts.md](docs/06-api-contracts.md) | REST API contracts (`119` endpoints), errors, idempotency |
| [07-deployment.md](docs/07-deployment.md) | Isolated Docker Compose, Nginx, ClamAV, HTTPS overlay, backup/restore |

---

## Limitations

- **Single-node scope:** Nginx, Spring Boot, PostgreSQL, SeaweedFS, and ClamAV are single points of failure with no HA or automatic failover.
- **ClamAV memory footprint:** Full signature databases require `~1 GiB` RAM; plan `>= 2–4 GiB` RAM or a dedicated scanner host for cloud deployments.
- **Previously issued presigned URLs:** Short-lived presigned S3 GET URLs remain valid until their natural expiry; account deletion, logout, and suspension immediately block all new downloads, API access, sessions, and sharing links.
- **Unfinished areas:** CI/CD pipelines, off-host backup automation, and public cloud deployment remain unimplemented.
- **S3 compatibility scope:** Verified locally against SeaweedFS `4.58` and AWS SDK for Java v2 `2.61.4`; other S3 providers should be integration-tested before switching.

## Current Collaboration Note (Phase 20.1 & Phase 20.2 / 20.2.1)

- **Live on Neon `obstrix` (`V30`):** Private user-to-user sharing (`VIEWER`, `DOWNLOADER`, and `EDITOR` roles with `EDITOR > DOWNLOADER > VIEWER`), folder permission inheritance with private-ancestor redaction, `/shared-with-me`, two-tab `ShareDialog` (`Share with people` + `Share via link`), scoped global search (`MY_FILES`, `SHARED_WITH_ME`, `ALL_ACCESSIBLE`), collaborative uploads integrated into `UploadQueuePanel` (direct presigned B2 multipart, resumable isolation, recursive `Upload folder` via `ensure-batch`, new-version uploads, cancellation, and retry), subfolder creation, non-root subfolder & file rename, contributor attribution (`ON DELETE SET NULL`), owner-based quota charging (`409 SHARED_STORAGE_FULL`), and `FOR SHARE`-serialized finalization checks. `V30__add_editor_collaboration.sql` is applied and verified on Neon `obstrix` (PostgreSQL 18.7) and live cloud-hybrid `:8081`.

---

## License

This project is licensed under the MIT License.
See [LICENSE](LICENSE) for details.
