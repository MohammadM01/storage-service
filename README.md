<div align="center">
  <img src="docs/assets/obstrix-logo.svg" alt="OBSTRIX logo" width="64" height="64" />
  <h1>OBSTRIX</h1>
  <p><strong>Secure, S3-inspired object storage platform with resumable multipart transfers, ClamAV malware quarantine, version history, role-based collaboration, and SHA-256 integrity verification.</strong></p>

  <p>
    <a href="https://obstrix.vercel.app/demo"><strong>Try Live Demo</strong></a> ·
    <a href="#screenshots">Screenshots</a> ·
    <a href="#architecture">Architecture</a> ·
    <a href="#engineering-highlights">Engineering Highlights</a> ·
    <a href="#local-development">Local Setup</a> ·
    <a href="#documentation">Docs</a>
  </p>

  <p>
    <img src="https://img.shields.io/badge/Java-21%20LTS-364F6B?style=flat-square&logo=openjdk&logoColor=white" alt="Java 21 LTS" />
    <img src="https://img.shields.io/badge/Spring%20Boot-4.2.1-364F6B?style=flat-square&logo=springboot&logoColor=white" alt="Spring Boot 4.2.1" />
    <img src="https://img.shields.io/badge/PostgreSQL-17%20%2F%2018-27272a?style=flat-square&logo=postgresql&logoColor=white" alt="PostgreSQL 17 / 18" />
    <img src="https://img.shields.io/badge/ClamAV-1.5.5-27272a?style=flat-square" alt="ClamAV 1.5.5" />
    <img src="https://img.shields.io/badge/React-19.3.1-27272a?style=flat-square&logo=react&logoColor=61dafb" alt="React 19.3.1" />
    <img src="https://img.shields.io/badge/TypeScript-5.9.3-27272a?style=flat-square&logo=typescript&logoColor=3178c6" alt="TypeScript 5.9.3" />
    <img src="https://img.shields.io/badge/Tests-467%20passed-0e7a5f?style=flat-square" alt="467 tests passed" />
    <img src="https://img.shields.io/badge/License-MIT-3f3f46?style=flat-square" alt="MIT License" />
  </p>
</div>

---

## Live Demo

**[https://obstrix.vercel.app/demo](https://obstrix.vercel.app/demo)**

> **Demo vs. Full-Stack:** The public Vercel deployment runs the standalone frontend in **browser-local IndexedDB mode** (`10 MB` quota, zero backend or cloud storage requests, no account required) so visitors can explore the file manager, nested folders, previews, search, themes, and quota enforcement immediately. The complete backend—authentication, MFA, PostgreSQL metadata, S3-compatible storage, ClamAV quarantine, private collaboration, and distributed rate limiting—runs in the full-stack Docker Compose or cloud-hybrid environment documented below.

---

## The Problem OBSTRIX Solves

Raw S3-compatible blob stores store bytes reliably, but they do **not** provide the safety, authorization, and consistency guarantees expected of a multi-user cloud storage application:

1. **No ACID coordination between databases and blob storage:** Network failures, crashes, or concurrent requests leave orphaned objects, duplicate writes, or drifted quota counters.
2. **Unsafe untrusted uploads:** Accepting raw user files risks spoofed MIME types, zip bombs, XXE/macro payloads, decompression bombs, and malware delivery to recipients.
3. **Expensive proxy bottlenecks:** Routing `1 GiB` uploads/downloads through an application server wastes memory and stalls request threads.
4. **Weak collaboration & sharing hygiene:** Unhashed share tokens, missing revocation semantics, stale presigned URLs, and un-scoped folder permissions leak private data.

**OBSTRIX** (`storage-service`) solves these problems as a **modular monolith** built on Java 21, Spring Boot 4, PostgreSQL, and any S3-compatible object store (verified against both local **SeaweedFS 4.58** and private **Backblaze B2**).

---

## Verified Project Snapshot

| Metric | Verified Value | Source |
| :--- | :--- | :--- |
| Automated Backend Tests | **467 passed** (`0` failed, `0` errors, `0` skipped) across `87` suites | `mvnw.cmd -B verify` (Phase 21.2) |
| Flyway Migrations | **30** (`V1`–`V30`, checksum-verified) | `backend/src/main/resources/db/migration/` |
| Database Tables | **41** (`39` application + `2` Spring Session JDBC) | `CREATE TABLE` across `V1`–`V30` |
| REST API Surface | **155** mapping annotations across **30** controllers | `backend/src/main/java/**/*Controller.java` |
| Content Validation | **10** allowed formats, byte-only Tika Core `4.3.0`, ClamAV `1.5.5` | `OoxmlArchiveValidator`, `ImageDimensionValidator`, `ClamAvTcpScanner` |
| Transfer Ceiling | `1 B`–`100 MiB` simple · `> 100 MiB`–`1 GiB` multipart (`8 MiB` chunks) | `application.yml` / `DirectMultipartService` |

*All figures above are verified directly from repository source files, Flyway SQL migrations, and Surefire test reports. No synthetic user, traffic, uptime, or production-scale claims are made.*

---

## Screenshots

*Captured from the real React 19 UI using isolated synthetic fixtures (`alex@obstrix.example`, `morgan@obstrix.example`, `sam@obstrix.example`). No real user accounts, emails, or private files are shown.*

### My Files Dashboard — Light & Zinc Dark Themes

| Light Theme (Deep Blue `#364F6B` + Cloud `#F5F5F5`) | Dark Theme (Neutral Zinc 900 `#18181B`) |
| :---: | :---: |
| ![OBSTRIX My Files dashboard in light theme](docs/assets/dashboard-light.png) | ![OBSTRIX My Files dashboard in dark theme](docs/assets/dashboard-dark.png) |

### Nested Folders, Previews, Search, Collaboration, Transfers & Mobile

| Nested Folder Management (Grid View) | Secure File Preview (Dark Overlay) |
| :---: | :---: |
| ![Nested folder grid view with breadcrumbs](docs/assets/folder-management.png) | ![Fullscreen dark text file preview viewer](docs/assets/file-preview.png) |

| Global Search Command Palette (`Ctrl+K`) | Private Collaboration (`Shared with me`) |
| :---: | :---: |
| ![Global search command palette with highlighted matches](docs/assets/global-search.png) | ![Shared with me table showing Editor, Downloader, and Viewer roles](docs/assets/private-collaboration.png) |

| Active Upload Queue & Reserved Quota | Responsive Mobile Interface (`390×844`) |
| :---: | :---: |
| ![Upload queue panel showing active transfers and reserved storage](docs/assets/upload-progress.png) | ![Mobile responsive My Files dashboard](docs/assets/dashboard-mobile.png) |

---

## Architecture

Control-plane traffic (authentication, CSRF, metadata, quotas, URL signing, sharing rules) is strictly decoupled from bulk object bytes. PostgreSQL, object storage, and ClamAV stay on private networks.

```mermaid
flowchart LR
    Browser["Browser (React 19 + TypeScript SPA)"]

    subgraph Edge["Edge / Reverse Proxy"]
        AppProxy["Vite Dev Proxy (:5174)\nor Nginx App Proxy (:8188 / HTTPS)"]
        S3Edge["Private S3 Gateway\n(SeaweedFS :9333 dev · Nginx :9334 · Backblaze B2)"]
    end

    subgraph App["OBSTRIX Modular Monolith (Java 21 · Spring Boot 4)"]
        API["REST API (30 Controllers)\nSpring Security · JDBC Sessions · CSRF"]
        Workers["Durable Workers\nVerify · MalwareScan · Cleanup · BulkCopy · Expiry"]
        Mail["Email Outbox\nSpring Mail / SMTP"]
    end

    subgraph Infra["Data & Security Infrastructure"]
        PG[("PostgreSQL 17 / 18\nFlyway V1–V30 (41 Tables)\nMetadata · Quotas · Jobs · Rate Limits")]
        S3[("Private S3 Bucket\nUUID Object Keys\nVersion-Aware Deletion")]
        AV[("ClamAV 1.5.5\nclamd + FreshClam\nzINSTREAM :3310 (Private Net)")]
        SMTP["SMTP Relay\n(Mailpit dev · TLS SMTP prod)"]
    end

    Browser -->|"Auth, Metadata, Quotas, URL Signing"| AppProxy
    AppProxy -->|"HTTP/1.1 streaming"| API
    Browser -->|"Direct Signed GET / PUT\n(no cookies, no CSRF)"| S3Edge
    S3Edge --> S3
    API -->|"Short ACID tx · Row & Advisory Locks"| PG
    API -->|"Internal S3 API & Presigner"| S3
    Workers -->|"SKIP LOCKED · Leases · Fencing"| PG
    Workers -->|"Single-read Spool · Delete Verify"| S3
    Workers -->|"64 KiB zINSTREAM + Freshness"| AV
    Mail --> SMTP
```

### Upload Validation & Malware Quarantine Flow

Every upload path—simple, new-version, proxied multipart, direct presigned multipart, and collaborative Editor upload—passes through the same fail-closed pipeline before any byte becomes accessible:

```mermaid
sequenceDiagram
    actor User
    participant API as Spring Boot API
    participant DB as PostgreSQL
    participant S3 as Object Storage (S3)
    participant AV as ClamAV 1.5.5

    User->>API: Initiate upload (filename, size, SHA-256, Idempotency-Key)
    API->>API: Sanitize name, allow-list & declared MIME check
    API->>DB: Reserve full quota atomically (FOR NO KEY UPDATE)
    API-->>User: Presigned PUT URL(s) or streaming proxy target
    User->>S3: Stream bytes (Web Worker incremental SHA-256)
    User->>API: Complete upload
    API->>DB: Mark PENDING_SCAN & enqueue MALWARE_SCAN job
    API-->>User: 202 Accepted (quarantined — preview/download/share return 404)

    API->>S3: Worker reads object once into bounded ephemeral spool
    API->>API: Verify SHA-256, Tika byte-only magic, MP4/OOXML/image limits
    API->>AV: zVERSION freshness check + 64 KiB zINSTREAM frames
    alt CLEAN & fresh signatures & exact byte match
        API->>DB: Commit CLEAN, activate version, convert reservation -> ACTIVE
    else INFECTED / limit exceeded / retries exhausted
        API->>DB: Mark rejected -> PENDING_CLEANUP (keep quota held)
        API->>S3: ObjectCleanupWorker deletes & confirms removal -> release quota once
    end
```

---

## Engineering Highlights

| Concern | How OBSTRIX Handles It | Why It Matters |
| :--- | :--- | :--- |
| **Atomic quota reservations** | Pessimistic row lock (`FOR NO KEY UPDATE`) on `storage_quotas` during short initiation transactions; disjoint 5-bucket accounting (`committed`, `historical`, `reserved`, `pending_cleanup`, `available`). | Prevents concurrent uploads from over-allocating storage without holding DB locks during network I/O. |
| **DB / object-storage consistency** | External S3 and ClamAV calls never run inside PostgreSQL transactions. Files transition through `PENDING_CREATION` → `PENDING_SCAN` → `ACTIVE` → `PENDING_CLEANUP`, and quota releases **only after** physical S3 deletion is confirmed. | Survives crashes between S3 writes and DB commits without silent data loss or leaked storage bytes. |
| **Idempotency & retries** | Upload initiation and share redemptions carry `Idempotency-Key` + `request_fingerprint` hashing; bulk/copy operations generate unique destination object keys on retry. | Safely handles browser refreshes, flaky networks, and duplicate submissions without double charging or duplicate files. |
| **SHA-256 integrity verification** | Incremental browser Web Worker hashing (`@noble/hashes`) paired with server-side streaming SHA-256 verification before activating any version. | Detects silent corruption, truncated chunks, and swapped bytes before files become readable. |
| **Malware quarantine & recovery** | Fail-closed ClamAV `1.5.5` (`zINSTREAM`, FreshClam `12` checks/day, `72h` max signature age). Outages, timeouts, stale signatures, or exceeded limits keep files quarantined; `CloudMaintenanceService` recovers pending scans automatically after outages. | Guarantees unscanned or partially scanned bytes can never be downloaded, previewed, or shared. |
| **Bounded single-read spooling** | `VerifiedObjectSpool` caches verified bytes temporarily (`64 MiB`/file, `256 MiB` global cap, POSIX `rw-------`, identity-bound `(versionId, objectKey, size, sha256)`, guaranteed `close()` cleanup) so SHA-256, deep validation, and ClamAV share **1 remote GET**. | Eliminates redundant S3 egress (`3 → 1` GETs for DOCX/images; `2 → 1` for PDF/TXT/MP4). |
| **Worker leases & fencing tokens** | PostgreSQL `background_jobs` queue uses `FOR UPDATE SKIP LOCKED`, atomic `UPDATE ... RETURNING` claims, expiring leases, and monotonic fencing tokens. | Enables concurrent workers without duplicate execution, Kafka, or Redis operational overhead. |
| **PostgreSQL advisory locks** | Cross-table directory locks (`pg_advisory_xact_lock`) serialize file-vs-folder name collisions in the same directory; pinned-folder limits enforce caps safely under concurrency. | Separate unique indexes on `files` and `folders` alone cannot prevent identical names across both tables. |
| **File versioning & optimistic locking** | Up to `5` immutable retained versions per file; `ETag` / `If-Match` returns `412 Precondition Failed` on concurrent rename/delete/restore. | Prevents lost updates across multiple tabs or collaborating editors. |
| **Role-based collaboration** | Separate from anonymous public links: private `resource_shares` (`VIEWER`, `DOWNLOADER`, `EDITOR`) with dynamic folder inheritance, private-ancestor redaction, `FOR SHARE` finalization guards, and owner-based quota charging (`409 SHARED_STORAGE_FULL`). | Immediately revokes in-flight editor access if permission is downgraded or revoked during scanning. |
| **Distributed rate limiting** | Interchangeable `RateLimiter` port backed by PostgreSQL (`V19`) using atomic rolling windows and token buckets, DB `clock_timestamp()`, `REQUIRES_NEW` rollback isolation, HMAC-SHA256 privacy-preserving keys, and fail-closed `503`. | Remains consistent across multiple JVM instances while allowing a future Redis adapter with zero controller changes. |
| **Presigned URL security** | Short-lived SigV4 URLs (`<= 5 min` GET, `<= 15 min` PUT part), isolated `storageClient` (`withCredentials: false`), strict explicit bucket CORS, and `noindex` `/s/:token` redaction (`/s/REDACTED` in logs and RFC 9457 error instances). | Keeps S3 credentials off clients, prevents CSRF/cookie leakage to storage, and avoids leaking tokens into logs. |

---

## Feature Overview

- **Identity & Account Security:** Email-first passwordless verification (`#token=` fragment links, single-use SHA-256 hashed tokens, `30m` TTL), Argon2id password hashing, optional admin approval gate, forgot-password recovery (`15m` TTL), optional RFC 6238 TOTP 2FA (AES-256-GCM encrypted secrets with user-bound AAD & key rotation, 10 recovery codes, local QR generation), device/session management (opaque session IDs, local `uap-java` parsing, masked IPs, remote revocation, 30d login history), security alerts & notification center (`security_events`, `user_notifications`, email outbox), and 7-day account deletion recovery with verified permanent purge.
- **Files, Folders & Transfers:** Hierarchical adjacency-list folders with recursive CTEs, metadata-only move, durable async recursive folder copy (`202` + progress/cancel/retry), multi-select, in-memory clipboard, keyboard shortcuts, resumable `8 MiB` multipart transfers, recursive drag-and-drop folder uploads (`getAsFileSystemHandle` → multi-batch `webkitGetAsEntry` → `webkitdirectory` fallback with `batchId` provenance), recycle bin (`7d` retention), and up to `5` retained file versions.
- **Search & Organization:** Global PostgreSQL `pg_trgm` fuzzy/prefix/multi-term search (`Ctrl+K` palette + `/search` page, scoped to `MY_FILES` / `SHARED_WITH_ME` / `ALL_ACCESSIBLE`, safe `ILIKE` fallback), stars, meaningful recent access tracking, manually ordered pinned folders (`max 10`), and root Quick Access.
- **Online File Preview:** Fullscreen Zinc viewer with lazy modules—images (zoom/pan/rotate), multi-page PDF (`pdfjs-dist` local worker, zero CDN), MP4 video (HTTP `206` Range seeking), TXT (escaped, line numbers/wrap), CSV (sticky table, inert cells), read-only DOCX/XLSX (bounded `jszip` + `DOMParser`, zero `innerHTML`/formula eval), and safe fallback for PPTX.
- **Sharing & Collaboration:**
  - *Anonymous public links (`/s/:token`):* optional Argon2id password protection, expiration presets, version pinning, atomic download caps (`5m` idempotency replay window), `PREVIEW_AND_DOWNLOAD` / `PREVIEW_ONLY` / `DOWNLOAD_ONLY` enforcement, local QR codes, regenerate/revoke controls.
  - *Private collaboration (`/shared-with-me`):* `VIEWER`, `DOWNLOADER`, and `EDITOR` grants with folder inheritance, collaborative file/folder uploads inside the shared `UploadQueuePanel`, version replacement, contributor attribution, and owner-charged quotas.
- **Admin Console:** Approval queue with custom quota assignment, read-only user/storage/transfer analytics (no file-content access), ClamAV health & signature freshness, security incident triage (`OPEN` → `INVESTIGATING` → `RESOLVED` / `FALSE_POSITIVE`), and append-only `admin_audit_logs`.
- **Interactive Guest Demo (`/demo`):** Browser-local IndexedDB workspace (`10,000,000 B` atomic multi-tab quota), zero backend traffic, standalone Vercel build mode (`VITE_STANDALONE_DEMO=true` hides unavailable auth actions and redirects unknown routes to `/demo`).

---

## Technology Stack

| Layer | Stack (Verified from `pom.xml`, `package.json`, `compose.yaml`) |
| :--- | :--- |
| **Backend** | Java `21` LTS (Eclipse Temurin), Spring Boot `4.2.1`, Spring Security, Spring Session JDBC, Spring Data JPA, Flyway, AWS SDK for Java v2 `2.61.4` (`s3`, `apache5-client`), BouncyCastle `1.87` (Argon2id), Apache Tika Core `4.3.0`, `java-otp` `1.0.0`, `uap-java` `1.6.1` |
| **Frontend** | React `19.3.1`, TypeScript `5.9.3`, Vite `8.4.4`, Tailwind CSS `4.3.5`, Radix UI primitives, TanStack Query `5.108.9`, Axios `1.22.0`, Recharts `3.11.3`, `@noble/hashes` `2.5.1`, `pdfjs-dist` `6.5.438`, `jszip` `3.10.2`, `qrcode` `1.5.4`, Sonner `2.0.8`, Lucide React `1.94.0` |
| **Data & Security** | PostgreSQL `17.12-alpine` (dev) / `18.7` (Neon cloud), SeaweedFS `4.58` / Backblaze B2, ClamAV `1.5.5-debian-unprivileged`, Mailpit `v1.35.1` (dev SMTP) |
| **Infrastructure** | Docker Compose (`compose.yaml`, `compose.deploy.yaml`, `compose.https.yaml`, `compose.prod.yaml`, `compose.demo.yaml`), `nginx/nginx-unprivileged:1.30.9-alpine`, Vercel (standalone `/demo`) |
| **Testing** | JUnit Jupiter, Mockito, Testcontainers `2.0.5` (disposable PostgreSQL + SeaweedFS), Playwright Chromium |

---

## Repository Structure

```text
storage-service/
├── backend/                     # Spring Boot 4 / Java 21 modular monolith
│   ├── src/main/java/           # 30 controllers, domain services, storage & ClamAV adapters
│   ├── src/main/resources/
│   │   ├── application*.yml     # default, cloud, and strict prod overlay profiles
│   │   └── db/migration/        # Flyway V1__*.sql through V30__*.sql
│   ├── src/test/java/           # 89 test files (467 verified JUnit + Testcontainers tests)
│   ├── Dockerfile               # Multi-stage Temurin 21 build -> non-root UID 10001 runtime
│   └── pom.xml / mvnw(.cmd)
├── frontend/                    # React 19 + Vite + TypeScript SPA
│   ├── src/features/            # auth, files, uploads, preview, search, shares, collaboration, guest, admin
│   ├── src/layouts/ & components/
│   ├── nginx/                   # Unprivileged SPA + streaming /api proxy templates
│   ├── vercel.json              # Standalone /demo Vercel config (VITE_STANDALONE_DEMO=true)
│   └── Dockerfile
├── infra/nginx/                 # Production HTTPS & demo Nginx templates
├── scripts/
│   ├── dev/                     # Local Windows PowerShell launchers (start-all, status, stop-all)
│   └── cloud/                   # Neon migration-only runner, admin bootstrap, cloud-hybrid backend
├── docs/                        # Requirements, capacity, HLD (01–05), DB, LLD, API, deployment
│   └── assets/                  # Logo SVG and README screenshots
├── compose*.yaml                # dev, deploy, https, prod (Neon+B2+ClamAV), and demo stacks
├── .env*.example                # Sanitized configuration templates (no real secrets)
├── vercel.json                  # Full-stack multi-service schema-valid Vercel configuration
└── LICENSE                      # MIT License
```

---

## Performance Optimizations (Local vs. Hosted)

| Measurement Scope | Verified Result | Environment |
| :--- | :--- | :--- |
| Redundant remote S3 reads | Cut **`3 → 1`** GETs (DOCX/images) and **`2 → 1`** GETs (PDF/TXT/MP4) via `VerifiedObjectSpool` | Localhost (`Phase21HardeningAndBenchmarkTest`) |
| Job claiming overhead | Collapsed `claimNextJob` to single atomic `UPDATE ... FROM picked ... RETURNING` (**`-2` DB RTTs** per inline upload) | PostgreSQL query path |
| Packaged JAR cold start | `8.05 s` (`Started ObjectStorageApplication`) | Localhost (`cloud,prod`, disposable TLS PG 17) |
| Frontend bundle & build | `vite build` in `~545–836 ms`; main chunk `525.47 kB` (`164.94 kB` gzip) with route-level `React.lazy` splitting | Local Vite `8.4.4` build |
| Auth & navigation RTT | Consolidated `/workspace/bootstrap` request, `staleTime: 30s`, eliminated duplicate post-login `/auth/me` | Client/server architecture |
| Cloud-hybrid collaboration E2E | `grantCreation` `4.6s`, `sharedFolderOpen` `8.4s`, `uploadInit` `11.2s`, `uploadComplete` `37.8s`, `versionReplace` `61.0s`, `downgrade` `3.4s`, `revoke` `3.6s` | Hosted Neon (`us-east-2`) + B2 (`us-east-005`) from India dev machine *(high cross-region RTT)* |

*Localhost timings are not hosted production benchmarks. Cross-region cloud-hybrid latency reflects physical distance between a local developer machine and US-East Neon/B2 services.*

---

## Local Development

### Prerequisites

- **Docker Desktop** (Linux containers / WSL 2 on Windows)
- **Eclipse Temurin JDK 21** (`%LOCALAPPDATA%\Programs\Java\temurin-21` on Windows)
- **Node.js 24+** & npm

### Quick Start (Local Stack)

```powershell
# 1. Copy sanitized template (ignored by Git — never commit real credentials)
Copy-Item .env.example .env

# 2. Generate fresh random values for POSTGRES_PASSWORD, S3_ACCESS_KEY, S3_SECRET_KEY,
#    MFA_ENCRYPTION_KEY (32-byte Base64), and RATE_LIMIT_HMAC_SECRET (32-byte Base64)

# 3. Start Postgres, SeaweedFS, ClamAV, Mailpit, Spring Boot (:8081), and Vite (:5174)
.\scripts\dev\start-all.ps1
.\scripts\dev\status.ps1               # Inspect health, ports, and RAM usage
.\scripts\dev\stop-all.ps1 -KeepInfra  # Stop app processes only for fast restarts
```

| Environment | Frontend / Edge | Backend API | PostgreSQL | Object Storage | ClamAV | Mailpit UI |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Local Dev** (`compose.yaml`) | `http://localhost:5174` | `http://127.0.0.1:8081` | `127.0.0.1:5442` | `http://127.0.0.1:9333` | `127.0.0.1:3310` | `http://127.0.0.1:8025` |
| **Cloud-Hybrid** (`-Cloud`) | `http://localhost:5174` | `http://127.0.0.1:8081` | Neon (`verify-full`) | Backblaze B2 (private) | `127.0.0.1:3310` | `http://127.0.0.1:8025` |
| **Production** (`compose.prod.yaml`) | Nginx `:80` / `:443` | *(internal only)* | Neon (`verify-full`) | Backblaze B2 (private) | *(internal only)* | External TLS SMTP |

### Environment Configuration

All real `.env*` files are gitignored; copy from the sanitized templates:
- `.env.example` — local Docker Compose stack
- `.env.cloud.example` — local cloud-hybrid (Neon + Backblaze B2)
- `.env.prod.example` — strict `cloud,prod` overlay (`ProductionConfigurationValidator` fails closed if Mailpit, HTTP URLs, wildcard proxies/CORS, insecure cookies, disabled ClamAV, or missing `CRON_SECRET` are detected)
- `.env.deploy.example` — self-hosted single-server Compose with SeaweedFS + Nginx

For the first administrator account, register via the UI, verify email (via Mailpit locally or SMTP in prod), then promote once with `ADMIN_BOOTSTRAP_EMAIL` (or `scripts/cloud/provision-first-admin.ps1`) and immediately clear the bootstrap variable.

---

## Testing

```powershell
# Backend (JDK 21 + Docker required for Testcontainers)
cd backend
.\mvnw.cmd -B verify         # Full suite: 467 tests, 0 failures, 0 errors, 0 skipped

# Frontend
cd frontend
npm run typecheck
npm run lint
npm run build
```

Test coverage spans PostgreSQL constraints and Flyway migration compatibility, concurrency/advisory-locking races, atomic quota reservations, idempotency, Apache Tika/OOXML/image validation, ClamAV quarantine/outage/retry recovery, MFA/session/rate-limit security, account deletion & physical S3 purge, recursive folder copy/delete, folder upload recovery, public share password/limit enforcement, and `ProductionConfigurationValidator` fail-closed checks (verified on the packaged `84.96 MB` JAR against disposable TLS PostgreSQL 17).

---

## Deployment Architecture & Free-Tier Note

- **Standalone `/demo` (live on Vercel Hobby, ₹0, no credit card):** `frontend/vercel.json` builds with `VITE_STANDALONE_DEMO=true npm run build`, redirects `/` → `/demo`, rewrites SPA refreshes to `/index.html`, caches `/assets/*` immutably, and enforces strict CSP (`connect-src 'self'`).
- **Full-stack `cloud,prod` (`compose.prod.yaml`):** Ready for a single **≥4 GB RAM, 2 vCPU US-East host** (near Neon `us-east-2` and B2 `us-east-005`) running `nginx` (UID `101`), `backend` (UID `10001`), and private `clamav` (`1.5.5`, persistent `/var/lib/clamav` volume).
- **Why the full backend is not hosted on Vercel Hobby:** Vercel Container Runtime provides no persistent volumes, restricts `services.<name>.bindings` to HTTP/HTTPS URLs (not private raw TCP `3310`), and caps containers at `2 GB` ephemeral RAM—incompatible with running private `clamav` (`~991 MiB` idle, `~1.5–1.9 GiB` reload peak) without weakening security. Full details and rollback procedures live in [07-deployment.md](docs/07-deployment.md).

---

## Security Model Summary

- **Defense-in-depth upload pipeline:** filename sanitization, extension allow-list, byte-only Tika magic, MP4 `ftyp` check, inline NUL detection, bounded OOXML validation (blocks macros, zip-slip, XXE, zip bombs), header-only image dimension limits, and fail-closed ClamAV quarantine.
- **Hardened auth & sessions:** Argon2id passwords, email-first verification with `#token=` fragment links, optional RFC 6238 TOTP MFA (AES-256-GCM secrets), Spring Session JDBC (`HttpOnly; SameSite=Lax; Secure`), CSRF token rotation, and PostgreSQL distributed rate limiting.
- **Zero-trust storage & headers:** private bucket with generated UUID keys, short-lived SigV4 URLs, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, strict CSP, and HSTS on HTTPS overlays.
- **Startup guardrails:** `ProductionConfigurationValidator` (`@Profile("prod")`) rejects unsafe defaults before serving traffic; `/actuator/*` is blocked at the public edge and `/api/internal/maintenance` requires `Authorization: Bearer <CRON_SECRET>`.

---

## Known Limitations

- **Single-node deployment topology:** `nginx`, Spring Boot, SeaweedFS, and ClamAV are single-host components without HA failover or multi-region replication.
- **ClamAV memory footprint:** Full signature databases require `~1 GiB` idle RAM (`>= 4 GB` host recommended alongside the JVM and Nginx).
- **Previously issued presigned URLs:** Short-lived S3 GET URLs stay valid until natural expiry (`<= 5 min`); logout, suspension, revocation, and deletion immediately block all new sessions, links, and URL signing.
- **Deferred automation:** CI/CD pipelines, automated off-host backups, and hosted full-stack VPS deployment are not yet provisioned.
- **Object-storage compatibility:** Tested against SeaweedFS `4.58` and private Backblaze B2 (`us-east-005`) via AWS SDK v2 `2.61.4`; validate other S3 providers with the integration suite before switching.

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
| [04-database-design.md](docs/04-database-design.md) | PostgreSQL schema design, constraints, and indexing |
| [05-low-level-design.md](docs/05-low-level-design.md) | Package structure, interfaces, validation & quarantine LLD |
| [06-api-contracts.md](docs/06-api-contracts.md) | REST API contracts, RFC 9457 errors, idempotency |
| [07-deployment.md](docs/07-deployment.md) | Docker Compose, Nginx, HTTPS, `cloud,prod`, Vercel Hobby & `/demo` guide |

---

## License

This project is licensed under the MIT License. See [LICENSE](LICENSE) for details.
