<div align="center">
  <img src="docs/assets/obstrix-logo.svg" alt="OBSTRIX logo" width="64" height="64" />
  <h1>OBSTRIX</h1>
  <p><strong>Secure, S3-inspired cloud object storage platform featuring resumable multipart transfers, ClamAV malware quarantine, version history, role-based collaboration, and SHA-256 integrity verification.</strong></p>

  <p>
    <a href="https://obstrix.vercel.app"><strong>Live Application</strong></a> ·
    <a href="https://obstrix.vercel.app/demo"><strong>Try Demo (10 MB)</strong></a> ·
    <a href="https://obstrix.vercel.app/login"><strong>Sign In</strong></a> ·
    <a href="#documentation"><strong>Documentation</strong></a>
  </p>

  <p>
    <img src="https://img.shields.io/badge/Java-21%20LTS-364F6B?style=flat-square&logo=openjdk&logoColor=white" alt="Java 21 LTS" />
    <img src="https://img.shields.io/badge/Spring%20Boot-4.2.1-364F6B?style=flat-square&logo=springboot&logoColor=white" alt="Spring Boot 4.2.1" />
    <img src="https://img.shields.io/badge/PostgreSQL-17%20%2F%2018-27272a?style=flat-square&logo=postgresql&logoColor=white" alt="PostgreSQL 17 / 18" />
    <img src="https://img.shields.io/badge/ClamAV-1.5.5-27272a?style=flat-square" alt="ClamAV 1.5.5" />
    <img src="https://img.shields.io/badge/React-19.3.1-27272a?style=flat-square&logo=react&logoColor=61dafb" alt="React 19.3.1" />
    <img src="https://img.shields.io/badge/TypeScript-5.9.3-27272a?style=flat-square&logo=typescript&logoColor=3178c6" alt="TypeScript 5.9.3" />
    <img src="https://img.shields.io/badge/License-MIT-3f3f46?style=flat-square" alt="MIT License" />
  </p>
</div>

---

## Live Deployment

| Surface | URL | Purpose |
| :--- | :--- | :--- |
| **Web Application** | [https://obstrix.vercel.app](https://obstrix.vercel.app) | Full-stack React 19 SPA with same-origin `/api/*` proxy rewrites |
| **Guest Demo** | [https://obstrix.vercel.app/demo](https://obstrix.vercel.app/demo) | Instant `10 MB` browser-local IndexedDB workspace (no account required) |
| **Sign In** | [https://obstrix.vercel.app/login](https://obstrix.vercel.app/login) | Live authentication, email verification (Brevo SMTP), TOTP MFA & admin approval |
| **Backend API** | [https://obstrix-api.vercel.app](https://obstrix-api.vercel.app) | Java 21 / Spring Boot 4 container service (`cloud,prod` profile) |

> **Security transparency:** Because Vercel Hobby cannot co-locate a private, persistent `clamd` daemon (`~991 MiB` idle RAM, raw TCP `3310`), the public deployment runs with **`MALWARE_SCAN_RESTRICTED_MODE=true`**. New cloud uploads fail closed with HTTP **`503 SCANNER_UNAVAILABLE`** before touching storage—scanning is never bypassed and unscanned files are never marked `CLEAN`. All authentication, browsing, search, sharing, previews/downloads of existing verified files, admin controls, and the `10 MB` local `/demo` workspace operate live. Run OBSTRIX locally or on a `≥4 GB` Docker host (`compose.prod.yaml`) for live ClamAV-scanned cloud uploads.

---

## What Problem OBSTRIX Solves

Raw S3-compatible object stores reliably persist bytes, but they do not provide the consistency, security, or authorization guarantees expected of a multi-user storage platform:

- **DB / blob-storage consistency:** Crashes, retries, and concurrent requests leave orphaned objects, duplicate writes, or drifted quotas when no ACID protocol bridges PostgreSQL and S3.
- **Untrusted upload safety:** Accepting arbitrary uploads exposes recipients to spoofed MIME types, zip bombs, XXE/macro documents, image decompression bombs, and malware.
- **Transfer efficiency:** Proxying `1 GiB` uploads/downloads through JVM threads wastes memory and adds latency compared to short-lived presigned transfers.
- **Access control & sharing hygiene:** Unhashed tokens, missing revocation semantics, and un-scoped folder permissions leak private resources.

**OBSTRIX** (`storage-service`) addresses these challenges as a clean **modular monolith** built on Java 21, Spring Boot 4, PostgreSQL, and S3-compatible storage (verified against both **SeaweedFS 4.58** and private **Backblaze B2**).

---

## Verified Metrics

| Metric | Value | Notes |
| :--- | :--- | :--- |
| Flyway Migrations | **30** (`V1`–`V30`) | Applied & checksum-verified on PostgreSQL 17 and Neon PostgreSQL 18 |
| Database Tables | **41** | `39` application tables + `2` Spring Session JDBC tables |
| REST API Surface | **155** mappings / **30** controllers | `/api/v1/**` plus secret-protected `/api/internal/maintenance` |
| Backend Test Suite | **90** test source files | `467` tests passed (`0` failed, `0` errors, `0` skipped) prior to the final Vercel proxy & restricted-upload guard additions; `12` targeted unit tests verified afterward for `VERCEL_PROXY_MODE`, `UploadAvailabilityGuard`, and `ProductionConfigurationValidator` |
| Content Validation | **10** allowed formats | Byte-only Apache Tika Core `4.3.0`, bounded OOXML & image header validators, ClamAV `1.5.5` |
| Transfer Limits | `1 B`–`100 MiB` simple · `≤ 1 GiB` multipart | `8 MiB` resumable chunks with Web Worker SHA-256 |

*All numbers above reflect repository source files and recorded local test runs. No synthetic user, uptime, throughput, or production-scale claims are made.*

---

## Screenshots

*Captured from the React 19 UI using isolated synthetic fixtures (`alex@obstrix.example`, `morgan@obstrix.example`, `sam@obstrix.example`). No real user accounts, emails, or private files are shown.*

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

## Deployed Architecture

The live deployment separates the React frontend and Spring Boot container into two independent Vercel projects linked by same-origin `/api/*` rewrites (preserving `HttpOnly; SameSite=Lax; Secure` session cookies and CSRF protection without cross-origin cookie issues).

```mermaid
flowchart LR
    Browser["Browser (React 19 + TypeScript)"]

    subgraph Vercel["Vercel Hobby (Two Independent Projects)"]
        FE["obstrix.vercel.app\nFrontend SPA (Vite Build)\nRewrites /api/* -> obstrix-api"]
        BE["obstrix-api.vercel.app\nSpring Boot 4 · Java 21 Container\nVERCEL_PROXY_MODE=true\nMALWARE_SCAN_RESTRICTED_MODE=true"]
        Cron["Vercel Cron\n0 3 * * * -> /api/internal/maintenance"]
    end

    subgraph Cloud["External Managed Services"]
        Neon[("Neon PostgreSQL 18\nTLS verify-full · Flyway V1–V30\n41 Tables · Spring Session JDBC")]
        B2[("Private Backblaze B2\nUUID Keys · Explicit CORS\nShort-lived SigV4 URLs")]
        Brevo["Brevo TLS SMTP\n(Port 587 · STARTTLS)"]
    end

    subgraph SelfHosted["Full-Scan Hosting Option (Local / compose.prod.yaml)"]
        AV[("Private ClamAV 1.5.5\nclamd + FreshClam\nzINSTREAM :3310")]
    end

    Browser -->|"SPA Routes, Auth, Metadata, Search"| FE
    FE -->|"Same-origin /api/* proxy"| BE
    Browser -->|"Direct Signed GET / PUT\n(no cookies, no CSRF)"| B2
    Cron -->|"Bearer CRON_SECRET"| BE
    BE -->|"ACID Tx, Row/Advisory Locks,\nRate Limits & Job Leases"| Neon
    BE -->|"S3 API & Local URL Signer"| B2
    BE -->|"Verification, Reset & Alert Emails"| Brevo
    BE -.->|"Enabled when private scanner\nis co-located"| AV
```

### Upload Validation & Quarantine Flow

Whenever a private ClamAV daemon is connected (local Docker Compose or `compose.prod.yaml`), every upload path passes through the same fail-closed pipeline before any byte is exposed:

```mermaid
sequenceDiagram
    actor User
    participant API as Spring Boot API
    participant DB as PostgreSQL
    participant S3 as Object Storage (S3)
    participant AV as ClamAV 1.5.5

    User->>API: Initiate upload (name, size, SHA-256, Idempotency-Key)
    API->>API: Sanitize filename, allow-list & MIME check
    API->>DB: Reserve full quota atomically (FOR NO KEY UPDATE)
    API-->>User: Presigned PUT URL(s) or streaming proxy target
    User->>S3: Stream bytes (Web Worker incremental SHA-256)
    User->>API: Complete upload
    API->>DB: Keep PENDING_SCAN & enqueue MALWARE_SCAN job
    API-->>User: 202 Accepted (quarantined — preview/download/share return 404)

    API->>S3: Worker reads object once into bounded ephemeral spool
    API->>API: Verify SHA-256, Tika magic, MP4/OOXML/image limits
    API->>AV: zVERSION freshness check + 64 KiB zINSTREAM frames
    alt CLEAN & fresh signatures & exact byte match
        API->>DB: Mark CLEAN, activate version, convert reservation -> ACTIVE
    else INFECTED / limit exceeded / retries exhausted
        API->>DB: Mark rejected -> PENDING_CLEANUP (hold quota)
        API->>S3: ObjectCleanupWorker deletes & confirms removal -> release quota once
    end
```

---

## Implemented vs. Public Deployment Availability

| Capability | Codebase Status | Live on `obstrix.vercel.app` |
| :--- | :---: | :---: |
| Registration, email verification (Brevo SMTP), login, password reset, admin approval | Implemented | **Live** *(tested)* |
| Optional TOTP 2FA (AES-256-GCM secrets, recovery codes, local QR) & device/session management | Implemented | **Live** |
| Security alerts, notification center, distributed PostgreSQL rate limiting | Implemented | **Live** |
| My Files, nested folders, Starred, Recent, Pinned, Quick Access, `pg_trgm` global search | Implemented | **Live** |
| Previews & downloads of already-verified `CLEAN` files from private B2 (incl. HTTP `206` MP4) | Implemented | **Live** |
| Anonymous public share links (`/s/:token`) & private sharing (`VIEWER` / `DOWNLOADER`) | Implemented | **Live** |
| File/folder rename, move, copy (existing `CLEAN` objects), Recycle Bin, Admin Console | Implemented | **Live** |
| Browser-local `10 MB` interactive guest demo (`/demo`) | Implemented | **Live** |
| New cloud file uploads, new versions, multipart transfers, Editor cloud uploads | Implemented | **Paused (`503 SCANNER_UNAVAILABLE`)** — requires private ClamAV |
| Malware quarantine scanning with ClamAV `1.5.5` + FreshClam | Implemented | **Local / `compose.prod.yaml` only** |
| Automated background workers (always-on polling) | Implemented | **Scale-to-zero via daily Vercel Cron (`0 3 * * *`)** |

---

## Engineering Highlights

| Concern | Implementation | Why It Matters |
| :--- | :--- | :--- |
| **Atomic quota reservations** | Pessimistic row locks (`FOR NO KEY UPDATE`) on `storage_quotas`; disjoint 5-bucket accounting (`committed`, `historical`, `reserved`, `pending_cleanup`, `available`). | Prevents over-allocation races without holding DB transactions during network I/O. |
| **DB / object-storage consistency** | External S3 and ClamAV calls execute outside DB transactions via explicit states (`PENDING_CREATION` → `PENDING_SCAN` → `ACTIVE` → `PENDING_CLEANUP`); quota releases only after confirmed physical deletion. | Survives partial failures and crashes without orphaned storage or leaked quota. |
| **Idempotency & retries** | `Idempotency-Key` + `request_fingerprint` hashing on uploads and share redemptions; unique object keys on retried copy jobs. | Safely handles network interruptions and duplicate submissions. |
| **SHA-256 integrity** | Incremental browser Web Worker hashing (`@noble/hashes`) matched against streaming server-side verification prior to activation. | Detects silent corruption, truncated parts, or swapped bytes before exposure. |
| **Bounded single-read spooling** | `VerifiedObjectSpool` (`64 MiB`/file, `256 MiB` global cap, POSIX `rw-------`, identity-bound cleanup) lets SHA-256, deep validation, and ClamAV share **1 remote GET**. | Cuts redundant S3 reads (`3 → 1` for DOCX/images; `2 → 1` for PDF/TXT/MP4). |
| **Malware quarantine & fail-closed uploads** | ClamAV `1.5.5` (`zINSTREAM`, FreshClam updates, `72h` max signature age) fails closed on outages/stale signatures; `UploadAvailabilityGuard` returns `503 SCANNER_UNAVAILABLE` when `MALWARE_SCAN_RESTRICTED_MODE=true`. | Never exposes unscanned or quarantined bytes, even on restricted hosting tiers. |
| **Worker leases & fencing tokens** | PostgreSQL `background_jobs` with `FOR UPDATE SKIP LOCKED`, atomic `UPDATE ... RETURNING` claims, expiring leases, and monotonic fencing tokens. | Safe concurrent processing without Kafka or Redis overhead. |
| **Cross-table advisory locks** | `pg_advisory_xact_lock` serializes concurrent file-vs-folder name collisions in the same directory and enforces pinned-folder caps. | Separate unique indexes on `files` and `folders` cannot prevent cross-table duplicates. |
| **Versioning & optimistic locking** | Up to `5` retained immutable versions; `ETag` / `If-Match` returns `412 Precondition Failed` on concurrent edits. | Eliminates lost updates across tabs or collaborating users. |
| **Role-based collaboration** | Separate `resource_shares` (`VIEWER`, `DOWNLOADER`, `EDITOR`) with dynamic folder inheritance, private-ancestor redaction, `FOR SHARE` finalization guards, and owner-charged quotas (`409 SHARED_STORAGE_FULL`). | Revoking or downgrading access immediately blocks in-flight operations. |
| **Distributed rate limiting** | Interchangeable `RateLimiter` port backed by PostgreSQL (atomic rolling windows & token buckets, `clock_timestamp()`, `REQUIRES_NEW` isolation, HMAC-SHA256 privacy-preserving keys, fail-closed `503`). | Consistent across multiple instances while keeping a Redis adapter swappable. |
| **Edge proxy & IP security** | Explicit opt-in `VERCEL_PROXY_MODE` validates rightmost IP literals from Vercel-managed `x-vercel-forwarded-for` / `x-real-ip` (ignored by default elsewhere); IPv4 masked to `/24`, IPv6 to `/48`. | Preserves per-IP rate limiting and privacy without wildcard proxy trust. |
| **Presigned URL & share security** | Short-lived SigV4 URLs (`≤ 5 min` GET, `≤ 15 min` PUT part), isolated `storageClient` (`withCredentials: false`), Argon2id share passwords, hashed tokens, and `/s/REDACTED` log redaction. | Prevents cookie/credential leakage and keeps share tokens out of logs. |

---

## Technology Stack

| Layer | Technologies |
| :--- | :--- |
| **Backend** | Java `21` LTS (Eclipse Temurin), Spring Boot `4.2.1`, Spring Security, Spring Session JDBC, Spring Data JPA, Flyway, AWS SDK for Java v2 `2.61.4` (`s3`, `apache5-client`), BouncyCastle `1.87` (Argon2id), Apache Tika Core `4.3.0`, `java-otp` `1.0.0`, `uap-java` `1.6.1` |
| **Frontend** | React `19.3.1`, TypeScript `5.9.3`, Vite `8.4.4`, Tailwind CSS `4.3.5`, Radix UI primitives, TanStack Query `5.108.9`, Axios `1.22.0`, Recharts `3.11.3`, `@noble/hashes` `2.5.1`, `pdfjs-dist` `6.5.438`, `jszip` `3.10.2`, `qrcode` `1.5.4`, Sonner `2.0.8`, Lucide React `1.94.0` |
| **Data & Security** | PostgreSQL `17.12-alpine` (dev) / `18` (Neon cloud), SeaweedFS `4.58` / Backblaze B2, ClamAV `1.5.5-debian-unprivileged`, Brevo TLS SMTP (prod) / Mailpit `v1.35.1` (dev) |
| **Deployment & Proxy** | Vercel (separate frontend SPA + backend Container Runtime projects), Docker Compose (`compose.yaml`, `compose.deploy.yaml`, `compose.https.yaml`, `compose.prod.yaml`, `compose.demo.yaml`), `nginx/nginx-unprivileged:1.30.9-alpine` |
| **Testing** | JUnit Jupiter, Mockito, Testcontainers `2.0.5` (PostgreSQL + SeaweedFS), Playwright Chromium |

---

## Repository Structure

```text
storage-service/
├── backend/                     # Spring Boot 4 / Java 21 modular monolith
│   ├── src/main/java/           # 30 controllers, domain services, storage & ClamAV adapters
│   ├── src/main/resources/      # application*.yml profiles & Flyway V1–V30 migrations
│   ├── src/test/java/           # 90 unit & Testcontainers integration test files
│   ├── Dockerfile               # Multi-stage Temurin 21 build -> non-root UID 10001 runtime
│   ├── vercel.json              # Backend project config (headers + daily maintenance cron)
│   └── pom.xml / mvnw(.cmd)
├── frontend/                    # React 19 + Vite + TypeScript SPA
│   ├── src/features/            # auth, files, uploads, preview, search, shares, collaboration, guest, admin
│   ├── nginx/                   # Self-hosted SPA + streaming /api proxy templates
│   ├── vercel.json              # Full-stack frontend config (/api/* rewrite -> obstrix-api)
│   ├── vercel.demo.json         # Optional standalone /demo-only Vercel template
│   └── Dockerfile
├── infra/nginx/                 # Production HTTPS & demo Nginx templates
├── scripts/
│   ├── dev/                     # Local Windows PowerShell launchers (start-all, status, stop-all)
│   └── cloud/                   # Neon migration-only runner, admin bootstrap, cloud-hybrid backend
├── docs/                        # Requirements, capacity, HLD (01–05), DB, LLD, API, deployment
│   └── assets/                  # Logo SVG and product screenshots
├── compose*.yaml                # dev, deploy, https, prod (Neon+B2+ClamAV), and demo stacks
├── .env*.example                # Sanitized environment templates (no secrets committed)
└── LICENSE                      # MIT License
```

---

## Local Development

### Prerequisites

- **Docker Desktop** (Linux containers / WSL 2 on Windows)
- **Eclipse Temurin JDK 21** (`%LOCALAPPDATA%\Programs\Java\temurin-21` on Windows)
- **Node.js 24+** & npm

### Quick Start (Full Local Stack with Live ClamAV)

```powershell
# 1. Copy sanitized template (ignored by Git — never commit real credentials)
Copy-Item .env.example .env

# 2. Populate fresh random secrets for POSTGRES_PASSWORD, S3_ACCESS_KEY, S3_SECRET_KEY,
#    MFA_ENCRYPTION_KEY (32-byte Base64), and RATE_LIMIT_HMAC_SECRET (32-byte Base64)

# 3. Start Postgres, SeaweedFS, ClamAV, Mailpit, Spring Boot (:8081), and Vite (:5174)
.\scripts\dev\start-all.ps1
.\scripts\dev\status.ps1               # Inspect health, ports, and RAM usage
.\scripts\dev\stop-all.ps1 -KeepInfra  # Stop app processes only for fast restarts
```

| Environment | Frontend / Edge | Backend API | PostgreSQL | Object Storage | ClamAV | Email |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Local Dev** (`compose.yaml`) | `http://localhost:5174` | `http://127.0.0.1:8081` | `127.0.0.1:5442` | `http://127.0.0.1:9333` | `127.0.0.1:3310` | Mailpit (`:8025`) |
| **Cloud-Hybrid** (`-Cloud`) | `http://localhost:5174` | `http://127.0.0.1:8081` | Neon (`verify-full`) | Backblaze B2 | `127.0.0.1:3310` | Mailpit (`:8025`) |
| **Live Vercel** | `https://obstrix.vercel.app` | `https://obstrix-api.vercel.app` | Neon (`verify-full`) | Backblaze B2 | Restricted (`503`) | Brevo TLS SMTP |
| **Self-Hosted** (`compose.prod.yaml`) | Nginx `:80` / `:443` | *(internal only)* | Neon (`verify-full`) | Backblaze B2 | *(internal only)* | External TLS SMTP |

### Running Tests

```powershell
# Backend (JDK 21 + Docker required for Testcontainers)
cd backend
.\mvnw.cmd -B verify

# Frontend
cd frontend
npm run typecheck
npm run lint
npm run build
```

---

## Security & Privacy Summary

- **Upload defense-in-depth:** filename sanitization, extension allow-list, byte-only Tika magic, MP4 `ftyp` check, inline NUL detection, bounded OOXML validation (blocks macros, zip-slip, XXE, zip bombs), header-only image dimension limits, and fail-closed ClamAV quarantine.
- **Hardened authentication:** Argon2id password hashing, email-first verification (`#token=` fragment links), optional RFC 6238 TOTP MFA (AES-256-GCM secrets), Spring Session JDBC (`HttpOnly; SameSite=Lax; Secure`), CSRF token rotation, and PostgreSQL distributed rate limiting.
- **Fail-closed production startup:** `ProductionConfigurationValidator` (`@Profile("prod")`) refuses insecure defaults (HTTP URLs, Mailpit SMTP, disabled scanning, wildcard proxy/CORS rules, missing `CRON_SECRET` when workers are disabled).
- **Zero-trust storage & headers:** private bucket with UUID keys, short-lived SigV4 URLs, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, strict CSP (`connect-src 'self' https://*.backblazeb2.com`), and `/actuator/*` restricted internally.

---

## Known Limitations

- **Cloud uploads paused on Vercel Hobby:** Running private `clamav` (`~991 MiB` idle RAM, raw TCP `3310`, persistent volume) exceeds Vercel Hobby Container Runtime constraints, so new cloud uploads safely return `503 SCANNER_UNAVAILABLE` until a private scanner host or `≥4 GB` Docker host (`compose.prod.yaml`) is attached.
- **Daily cron cadence on Vercel Hobby:** Scheduled maintenance (`GET /api/internal/maintenance`) runs once per day (`0 3 * * *`).
- **Previously issued presigned URLs:** Short-lived S3 GET URLs stay valid until natural expiry (`≤ 5 min`); logout, revocation, suspension, and deletion immediately block all new sessions, links, and signing.
- **Single-node self-hosted topology:** `compose.prod.yaml` is single-host without multi-region HA failover; CI/CD pipelines and automated off-host backups are not yet configured.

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
| [04-database-design.md](docs/04-database-design.md) | PostgreSQL schema design, constraints, and indexing (`V1`–`V30`) |
| [05-low-level-design.md](docs/05-low-level-design.md) | Package structure, interfaces, validation & quarantine LLD |
| [06-api-contracts.md](docs/06-api-contracts.md) | REST API contracts, RFC 9457 errors, idempotency |
| [07-deployment.md](docs/07-deployment.md) | Live Vercel two-project setup, Docker Compose, Nginx & `compose.prod.yaml` guide |

---

## License

This project is licensed under the MIT License. See [LICENSE](LICENSE) for details.
