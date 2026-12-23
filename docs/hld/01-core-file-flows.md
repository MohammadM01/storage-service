# HLD Part 02 — Core File Upload, Download & Failure Recovery Flows

> **Document Status:** Design Reference (**Core Upload/Download/Cleanup Flows Implemented & Locally Verified in OBSTRIX Phase 04**; see [README](../../README.md) for latest Phase 03/04 validation & ClamAV quarantine additions)
> **Navigation:** [← HLD Part 01 (Overview)](../03-hld.md) · [Requirements](../01-requirements.md) · [Capacity Estimation](../02-capacity-estimation.md) · [Part 03 (Multipart & Resumable) →](02-multipart-uploads.md)
> **Scope:** Simple proxied upload, leases/fencing tokens, checksum strategy, end-to-end streaming, proxied and direct pre-signed downloads, listing/metadata, failure scenarios `F-01`–`F-14`, unknown-commit recovery, idempotency, and consistency guarantees.

**Contents:** [1. Simple Upload](#1-simple-file-upload-proxied--phase-12) · [2. Streaming](#2-streaming-architecture) · [3. Auth Download](#3-authenticated-file-download-proxied--phase-12) · [4. Direct Download](#4-direct-pre-signed-download-phase-3) · [5. Listing & Metadata](#5-file-listing-and-metadata-retrieval) · [6. Failure Scenarios](#6-failure-scenarios-f-01f-14) · [7. Recovery Sequence](#7-critical-failure-recovery-sequence-unknown-commit--late-writes) · [8. Idempotency](#8-idempotency-strategy-conceptual) · [9. Consistency Guarantees](#9-data-consistency-guarantees)

---

## 1. Simple File Upload (Proxied — Phase 1–2)

Covers `FR-01`–`FR-03`, `FR-07`, `FR-18`, `FR-24`, `FR-25`, `FR-27`. Max size: **`100 MiB`** (`simple` path).

### Three-Phase Execution & Transaction Boundaries

1. **Before transferring bytes — Short Local DB Transaction #1:**
   - Authenticate session, confirm account is active (not disabled), verify CSRF and rate limit.
   - Require an **explicit expected file size** (reject missing/unknown length initially), validate declared metadata (filename sanitization, declared size `≤ 100 MiB`, extension vs. allow-list), handle duplicate active filename choice (`keep both` / `new version` / `cancel`), and enforce concurrent-upload cap (`3`).
   - Generate a **unique internal object identity** (never derived from user filename), persist an **upload-intent record** (`Pending / Reserved`) with an **idempotency key**, grant a **time-limited upload lease + initial fencing token**, and place an **atomic quota reservation** matching the explicit expected size.
   - **Commit and release the DB connection** *before* reading/forwarding file bytes.
2. **During transfer — NO Database Transaction / NO DB Connection Held:**
   - Stream request bytes through Nginx → Spring Boot → `Storage Integration` → Object Storage with **bounded memory**.
   - Periodically renew the upload **heartbeat/lease** (short independent DB update) while bytes flow so slow legitimate uploads are not mistaken for abandoned ones.
   - Wrap the stream to (a) count actual bytes and **abort immediately if actual bytes exceed `100 MiB` or the reserved expected size** (and reject after transfer if actual bytes are smaller than expected), (b) validate actual content signature (magic bytes/container inspection, not just extension or MIME header), and (c) compute **SHA-256 inline**.
   - Await object storage confirmation and classify strictly via [`RD-05`](../03-hld.md#storage-failure-semantics-rd-05--architectural-contract). **Do not finalize unconditionally if storage fails or times out.**
3. **After confirmed storage success — Short Local DB Transaction #2:**
   - Confirm exact byte count matches expected size, verify integrity per the strategy below, and run a **conditional state transition** requiring `status = Pending`, matching **fencing token**, non-cancelled intent, and active account.
   - On match: transition intent to `Completed`, activate the logical file/version record, convert reservation to committed usage atomically, and (if displacing beyond `5` visible versions) move the oldest eligible version to `Pending Physical Cleanup` with a durable cleanup job.
   - On stale fencing token / cancelled / disabled account: reject finalization cleanly and schedule safe cleanup of the unused object (never silently expose it).

> **Why storage I/O stays outside DB transactions:** PostgreSQL connection pools are tiny (typically `10–20`). Holding a connection open during a `10–60 s` upload stalls lightweight metadata queries and risks pool exhaustion under modest concurrency (`~17–104` uploads in Scenario B).

```mermaid
sequenceDiagram
    actor User as Browser
    participant Nginx as Nginx Proxy
    participant App as Spring Boot
    participant DB as PostgreSQL
    participant S3 as Object Storage

    User->>Nginx: Upload request (session, CSRF, expected size, metadata, bytes)
    Nginx->>App: Forward request (proxy buffering disabled)
    Note over App,DB: Short DB Tx #1 (released before byte transfer)
    App->>DB: Validate session, account, explicit size (<=100 MiB), allow-list, cap (3)
    App->>DB: Persist Pending intent (unique key, lease, fencing token) + atomic quota reservation
    DB-->>App: Committed (DB connection released)

    Note over App,S3: NO DB transaction held during streaming (periodic heartbeat renews lease)
    App->>S3: Stream bytes (enforce exact size limit, sniff type, compute SHA-256 inline)
    alt Storage confirms upload (RD-05: Success)
        S3-->>App: Upload confirmed
        Note over App,DB: Short conditional DB Tx #2 (check status + fencing token + account + size/checksum)
        App->>DB: Finalize file/version Active + convert reservation once (prune >5 if needed)
        DB-->>App: Committed
        App-->>Nginx: File metadata response
        Nginx-->>User: Upload complete
    else Storage error or uncertain outcome (RD-05)
        S3-->>App: Definite failure OR timeout/unknown
        Note over App,DB: Do NOT finalize unconditionally
        App->>DB: Short Tx: mark Failed (definite, no bytes) OR leave Pending for reconciliation (uncertain)
        App-->>Nginx: Clear error / uncertain-status response
        Nginx-->>User: Retryable / status message
    end
```

### Upload Ownership, Leases & Fencing Tokens

Slow legitimate uploads must **not** be treated as abandoned crashes:

- **Ownership & lease:** When an upload starts, the worker holds a time-limited **upload lease** tied to a **monotonic fencing token** (generation counter) persisted on the upload intent.
- **Heartbeat renewal:** While bytes actively flow, the worker periodically extends the lease expiry in a tiny separate DB call.
- **Stale worker detection:** Only after the lease expires (no heartbeat beyond threshold) is an intent eligible for recovery claiming — **never** while a lease is valid.
- **Fencing against races:** When background recovery claims a stale intent, it **atomically increments the fencing token**. Every subsequent state transition (`finalize`, `fail`, `mark cleanup`) requires matching `status` **and** `fencing_token`. If the original slow worker wakes up late, its conditional update affects zero rows and **cannot** overwrite recovery or make a cancelled/abandoned object visible.
- **Lease expiry ≠ storage stopped:** An expired lease only revokes *application ownership*; an in-flight S3 request may still finish later (see [Section 7](#7-critical-failure-recovery-sequence-unknown-commit--late-writes)).

### File Size & Quota Enforcement Rules

Initial simple uploads **require an explicit expected file size** before reserving quota:

| Case | Enforcement & Outcome |
| --- | --- |
| **Missing / unknown content length** | **Rejected upfront** before reserving quota or opening storage write |
| **Declared size > `100 MiB` max** | **Rejected upfront** (simple upload path) |
| **Declared size > available quota** | **Rejected upfront** by atomic reservation check |
| **Actual streamed bytes > declared size (or > `100 MiB`)** | **Aborted mid-stream**, rejected, intent moved to cleanup/failure; quota never bypassed |
| **Actual streamed bytes < declared size** | **Rejected on mismatch** after transfer; unused object queued for cleanup and reservation released only after confirmed deletion/absence |

### Checksum Verification Strategy

Computing a hash is **not** the same as verifying stored bytes:

| Checksum Concept | What It Actually Proves | Limitation |
| --- | --- | --- |
| **Client-provided expected SHA-256** | Client's claimed digest (detects accidental transit corruption) | Untrusted alone — cannot prove file safety |
| **Server-computed SHA-256 (incoming stream)** | Exact digest of bytes *received by Spring Boot* | Alone, does not independently confirm what landed on storage if storage silently corrupted or truncated bytes |
| **Storage-provider checksum validation** | End-to-end check enforced by storage itself upon PUT | **SeaweedFS support is unverified** — requires integration testing before relying on it |
| **Independent read-back verification** | Stored object bytes read back from storage match expected SHA-256 | Costs `1×` internal read bandwidth; used for direct multipart & uncertain crash recovery |

- **When expected SHA-256 is present:** Compare against server-computed/verified SHA-256; mismatch fails verification (never retried as transient).
- **When expected SHA-256 is missing:** For proxied simple uploads, server computes SHA-256 inline and pairs it with verified size + provider checksum validation (*once tested*). Avoid unnecessary full-object read-back on every simple upload **only** if equivalent provider-side integrity validation is verified in tests.
- **Read-back limitation:** **Computing a new digest** during read-back **without** an independent expected digest **cannot** prove that stored content matches the original input. Keep four concepts distinct: (1) *computing a new digest*, (2) *comparing against an expected digest*, (3) *provider-validated transfer integrity*, and (4) *authenticity of file content* (SHA-256 detects corruption/mismatch, not malicious intent or forged client hashes).
- **Crash before checksum persisted:** During recovery, if required integrity evidence is missing, **never silently approve the object** — verify against an independent expected digest via read-back when available, or transition to failed verification / cleanup rather than serving unverified bytes.

---

## 2. Streaming Architecture

**Data Path (Phase 1–2):** `Browser → Nginx → Spring Boot → Storage Integration → Object Storage`.

| Approach | JVM / Disk Overhead | Memory at `10 × 1 GiB` | Backpressure & Risks | Verdict |
| --- | --- | ---: | --- | --- |
| **Entire-file buffering** (`byte[]`) | Whole file in JVM heap | `~10 GiB` (**OOM crash**) | Blocks GC, crashes pod/VPS | **Rejected** |
| **Temporary disk spooling** | Whole file copied to `/tmp` first | Low heap, **high disk I/O & space** | Doubles write I/O; fills small VPS SSD; leaks temp files on crash | **Avoid for large payloads** |
| **Bounded-memory streaming** | Small fixed buffer per active stream (`~4 MiB` est. incl. TLS/SDK) | **`~40 MiB`** *(from capacity doc)* | Propagates slow-consumer pressure; ties up servlet thread | **Selected** |

**Key Runtime Concerns:**
- **Backpressure & slow clients:** Bounded buffers let TCP flow control slow the sender when object storage lags (and vice versa), preventing runaway heap growth — but slow clients keep request threads occupied longer (Little's Law: `~104` active uploads at `W = 60 s` in Scenario B).
- **Thread occupancy & timeouts:** Separate read/connect timeouts for client vs. object storage; keep `proxy_read_timeout` / `proxy_send_timeout` aligned with large uploads without allowing indefinite hangs.
- **Connection management:** Pool outbound HTTP connections to object storage inside `Storage Integration` with bounded concurrency; always close response/request streams in finally/try-with-resources.

> **Critical Warning — `InputStream` alone does NOT guarantee end-to-end streaming:** Hidden buffering frequently sneaks in at multiple layers. Verify explicitly during implementation:
> 1. **Nginx proxy buffering:** Disable `proxy_request_buffering` on upload routes (and `proxy_buffering` on download routes) so Nginx does not spool entire files to disk.
> 2. **Servlet / Spring multipart buffering:** Standard servlet `@RequestPart` / `MultipartFile` often spills uploads to temp disk above a small threshold; verify streaming multipart parsing (or raw streaming body) directly.
> 3. **Storage SDK buffering:** Verify how AWS SDK for Java v2 handles `InputStream` length, retries, and checksum calculation (unknown-length streams or automatic signing/checksum features can trigger hidden buffering or spooling in some configurations).

---

## 3. Authenticated File Download (Proxied — Phase 1–2)

Covers `FR-02`, `FR-04`, `FR-06`, `NFR-05`.

1. **Short DB read (released before streaming):** Authenticate session, verify account active, verify ownership, verify file/version is **Active** or **Superseded (Retained)** (explicitly blocking `Pending`, `Pending Verification`, `Pending Physical Cleanup`, and soft-deleted files), resolve the **specific version's internal object key** and sanitized filename/content type. **Release the DB connection immediately.**
2. **Stream from object storage:** Open object byte stream via `Storage Integration`. If storage reports `Confirmed object absence` (`RD-05`), return a controlled error and log an inconsistency event for reconciliation (do **not** expose internal keys).
3. **Safe response headers:** Send `Content-Disposition: attachment` with sanitized original filename, `X-Content-Type-Options: nosniff`, validated `Content-Type`, and known `Content-Length`.
4. **Client disconnect & cleanup:** Handle aborted client sockets quietly (expected event, not a crash alert), close the upstream storage stream immediately to free pooled HTTP connections, and avoid writing partial error JSON into an already-started binary response.
5. **Concurrent deletion / permission change:** Because authorization is checked before streaming begins, an in-flight download may finish from the storage object snapshot (or abort cleanly if deleted mid-stream); all **subsequent** requests are denied immediately.
6. **Future capability — HTTP Range requests:** Byte-range (`206 Partial Content`) support is deferred; useful later for resumable downloads and MP4 video seeking.

```mermaid
sequenceDiagram
    actor User as Browser
    participant Nginx as Nginx Proxy
    participant App as Spring Boot
    participant DB as PostgreSQL
    participant S3 as Object Storage

    User->>Nginx: Request file download (optional version)
    Nginx->>App: Forward request (proxy buffering disabled)
    Note over App,DB: Short DB read (connection released before streaming)
    App->>DB: Verify session, ownership, visibility (not trash/pending), resolve key & metadata
    DB-->>App: Object key, size, validated type, sanitized filename
    App->>S3: Open object byte stream
    alt Object exists
        S3-->>App: Byte stream
        App-->>Nginx: Headers (attachment, nosniff, length) + streamed bytes
        Nginx-->>User: Streamed file download
    else Confirmed object absence (RD-05)
        S3-->>App: Confirmed absence
        App-->>Nginx: Controlled unavailable error (no internal keys)
        Nginx-->>User: Error response
    end
    Note over App,S3: Always close storage stream on completion or client disconnect
```

---

## 4. Direct Pre-signed Download (Phase 3+)

Covers `FR-21`, `NFR-05`, and capacity findings from [Capacity Estimation](../02-capacity-estimation.md).

1. Client requests download authorization for a file/version.
2. Spring Boot checks session, active account, ownership, and visibility in PostgreSQL, selects the **version-specific internal object key**, and generates a **`5-minute` pre-signed GET URL locally** via AWS SDK v2 **`S3Presigner`** (zero network call to object storage; response headers embedded in signature).
3. Browser downloads bytes **directly** from the **controlled HTTPS object-storage endpoint** (matching the signed `Host`/scheme). Object storage validates the SigV4 signature and expiry before streaming bytes.
4. **Renewal & revocation limits:** Renewal requires a fresh authorization check (denied if deleted, unowned, or account disabled). Previously issued URLs **cannot be immediately revoked** and may remain usable until the `5-minute` TTL expires.

```mermaid
sequenceDiagram
    actor User as Browser
    participant App as Spring Boot (Local S3Presigner)
    participant DB as PostgreSQL
    participant S3 as Object Storage (HTTPS Endpoint)

    User->>App: Request download URL (file / version)
    App->>DB: Verify session, ownership & visibility, resolve version object key
    DB-->>App: Authorized object key + headers
    Note over App: Local SigV4 signing (5-min TTL, zero call to S3)
    App-->>User: Short-lived pre-signed GET URL
    User->>S3: HTTPS GET directly to signed URL
    S3->>S3: Validate SigV4 signature & expiry
    S3-->>User: Streamed object bytes (attachment headers)
```

| Dimension | Proxied Download (Phase 1–2) | Direct Pre-signed Download (Phase 3+) |
| --- | --- | --- |
| **Bandwidth (Scen. B, `15.73 TB/mo` egress)** | App server moves `2×` download bytes (`~485 Mbps` peak combined in/out) | **`0` client download bytes through Spring Boot** (`-81.6%` combined with direct multipart) |
| **App memory & threads** | Occupies servlet thread + `~4 MiB` stream buffer for full duration | Milliseconds only; releases thread immediately |
| **Security & access control** | Fully hides storage endpoint; checked per request | Exposes scoped HTTPS storage endpoint; requires matching `Host` & CORS |
| **Revocation** | Immediate on next request | **Delayed up to `5 min` TTL** for already-issued URLs |
| **Operational complexity** | Lower (single edge origin) | Higher (TLS storage endpoint, `Host` signing alignment, CORS) |
| **Observability** | App logs every completed/aborted byte transfer | App logs URL *issuance*; download completion/errors live in storage/proxy logs |

---

## 5. File Listing and Metadata Retrieval

Covers `FR-05`, `FR-06`, `FR-11`.

- **Why query PostgreSQL (never S3 `ListObjects` per request):** Object storage lacks user ownership, rich search/filtering, version visibility rules, recycle bin flags, `Pending Verification` status, and consistent sorting/pagination. Listing physical storage on every page load is slow, insecure, and leaks internal state.
- **Visibility rules:** Ordinary listings return **only** the caller's files in **`Active`** state — explicitly excluding incomplete uploads (`Pending / Reserved`), `Pending Verification`, `Pending Physical Cleanup`, failed uploads, and soft-deleted recycle bin items.
- **Metadata & version info:** Returns logical UUID, sanitized filename, active version size, validated content type, SHA-256 digest, timestamps, and count of **visible** retained versions (max `5`).
- **Filtering, searching & sorting:** Scoped strictly to authenticated owner; deterministic tie-breaker (e.g., primary sort field + unique file UUID) prevents duplicate or skipped rows across pages.

| Pagination Approach | Strengths | Trade-offs | Recommendation |
| --- | --- | --- | --- |
| **Offset pagination** | Simple UI page numbers (`1, 2, 3...`), easy random page jump | Deep offsets scan skipped rows; minor drift under concurrent inserts | **Recommended initially (Phase 1–2)** with deterministic `(sort_col, file_id)` ordering and capped page size |
| **Cursor (keyset) pagination** | Stable under concurrent changes; constant cost at deep pages | No arbitrary page-number jumping; slightly more client/query complexity | **Adopt later** if per-user catalogs grow large enough to make deep offsets slow |

---

## 6. Failure Scenarios (`F-01`–`F-14`)

> **Golden Rules:** Never assume a timeout means an operation failed. Never blindly delete an object after an uncertain DB commit. Never release a reservation twice.

| ID | Failure Scenario | Failure Point | Expected System State | User-Visible Behaviour | Recovery Mechanism | Quota Implication | Retry Eligible? |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `F-01` | DB fails before quota reservation | Pre-transfer Tx #1 | Nothing persisted; no storage write occurred | Immediate error; upload not started | None needed | Unchanged | Yes (safe) |
| `F-02` | Storage upload fails after reservation | During/end of S3 PUT | Intent stays `Pending`; definite storage failure recorded as `Failed` | Clear upload-failed error | Mark failed (or enqueue cleanup if uncertain per `RD-05`) | Released once on confirmed failure/no bytes | Yes (up to `3` backoff) |
| `F-03` | Client disconnects during upload | Mid-stream | Intent remains incomplete; stream aborted & resources closed | Upload stops/fails in UI | Expire after `24h` inactivity; clean any partial data | Held until fail/cancel/expiry confirms cleanup | Yes (new/resumed attempt) |
| `F-04` | Storage succeeds, DB finalization fails | Post-S3 Tx #2 | Object exists; intent remains `Pending` with recorded key | Error (never falsely reported saved) | Periodic reconciliation discovers stale intent & verifies object ([Sec. 7](#7-critical-failure-recovery-sequence-unknown-commit--late-writes)) | Reservation stays **held** until resolved | Yes (same op identity) |
| `F-05` | DB commit outcome is unknown | Tx #2 commit timeout/drop | Commit may or may not have succeeded | "Status uncertain — retrying" / timeout error | Re-query intent status by stable operation identity; **never blindly delete object** | Unchanged until state confirmed | Yes (idempotent check first) |
| `F-06` | Server crashes during file transfer | Mid-stream JVM crash | Intent stays `Pending`; partial stream dropped | Connection reset / upload error | Sweep detects stale intent after timeout; checks storage (`RD-05`); cleans/releases | Held until cleanup/absence confirmed | Yes |
| `F-07` | Server crashes after object created, before metadata finalize | Between S3 PUT & Tx #2 | Object exists; intent stays `Pending` | Connection reset | Reconciliation sees object + `Pending` intent; promotes or cleans safely ([Sec. 7](#7-critical-failure-recovery-sequence-unknown-commit--late-writes)) | Held until reconciled | Yes (same op identity) |
| `F-08` | Checksum mismatch (SHA-256) | Inline verify or `Pending Verification` | Never becomes `Active`; marked `Verification Failed` + cleanup queued | Integrity error; file not saved | Delete object asynchronously; **never retry as transient** | Released once **after** confirmed deletion/absence | Only fresh re-upload |
| `F-09` | User retries upload after timeout | Client retry | Duplicate request shares operation identity | Replays prior success or resumes/reports status | Idempotency guard returns existing outcome ([Sec. 8](#8-idempotency-strategy-conceptual)) | Charged **at most once** | Yes (with same op ID) |
| `F-10` | DB metadata exists, physical object missing | Download / `HEAD` | DB says `Active`; storage confirms absence (`RD-05`) | Controlled unavailable error | Flag inconsistency for operator/reconciliation (never auto-hide silently) | Unchanged pending review/repair | No (requires repair) |
| `F-11` | Client disconnects during download | Mid-download | Server closes upstream S3 stream quietly; DB unchanged | Download stops on client | Pool returns HTTP connection cleanly | Unchanged | Yes |
| `F-12` | Storage timeout / unknown outcome | Any S3 call | Outcome treated as **indeterminate** (`RD-05`) | Clear temporary error | Reconciliation checks object state before deciding commit vs. cleanup | **Never release quota on timeout** | Yes (reconcile first) |
| `F-13` | User account disabled during upload | Before/during Tx #2 | Account disabled; Tx #2 sees inactive account & refuses finalization | Upload rejected; session terminated | Object/intent queued for cleanup via durable job | Held until cleanup confirms removal/absence | No |
| `F-14` | File deletion races with download init | Download auth check vs. delete Tx | Whichever commits first wins cleanly | Active download may finish or stop; next fails | Subsequent requests/renewals denied (`5-min` pre-signed URL limit applies) | Unchanged by download | No (if deleted) |

---

## 7. Critical Failure Recovery Sequence (Unknown Commit & Late Writes)

Scenario: **Object storage confirms the upload, but PostgreSQL metadata finalization fails or its commit response is lost (`F-04` / `F-05` / `F-07`).**

> **Why recovery works even when PostgreSQL is unavailable:** We do **not** try to insert a new recovery job into a dead database. The **upload intent, unique internal object key, expected size/checksum, lease/fencing token, and quota reservation were already committed in Tx #1 *before* touching object storage.**

### Inspecting Authoritative State First (Before Any Retry or Cleanup)

| Persisted Intent State | Meaning | Required Action |
| --- | --- | --- |
| **Already `Completed`** | Lost response — Tx #2 actually committed | Replay existing success; **do not** re-upload, delete, or charge quota again |
| **Still `Pending` (expired lease)** | Tx #2 rolled back or crashed before commit | Claim recovery with **new fencing token**, inspect storage (`RD-05`), verify integrity, finalize conditionally |
| **`Cancelled` / `Failed`** | Upload superseded or account disabled | Schedule/continue safe cleanup; **never** make object visible |
| **DB temporarily unavailable** | Unknown commit outcome | **Wait and retry** — never perform destructive cleanup blindly |

```mermaid
sequenceDiagram
    participant App as Original Worker (token=N)
    participant DB as PostgreSQL
    participant S3 as Object Storage
    participant Rec as Reconciler

    Note over App,DB: Tx #1 already committed: Pending intent, unique key, expected size, token=N, reservation
    App->>S3: Stream bytes to unique object key
    S3-->>App: Upload confirmed
    App-xDB: Tx #2 response lost / DB error (outcome unknown)
    Note over App: Do NOT blindly delete object or write a new job to an unavailable DB

    Note over Rec,DB: Once DB is reachable, inspect authoritative persisted state FIRST
    Rec->>DB: Read intent status & lease expiry
    alt Already Completed (Tx #2 actually committed)
        DB-->>Rec: Completed (file metadata)
        Note over Rec: No-op / replay success (zero re-upload, zero double charge)
    else DB temporarily unavailable
        Note over Rec: Wait and retry (NO destructive action)
    else Cancelled or Failed
        DB-->>Rec: Closed state
        Rec->>S3: Delete object -> release quota once on confirmed delete/absence
    else Pending with expired lease
        Rec->>DB: Claim recovery atomically (set token=N+1, renew lease)
        DB-->>Rec: Claimed (token=N+1)
        Rec->>S3: Inspect object & verify size/integrity (RD-05)
        alt Object valid AND account active
            Rec->>DB: Conditional Tx (status=Pending AND token=N+1): finalize Active + convert reservation
            Note over App,DB: Late Tx #2 from original worker (token=N) affects 0 rows (fenced out!)
        else Confirmed absence (RD-05)
            Rec->>DB: Conditional Tx (token=N+1): mark Failed/Closed + release reservation once
        else Integrity mismatch or unverified / account disabled
            Rec->>DB: Conditional Tx (token=N+1): mark Failed + enqueue Pending Physical Cleanup
            Rec->>S3: Delete object -> release quota once on confirmed delete/absence
        else Transient error / timeout (RD-05)
            Rec->>DB: Keep Pending, bump retry backoff (NEVER release quota)
        end
    end
```

### Confirmed Absence & Late Writes

- **Point-in-time limit:** A `Confirmed object absence` at instant $T$ does **not** prove a timed-out upload from an expired worker cannot land at $T + \Delta$.
- **How late writes stay harmless:**
  1. Recovery transitions the abandoned/expired intent to a closed state (`Failed` / `Cancelled`) using the incremented **fencing token**, so the expired worker can **never** flip the upload to `Active` or double-adjust quota even if its object appears later.
  2. Subsequent **orphan-detection and repeat-cleanup sweeps** scan for objects whose unique internal keys belong to closed/superseded/unreferenced intents (older than a safety grace period) and delete them safely without affecting any active operation.

---

## 8. Idempotency Strategy (Conceptual)

*(Conceptual only — concrete table schemas and HTTP headers/contracts belong to later design documents.)*

- **Retry vs. intentional duplicate:** Retrying a timed-out request reuses the **same stable operation identity**; intentionally uploading a second copy uses a **new** operation identity (triggering normal duplicate-filename rules).
- **Preventing duplicate finalization & charging:** A stable operation identity binds upload initiation, object key, quota reservation, and finalization so repeats resolve to **one** logical transition and **one** quota charge.
- **Concurrent duplicate requests:** Atomic uniqueness/state checks ensure only the first caller executes the transition; concurrent duplicates wait, replay the committed result, or receive a clean in-progress/conflict status.
- **Same operation identity, different payload/metadata:** Reject explicitly as a conflict — never silently overwrite or mix request payloads under an existing operation ID.
- **Replaying successful outcomes:** If finalization already succeeded, repeating the request returns the already-committed file metadata without touching storage or quota again.
- **Recovering uncertain operations:** Clients/workers inspect the persisted state for that operation identity first instead of blindly restarting or deleting storage objects.

---

## 9. Data Consistency Guarantees

| System Invariant | Enforced By | Guarantee Type |
| --- | --- | --- |
| Only finalized and integrity-verified files are downloadable | Visibility state gates in `File & Version` / `Sharing` | **Strong (local DB)** |
| Failed uploads never appear as completed files | State transition only inside Tx #2 after confirmation + SHA-256 | **Strong (local DB)** |
| Quota enforcement never exceeds limit under concurrency | Atomic reservation check-and-hold per user | **Strong (local DB)** |
| Reservations cannot be converted or released twice | Idempotent state-transition guard (conditional update) | **Strong (local DB)** |
| Retries do not create unintended duplicate versions | Stable operation identity + uniqueness guard | **Strong (local DB)** |
| A completed file version references its intended physical object | Unique immutable internal key written at Tx #1 + verified at Tx #2 | **Strong** *(metadata link)* + **Eventual** *(storage availability)* |
| Cleanup never removes another operation's object | Every upload/version owns a unique internal key; cleanup checks state before delete | **Strong (key isolation)** + **Eventual (execution)** |
| Storage state converges after crashes, failed deletes, or uncertain commits | Pre-persisted `Pending` intent + `RD-05` + idempotent periodic reconciliation | **Eventual consistency** |

**Status note:** All flows, guarantees, and recovery sequences in this document are **proposed designs (not yet implemented)** and must be validated with real PostgreSQL and S3-compatible container failure-injection tests.
