# HLD Part 05 — File Lifecycle, Versioning, Recycle Bin & Quota Management

> **Document Status:** Design Reference (**Versioning, 7d Recycle Bin, Atomic Quotas & Cleanup Worker Implemented & Locally Verified; Account Purge Email Flow Deferred**)
> **Navigation:** [← HLD Part 01 (Overview)](../03-hld.md) · [← Part 02 (Core File Flows)](01-core-file-flows.md) · [← Part 03 (Multipart Uploads)](02-multipart-uploads.md) · [← Part 04 (Security & Sharing)](03-security-sharing.md) · [Requirements](../01-requirements.md)
> **Scope:** Logical file, version, and cleanup lifecycles; bounded `5`-version history (`V1`–`V6`); `7-day` recycle bin; mutually exclusive quota accounting and locking strategy; durable permanent deletion and account purge; failure matrix and invariants. SQL, database schemas, and REST contracts are excluded.

**Contents:** [1. File Lifecycle](#1-file-lifecycle) · [2. Versioning](#2-file-versioning-v1v6) · [3. Recycle Bin](#3-recycle-bin) · [4. Quota Management](#4-quota-management-and-concurrency) · [5. Deletion & Cleanup](#5-permanent-deletion-and-durable-cleanup) · [6. Account Deletion](#6-account-deletion-and-purge) · [7. Failure Matrix](#7-failure-and-concurrency-matrix) · [8. Invariants](#8-system-invariants)

---

## 1. File Lifecycle

Covers `FR-05`–`FR-10`, `FR-22`, `FR-23`, `FR-28`. Three **distinct** state dimensions prevent conflating visibility, history, and storage removal:

| Dimension | States | Owner |
| --- | --- | --- |
| **Logical file state** | `PENDING_CREATION`, `ACTIVE`, `SOFT_DELETED`, `PENDING_PURGE`, `PURGED`, `FAILED` | User-visible file record |
| **Individual version state** | `PENDING`, `ACTIVE` *(current)*, `SUPERSEDED` *(visible history)*, `PENDING_CLEANUP`, `PURGED`, `FAILED` | Specific immutable object |
| **Physical cleanup state** | `PENDING_DELETE`, `RETRYING`, `DELETED`, `CONFIRMED_ABSENT` *(separate durable job)* | Async storage removal |

- **Pending creation:** Initial upload intent exists; hidden from listings/downloads until finalized and verified.
- **Active:** Current version is verified and accessible; older retained versions stay `SUPERSEDED` (visible).
- **Soft-deleted:** Hidden in recycle bin for `7 days`; sharing links revoked immediately; bytes stay charged.
- **Restored:** Returns to `ACTIVE` (auto-suffix if name collides); previously revoked links stay revoked.
- **Pending physical cleanup / Purge:** Access revoked immediately; durable cleanup removes stored bytes before quota releases.
- **Failed operations:** Never transition a file to `ACTIVE`; existing versions remain intact.

```mermaid
stateDiagram-v2
    [*] --> PENDING_CREATION
    PENDING_CREATION --> ACTIVE : First upload verified
    PENDING_CREATION --> FAILED : Upload failed / cancelled / expired

    ACTIVE --> SOFT_DELETED : User soft-deletes (revoke links)
    ACTIVE --> PENDING_PURGE : Manual permanent delete

    SOFT_DELETED --> ACTIVE : Restore within 7d (auto-suffix if clash)
    SOFT_DELETED --> PENDING_PURGE : Manual permanent delete or 7d expiry

    PENDING_PURGE --> PURGED : All version objects deleted or confirmed absent

    FAILED --> [*]
    PURGED --> [*]
```

---

## 2. File Versioning (`V1`–`V6`)

Covers `FR-07`, `FR-22`, `FR-23`, `FR-27`.

- **Identities:** One stable **logical file UUID** points to a **current version ID**. Every version holds a unique, **immutable physical object key** — bytes are never overwritten in place.
- **Cap:** Max **`5` visible retained versions** per logical file (including current).
- **Uploading a new version:** Requires upfront atomic quota reservation for the full incoming size (never assumes an older version will free space first). Existing versions stay untouched if upload or verification fails.
- **Restoring an older version:** Creates a **new** version copy under a fresh immutable object key (reserving quota upfront). Even restoring the oldest version (`V1`) copies bytes to a new key *first*, verifies integrity, and only then prunes original `V1`.
- **Concurrent version updates:** Protected by conditional expected-current-version checks (optimistic version counter). A conflicting update is rejected cleanly rather than silently overwriting or corrupting sequence numbering.
- **Version-specific sharing links:** Links pin to an immutable version (see [Part 04](03-security-sharing.md#3-secure-file-sharing)). When a pinned version is displaced beyond `5` and enters `PENDING_CLEANUP`, its sharing links are immediately treated as revoked/unavailable.

**Worked Example (`V1` → `V6`):**
1. Logical file starts with `V1`–`V5` (`current = V5`, `5` visible versions).
2. User uploads (or restores `V2` as) **`V6`** → reserves `V6` bytes upfront → writes & verifies immutable **`V6`** object.
3. Short local DB transaction atomically switches `current → V6`, sets `V5` to `SUPERSEDED`, moves **`V1`** to `PENDING_CLEANUP`, revokes any sharing links pinned to `V1`, and enqueues durable cleanup for `V1`'s object key.
4. Visible history is now **`V2, V3, V4, V5, V6`** (`5` visible). `V1`'s bytes stay counted in pending cleanup until storage confirms deletion or absence.

```mermaid
sequenceDiagram
    actor User as Browser
    participant App as Spring Boot
    participant DB as PostgreSQL
    participant S3 as Object Storage

    User->>App: Upload new version / Restore V2 (expected current=V5)
    App->>DB: Short Tx #1: lock quota row, reserve V6 bytes, verify file ACTIVE & current=V5
    DB-->>App: Reserved + new immutable V6 key
    App->>S3: Write/copy V6 bytes to new unique key (NO DB tx held)
    alt V6 succeeds & verified
        S3-->>App: Confirmed
        Note over App,DB: Short conditional Tx #2 (current must still be V5!)
        App->>DB: Insert V6 (ACTIVE), V5 -> SUPERSEDED, V1 -> PENDING_CLEANUP
        App->>DB: Revoke V1 share links + convert reservation + enqueue V1 cleanup job
        DB-->>App: Committed (visible: V2..V6)
        App-->>User: V6 active
    else V6 fails / conflict detected
        Note over App,DB: V1..V5 remain completely untouched; enqueue V6 cleanup if bytes written
        App-->>User: Conflict / failure (no history lost)
    end
```

---

## 3. Recycle Bin

Covers `FR-08`–`FR-10`, `FR-20`.

- **Retention & visibility:** Soft-deleted files stay **`7 days`**, immediately disappear from normal listings, block normal downloads, and do **not** block new active uploads with the same filename.
- **Sharing revocation:** Active application sharing links are revoked inside the soft-delete transaction.
- **Restoration:** Restoring within `7 days` checks active filename collisions and **auto-appends a unique numeric suffix** if needed (never overwrites). **Previously revoked sharing links are NOT reactivated.**
- **Manual & automatic permanent deletion:** Both transition the file conditionally from `ACTIVE`/`SOFT_DELETED` → `PENDING_PURGE`, blocking restoration immediately and enqueuing durable cleanup jobs for every non-purged version.
- **Race & repeat protection:** Conditional state checks (`status = SOFT_DELETED` for restore; `status IN ('ACTIVE','SOFT_DELETED')` for purge) ensure concurrent restore vs. purge has exactly **one** winner, and repeated delete clicks are idempotent no-ops.

---

## 4. Quota Management and Concurrency

Covers `FR-18`, `FR-25`, `FR-27`. Default limit: **`2 GiB` (`2,048 MiB`)** per user (configurable).

### Mutually Exclusive Accounting Categories

Every byte is counted **once** across five disjoint buckets:

$$\text{Available Quota} = \text{Limit} - \big(\text{Active} + \text{Historical} + \text{Recycle Bin} + \text{Pending Cleanup} + \text{Reservations}\big)$$

| Category | Example (`MiB`) | Notes |
| --- | ---: | --- |
| Active current versions | `600` | Verified `ACTIVE` files |
| Historical retained versions (`SUPERSEDED`) | `250` | Older visible versions (`≤ 5` total/file) |
| Recycle bin (`SOFT_DELETED`) | `300` | Active + historical versions in trash |
| Pending physical cleanup | `150` | Pruned/deleted/failed objects awaiting confirmed removal |
| Active upload reservations | `248` | Separate in-flight holds (not yet committed) |
| **Total committed + reserved** | **`1,548`** | Mutually exclusive — zero double counting |
| **Available quota** (`2,048 - 1,548`) | **`500`** | Space left for new uploads or restores |

- **Lifecycle transitions:** Upload finalization moves bytes `Reservations → Active` (zero net change if exact). Pruning moves `Historical → Pending Cleanup`. Confirmed deletion/absence subtracts from `Pending Cleanup` **once**, raising `Available`.

### Competing Concurrent Uploads

If **`500 MiB`** is available and two simultaneous uploads each request **`350 MiB`**:
1. Upload A acquires the short quota transaction first (`500 ≥ 350`), reserves `350 MiB` (`150 MiB` left), and commits.
2. Upload B evaluates next (`150 < 350`) and is rejected cleanly before writing any storage bytes.

### Concurrency Control Comparison

| Approach | Mechanism | Strengths | Trade-offs | Use Here |
| --- | --- | --- | --- | --- |
| **Optimistic locking** | Version column / conditional update; retry on mismatch | Zero row-lock wait; great for low-contention edits | Retry loops under hot contention | **File version edits & lifecycle transitions** |
| **Pessimistic locking** | Exclusive row lock during short DB transaction | Strict serialization; no retry storms on concurrent checks | Brief lock wait if transactions are slow | **Per-user quota row reservations** *(short tx only!)* |

**Recommendation:** Use **pessimistic row locking** on the single per-user quota record strictly for the millisecond-level check-and-reserve/convert/release DB transaction (each user allows only `3` concurrent uploads, so lock contention is negligible). Never hold that lock across object storage I/O. Use **optimistic conditional updates** for file version switching, restore, and purge races.

---

## 5. Permanent Deletion and Durable Cleanup

Covers `FR-10`, `FR-25`, `FR-28`, and [`RD-05`](../03-hld.md#storage-failure-semantics-rd-05--architectural-contract).

1. **Immediate logical revocation (short DB Tx):** Transition file/versions to `PENDING_PURGE` / `PENDING_CLEANUP`, revoke sharing links, and persist durable cleanup jobs in the **same transaction**. Once authorized for cleanup, `PENDING_CLEANUP` is **irreversible** (cannot transition back to `ACTIVE` or `SUPERSEDED`). User loses access immediately.
2. **Pre-delete safety gate (short DB claim & verify, released before storage I/O):** Before issuing any physical delete, verify all six guards:
   - Version state is **`PENDING_CLEANUP`** (never `ACTIVE` or `SUPERSEDED`).
   - Worker holds a **valid cleanup job ownership and unexpired lease**.
   - **Matching immutable object key** matches the target version record.
   - **Valid fencing token** (monotonic generation counter) blocks stale workers.
   - **No active references** require that object key (e.g., no copy/restore still referencing it).
   - **Cleanup eligibility is irreversible** — no restore or promotion can reverse `PENDING_CLEANUP`.
3. **Background execution (NO DB tx held):** Call object storage delete (and `HEAD` verification if uncertain) and classify strictly via `RD-05`.
4. **Atomic conditional quota release:** Only on **`Successful deletion`** or **`Confirmed object absence`** does a conditional DB transaction require **`status = PENDING_CLEANUP` AND matching `fencing_token` AND matching `object_key`**, transition **`PENDING_CLEANUP → PURGED`**, release `Pending Cleanup` bytes **exactly once**, and close the job.
5. **Failed, uncertain & stale outcomes:** Transient failures and timeouts keep `PENDING_CLEANUP` for backoff retry (**never** releasing quota on timeout, access denied, or config errors). Stale workers whose lease expired fail the conditional update (`0` rows affected) and cannot delete active content or double-release quota.
6. **Orphan detection:** Periodic reconciliation scans expired closed intents and unreferenced storage keys (older than safety grace period) to catch late writes that bypassed normal cleanup.

```mermaid
sequenceDiagram
    actor User as Browser
    participant App as Spring Boot
    participant DB as PostgreSQL
    participant W as Cleanup Worker (token=N)
    participant S3 as Object Storage

    User->>App: Permanently delete file
    Note over App,DB: Short DB Tx: irreversible PENDING_CLEANUP + revoke links + durable jobs
    App->>DB: File -> PENDING_PURGE, versions -> PENDING_CLEANUP, revoke share links
    App->>DB: Persist durable delete job per version (quota stays held)
    DB-->>App: Committed
    App-->>User: Deleted from user view (cleanup pending)

    Note over W,DB: Short DB Tx: claim lease, bump token=N, verify all 6 guards
    W->>DB: Claim job + verify PENDING_CLEANUP, matching key, no active refs, unexpired lease
    DB-->>W: Authorized (token=N, immutable object key)

    Note over W,S3: NO DB tx held during storage I/O
    W->>S3: Delete object by immutable key
    alt Confirmed deleted OR Confirmed absent (RD-05)
        S3-->>W: Deleted / Absent
        Note over W,DB: Atomic conditional Tx: PENDING_CLEANUP AND token=N AND key match -> PURGED
        W->>DB: PENDING_CLEANUP -> PURGED, release Pending Cleanup bytes ONCE, close job
        Note over W,DB: Stale worker (token < N) or repeat run updates 0 rows; file -> PURGED when all versions done
    else Transient error / timeout / unknown (RD-05)
        S3-->>W: Error / indeterminate
        W->>DB: Conditional update (token=N): keep PENDING_CLEANUP, schedule backoff retry (NO quota release!)
    end
```

---

## 6. Account Deletion and Purge

Covers `FR-29` and [`RD-02`](../03-hld.md#10-key-architectural-decisions--finalized-rd-01rd-05).

- **Immediate disablement (single DB Tx):** Disable account, invalidate all sessions and active sharing links, invalidate recovery tokens, and persist durable account-deletion cleanup jobs (cancelling active uploads and preventing in-flight finalization).
- **`7-day` recovery window:** Retained files stay untouched on storage while the account is disabled. Identity-verified recovery via single-use `15-min` email token re-enables the account and cancels the scheduled purge job — **revoked sharing links remain revoked** and cancelled uploads remain cancelled.
- **Post-expiry permanent purge:** After `7 days`, purge job transitions every owned file to `PENDING_PURGE` and enqueues version-level object cleanup jobs.
- **Metadata retention rule:** **Never delete file/version metadata rows containing physical object keys until storage confirms every associated object is deleted or absent.** Partial cleanup failures retry safely without stranding unreachable orphan blobs.

---

## 7. Failure and Concurrency Matrix

| Race / Failure Scenario | Expected Behaviour | Recovery / Consistency |
| --- | --- | --- |
| **Restore vs. permanent deletion** | Both require conditional state check (`SOFT_DELETED`); single atomic winner | Loser returns conflict/not-found; no resurrection |
| **Version creation vs. file deletion** | `Tx #2` checks file is still `ACTIVE` and `current` matches | If deleted, new version is fenced out & cleaned up |
| **Two simultaneous version restores** | Both check expected `current`; first wins, second rejected as conflict | History stays strictly ordered; loser cleans copy |
| **Concurrent quota reservations** | Per-user quota row lock serializes checks; excess request rejected | Quota never exceeded |
| **Storage delete OK, DB update fails** | Job lease expires; retry hits already-deleted object → `Confirmed absent` | Idempotent conditional Tx marks `PURGED` & releases once |
| **Storage delete timeout** | Outcome indeterminate (`RD-05`); quota stays held | Retry with backoff until confirmed deleted/absent |
| **Duplicate / stale cleanup execution** | Worker requires `PENDING_CLEANUP` + matching `fencing_token` + matching `object_key` (`0` rows if stale/already `PURGED`) | Stale worker cannot delete active content; quota released **at most once** |
| **Account recovery vs. scheduled purge** | Both require conditional account state (`DISABLED` + not yet purging) | If purge began, recovery denied cleanly; no half-purged account |
| **Pre-signed URL during deletion** | App sharing links revoke immediately; `≤ 5 min` storage URL may remain usable until TTL | Documented non-revocability limit ([Part 04](03-security-sharing.md#3-secure-file-sharing)) |

---

## 8. System Invariants

| Invariant | Enforcement | Guarantee Type |
| --- | --- | --- |
| **Ownership isolation** | Every query/mutation scoped by owner ID | **Strong (local DB)** |
| **Max `5` visible retained versions** | Atomic swap inside conditional version Tx | **Strong (local DB)** |
| **Quota conservation** | Mutually exclusive buckets; pessimistic per-user lock; single-release guard | **Strong (local DB)** |
| **Immutable object identity** | New unique key per version/restore; never overwrite bytes | **Strong (key design)** |
| **No resurrection after permanent deletion** | One-way `PENDING_PURGE → PURGED`; conditional checks reject restore | **Strong (local DB)** |
| **Safe cleanup (metadata retained)** | Keep object-key metadata until `DELETED` or `CONFIRMED_ABSENT` | **Strong (metadata) + Eventual (storage)** |
| **Eventual physical removal** | Durable at-least-once cleanup jobs + orphan reconciliation | **Eventual consistency** |

**Status note:** All flows and invariants in this document are **proposed designs (not yet implemented)** and must be validated with real PostgreSQL and S3-compatible container concurrency and failure-injection tests.
