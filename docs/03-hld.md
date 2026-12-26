# High-Level Design (HLD) — OBSTRIX

> **Document Status:** Architecture Reference — **Implemented & Live on Vercel** (two separate projects: `https://obstrix.vercel.app` + `https://obstrix-api.vercel.app` with Neon PostgreSQL, private Backblaze B2, and Brevo SMTP; ClamAV-scanned cloud uploads run locally / via `compose.prod.yaml`).
> **Inputs:** [Requirements](01-requirements.md) · [Capacity Estimation](02-capacity-estimation.md)
> **Scope:** Part 01 — Overall architecture, system boundaries, module responsibilities, data ownership, durable workflows, control/data plane separation, and finalized decisions (`RD-01`–`RD-05`). Database schemas, REST API contracts, Java interfaces, and LLD/class diagrams remain excluded.

## HLD Documentation Index

| Document | Scope | Diagrams |
| --- | --- | ---: |
| **Part 01 — Architecture Overview** *(this document)* | System context, C4 containers, modules, data ownership, durable jobs, decisions | `4` |
| [Part 02 — Core File Flows](hld/01-core-file-flows.md) | Simple upload, streaming, downloads, listing, failures `F-01`–`F-14`, recovery, idempotency, consistency | `4` |
| [Part 03 — Multipart & Resumable Uploads](hld/02-multipart-uploads.md) | Initiation, proxied/direct parts, resume, completion manifest, state machine, retries, compatibility checklist | `6` |
| [Part 04 — Security, Auth & Sharing](hld/03-security-sharing.md) | Spring Session JDBC, Argon2id, ownership authz, revocable sharing links, account recovery, OWASP controls | `2` |
| [Part 05 — File Lifecycle, Versioning & Quotas](hld/04-file-lifecycle.md) | Lifecycle states, `V1`–`V6` versioning, `7d` recycle bin, quota accounting, locking, durable purge/cleanup | `3` |
| [Part 06 — Reliability, Scalability & Deployment](hld/05-reliability-deployment.md) | Topologies, fault tolerance, scaling triggers, observability, backups (RPO/RTO), testing strategy, HLD review | `1` |

**Contents (Part 01):** [1. Overview](#1-architecture-overview) · [2. Drivers](#2-architectural-drivers) · [3. Style Selection](#3-architecture-style-selection) · [4. Context Diagram](#4-system-context-diagram) · [5. Container Architecture](#5-container-level-architecture-c4-inspired) · [6. Backend Modules](#6-backend-module-architecture) · [7. Data Ownership](#7-data-ownership-multipart-state--reconciliation) · [8. Durable Workflows](#8-durable-workflows--delivery-semantics) · [9. Control & Data Plane](#9-control-plane-and-data-plane) · [10. Decisions](#10-key-architectural-decisions--finalized-rd-01rd-05) · [11. Validation & Risks](#11-validation-summary--remaining-risks)

---

## 1. Architecture Overview

**OBSTRIX** is an independent, full-stack, S3-inspired object storage application built as a **modular monolith** in a single monorepo (`storage-service`).

- **System purpose:** Provide private, authenticated, quota-enforced file storage with streaming transfers, versioning, resumable multipart uploads, revocable sharing, checksum verification, multi-layer content validation (Apache Tika Core, bounded OOXML, image dimensions), ClamAV `1.5.5` malware quarantine scanning, and durable failure recovery.
- **Architectural style:** Single deployable Spring Boot `4.2.1` backend organized into cohesive feature packages (`identity`, `quota`, `file`, `upload`, `sharing`, `scanning`, `activity`, `admin`, `job`, `maintenance`, `storage`, `common`), paired with a React `19.3.1` SPA behind a Vite dev proxy (local) or unprivileged Nginx reverse proxy (deploy/demo), PostgreSQL `17.12` (`V1`–`V16`), SeaweedFS `4.58`, isolated ClamAV `1.5.5`, and local Mailpit `v1.35.1` SMTP capture.
- **System boundary:** Our application owns authentication, authorization, metadata, quotas, sharing rules, lifecycle states, **local pre-signed URL generation**, and durable workflow coordination. The object storage engine owns physical byte persistence, physical parts, and validation/execution of signed S3 requests.
- **Metadata vs. physical content:** PostgreSQL holds structured, transactional state. Object storage holds binary payloads addressed strictly by internal generated identifiers — never by user-provided filenames.
- **Primary architectural goals:** Correctness under concurrency, low memory usage via streaming, explicit eventual consistency between database and storage, strict per-user isolation, vendor portability through a `StorageProvider` abstraction, and operational simplicity for local and budget single-node deployment.

---

## 2. Architectural Drivers

| Driver | Source (Requirements / Capacity) | Architectural Impact |
| --- | --- | --- |
| **Large file transfers** | `FR-03`, `FR-12`; `10` × `1 GiB` uploads ≈ `10 GiB` buffered vs. `~40 MiB` streamed | Streaming I/O is mandatory; never buffer full files in JVM heap or hold DB transactions open during storage transfers |
| **Storage growth & finite disk** | `FR-25`; Scen. A `66.09 GiB` (`1×`/yr), Scen. B `32.27 TiB` (`1×`/yr) | Separate metadata from object bytes; configurable per-user quotas protect finite VPS SSDs |
| **Bandwidth consumption** | Scen. B: `20.45 TB/mo` combined (`4.72` in / `15.73` out); proxying hits `631 Mbps` aggregate peak | Separate control plane from data plane; direct multipart + pre-signed downloads cut app-server traffic by `81.6%` |
| **File integrity** | `FR-16`, `FR-24`; multipart ETags ≠ SHA-256 | Inline SHA-256 during proxied streaming; `Pending Verification` background streaming check for future direct uploads |
| **Data consistency & durability** | `NFR-04`, `NFR-06`, `FR-10`, `FR-28` | No 2PC across DB and S3; use PostgreSQL-backed durable jobs (at-least-once, idempotent handlers) and strict absence semantics |
| **Concurrent operations** | `FR-18`, `FR-25`, `FR-27`; Little's Law peak `~104` slow uploads (`W=60s`) | Atomic quota reservations, conflict rejection on concurrent version edits, DB connections released before streaming |
| **Limited budget** | `NFR-12`; Scen. A `0.033` peak HTTP RPS, `~27 MiB` DB | Avoid microservices, message brokers, Redis, Kubernetes, or Elasticsearch; run modular monolith + Docker Compose |
| **Storage portability** | `NFR-08`; SeaweedFS pending test | Isolate AWS SDK for Java v2 (`S3Client` + `S3Presigner`) inside `Storage Integration` so SeaweedFS/RustFS/AWS S3 stay swappable |
| **Security & access control** | `FR-01`, `FR-02`, `FR-19`–`FR-21`, `NFR-05` | Same-origin Nginx reverse proxy for server-side session cookies + CSRF; private internal DB/admin ports; distinct app share links vs. short-lived pre-signed URLs |

---

## 3. Architecture Style Selection

| Criterion | Traditional Layered Monolith | **Modular Monolith *(Selected)*** | Microservices |
| --- | --- | --- | --- |
| **Complexity** | Low initially, degrades quickly | **Low–Moderate** (clear module boundaries) | High (network, discovery, distributed tracing) |
| **Development cost** | Low initially | **Low** (single build, shared runtime) | High (multi-pipeline/contract overhead) |
| **Deployment** | Simple (1 artifact) | **Simple** (1 backend artifact via Docker Compose) | Complex (orchestration, independent rollouts) |
| **Maintainability** | Weak (tight cross-layer coupling) | **Strong** (cohesive modules, strict DAG) | Strong *only* with dedicated teams |
| **Transaction management** | Simple local ACID | **Simple local ACID** inside PostgreSQL | Hard (sagas / eventual consistency everywhere) |
| **Scalability** | Single-unit scaling | **Stateless horizontal scaling possible** once media path is externalized | Fine-grained scaling (unneeded at `0.033–16.7` peak HTTP RPS) |
| **Testing** | Fast unit, tangled integration | **Fast unit + clean module/container integration** | Heavy contract + multi-service integration |
| **Operational overhead** | Minimal | **Minimal** (fits 1 developer & small VPS) | High (unjustified for portfolio budget) |

**Justification:** At Scenario A (`0.033` peak HTTP RPS, `~27 MiB` DB) and even Scenario B (`16.7` peak HTTP RPS, `~13.1 GiB` DB), request concurrency does not justify microservices. A modular monolith keeps PostgreSQL transactions simple (including atomic state + durable job persistence), runs on a `16 GiB` laptop and small VPS, and stays extractable later.

**Triggers for Future Service Extraction:** Verification/cleanup workers saturating CPU/NIC on API nodes even after direct transfers are enabled, independent team ownership, or measured need to scale background verification independently from web API nodes.

---

## 4. System Context Diagram

```mermaid
flowchart LR
    user["End User (Browser)"]
    recipient["Sharing Link Recipient (Browser)"]

    subgraph boundary["System Boundary — OBSTRIX"]
        platform["OBSTRIX Application (Web UI, Backend API, Local URL Signer, Metadata Store, Malware Scanner)"]
    end

    storage["S3-Compatible Object Storage (SeaweedFS Candidate — Validates Signed Requests)"]
    email["Email Delivery Provider (Pending Selection — Account Recovery Tokens)"]

    user -->|"HTTPS: Manage, upload & download files"| platform
    recipient -->|"HTTPS: Download via revocable share link"| platform
    platform -->|"S3 API (HTTP/HTTPS): Store, read, delete & verify bytes"| storage
    user -.->|"Future Phase 3+: Direct transfer via app-signed URL"| storage
    platform -.->|"Future: Send 15-min single-use recovery token"| email
```

- **Inside boundary:** UI, auth/sessions, authorization, metadata persistence, quota accounting, **local cryptographic signing of pre-signed URLs** (no storage call required), lifecycle orchestration, and durable background workers.
- **Outside boundary:** The S3-compatible object storage engine (validates signed requests and persists bytes/parts) and the future external email delivery provider (selection pending; **not** implemented yet).

---

## 5. Container-Level Architecture (C4-Inspired)

> **Terminology note:** A C4 **container** is an independently runnable architectural unit — **not** necessarily a Docker container.

```mermaid
flowchart TB
    browser["React 19 SPA (Runs in User Browser)"]
    nginx["Nginx Reverse Proxy (Production Same-Origin Edge + TLS)"]
    app["Spring Boot 4.x Modular Monolith (API + Local S3Presigner + Durable Job Runner)"]
    pg[("PostgreSQL 17 (Private Network — Metadata, Sessions, Durable Jobs)")]
    s3[("S3-Compatible Object Storage (Internal API; Controlled HTTPS Endpoint Later)")]

    browser -->|"HTTPS: Static SPA & /api/* (same origin)"| nginx
    nginx -->|"HTTP: Proxied API & control requests"| app
    nginx -->|"HTTP: Proxied file transfers (Phase 1-2)"| app
    app -->|"JDBC/TCP: Metadata, sessions & durable jobs"| pg
    app -->|"S3 API (HTTP): Stream bytes, delete & verify"| s3
    browser -.->|"HTTPS: Direct pre-signed GET/PUT (Phase 3+)"| s3
```

### Deployment Boundaries (`RD-01` Finalized)

| Environment / Container | Deployment Model | Public Exposure | Protocol & Notes |
| --- | --- | --- | --- |
| **React 19 SPA** | Prod: static build served by Nginx. Local dev: Vite dev server with HMR proxying API calls to Spring Boot | Indirect via Nginx (prod) | HTTPS same-origin (prod); localhost HTTP (dev) |
| **Nginx Reverse Proxy** | Independent edge process in production *(optional locally)* | **Public** (`80/443`, TLS) | Serves static SPA and routes `/api/*` to Spring Boot; enforces size/timeout limits |
| **Spring Boot Application** | Independent JVM process | **Internal only** (behind Nginx) | Runs API, local `S3Presigner`, proxied streaming (Phase 1–2), and durable job runner |
| **PostgreSQL 17** | Independent DB process (persistent volume) | **Never public** | Private Docker/VPS network only; JDBC over TCP |
| **Object Storage (SeaweedFS candidate)** | Independent storage process (persistent volume) | Admin/master/filer UIs **never public**. S3 endpoint internal in Phase 1–2; controlled HTTPS endpoint exposed **only** when Phase 3+ direct transfers ship | Must match scheme & `Host` signed by `S3Presigner`, plus strict CORS rules for browser uploads |

**Path Distinction:**
- **API / control path:** Browser → Nginx → Spring Boot → PostgreSQL (same-origin session cookie + CSRF).
- **Proxied transfer path (Phase 1–2):** Browser → Nginx → Spring Boot → Object Storage (see [Part 02](hld/01-core-file-flows.md)).
- **Future direct transfer path (Phase 3+):** Browser receives a URL signed **locally** by Spring Boot (`S3Presigner`, zero call to storage), then transfers bytes directly to/from a browser-accessible HTTPS storage endpoint (see [Part 03](hld/02-multipart-uploads.md)).

---

## 6. Backend Module Architecture

### Grouping & Background Inversion

- **Grouped:** `File Management` + `Version Management` → **`File & Version Management`** (a logical file governs its active version pointer, `5`-version cap, restore-as-new-version flow, active-only duplicate check, and `7`-day recycle bin; avoids File↔Version cycles).
- **Clean background boundary (no God module):** **`Background Job Infrastructure`** owns **only** scheduling, durable job persistence/claiming, retry backoff, failure tracking, and restart recovery — **zero** domain business logic and **zero** compile-time dependencies on business modules. Each business module owns its own idempotent job handlers and registers them with the runner while persisting durable job records inside the same local PostgreSQL transaction as its state change.

### Module Responsibilities

| Module | Primary Responsibility | Owned Business Concepts | Direct Dependencies | Outside Its Boundary | Key Failure Considerations |
| --- | --- | --- | --- | --- | --- |
| **`Identity & Access`** | Registration, login/logout, server-side sessions, account disable & `7d` email-verified recovery (`15-min` single-use token) | User account, session state, account status, recovery token | `Background Job Infrastructure` | File metadata, link/upload business rules, storage calls, email provider impl | Brute-force attempts, disabled-account races, expired/reused recovery tokens |
| **`Storage Integration`** | `StorageProvider` port, AWS SDK v2 `S3Client` + local `S3Presigner` adapter; error-outcome classification (`RD-05`) | Internal object keys, streaming I/O, multipart ops, local URL signing, failure classification | *None* | Ownership, quotas, DB metadata, URL-renewal authorization | Timeouts, unknown outcomes, transient errors, SeaweedFS quirks |
| **`Background Job Infrastructure`** | Scheduling, durable PostgreSQL job storage, atomic claiming/leases, retry coordination, failure tracking, restart recovery | Job record, lease/attempt state, backoff schedule | *None* | Domain rules (SHA-256 verification policy, deletion rules, quota release) | Crash mid-job, duplicate/at-least-once delivery, stuck leases |
| **`Quota Management`** | Configurable quota policy, atomic reservations, single-release accounting | User quota, committed bytes, pending-cleanup bytes, active reservation | `Identity & Access` | File content, physical object deletion, streaming | Concurrent oversubscription, double-release on retried cleanup |
| **`File & Version Management`** | Logical files, metadata, search/sort/pagination, duplicates, versioning (`5` visible), restore-as-new-version, recycle bin, permanent delete + domain cleanup/pruning handlers | Logical file UUID, active/superseded/recycle-bin/pending-cleanup versions, suffix resolution | `Identity & Access`, `Quota Management`, `Storage Integration`, `Background Job Infrastructure` | Chunked upload tracking, sharing links, job runner mechanics | Concurrent version edits, swap failure (`5→6→5`), delete during download |
| **`Upload Management`** | Upload initiation, streaming simple & multipart transfers, resume/cancel/retry, idempotent finalization, pre-signed URL signing/renewal + verification/expiry/orphan handlers | Upload session, completion manifest (part numbers & ETags), `Pending Verification`, expiry state | `Identity & Access`, `Quota Management`, `File & Version Management`, `Storage Integration`, `Background Job Infrastructure` | Long-term file listing, sharing links, job runner mechanics | Disconnects, duplicate finalization, late pre-signed completion after account deletion |
| **`Sharing`** | Revocable application sharing links (`1h`/`24h`/`7d`), link validation, revocation handler, download authorization | Sharing link token, expiry, revocation status | `Identity & Access`, `File & Version Management`, `Storage Integration`, `Background Job Infrastructure` | Upload flows, quota accounting, raw storage credentials | Revoked/expired link access, per-IP/per-link abuse |

> **Why every dependency is necessary:** `Storage Integration` and `Background Job Infrastructure` sit at the base with zero internal deps so any module can perform storage operations or enqueue/handle durable jobs without creating cycles. `Identity & Access` depends only on `Background Job Infrastructure` to record durable account-deletion work atomically when disabling an account; downstream modules (`Sharing`, `Upload Management`, `File & Version Management`) own and execute their respective revocation/cancellation/purge handlers asynchronously — **zero circular dependencies**.

### Module Dependency Diagram (Strict Acyclic DAG)

```mermaid
flowchart TD
    upload["Upload Management (+ Verify / Expiry / Orphan Handlers)"]
    sharing["Sharing (+ Link Revocation Handler)"]
    files["File and Version Management (+ Cleanup / Pruning Handlers)"]
    quota["Quota Management"]
    identity["Identity and Access (+ Account Deletion Enqueue)"]
    jobs["Background Job Infrastructure (Scheduling, Claiming, Retries)"]
    storage["Storage Integration (S3Client + Local S3Presigner)"]

    upload --> files
    upload --> quota
    upload --> identity
    upload --> storage
    upload --> jobs

    sharing --> files
    sharing --> identity
    sharing --> storage
    sharing --> jobs

    files --> quota
    files --> identity
    files --> storage
    files --> jobs

    quota --> identity
    identity --> jobs
```

---

## 7. Data Ownership, Multipart State & Reconciliation

| Concept | Authoritative Store | Notes |
| --- | --- | --- |
| User identity, sessions, account status & recovery tokens | **PostgreSQL** | Transactional uniqueness, instant invalidation |
| Logical file metadata (UUID, name, type, owner, timestamps) | **PostgreSQL** | Queryable, indexed, ACID ownership rules |
| File versions & visibility states | **PostgreSQL** | Enforces `5`-version cap & conflict checks |
| **Application upload sessions & expected file metadata** | **PostgreSQL** | Expected size, checksum, duplicate choice, expiry |
| **Completion manifest (recorded part numbers & ETags)** | **PostgreSQL** | Authoritative ordered manifest verified against provider `ListParts` |
| **Application lifecycle & visibility states** | **PostgreSQL** | `Pending Verification`, `Active`, `Pending Physical Cleanup`, recycle bin |
| Storage usage & quota reservations | **PostgreSQL** | Atomic check-and-reserve; single-release accounting |
| Sharing permissions & link revocation | **PostgreSQL** | Immediate revocation independent of storage URL TTLs |
| Durable job queue & cleanup/verification tracking | **PostgreSQL** | Survives restarts; tracks attempts & retry schedule |
| **Physical uploaded parts** | **Object Storage** | Raw chunk bytes before multipart completion |
| **Actual object bytes** | **Object Storage** | Immutable payloads addressed by internal keys |
| **Physical object existence** | **Object Storage** | Ground truth for deletion/absence (`RD-05`) |

- **Temporary divergence & reconciliation:** Recorded PostgreSQL state can temporarily differ from physical object storage during crashes, retries, or late direct-upload requests. Periodic reconciliation detects unreferenced/expired parts and retries incomplete cleanups safely.
- **Strict absence rule:** Never treat a storage timeout, connection error, or permission error as confirmed object absence.
- **No cross-store transaction:** PostgreSQL transactions never cover S3 operations — and DB transactions must **never** be held open during external object storage transfers.

---

## 8. Durable Workflows & Delivery Semantics

All crash-sensitive workflows use **PostgreSQL-backed durable work records** rather than in-memory-only events (no message broker introduced):

- Account deletion cleanup (downstream link revocation, upload cancellation, `7d` purge)
- Expired multipart upload cleanup (`24h` inactivity)
- Background object SHA-256 verification (`Pending Verification`)
- Failed physical deletion retries (`Pending Physical Cleanup`)
- Orphaned object reconciliation
- Displaced version pruning cleanup (beyond `5` visible versions)

**Core Guarantees:**
- **Atomic enqueue:** Where applicable, persist the business state transition and its durable work record inside the **same local PostgreSQL transaction**.
- **At-least-once execution:** Workers may retry or re-claim a job after crashes or lease expiry. The system explicitly does **not** claim exactly-once execution.
- **Idempotent handlers:** Every handler must tolerate duplicate runs safely (e.g., releasing quota **at most once**, tolerating already-deleted objects, ignoring already-revoked links).
- **Short DB transactions:** Claim job → commit/release DB connection → execute external S3 call → open short DB transaction to record outcome.

---

## 9. Control Plane and Data Plane

- **Control plane:** Authentication, ownership checks, metadata CRUD, atomic quota decisions, upload coordination, sharing permissions, and **local pre-signed URL generation (`S3Presigner`)**. Small payloads, low RPS, PostgreSQL-backed.
- **Data plane:** Actual file bytes — simple uploads, downloads, multipart chunk transfers, and background SHA-256 verification reads. High bandwidth, streaming-only, validated and executed by object storage.

```mermaid
flowchart LR
    subgraph p1["Phase 1-2: Proxied Data Plane"]
        c1["Browser"] -->|"Control + File Bytes"| app1["Spring Boot"]
        app1 -->|"Metadata + Jobs"| db1[("PostgreSQL")]
        app1 -->|"Streamed Bytes"| s31[("Object Storage")]
    end

    subgraph p2["Phase 3+: Separated Control and Data Planes"]
        c2["Browser"] -->|"Control Plane + Request Signed URL"| app2["Spring Boot (Local S3Presigner)"]
        app2 -->|"Metadata + Durable Jobs"| db2[("PostgreSQL")]
        c2 -.->|"Data Plane: Signed HTTPS PUT/GET"| s32[("Object Storage (Validates Signature)")]
        app2 -.->|"Async SHA-256 Verify Read-Back"| s32
    end
```

**Evolution:** Proxying keeps Phase 1–2 simpler (inline SHA-256, single edge origin). Separating planes in Phase 3+ eliminates double-hop traffic (`-81.6%` aggregate peak app-server traffic with direct multipart + pre-signed downloads in Scenario B), requiring a browser-accessible HTTPS storage endpoint matching the signed URL's `Host` and scheme.

---

## 10. Key Architectural Decisions & Finalized `RD-01`–`RD-05`

| Decision | Problem | Selected Approach | Alternatives | Reasoning & Trade-offs | Reconsideration Trigger |
| --- | --- | --- | --- | --- | --- |
| **Modular monolith** | Clean boundaries without distributed overhead | `7`-module Spring Boot app | Layered monolith; microservices | Fits `0.033–16.7` peak HTTP RPS; local ACID; shared deploy domain | Worker CPU/NIC contention or multi-team scale |
| **PostgreSQL 17** | Transactional metadata & durable jobs | PostgreSQL 17 + Flyway | NoSQL; external queue | ACID quotas, versioning & job enqueue; vertical write limit eventually | Extreme job/metadata write QPS |
| **External object storage** | Store bytes outside DB | S3-compatible (SeaweedFS candidate, *unverified*) | DB BLOBs; local FS | Keeps DB tiny; multipart & pre-signed support; requires compatibility testing | Fails compatibility suite (evaluate RustFS / AWS S3) |
| **Storage abstraction** | Avoid lock-in & isolate SDK | `StorageProvider` + AWS SDK v2 (`S3Client` + `S3Presigner`) | Raw SDK in services | Dependency Inversion, clean mocking, one swap point | Low cost, permanent |
| **Streaming I/O** | Prevent OOM on large files | Stream bytes; release DB connections before I/O | `byte[]` buffering | `10` × `1 GiB` ≈ `40 MiB` vs. `10 GiB` heap | Always required |
| **Same-origin deployment (`RD-01`)** | Secure session cookies & CSRF | **Nginx reverse proxy** serving static SPA + `/api/*` | Separate Vercel origin + cross-site VPS API | Simplifies `HttpOnly`/`SameSite`/`Secure` cookies & CSRF; Vite dev server used locally only; internal DB/admin ports stay private | Global edge CDN needed for static assets |
| **Server-side sessions** | Instant logout/deletion invalidation | Spring Security sessions in PostgreSQL | Stateless JWTs | Immediate revocation; minor per-request DB lookup | Very high RPS or multi-region stateless auth |
| **TOTP Two-Factor Auth (Phase 07)** | Stronger account takeover defense | Optional RFC 6238 TOTP (`java-otp`) + AES-256-GCM secrets (user-bound AAD, `MFA_PREVIOUS_KEYS`) + single-use recovery codes + 5m session-bound challenges | SMS OTP; trusted-device bypass | Zero external SMS/QR dependencies; atomic DB replay prevention (`last_used_time_step`); key-loss requires recovery codes or operator reset | If WebAuthn/passkeys or org-enforced MFA are added |
| **Device & Session Mgmt (Phase 08)** | Remote session visibility & revocation | Companion `user_sessions` + `login_history_events` (`V18`) over Spring Session JDBC, opaque `public_session_id`, `uap-java` local parsing, trusted-proxy `/24`/`/48` IP masking | Altering Spring Session tables; external geolocation/fingerprinting | Zero raw session ID exposure, anti-resurrection check on every request, throttled `last_activity_at` writes; pre-issued signed URLs expire naturally (up to 5m) | If distributed session cache is ever warranted |
| **Distributed Rate Limiting (Phase 09)** | Multi-JVM throttling without Redis | PostgreSQL `rate_limit_windows` + `rate_limit_buckets` (`V19`) behind `RateLimiter` port, HMAC-SHA256 keys, `REQUIRES_NEW`, fail-closed `503` | In-memory-only counters; Redis Cluster now | Zero extra infrastructure, strict atomic SQL + DB clock, rollback isolation; higher per-op latency (~1–3 ms local) than in-memory Redis | Sustained high RPS (> few hundred limiter ops/s) contending on Postgres |
| **Account recovery (`RD-02`)** | Verified recovery within `7-day` window | **Verified email token** (single-use, **`15-min` TTL** distinct from `7-day` eligibility window) | Password-only; no recovery | Safe recovery without auto-restoring revoked links; email provider selection still pending (not implemented) | When choosing SMTP/email vendor |
| **Operational defaults (`RD-03`, `RD-04`)** | Prevent abuse & bound worker load | Multipart: `3` uploads/user, `4` parts/upload, `240` part-auth/min/user. Anon share: `30` DL-auth/min/IP, `60` meta/min/IP, `120` preview/min/IP, `10` unlock/min/IP + `20` unlock/15m/link. Verify worker: max `2` concurrent, `10-min` timeout/attempt, `3` backoff retries (never retry checksum mismatch) | Unbounded concurrency / flat global limits | Initial configurable planning defaults — validate & tune via simulated large-upload, throttling, and slow-storage tests | Measured 429 false positives or verification queue lag |
| **Advanced sharing (`Phase 19/19.1/19.2`, `V28` on Neon)** | Granular public sharing without metadata leaks or URL harvesting | Branded `/s/:token` UI (`noindex, nofollow`), Argon2id password hashed outside DB tx, `policy_revision`-versioned `HttpSession` grants (`<= min(15m, remaining)`), atomic `downloads_consumed`, `5m` idempotency replay cap (`share_download_redemptions`), compensating rollback on signing failure, `/s/REDACTED` log redaction | Plaintext token/password storage; reusable indefinite idempotency keys | Direct-only cloud downloads issue short-lived (`<= min(120s, remaining)`) SigV4 URLs — counts reflect **authorizations issued**, not guaranteed single physical downloads | If strictly single-use edge-proxied streaming is required at scale |
| **Storage failure semantics (`RD-05`)** | Prevent premature quota release on storage errors | `7`-outcome taxonomy (see below); release quota **only** on confirmed deletion or confirmed absence | Treat any error/404-like failure as deleted | Protects quota accuracy against timeouts/outages; requires provider-specific integration testing | Swapping storage provider |
| **Durable DB-backed jobs** | Survive crashes without a broker | PostgreSQL job table (at-least-once, idempotent) | In-memory events; Redis/Kafka | Zero extra infra; transactional enqueue; polling overhead at huge scale | High job throughput / sub-second dispatch |

### Storage Failure Semantics (`RD-05` — Architectural Contract)

| Outcome Class | Retryable? | Permits Quota Release? | System Action |
| --- | --- | --- | --- |
| **1. Successful operation** | No | **Yes** *(for delete ops)* | Record completion / transition lifecycle state |
| **2. Confirmed object absence** | No | **Yes** *(idempotently, once)* | Confirmed absent by provider-verified check; close cleanup & release quota once |
| **3. Access denied** | No | **No** | Alert/log config or credential error; halt blind retries |
| **4. Transient failure** | **Yes** (capped backoff) | **No** | Keep job pending; retry safely |
| **5. Timeout or unknown outcome** | **Yes** (capped backoff) | **No** | Treat as indeterminate; reconcile before releasing quota |
| **6. Integrity mismatch (SHA-256)** | **No** *(never retry as transient!)* | **No** *(until cleanup confirms removal/absence)* | Mark verification failed; block access; enqueue physical cleanup |
| **7. Permanent configuration error** | No | **No** | Surface operational error; pause affected cleanup until fixed |

> **Compatibility gate:** SeaweedFS + AWS SDK v2 behaviour for `confirmed object absence` vs. transient/permission errors **must** be verified via real container integration tests before relying on absence semantics.

---

## 11. Validation Summary & Remaining Risks

- **Alignment:** All `29` FRs, `12` NFRs, and capacity findings remain satisfied with zero circular dependencies (`Identity & Access`, `Storage Integration`, and `Background Job Infrastructure` sit cleanly without upward dependencies) and zero unapproved infrastructure.
- **Mermaid status:** Diagrams are reviewed **statically** (balanced fences, quoted labels, no HTML tags); rendered visual output is **unverified** until opened in a Mermaid-capable renderer.
- **Single points of failure (local dev / single-node VPS):** Nginx, Spring Boot JVM, PostgreSQL, and single-node SeaweedFS are each SPoFs — no HA is claimed; backups of both PostgreSQL and object volumes are required.
- **Remaining architectural risks & open items:**
  1. **SeaweedFS + AWS SDK v2 compatibility** (multipart, pre-signed URLs, HTTP 200 embedded errors, absence semantics, checksum defaults) remains **unverified** — see [Part 03 checklist](hld/02-multipart-uploads.md#11-provider-compatibility-checklist-unverified).
  2. **Email delivery provider (`RD-02`)** is not yet selected (needed before implementing `15-min` recovery tokens).
  3. **Direct browser HTTPS storage endpoint (Phase 3+)** must match the signed `Host`/scheme and enforce strict CORS without exposing admin UIs.
  4. **Initial rate-limit & verification defaults (`RD-03`, `RD-04`)** are unmeasured assumptions — tune against real load tests once built.
  5. **Budget VPS disk mismatch:** Lower configurable quotas or attach external storage if a `40–80 GB` SSD cannot fit retained + overhead + DB + OS headroom.

## Phase 20.1 Addendum — Private Collaboration & Shared with Me Architecture (`V29` pending Neon)
- Kept strictly separate from Phase 19 anonymous public `share_links` inside `com.objectstorage.sharing` (`ResourceAccessService`, `PrivateShareService`, `PrivateShareController`, `SharedWithMeController`), maintaining an acyclic modular-monolith dependency DAG.
- Uses bounded cycle-safe recursive PostgreSQL CTEs (`maxDepth=50`) instead of materialized descendant grant rows so folder moves stay metadata-only and permission revocations apply immediately.
- Search integrates via optional `accessScope` (`MY_FILES` default, `SHARED_WITH_ME`, `ALL_ACCESSIBLE`) querying `resource_shares` directly in SQL with private-ancestor redaction and zero N+1.

## Phase 20.2 / 20.2.1 / 20.2.2 Addendum — Editor Collaboration & Acyclic Finalization Guard (`V30`, live on Neon)
- **Strict owner-only route isolation:** Existing `/api/v1/files`, `/api/v1/folders`, `/api/v1/operations`, `/api/v1/shares`, and `/api/v1/uploads/multipart` routes remain strictly owner-only. All collaborative writes execute under `/api/v1/shared-with-me/**` via `CollaborativeWriteService`, which derives authoritative `ownerUserId` exclusively from PostgreSQL and never trusts client-supplied owner IDs.
- **Acyclic module boundary:** `CollaborativeFinalizationGuard` (2-method SPI in `com.objectstorage.upload`) is implemented by `ResourceAccessFinalizationGuard` (`com.objectstorage.sharing`) so `SimpleUploadService`, `MultipartUploadService`, `MultipartVerificationWorker`, and `MalwareScanWorker` re-verify live `EDITOR` permissions with `FOR SHARE` row locks before database activation without circular dependencies.
- **Personal vs collaborative transfer isolation:** Personal active-upload caps and resumable multipart session lists strictly exclude `collaborative_upload = TRUE` sessions so Editors cannot consume an Owner's personal upload slots or leak unfinished sessions across workspaces.
