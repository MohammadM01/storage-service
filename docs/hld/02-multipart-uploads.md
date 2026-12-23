# HLD Part 03 — Multipart and Resumable Upload Architecture

> **Document Status:** Design Reference (**Multipart, Resumable & Direct Pre-Signed Transfers Implemented & Locally Verified Against SeaweedFS 4.58 in OBSTRIX Phase 04**)
> **Navigation:** [← HLD Part 01 (Overview)](../03-hld.md) · [← Part 02 (Core File Flows)](01-core-file-flows.md) · [Requirements](../01-requirements.md) · [Capacity Estimation](../02-capacity-estimation.md)
> **Scope:** Multipart initiation, proxied & direct part uploads, completion manifest & provider semantics, resumable uploads, upload state machine, pause/cancel/expiration, concurrency, nuanced retry classification, part-size trade-offs, and SeaweedFS compatibility checklist. Database schemas, REST API contracts, and LLD/class diagrams remain excluded.

**Contents:** [1. Overview](#1-multipart-upload-overview) · [2. Initiation](#2-multipart-upload-initiation) · [3. Part Uploads](#3-part-upload-architecture) · [4. Resumable Uploads](#4-resumable-upload-architecture) · [5. Completion & Manifest](#5-multipart-completion-and-manifest) · [6. State Machine](#6-upload-state-machine) · [7. Pause / Cancel / Expire](#7-pause-cancel-and-expiration) · [8. Concurrency & Idempotency](#8-concurrency-and-idempotency) · [9. Retry Classification](#9-retry-classification-and-failure-recovery) · [10. Part-Size Trade-offs](#10-performance-and-part-size-trade-offs-1-gib-upload) · [11. Compatibility Checklist](#11-provider-compatibility-checklist-unverified)

---

## 1. Multipart Upload Overview

Covers `FR-12`–`FR-18`, `FR-24`, `FR-25`, `FR-27`. Builds on [`StorageProvider`, durable jobs & `RD-05`](../03-hld.md#10-key-architectural-decisions--finalized-rd-01rd-05) and [leases, fencing tokens & checksum distinctions](01-core-file-flows.md#1-simple-file-upload-proxied--phase-12).

- **Simple vs. Multipart:** Simple upload sends a file (`≤ 100 MiB`) in one request. Multipart splits larger files (`> 100 MiB` up to `1 GiB`) into numbered chunks uploaded independently and assembled by object storage.
- **Multipart vs. Resumable:** *Multipart* is a storage-protocol transfer mechanism; *resumable* adds application-persisted session/part tracking so interrupted uploads continue without re-sending already confirmed parts.
- **Why useful:** Bounds retry cost to a single failed chunk, enables safe resume after disconnects, allows limited parallel chunk transfers, and fits within streaming memory constraints.
- **Trade-offs:** Extra HTTP round-trips, session/part manifest tracking, orphan-part cleanup, and stricter verification complexity (multipart ETags ≠ whole-file SHA-256).

### Approved Defaults & Worked Examples

| Parameter | Default |
| --- | --- |
| Simple upload max / Multipart max | `100 MiB` / `1 GiB` (`1,024 MiB`) |
| Default part size | `8 MiB` *(final part may be smaller; min `5 MiB` non-final per S3 convention — verify on SeaweedFS)* |
| Max parallel parts / upload | `4` |
| Max concurrent uploads / user | `3` |
| Inactivity expiry | `24 hours` *(meaningful server-verified upload activity)* |
| Max automatic retries | `3` *(bounded exponential backoff + jitter; avoid SDK+app multiplication)* |
| Pre-signed part URL TTL (Phase 3+) | `15 minutes` *(renewable while authorized)* |

- **Exact multiple (`1 GiB = 1,024 MiB`):** `1,024 / 8 =` **`128` parts** (`Part 1`–`Part 128`, each `8 MiB`, byte ranges `0..8 MiB-1` through `1,016 MiB..1,024 MiB-1`).
- **Non-multiple (`105 MiB` file):** `13` full `8 MiB` parts (`104 MiB`) + `1` smaller final part (`Part 14`, `1 MiB`).

*Provider constraints (min/max part size, max part count, `ListParts` pagination) must be verified against SeaweedFS before assuming full S3 parity ([Section 11](#11-provider-compatibility-checklist-unverified)).*

---

## 2. Multipart Upload Initiation

### Distinct Identifiers (Never Conflated)

| Identifier | Owner / Scope | Purpose |
| --- | --- | --- |
| **Application Upload ID** | PostgreSQL (`Upload Mgmt`) | Client-facing handle for resume, progress, cancel, completion |
| **Storage Provider Upload ID** | Object Storage (recorded in PostgreSQL) | Opaque provider session ID required by `UploadPart`, `Complete`, `Abort` |
| **Logical File ID** | PostgreSQL (`File & Version Mgmt`) | Stable UUID of the logical file across versions |
| **File Version ID** | PostgreSQL (`File & Version Mgmt`) | Unique internal identity of one specific version |
| **Storage Object Key** | PostgreSQL → Object Storage | Immutable generated key (never derived from user filename) |
| **Idempotency Key** | Client → PostgreSQL | Stable retry identity preventing duplicate initiation/charging |

### Initiation Flow & Lost Provider ID Recovery

1. Short DB **Tx #1**: verify auth, active account, CSRF, rate limit, sanitized metadata, explicit expected total size (`≤ 1 GiB`), expected SHA-256 (required upfront for future direct uploads), allow-list, duplicate filename choice, active upload cap (`3`), and **atomic quota reservation**. Persist upload intent (`INITIATING`) with unique object key, lease, fencing token, and idempotency key. **Release DB connection.**
2. Call object storage `CreateMultipartUpload` (no DB tx held).
3. Short conditional DB **Tx #2**: store the returned **Provider Upload ID** and transition session to `UPLOADING`.
4. **Recovery if provider created the upload but recording its ID fails/times out:** Keep intent in `INITIATING`; reconciler checks active provider multipart uploads matching the unique key (if supported — [Section 11](#11-provider-compatibility-checklist-unverified)) to attach the existing ID or abort the orphan safely before retry/release.

```mermaid
sequenceDiagram
    actor User as Browser
    participant App as Spring Boot
    participant DB as PostgreSQL
    participant S3 as Object Storage

    User->>App: Initiate multipart (expected size, SHA-256, metadata, idempotency key)
    Note over App,DB: Short DB Tx #1 (released before S3 call)
    App->>DB: Validate auth, account, size (<=1 GiB), cap (3), duplicate rule
    App->>DB: Persist INITIATING session (unique key, token, idempotency key) + atomic quota reservation
    DB-->>App: Committed (Application Upload ID)

    Note over App,S3: NO DB transaction held
    App->>S3: CreateMultipartUpload(unique key)
    alt Provider returns Upload ID
        S3-->>App: Provider Upload ID
        App->>DB: Conditional Tx #2: save Provider Upload ID, transition -> UPLOADING
        DB-->>App: Committed
        App-->>User: Upload session (app ID, 8 MiB part plan, TTL)
    else Recording fails or provider call times out
        Note over App,DB: Intent stays INITIATING; reconciler locates/aborts orphaned provider upload before retry/release
        App-->>User: Temporary failure / uncertain status
    end
```

---

## 3. Part Upload Architecture

### Responsibility Split

| Component | Phase 2 (Proxied Parts) | Phase 3+ (Direct Pre-signed Parts) |
| --- | --- | --- |
| **React Frontend** | Slices file into `8 MiB` parts (max `4` parallel), tracks UI progress | Same, plus uploads directly to signed HTTPS URLs & renews expired URLs |
| **Upload Management** | Authorizes part, validates range/size, streams, persists confirmed manifest entry | Authorizes part (`240 req/min/user`), signs URLs locally, reconciles manifest via `ListParts` |
| **Quota Management** | Reservation already held from initiation | Same (rejects renewal/completion if reservation invalid) |
| **Storage Integration** | Streams `UploadPart` to S3, returns ETag & `RD-05` outcome | Local `S3Presigner` signs `15-min` `UploadPart` URL; `ListParts` verifies reality |
| **PostgreSQL** | Authoritative ordered manifest (part numbers, sizes, ETags) + verified activity timestamp | Same — reconciles tentative client reports with provider `ListParts` |
| **Object Storage** | Stores physical part bytes & returns ETag | Validates SigV4 signature, stores physical part bytes & returns ETag |

### Core Part Rules
- **Part numbering & ranges:** `1`-indexed (`1..N`); byte offset `(partNo - 1) × 8 MiB`, `8 MiB` for `1..N-1`, and `≤ 8 MiB` for the final part.
- **Duplicate, replacement & out-of-order arrivals:** Parts may arrive out of order. Replacing the same part number is permitted **only** while `UPLOADING` (updates recorded manifest entry conditionally by session state and fencing token).
- **Never trust unverified client reports:** Do **not** extend the `24h` inactivity timeout indefinitely based solely on unverified client progress reports. Update meaningful `last_activity_at` only after **provider-acknowledged** part uploads (proxied path) or **provider-verified** progress checks (`ListParts` in direct path).
- **Oversized parts & direct-upload limits:** Pre-signed URLs do **not** automatically enforce content sniffing, total quota across parts, or mid-window revocation. Bind signed headers (`Content-Length` where supported — verify on SeaweedFS), enforce part-auth rate limits (`240/min/user`), keep TTL short (`15 min`), and verify actual sizes via `ListParts` + full object size/SHA-256 on completion.
- **Progress calculation:** Computed from **confirmed unique manifest bytes ÷ expected total size** (never optimistic guesses exceeding `100%`).

#### A. Proxied Part Upload (Phase 2)
```mermaid
sequenceDiagram
    actor User as Browser
    participant App as Spring Boot
    participant DB as PostgreSQL
    participant S3 as Object Storage

    User->>App: Upload part N (app upload ID, partNo, bytes)
    App->>DB: Verify auth, active account, session=UPLOADING, valid partNo & expected size
    DB-->>App: Authorized + Provider Upload ID + unique key
    Note over App,S3: NO DB tx held (stream <=8 MiB, count bytes, sniff type on Part 1)
    App->>S3: UploadPart(key, providerUploadId, partNo, stream)
    alt Provider acknowledges part (RD-05: Success)
        S3-->>App: Part ETag
        App->>DB: Conditional Tx (UPLOADING + valid token): record part in manifest + update last_activity_at
        DB-->>App: Manifest updated
        App-->>User: Part confirmed (bytes recorded)
    else Storage error or uncertain outcome (RD-05)
        S3-->>App: Definite failure OR timeout/unknown
        Note over App,DB: Do NOT record part as confirmed or advance last_activity_at
        App-->>User: Retryable / uncertain-status error (reconcile via ListParts if needed)
    end
```

#### B. Direct Pre-signed Part Upload (Phase 3+)
```mermaid
sequenceDiagram
    actor User as Browser
    participant App as Spring Boot (Local S3Presigner)
    participant DB as PostgreSQL
    participant S3 as Object Storage (HTTPS Endpoint)

    User->>App: Request part URL (app upload ID, partNo, expected part size)
    App->>DB: Verify auth, active account, session=UPLOADING, rate limit (240/min/user)
    DB-->>App: Authorized + Provider Upload ID + key
    Note over App: Local SigV4 sign (15-min TTL, zero call to S3)
    App-->>User: Pre-signed UploadPart URL
    User->>S3: HTTPS PUT part bytes directly
    S3-->>User: 200 OK + ETag header (exposed via CORS)
    User->>App: Report part N uploaded (app upload ID, partNo, ETag)
    App->>DB: Record tentative manifest entry (does NOT extend 24h expiry indefinitely until provider-verified)
```

---

## 4. Resumable Upload Architecture

Covers recovery across **internet disconnects, browser refreshes, browser/tab closure, computer restarts, backend restarts, and expired sessions** (`FR-13`).

- **Server-side persistence:** Upload sessions, completion manifests, quota reservations, and verified activity timestamps live in PostgreSQL; physical chunks live in object storage. **Backend restarts and expired login sessions do not lose progress** (re-authenticate within `24h`).
- **Browser file access limitation:** Browsers do **not** reliably retain access to a local file handle after a page refresh, tab close, or computer restart. The UI **must ask the user to reselect the original file** and validate its identity (filename, exact total byte size, last-modified hint, optional hash sample/SHA-256 check) — **rejecting a different file** before uploading missing parts.
- **Reconciling missing ETags:** If object storage accepted a part (`UploadPart` succeeded) but the application failed to persist its ETag into the manifest, resume queries `ListParts` (paginated), verifies part number & expected size, **backfills the verified ETag** (flagging any conflicting ETag vs. existing manifest entry for re-upload!), and asks the client to upload only genuinely missing/invalid parts.

**Worked Resume Example (`1 GiB` file):**
- Total parts: **`128`** (`8 MiB` each = `1,024 MiB`) · Confirmed on provider: **`80` parts** (`640 MiB`) · Remaining missing parts: **`48` parts** (`384 MiB`).

```mermaid
sequenceDiagram
    actor User as Browser
    participant App as Spring Boot
    participant DB as PostgreSQL
    participant S3 as Object Storage

    Note over User: Re-authenticate if session expired; reselect file if browser lost handle
    User->>App: Resume upload (app upload ID + file identity hint)
    App->>DB: Verify ownership, account active, session=UPLOADING, not expired (24h)
    DB-->>App: Expected size, part plan, manifest, Provider Upload ID, key
    App->>S3: ListParts(key, providerUploadId) (handle pagination)
    S3-->>App: Actual physical parts (e.g., 80 confirmed = 640 MiB)
    App->>DB: Reconcile manifest (backfill accepted missing ETags; flag conflicts; find 48 missing)
    App-->>User: Resume plan (missing 48 parts + validate reselected file matches!)
    User->>S3: Upload only missing 48 parts (Phase 2 proxy or Phase 3+ pre-signed URLs)
```

---

## 5. Multipart Completion and Manifest

### Application-Owned Manifest vs. Provider `ListParts`

- **Maintain an ordered application manifest:** The backend keeps its **own persisted, ordered manifest** of successfully uploaded part numbers and corresponding ETags.
- **Do NOT blindly build `CompleteMultipartUpload` directly from `ListParts`:** Blindly forwarding whatever parts happen to exist in storage can silently assemble stale, conflicting, or unapproved uploads. Use **`ListParts` strictly for verification and reconciliation** against the application manifest.

### Mandatory 8-Point Pre-Completion Verification
Before calling `CompleteMultipartUpload`, verify:
1. **Completion authorization** (active session, active non-disabled account, owner matches).
2. **Current upload ownership** (conditional transition `UPLOADING → COMPLETING`, incremented fencing token).
3. **Expected part numbers** (`1..N`, strictly ascending, no gaps, no unexpected extras).
4. **Expected part sizes** (`8 MiB` for `1..N-1`, exact remainder for `N`).
5. **Total file size** (sum equals explicit expected total size from initiation).
6. **Recorded manifest ETags** (non-empty, consistent with completion manifest).
7. **Actual provider inventory** (paginated `ListParts` matches manifest part numbers, sizes, and ETags).
8. **Missing or conflicting parts** (zero unresolved gaps or ETag mismatches — if provider accepted a part whose ETag was never persisted, reconcile explicitly via resume/backfill **before** assembly; reject unexplained conflicts!).

### Provider `CompleteMultipartUpload` Semantics (HTTP `200` Embedded Errors)

> **Critical S3 behaviour:** Amazon S3 `CompleteMultipartUpload` can return **HTTP `200 OK` with an embedded XML error payload** if assembly fails after headers are sent.
> - **Always** rely on the **AWS SDK for Java v2's successfully parsed completion result** (throwing on embedded error responses) — **never** treat HTTP status `200` alone as success.
> - Equivalent SeaweedFS behaviour is **`UNVERIFIED`** until tested ([Section 11](#11-provider-compatibility-checklist-unverified)).
> - If the completion outcome is unknown (timeout, connection drop, or lost DB update), **never** blindly call `Abort` or repeat `Complete`: inspect authoritative session state first (`COMPLETING` + expired lease → check `HEAD` on final key per `RD-05`).

```mermaid
sequenceDiagram
    actor User as Browser
    participant App as Spring Boot
    participant DB as PostgreSQL
    participant S3 as Object Storage
    participant W as Verification Worker (max 2)

    User->>App: Complete upload (app upload ID)
    App->>DB: Conditional Tx: UPLOADING -> COMPLETING (bump token; reject duplicates/disabled account)
    DB-->>App: Acquired COMPLETING + ordered application manifest

    Note over App,S3: NO DB tx held
    App->>S3: ListParts (paginated inventory check)
    S3-->>App: Actual provider parts
    Note over App: Reconcile manifest vs ListParts (8 checks: auth, owner, partNo, sizes, total, ETags, gaps/conflicts)
    alt Manifest matches provider inventory
        App->>S3: CompleteMultipartUpload(key, providerUploadId, ordered manifest)
        alt AWS SDK returns parsed success (NOT raw HTTP 200 check!)
            S3-->>App: Assembled object confirmed (ETag != SHA-256)
            App->>DB: Conditional Tx: COMPLETING -> PENDING_VERIFICATION + enqueue verify job
            App-->>User: Upload processing (not yet downloadable)
            W->>DB: Claim verify job (lease, short Tx)
            W->>S3: Stream read-back (10-min timeout, sniff content, compute SHA-256)
            alt SHA-256 matches independent expected digest
                W->>DB: Conditional Tx: COMPLETED, version Active, convert reservation once (prune >5 if needed)
            else Mismatch / missing integrity evidence / cancelled during verify
                W->>DB: Conditional Tx: FAILED or CANCELLED + enqueue Pending Physical Cleanup
                W->>S3: Delete object -> release quota once on confirmed delete/absence
            end
        else Embedded error or definite provider failure
            S3-->>App: Parsed SDK error
            App->>DB: Conditional Tx: COMPLETING -> UPLOADING (if confirmed not assembled) or FAILED
            App-->>User: Completion failed (clear error)
        else Timeout / unknown outcome (RD-05)
            Note over App,DB: Leave COMPLETING; reconciler checks HEAD on final key after lease expiry
            App-->>User: Finalization status uncertain
        end
    else Missing or conflicting parts
        App->>DB: Conditional Tx: COMPLETING -> UPLOADING (safe retry/reconcile)
        App-->>User: Part mismatch / missing parts list
    end
```

---

## 6. Upload State Machine

**Persistent backend states (`8`):** `INITIATING`, `UPLOADING`, `COMPLETING`, `PENDING_VERIFICATION`, `COMPLETED`, `CANCELLED`, `EXPIRED`, `FAILED`.
- **`PAUSED` is frontend-only** (backend remains `UPLOADING` until resumed or `24h` idle).
- **Business terminal states are strictly separate from physical cleanup status:** An upload can be `CANCELLED`, `EXPIRED`, or `FAILED` immediately while physical `AbortMultipartUpload`/object deletion continues asynchronously via `Pending Physical Cleanup` durable jobs (quota releases only once cleanup confirms removal/absence!).

```mermaid
stateDiagram-v2
    [*] --> INITIATING
    INITIATING --> UPLOADING : Provider upload ID saved
    INITIATING --> FAILED : Provider init failed or retries exhausted
    INITIATING --> CANCELLED : User cancel or account deletion
    INITIATING --> EXPIRED : 24h inactivity

    UPLOADING --> COMPLETING : Complete requested (manifest ready)
    UPLOADING --> CANCELLED : User cancel or account deletion
    UPLOADING --> EXPIRED : 24h no provider-verified activity
    UPLOADING --> FAILED : Unrecoverable error / retries exhausted

    COMPLETING --> PENDING_VERIFICATION : Parsed provider completion succeeded
    COMPLETING --> UPLOADING : Confirmed NOT assembled (missing/invalid parts)
    COMPLETING --> CANCELLED : Account deletion / cancel before assembly
    COMPLETING --> FAILED : Permanent completion error / retries exhausted

    PENDING_VERIFICATION --> COMPLETED : SHA-256 verified & account active
    PENDING_VERIFICATION --> CANCELLED : User cancel or account deletion during verify
    PENDING_VERIFICATION --> FAILED : Checksum mismatch / unverified / retries exhausted

    COMPLETED --> [*]
    CANCELLED --> [*]
    EXPIRED --> [*]
    FAILED --> [*]
```

| State | Quota Behaviour | Visible / Downloadable? | Key Race / Edge-Case Resolution |
| --- | --- | --- | --- |
| `INITIATING` | Held | No | Expired lease → reconciler locates/aborts orphan provider upload |
| `UPLOADING` *(UI may show `PAUSED`)* | Held | No | `cancel` vs `complete` vs `expire`: conditional `status=UPLOADING` — first commit wins |
| `COMPLETING` | Held | No | **Unknown outcome:** stays `COMPLETING` until lease expires → `HEAD` reconciliation. **Account deletion before assembly:** → `CANCELLED` + cleanup. **Missing/invalid parts (not assembled):** → `UPLOADING` |
| `PENDING_VERIFICATION` | Held | **No (blocked)** | **Cancel or account deletion during verify:** → `CANCELLED` + fencing blocks worker promotion + cleanup deletes assembled object |
| `COMPLETED` | Converted once | **Yes** | Terminal; replays existing result on duplicate request |
| `CANCELLED` | Held until abort/delete/absence confirmed | No | Terminal business state; **failed provider abort** retried via separate cleanup job |
| `EXPIRED` | Held until abort/delete/absence confirmed | No | Terminal business state; late parts fenced out & swept |
| `FAILED` | Held until abort/delete/absence confirmed | No | Terminal business state; retries exhausted or checksum mismatch |

---

## 7. Pause, Cancel and Expiration

| Action / Event | Backend State | Provider Action | Reservation Release | Resume Possible? |
| --- | --- | --- | --- | --- |
| **Pause** *(UI only)* | Remains `UPLOADING` | None (keep parts) | Remains **held** | Yes (within `24h`) |
| **Cancel** *(user)* | `CANCELLED` (idempotent) | `AbortMultipartUpload` (or delete if assembled) | Only after confirmed abort/delete/absence | No |
| **Expire** (`24h` idle) | `EXPIRED` | `AbortMultipartUpload` (durable job) | Only after confirmed abort/absence | No |
| **Temporary failure** | Stays active (`UPLOADING`/`COMPLETING`/`PENDING_VERIFICATION`) | Keep parts / reconcile | Remains **held** | Yes |
| **Permanent failure** | `FAILED` | Abort/delete (durable job) | Only after confirmed delete/absence | No |

- **Preventing infinite `24h` extension:** Only provider-acknowledged part uploads or verified progress updates extend `last_activity_at` — **never** passive polling or unverified client reports.
- **Late parts & stuck reservations:** Pre-issued `15-min` URLs may briefly hit storage after cancel/expire. Fencing blocks completion; scheduled sweeps re-run aborts/orphan cleanup until storage confirms removal or absence (`RD-05`).

---

## 8. Concurrency and Idempotency

Reuses existing HLD primitives (no Redis, no distributed lock service):

| Race / Scenario | Deterministic Protection |
| --- | --- |
| **Multi-tab same file** | Distinct sessions follow duplicate-filename rules; same idempotency key replays session |
| **Duplicate part submission** | Conditional manifest upsert keyed by `(upload_session_id, part_number)` |
| **Conflicting part content / ETag** | Conditional update guarded by `UPLOADING` + token; verified against `ListParts` before assembly |
| **Part upload vs. cancellation** | `CANCELLED` bumps fencing token; late manifest update affects `0` rows; durable abort cleans parts |
| **Completion vs. cancellation vs. expiration** | All require conditional `status = UPLOADING` — single atomic winner; losers stop cleanly |
| **Upload vs. account deletion** | Active-account check inside every conditional DB transition (`UPLOADING → COMPLETING`, `PENDING_VERIFICATION → COMPLETED`) |
| **Recovery worker vs. active request** | Recovery claims **only** expired leases and increments fencing token (`N → N + 1`) |

---

## 9. Retry Classification and Failure Recovery

### Nuanced Error Classification (Not All `4xx` Are Permanent!)

> **Anti-storm rule (retry amplification):** Never stack full application retries on top of full SDK internal retries (e.g., `3` app × `3` SDK = **`9×` retry storm**!). Assign a single primary retry owner per layer (keep SDK auto-retries tightly bounded or disabled for app-managed durable loops) and use **bounded exponential backoff with jitter**: `min(cap, base × 2^attempt) × random(0.5, 1.0)`.

| Error Category | Typical Signal | Retryable? | Handling Strategy |
| --- | --- | --- | --- |
| **Invalid request** | Malformed input, bad size/type (`400`) | **No** | Reject immediately; fix input |
| **Expired authentication** | Expired session (`401`) | **After re-auth** | Prompt user login; preserve `UPLOADING` session |
| **Expired signed URL** | Expired SigV4 (`403` expired) | **After URL renewal** | Re-check auth/account/session, issue fresh `15-min` URL, retry part |
| **Permission denied** | Policy/credential denial (`403` ACL) | **No** | Log/alert misconfig; never blind-retry or release quota |
| **Rate limiting** | Throttling (`429` / `SlowDown`) | **Yes** | Back off with jitter and **respect `Retry-After` header** |
| **Request timeout** | HTTP `408` / client or read timeout | **Conditional** | Treat write outcome as **unknown** — reconcile via `ListParts`/`HEAD` before repeating |
| **Transient server error** | `500` / `502` / `503` / `504` / reset | **Yes** (`3` max) | Exponential backoff + jitter |
| **Unknown operation outcome** | Dropped connection / lost commit / unparsed response | **Reconcile first** | Inspect authoritative DB/storage state before retry or cleanup |
| **Checksum mismatch** | SHA-256 mismatch | **No** *(never transient)* | Mark failed; delete object; require fresh re-upload (or re-upload single bad part) |

### Key Multipart Failure Summary

| Failure Case | State | Recovery & Quota Impact |
| --- | --- | --- |
| **Provider init fail / lost ID** | `FAILED` (definite) or `INITIATING` (uncertain) | Reconcile orphan upload before retry; release quota once on confirmed no-upload |
| **Interrupted / missing-ETag part** | `UPLOADING` | Retry single part or backfill ETag via `ListParts`; reservation held |
| **Incorrect part size / checksum mismatch** | Part rejected | Re-upload corrected part; completion blocked until manifest matches |
| **DB unavailable during op** | Unchanged | Wait & retry safely; **never** perform destructive cleanup or release quota |
| **Duplicate completion / unknown completion** | `COMPLETING` / `PENDING_VERIFICATION` / `COMPLETED` | Idempotent replay or `HEAD` reconciliation after lease expiry; charged once |
| **Failed provider abort** | Terminal (`CANCELLED`/`EXPIRED`/`FAILED`) + cleanup job | Durable cleanup retries abort; quota held until confirmed abort/absence |
| **Failed background verify** | `PENDING_VERIFICATION` (transient) / `FAILED` (mismatch) | Transient: `3×` backoff (`10-min` timeout); mismatch: cleanup then single release |
| **Late part arrival after cancel** | `CANCELLED` | Fenced out; caught by repeat abort / orphan sweep |

---

## 10. Performance and Part-Size Trade-offs (`1 GiB` Upload)

| Part Size | Parts (`1 GiB`) | Retry Cost (1 Part) | Streaming Heap (`4` Parallel) | Resume Granularity | Request Overhead |
| --- | ---: | ---: | ---: | --- | --- |
| **`5 MiB`** *(S3 min)* | `205` (`204 × 5 + 4`) | Smallest (`5 MiB`) | Lowest | Finest | Highest (`207` reqs) |
| **`8 MiB` *(Selected)*** | **`128`** | Low (`8 MiB`) | Low (bounded stream) | **Fine (`8 MiB`)** | **Balanced (`130` reqs)** |
| **`16 MiB`** | `64` | Moderate (`16 MiB`) | Slightly higher | Coarser | Lower (`66` reqs) |
| **`32 MiB`** | `32` | High (`32 MiB`) | Higher if buffered | Coarsest | Lowest (`34` reqs) |

- **Why `8 MiB`:** Safely above S3's `5 MiB` non-final part floor, divides `1 GiB` evenly (`128` parts), keeps single-part retry cost small, and avoids excessive HTTP round-trips.
- **Why `4` parallel parts ≠ `4×` throughput:** Parallelism hides per-request RTT latency, but shared client uplink, TCP congestion, TLS/CPU overhead, disk IOPS, and VPS NIC caps limit actual throughput — measure before tuning.

---

## 11. Provider Compatibility Checklist *(Unverified)*

All behaviours below remain **`UNVERIFIED`** until tested against **SeaweedFS** using **AWS SDK for Java v2** inside a real container integration suite:

| # | Behaviour to Verify | Status |
| --- | --- | --- |
| 1 | `CreateMultipartUpload` (unique key, metadata, content type) | `UNVERIFIED` |
| 2 | `UploadPart` (streaming, `8 MiB` & smaller final part, min `5 MiB` non-final enforcement) | `UNVERIFIED` |
| 3 | `ListParts` (ordering, sizes, ETags, **pagination** beyond page limits) | `UNVERIFIED` |
| 4 | `CompleteMultipartUpload` (out-of-order rejection, size mismatch, ETag validation) | `UNVERIFIED` |
| 5 | `CompleteMultipartUpload` **HTTP `200` embedded error handling** (SDK parsing behaviour) | `UNVERIFIED` |
| 6 | `AbortMultipartUpload` (idempotency when already aborted/completed, cleanup timing) | `UNVERIFIED` |
| 7 | Pre-signed `UploadPart` URLs (`15-min` TTL, `Content-Length` enforcement if supported) | `UNVERIFIED` |
| 8 | ETag format & stability (multipart ETag vs. single PUT) | `UNVERIFIED` |
| 9 | AWS SDK v2.30+ checksum defaults (`WHEN_SUPPORTED` vs. `WHEN_REQUIRED` behaviour) | `UNVERIFIED` |
| 10 | Duplicate part replacement (overwriting same part number returns latest ETag/bytes) | `UNVERIFIED` |
| 11 | Missing uploads / confirmed absence semantics (`RD-05` error mapping) | `UNVERIFIED` |
| 12 | Expired SigV4 signatures (exact rejection status & message) | `UNVERIFIED` |
| 13 | Browser CORS (`PUT`, `OPTIONS`, exposed `ETag` header for direct uploads) | `UNVERIFIED` |
| 14 | Concurrent `Abort` vs. `Complete` race behaviour | `UNVERIFIED` |
