# REST API Contracts — OBSTRIX

> **Document Status:** Implemented Reference — **30 controllers, 155 `@...Mapping` annotations** (`/api/v1/**` plus `/api/internal/maintenance`). Live on `https://obstrix-api.vercel.app` (via same-origin `/api/*` rewrite from `https://obstrix.vercel.app`).
> **Inputs:** [Requirements](01-requirements.md) · [HLD Overview](03-hld.md) · [Core Flows](hld/01-core-file-flows.md) · [Multipart Uploads](hld/02-multipart-uploads.md) · [Security & Sharing](hld/03-security-sharing.md) · [File Lifecycle](hld/04-file-lifecycle.md) · [Database Design](04-database-design.md) · [LLD](05-low-level-design.md)
> **Scope:** `/api/v1` REST conventions, baseline endpoint inventory, **[Phase 04 Implemented Route Supplement](#10-obstrix-phase-04--implemented-endpoint-supplement-53-active-routes)** (`52` `/api/v1/**` + `1` `/api/internal/maintenance`), RFC 9457 Problem Details contract, idempotency & concurrency guarantees, pagination/search, security/delivery headers, and Phase 3–04 validation/quarantine error codes.

**Contents:** [1. Conventions](#1-api-conventions) · [2. Baseline Inventory](#2-endpoint-inventory-36-total) · [3. MVP Contracts](#3-detailed-mvp-contracts) · [4. HTTP Status Codes](#4-http-status-codes) · [5. Error Contract](#5-error-response-contract-rfc-9457-problem-details) · [6. Idempotency & Concurrency](#6-idempotency-and-concurrency) · [7. Pagination & Search](#7-pagination-and-search) · [8. Security & Delivery](#8-security-and-file-delivery) · [9. Implementation Priority](#9-implementation-priority) · [10. Phase 04 Supplement](#10-obstrix-phase-04--implemented-endpoint-supplement-53-active-routes)

---

## 1. API Conventions

- **Base path & versioning:** URI path prefix `/api/v1`. Introduce `/api/v2` only for breaking changes; additive optional fields stay inside `v1`.
- **Resource naming:** Plural kebab-case nouns (`files`, `versions`, `shares`, `uploads/multipart`). Verbs appear only for true non-CRUD state transitions (`login`, `logout`, `resume`, `complete`, `restore`, `confirm`, `presign`).
- **HTTP methods:** `GET` (safe reads), `POST` (create / streaming upload / state transitions), `PUT` (idempotent part upload), `PATCH` (partial metadata update such as rename), `DELETE` (soft-delete, cancel, revoke, or permanent delete).
- **Identifiers, timestamps & sizes:** UUIDv4 strings for all resource IDs; ISO 8601 UTC timestamps (`2026-12-19T14:30:00Z`); integer **bytes** (`long`) for all sizes and quotas (`2 GiB = 2147483648`).
- **Data formats:** JSON (`application/json`) for control/metadata payloads. Raw binary HTTP streams (`application/octet-stream` or validated file MIME) for uploads and downloads — **never Base64 or JSON-wrapped bytes**.
- **Validation:** Strict Bean Validation on JSON DTOs plus server-side filename sanitization, allow-list checking (`10` types), and magic-byte sniffing on uploads. Reject unknown/unsupported fields cleanly where appropriate.
- **Authentication & CSRF:** Spring Session JDBC `HttpOnly` cookie (`SameSite=Lax`, `Secure` in HTTPS deployments). Every state-changing request (`POST`, `PUT`, `PATCH`, `DELETE`) requires a CSRF token fetched from `GET /api/v1/auth/csrf` and sent back in `X-XSRF-TOKEN`. *(Anonymous share reads are `GET` and do not require CSRF.)*
- **Pagination, filtering & sorting:** `1`-based `?page=1&size=20` (max `100`), search `?q=...`, type filter `?contentType=...`, deterministic `?sort=updatedAt,desc` tied by `fileId`.
- **Idempotency:** `Idempotency-Key` header required on upload creation endpoints (`upload_sessions` backed). See [Section 6](#6-idempotency-and-concurrency) for exact DB-backed guarantees and flagged gaps.
- **Correlation IDs:** Clients may send `X-Correlation-Id`; backend generates a UUID if absent, echoes it in response headers, includes it in RFC 9457 error bodies, and attaches it to redacted structured logs.
- **Rate limiting:** Enforced per HLD defaults (`5` failed logins / `15 min` per account + IP; `20` upload inits/min, `60` download inits/min, `120` metadata reads/min, `10` share creates/min, `240` part-auths/min per user; `30` share downloads/min per IP). Returns `429` with `Retry-After`.
- **Concurrency conflicts:** Optimistic locking on `files.lock_version` exposed via `ETag` (e.g., `"v3"`) and checked via `If-Match` on rename/version-replacement requests (`412 Precondition Failed` on mismatch).
- **Error format:** RFC 9457 **Problem Details** (`application/problem+json`) for all `4xx`/`5xx` JSON errors.

---

## 2. Endpoint Inventory (`36` Total)

Breakdown: **`11` MVP** · **`19` Phase 2** · **`3` Phase 3+** · **`3` Deferred (`RD-02` email provider pending)**.

### A. Identity & Authentication (`8`)

| Method | Route | Purpose | Auth | Success | Phase |
| --- | --- | --- | --- | --- | --- |
| `GET` | `/api/v1/auth/csrf` | Acquire CSRF token & cookie | Public | `200` | **MVP** |
| `POST` | `/api/v1/auth/register` | Create user + default `2 GiB` quota atomically (`RegistrationCoordinator`) | Public *(CSRF)* | `201` | **MVP** |
| `POST` | `/api/v1/auth/login` | Verify Argon2id credentials & rotate session | Public *(CSRF)* | `200` | **MVP** |
| `POST` | `/api/v1/auth/logout` | Invalidate server-side session & clear cookie | Session *(CSRF)* | `204` | **MVP** |
| `GET` | `/api/v1/auth/me` | Return current authenticated user summary | Session | `200` | **MVP** |
| `POST` | `/api/v1/account/deletion` | Disable account, revoke sessions/links, start `7d` window | Session *(CSRF)* | `202` | Deferred |
| `POST` | `/api/v1/account/recovery/request` | Request single-use `15-min` email recovery token | Public *(CSRF)* | `202` | Deferred |
| `POST` | `/api/v1/account/recovery/confirm` | Redeem recovery token & re-enable account | Public *(CSRF)* | `200` | Deferred |

### B. File Management (`7`)

| Method | Route | Purpose | Auth | Success | Phase |
| --- | --- | --- | --- | --- | --- |
| `POST` | `/api/v1/files` | Simple streaming binary upload (`≤ 100 MiB`) | Session *(CSRF)* | `201` | **MVP** |
| `GET` | `/api/v1/files` | List caller's active files (search, filter, sort, page) | Session | `200` | **MVP** |
| `GET` | `/api/v1/files/{fileId}` | Retrieve active file metadata (+ `ETag` lock version) | Session | `200` | **MVP** |
| `GET` | `/api/v1/files/{fileId}/content` | Stream active version binary content | Session | `200` | **MVP** |
| `PATCH` | `/api/v1/files/{fileId}` | Rename active file (`If-Match` optimistic guard) | Session *(CSRF)* | `200` | Phase 2 |
| `DELETE` | `/api/v1/files/{fileId}` | Soft-delete to `7d` recycle bin & revoke share links | Session *(CSRF)* | `204` | **MVP** |
| `POST` | `/api/v1/files/{fileId}/download-url` | Issue `5-min` pre-signed GET URL (`POST` avoids caching) | Session *(CSRF)* | `200` | Phase 3+ |

### C. File Versioning (`4`)

| Method | Route | Purpose | Auth | Success | Phase |
| --- | --- | --- | --- | --- | --- |
| `GET` | `/api/v1/files/{fileId}/versions` | List retained visible versions (`≤ 5`) | Session | `200` | Phase 2 |
| `POST` | `/api/v1/files/{fileId}/versions` | Upload new version (raw binary `≤ 100 MiB`; `> 100 MiB` uses multipart with `targetFileId`) | Session *(CSRF)* | `201` | Phase 2 |
| `GET` | `/api/v1/files/{fileId}/versions/{versionId}/content` | Stream specific retained version | Session | `200` | Phase 2 |
| `POST` | `/api/v1/files/{fileId}/versions/{versionId}/restore` | Copy historical version as new `ACTIVE` version | Session *(CSRF)* | `201` | Phase 2 |

### D. Multipart Uploads (`8`)

| Method | Route | Purpose | Auth | Success | Phase |
| --- | --- | --- | --- | --- | --- |
| `POST` | `/api/v1/uploads/multipart` | Initiate session (`≤ 1 GiB`, optional `targetFileId`) | Session *(CSRF)* | `201` | Phase 2 |
| `GET` | `/api/v1/uploads/multipart/{uploadId}` | Get session state & confirmed manifest progress | Session | `200` | Phase 2 |
| `PUT` | `/api/v1/uploads/multipart/{uploadId}/parts/{partNumber}` | Stream proxied binary part (`≤ 8 MiB`) | Session *(CSRF)* | `200` | Phase 2 |
| `POST` | `/api/v1/uploads/multipart/{uploadId}/parts/{partNumber}/presign` | Issue `15-min` pre-signed `UploadPart` URL | Session *(CSRF)* | `200` | Phase 3+ |
| `POST` | `/api/v1/uploads/multipart/{uploadId}/parts/{partNumber}/confirm` | Record tentative direct-uploaded part ETag | Session *(CSRF)* | `200` | Phase 3+ |
| `POST` | `/api/v1/uploads/multipart/{uploadId}/resume` | Reconcile `ListParts` & return missing part plan | Session *(CSRF)* | `200` | Phase 2 |
| `POST` | `/api/v1/uploads/multipart/{uploadId}/complete` | Verify `8`-point manifest & finalize (`201` if verified/available; `202` if verification pending) | Session *(CSRF)* | `201` / `202` | Phase 2 *(P3+ `202`)* |
| `DELETE` | `/api/v1/uploads/multipart/{uploadId}` | Cancel session & enqueue abort cleanup | Session *(CSRF)* | `204` | Phase 2 |

### E. Recycle Bin (`3`)

| Method | Route | Purpose | Auth | Success | Phase |
| --- | --- | --- | --- | --- | --- |
| `GET` | `/api/v1/trash` | List caller's soft-deleted files (`purgeAfter` shown) | Session | `200` | Phase 2 |
| `POST` | `/api/v1/trash/{fileId}/restore` | Restore deleted file (auto-suffix on clash) | Session *(CSRF)* | `200` | Phase 2 |
| `DELETE` | `/api/v1/trash/{fileId}` | Manually permanently delete (async cleanup) | Session *(CSRF)* | `202` | Phase 2 |

### F. Sharing (`4`)

| Method | Route | Purpose | Auth | Success | Phase |
| --- | --- | --- | --- | --- | --- |
| `POST` | `/api/v1/shares` | Create revocable link pinned to immutable `versionId` | Session *(CSRF)* | `201` | Phase 2 |
| `GET` | `/api/v1/shares` | List caller's sharing links (never returns raw token) | Session | `200` | Phase 2 |
| `DELETE` | `/api/v1/shares/{shareLinkId}` | Revoke sharing link immediately | Session *(CSRF)* | `204` | Phase 2 |
| `GET` | `/api/v1/public/shares/{token}` | Stream shared file (or issue bounded `≤ 5 min` URL in P3+) | Public *(rate-limited)* | `200` | Phase 2 |

### G. Storage Quota (`2`)

| Method | Route | Purpose | Auth | Success | Phase |
| --- | --- | --- | --- | --- | --- |
| `GET` | `/api/v1/quota` | Quota summary (`limit`, `used`, `reserved`, `available`) | Session | `200` | **MVP** |
| `GET` | `/api/v1/quota/breakdown` | Disjoint `5`-bucket storage breakdown | Session | `200` | Phase 2 |

---

## 3. Detailed MVP Contracts

### 3.1 Register — `POST /api/v1/auth/register` (`201 Created`)
```json
// Request (headers: Content-Type: application/json, X-XSRF-TOKEN)
{ "email": "alice@example.com", "password": "correct-horse-battery-staple" }

// Response (201) — does not auto-log in; avoids silent session side-effects
{
  "userId": "a2b8c3d4-1111-4444-8888-1234567890ab",
  "email": "alice@example.com",
  "accountStatus": "ACTIVE",
  "createdAt": "2026-12-19T14:30:00Z"
}
```

### 3.2 Login — `POST /api/v1/auth/login` (`200 OK`)
```json
// Request
{ "email": "alice@example.com", "password": "correct-horse-battery-staple" }

// Response (200) + Set-Cookie: SESSION=<opaque-id>; HttpOnly; Secure; SameSite=Lax; Path=/
{
  "userId": "a2b8c3d4-1111-4444-8888-1234567890ab",
  "email": "alice@example.com",
  "accountStatus": "ACTIVE"
}
```

### 3.3 Current User — `GET /api/v1/auth/me` (`200 OK`)
```json
{
  "userId": "a2b8c3d4-1111-4444-8888-1234567890ab",
  "email": "alice@example.com",
  "accountStatus": "ACTIVE",
  "createdAt": "2026-12-19T14:30:00Z"
}
```

### 3.4 Simple Streaming Upload — `POST /api/v1/files` (`201 Created`)

> **Why raw binary streaming + `X-Expected-File-Size`:** Standard servlet multipart parsing often spools payloads to `/tmp`, and **browser JavaScript cannot manually set `Content-Length`**. Sending raw binary bytes with `X-Expected-File-Size` preserves end-to-end bounded-memory streaming straight into `LimitedDigestInputStream`.

- **Required request headers:**
  - `Content-Type: application/octet-stream` (or declared file MIME; server still verifies magic bytes!)
  - `X-Expected-File-Size: 5242880` (**required upfront before quota reservation**, `1 .. 104857600`; browser/HTTP client manages `Content-Length` automatically)
  - `X-Upload-Filename: report%202026.pdf` (UTF-8 percent-encoded original filename; sanitized server-side)
  - `X-Duplicate-Policy: KEEP_BOTH` (`KEEP_BOTH` | `NEW_VERSION` | `CANCEL`)
  - `Idempotency-Key: <client-uuid-or-opaque-key>` (user-scoped retry safety)
- **Optional request headers:**
  - `X-Content-SHA256: <64-char-lowercase-hex>` (recommended; verified against server-computed SHA-256)
  - `X-Content-Type: application/pdf` (hint only; validated alongside extension & magic bytes)
- **Size validation rules:** When `Content-Length` is present on a raw binary request, verify it matches `X-Expected-File-Size` (`400` on mismatch). Always count **actual streamed bytes** inside `LimitedDigestInputStream`: abort immediately if oversized (`> X-Expected-File-Size` or `> 100 MiB` → `413` / `422`), reject undersized after stream ends (`422`), and never trust client-provided size alone.
- **Request body:** Raw binary file bytes (streamed; **no Base64 / JSON wrapping**).

```json
// Response (201) + ETag: "v0" + Location: /api/v1/files/f7e6d5c4-...
{
  "fileId": "f7e6d5c4-2222-4444-9999-abcdef012345",
  "displayName": "report 2026.pdf",
  "versionId": "99887766-3333-4444-8888-fedcba654321",
  "versionNumber": 1,
  "sizeBytes": 5242880,
  "contentType": "application/pdf",
  "sha256": "<64-char-lowercase-hex-sha256-of-uploaded-bytes>",
  "lockVersion": 0,
  "createdAt": "2026-12-19T14:32:10Z",
  "updatedAt": "2026-12-19T14:32:10Z"
}
```

### 3.5 List Files — `GET /api/v1/files?page=1&size=20&sort=updatedAt,desc&q=report` (`200 OK`)
```json
{
  "items": [
    {
      "fileId": "f7e6d5c4-2222-4444-9999-abcdef012345",
      "displayName": "report 2026.pdf",
      "sizeBytes": 5242880,
      "contentType": "application/pdf",
      "versionCount": 1,
      "updatedAt": "2026-12-19T14:32:10Z"
    }
  ],
  "page": 1,
  "size": 20,
  "totalItems": 1,
  "totalPages": 1
}
```

### 3.6 File Metadata — `GET /api/v1/files/{fileId}` (`200 OK`)
Returns the same metadata fields as Section 3.4 plus `"fileState": "ACTIVE"` and `"versionCount": 1`, with header `ETag: "v0"`.

### 3.7 Download — `GET /api/v1/files/{fileId}/content` (`200 OK`)
Response headers:
```http
HTTP/1.1 200 OK
Content-Type: application/pdf
Content-Length: 5242880
Content-Disposition: attachment; filename="report_2026.pdf"; filename*=UTF-8''report%202026.pdf
X-Content-Type-Options: nosniff
Cache-Control: private, no-store
X-Correlation-Id: 5b9d...
```
Body: raw binary stream (closed via `ObjectStreamHandle` `try-with-resources`).

### 3.8 Soft Delete — `DELETE /api/v1/files/{fileId}` (`204 No Content`)
Empty body. Moves file to recycle bin for `7 days`, revokes pinned sharing links immediately; quota stays charged.

### 3.9 Storage Usage — `GET /api/v1/quota` (`200 OK`)
```json
{
  "limitBytes": 2147483648,
  "committedBytes": 5242880,
  "reservedBytes": 0,
  "availableBytes": 2142240768,
  "updatedAt": "2026-12-19T14:32:10Z"
}
```
*(In Phase 2, `/api/v1/quota/breakdown` splits `committedBytes` into `activeBytes`, `historicalBytes`, `recycleBinBytes`, and `pendingCleanupBytes`.)*

---

## 4. HTTP Status Codes

| Code | Usage in This API |
| --- | --- |
| **`200`** | Successful read, login, rename, part upload, resume plan, restore-from-trash, signed URL issue |
| **`201`** | Created: register, simple/version upload, multipart init/complete (proxied), version restore, share link create |
| **`202`** | Accepted for async work: direct multipart `PENDING_VERIFICATION`, permanent delete cleanup, account delete/recovery |
| **`204`** | No Content: logout, soft-delete, upload cancel, share link revoke |
| **`400`** | Malformed JSON, missing/invalid `X-Expected-File-Size` or `Idempotency-Key`, `Content-Length` mismatch, bad query param |
| **`401`** | Unauthenticated, expired session, or invalid login credentials |
| **`403`** | Missing/invalid CSRF token, disabled account, or denied operation on an authenticated scope |
| **`404`** | Resource missing **OR owned by another user** *(anti-IDOR: never leak existence!)* |
| **`409`** | Duplicate email, active filename clash (`CANCEL` policy), invalid state transition, or idempotency payload conflict |
| **`410`** | Expired or revoked public sharing link / expired recovery token |
| **`412`** | Optimistic concurrency failure (`If-Match` ≠ current `lockVersion`) |
| **`413`** | File/part exceeds max upload limit (`100 MiB` simple / `8 MiB` part / `1 GiB` multipart) |
| **`415`** | Unsupported file type / MIME or magic-byte mismatch against allow-list |
| **`422`** | Semantically invalid request: **insufficient storage quota**, SHA-256 mismatch, size mismatch, incomplete manifest |
| **`429`** | Rate limit exceeded (login failures, upload/download/share/part-auth caps) — includes `Retry-After` |
| **`500`** | Unexpected internal server error (redacted generic detail + `correlationId`) |
| **`503`** | **External storage or database dependency temporarily unavailable** (includes `Retry-After` when appropriate) |

**Clear separation:** Quota exceeded = **`422`** (`QUOTA_EXCEEDED`); rate limit = **`429`** (`RATE_LIMIT_EXCEEDED`); physical storage outage = **`503`** (`STORAGE_UNAVAILABLE`).

---

## 5. Error Response Contract (RFC 9457 Problem Details)

All JSON errors return `Content-Type: application/problem+json`. Never leak stack traces, SQL errors, internal object keys, session IDs, raw tokens, or storage credentials.

| Field | Purpose |
| --- | --- |
| `type` | Stable URI classifying the error (`https://api.objectstorage.local/problems/<slug>`) |
| `title` | Short human-readable summary |
| `status` | Matching HTTP status code |
| `detail` | Safe, actionable client explanation |
| `instance` | Request URI path (query tokens redacted!) |
| `errorCode` | Machine-readable app code (e.g., `QUOTA_EXCEEDED`, `VALIDATION_FAILED`) |
| `correlationId` | Matches `X-Correlation-Id` for log tracing |
| `errors` *(optional)* | Field-level validation list (`field`, `message`) |

```json
// Example 1: Validation error (400)
{
  "type": "https://api.objectstorage.local/problems/validation-failed",
  "title": "Validation Failed",
  "status": 400,
  "detail": "One or more request fields are invalid.",
  "instance": "/api/v1/auth/register",
  "errorCode": "VALIDATION_FAILED",
  "correlationId": "c1f8a210-33aa-4b11-9c22-112233445566",
  "errors": [{ "field": "email", "message": "Must be a valid email address." }]
}

// Example 2: Insufficient quota (422)
{
  "type": "https://api.objectstorage.local/problems/quota-exceeded",
  "title": "Storage Quota Exceeded",
  "status": 422,
  "detail": "Available quota (500 MiB) is insufficient for this upload.",
  "instance": "/api/v1/files",
  "errorCode": "QUOTA_EXCEEDED",
  "correlationId": "d92e1455-77bb-4c88-9001-aabbccddeeff"
}
```

---

## 6. Idempotency and Concurrency

### Deterministic `request_fingerprint` (`upload_sessions`)

For upload creation endpoints, compute a lowercase hex SHA-256 digest over canonicalized attributes:
`operationType | targetFileId | normalizedFilename | expectedSizeBytes | duplicatePolicy | expectedSha256Hex` (empty string when optional field is absent). Store alongside `UNIQUE (owner_user_id, idempotency_key)` on `upload_sessions` ([Database Design](04-database-design.md)).

| Operation | Idempotency Mechanism | DB Backing (`04-database-design.md`) | Behaviour on Repeat |
| --- | --- | --- | --- |
| **Simple / version / multipart upload create** | Required `Idempotency-Key` + `request_fingerprint` (user-scoped) | `UNIQUE (owner_user_id, idempotency_key)` + `request_fingerprint` | Matching + `COMPLETED` → replay (no dup version/quota charge). Matching + `UPLOADING` → return/resume session. Matching + processing (`INITIATING`/`COMPLETING`/`PENDING_VERIFICATION`) → `409 UPLOAD_IN_PROGRESS` + status link. Conflicting fingerprint → `409 IDEMPOTENCY_CONFLICT` |
| **Multipart part upload** | Naturally idempotent per `(uploadId, partNumber)` | Composite PK `(upload_id, part_number)` | Replaces tentative/unfinalized part while `UPLOADING` |
| **Multipart complete** | Conditional `UPLOADING → COMPLETING` | `session_state` + `fencing_token` | **`201 Created`** *only* when verified/available (`COMPLETED`); **`202 Accepted`** with `Location: /api/v1/uploads/multipart/{uploadId}` whenever verification remains pending (`PENDING_VERIFICATION`), regardless of transfer mode. Frontend polls `GET .../multipart/{uploadId}` until terminal. Duplicate after `COMPLETED` replays result; racing call gets `409` |
| **Soft delete / cancel / revoke** | Naturally idempotent state transition | Conditional `UPDATE` on state column | Already deleted/cancelled/revoked returns `204` |
| **Rename / version replace** | Optimistic concurrency (`If-Match: "vN"`) | `files.lock_version` | Stale `ETag` returns `412 Precondition Failed` |
| **Share link create / version restore** | **NOT key-idempotent initially** | *No `idempotency_key` column (no extra table)* | **Automatic retries are unsafe** until dedicated idempotency support exists |

- **Conservative byte guarantee:** When `X-Content-SHA256` is omitted, metadata fingerprinting alone **cannot establish identical file bytes** — it guarantees only matching normalized request metadata under that key.
- **Initial retention:** Retain `upload_sessions` idempotency records for **`≥ 7 days`** (covers `24h` inactivity expiry plus recovery/retry grace; configurable later).

---

## 7. Pagination and Search

- **Parameters:** `page` (`1`-based, default `1`), `size` (default `20`, min `1`, max `100`), `q` (case-insensitive filename substring), `contentType` (exact MIME filter from allow-list), `sort` (`field,dir`).
- **Allowed sort fields:** `updatedAt`, `createdAt`, `displayName`, `sizeBytes` (default `updatedAt,desc`). Reject unknown sort fields with `400`.
- **Deterministic tie-breaker:** Always append `fileId ASC` so pagination stays stable across identical timestamps.
- **Response metadata:** `items`, `page`, `size`, `totalItems`, `totalPages`. Offset pagination is used initially; cursor pagination stays deferred until large per-user catalogs justify it.

---

## 8. Security and File Delivery

- **Session cookies:** `HttpOnly`, `SameSite=Lax`, `Secure` (prod HTTPS), rotated on login, invalidated on logout/disable (`24h` idle / `7d` max).
- **CSRF token lifecycle (Spring Security aligned, same-origin `RD-01`):**
  1. *Initial load:* SPA calls `GET /api/v1/auth/csrf` to obtain the CSRF cookie/token before showing mutating auth forms.
  2. *Login & registration:* Both `POST /api/v1/auth/register` and `POST /api/v1/auth/login` require the current `X-XSRF-TOKEN`.
  3. *After login:* Spring Security rotates the session ID and invalidates the pre-login CSRF token — **SPA must fetch a fresh CSRF token** (`GET /api/v1/auth/csrf`) immediately after successful login.
  4. *Authenticated mutations:* Attach current `X-XSRF-TOKEN` on every `POST`, `PUT`, `PATCH`, and `DELETE`.
  5. *Logout:* `POST /api/v1/auth/logout` requires the valid current `X-XSRF-TOKEN`.
  6. *After logout:* Session and token are cleared — **SPA fetches a fresh CSRF token** before the next login/registration attempt.
  7. *Authentication & CSRF error handling:*
     - **`401` (expired or missing authentication):** clear client auth state, refresh CSRF token if needed, and redirect to login.
     - **`403` (insufficient permission):** retain valid authentication and display a permission-denied message — **do not automatically log out on every `403`**.
     - **Invalid or expired CSRF token (`403` with CSRF error code):** refresh CSRF state via `GET /api/v1/auth/csrf` and let the user resubmit explicitly — **never automatically blind-retry state-changing requests**.
- **Ownership:** Every authenticated file/version/upload/share/trash route scopes lookup by `(resourceId, sessionUserId)` and returns `404` on foreign resources (never leaking existence).
- **Download headers:** `Content-Disposition: attachment` (never `inline`), `X-Content-Type-Options: nosniff`, `Content-Length` when known, `Cache-Control: private, no-store`, and `Referrer-Policy: no-referrer` on public share pages.
- **Expired/revoked links:** `GET /api/v1/public/shares/{token}` returns `410 Gone` for expired or revoked tokens (generic body, zero file metadata).
- **Pre-signed URL limits (Phase 3+):** Download URLs `≤ 5 min` (`min(5 min, remaining share TTL)` for shares); upload part URLs `≤ 15 min`. Previously issued URLs **cannot be immediately revoked** before expiry.
- **Redaction:** Never log raw sharing tokens, `Cookie` / `X-XSRF-TOKEN`, passwords, recovery tokens, or signed URL query strings.

---

## 9. Implementation Priority

Build the **smallest end-to-end MVP slice first** (`11` endpoints), validating real PostgreSQL 17 + object storage streaming before adding Phase 2–3 features:

1. `GET /api/v1/auth/csrf` → CSRF acquisition
2. `POST /api/v1/auth/register` → Atomic `1:1` user + `2 GiB` quota (`RegistrationCoordinator`)
3. `POST /api/v1/auth/login` · `POST /api/v1/auth/logout` · `GET /api/v1/auth/me` → Session lifecycle
4. `POST /api/v1/files` → Bounded-memory streaming upload (`≤ 100 MiB`, inline SHA-256, quota reserve)
5. `GET /api/v1/files` · `GET /api/v1/files/{fileId}` → List & metadata
6. `GET /api/v1/files/{fileId}/content` → Streamed download (`AutoCloseable` handle)
7. `DELETE /api/v1/files/{fileId}` → Soft delete to recycle bin
8. `GET /api/v1/quota` → Storage usage summary

Only after those `11` endpoints pass integration, security (IDOR/CSRF), and streaming tests proceed to Versioning, Recycle Bin, Sharing, Multipart/Resume (Phase 2), Direct Pre-signed Transfers (Phase 3+), and Account Recovery (Deferred pending `RD-02`).

### Multipart Resumable Discovery Addition (Prompt 74)
- `GET /api/v1/uploads/multipart` — Returns the authenticated user's active/resumable multipart sessions (`INITIATING`, `UPLOADING`, `COMPLETING`, `PENDING_VERIFICATION`, unexpired) ordered by `last_activity_at DESC` so browser refresh and cross-device resume can discover pending sessions without exposing `objectKey` or `providerUploadId`.
- `POST /api/v1/uploads/multipart/{uploadId}/pause` — Optional `204` observable pause hook recording `MULTIPART_UPLOAD_PAUSED` without extending `24h` expiry or changing backend `session_state` (`UPLOADING`).

### Advanced File Validation Error Codes (OBSTRIX Phase 3)
All validation failures return RFC 9457 `application/problem+json` with safe, non-disclosing messages (never exposing object keys, parser internals, archive entry names, or stack traces):
- `415 Unsupported Media Type` — `UNSUPPORTED_MEDIA_TYPE`: disallowed extension, declared MIME mismatch, executable/script/HTML/SVG/XML signature, invalid MP4 brand/box, or binary NUL bytes inside `.txt`/`.csv`.
- `422 Unprocessable Entity` — `INVALID_ARCHIVE_STRUCTURE`: generic ZIP disguised as OOXML, cross-type Office mismatch, zip-slip/traversal/duplicate entry, macro payload, nested archive, executable entry, XXE declaration, or exceeded archive entry/expansion/ratio limit.
- `422 Unprocessable Entity` — `IMAGE_DIMENSIONS_EXCEEDED`: malformed/truncated image header, width or height `> 16,384`, decoded pixel count `> 64,000,000`, or JPEG metadata scan `> 2 MiB`.

---

## 10. OBSTRIX Phase 04 — Implemented Endpoint Supplement (`53` Active Routes)

The running Spring Boot backend implements **`53` mapped routes across `16` controllers** (`52` under `/api/v1/**` and `1` under `/api/internal`). In addition to the implemented baseline routes in Section 2 (`33` active; `3` `account/*` remain Deferred), the following routes are live and verified:

### Activity & Telemetry (`ActivityController` — `2`)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `GET` | `/api/v1/activity` | Session | Paginated owner-scoped upload/download/lifecycle events |
| `GET` | `/api/v1/activity/summary` | Session | Real aggregate counts for caller's activity |

### Upload Scan Status & Multipart Additions (`UserScanStatusController` — `1`, `MultipartUploadController` — `+4`)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `GET` | `/api/v1/uploads/scans` | Session | Owner-scoped pending/scanning/rejected malware scan states |
| `GET` | `/api/v1/uploads/multipart/config` | Session | Active transfer limits, chunk sizes, and direct-mode flags |
| `GET` | `/api/v1/uploads/multipart` | Session | List caller's resumable multipart sessions |
| `POST` | `/api/v1/uploads/multipart/{uploadId}/pause` | Session *(CSRF)* | Observable pause hook (does not extend `24h` expiry) |
| `POST` | `/api/v1/uploads/multipart/{uploadId}/verify` | Session *(CSRF)* | Re-trigger/check verification state for assembled session |

### Administration (`AdminAnalyticsController` — `5`, `AdminUserManagementController` — `8`)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `GET` | `/api/v1/admin/overview` | `ADMIN` | Platform user/file/storage aggregate metrics |
| `GET` | `/api/v1/admin/users` | `ADMIN` | Paginated user management list (approval, role, quota usage) |
| `GET` | `/api/v1/admin/storage` | `ADMIN` | Logical quota bucket breakdown and platform cap |
| `GET` | `/api/v1/admin/transfers` | `ADMIN` | Aggregate transfer/outcome counts (real DB rows) |
| `GET` | `/api/v1/admin/health` | `ADMIN` | DB, SeaweedFS (`GET` probe), ClamAV reachability, signature freshness, and scan statistics |
| `GET` | `/api/v1/admin/pending-count` | `ADMIN` | Pending registration approval count |
| `POST` | `/api/v1/admin/users/{userId}/approve` | `ADMIN` *(CSRF)* | Approve pending account |
| `POST` | `/api/v1/admin/users/{userId}/reject` | `ADMIN` *(CSRF)* | Reject pending account |
| `POST` | `/api/v1/admin/users/{userId}/suspend` | `ADMIN` *(CSRF)* | Suspend active user & invalidate Spring Session rows |
| `POST` | `/api/v1/admin/users/{userId}/reactivate` | `ADMIN` *(CSRF)* | Reactivate suspended user |
| `PATCH` | `/api/v1/admin/users/{userId}/quota` | `ADMIN` *(CSRF)* | Update user quota within platform budget |
| `POST` | `/api/v1/admin/users/bulk-approve` | `ADMIN` *(CSRF)* | Approve multiple pending accounts |
| `GET` | `/api/v1/admin/audit-logs` | `ADMIN` | Immutable admin action audit history |

### Internal Maintenance (`InternalMaintenanceController` — `1`)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `GET` | `/api/internal/maintenance` | Internal | Maintenance status probe (never exposed publicly through Nginx) |

### Quarantine & Malware Scanning Semantics (Phase 04)
- **Quarantine-first uploads:** Simple, new-version, multipart proxied, and direct pre-signed uploads return **`202 Accepted`** (pending scan) when ClamAV verification is queued asynchronously, and remain blocked from download, preview, sharing, and signed `GET` URL issuance until `scan_status = 'CLEAN'`.
- **Failure responses (RFC 9457, non-disclosing):**
  - `409 Conflict` / `423` / quarantine gate: un-scanned or rejected file requested for download/preview/share/presign.
  - `422 Unprocessable Entity` — `MALWARE_DETECTED` *(persisted scan error code)*: infected payload quarantined and scheduled for physical deletion (`PENDING_CLEANUP`) before quota release.
  - `503 Service Unavailable` — `SCANNER_UNAVAILABLE`: ClamAV unreachable, timed out, stale signatures, or exceeded scan limit (**fail closed** — never treated as `CLEAN`).

### Email Ownership Verification Additions (`EmailVerificationController` — `2`, Phase 05 / 05.2)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `POST` | `/api/v1/auth/register` *(email-first mode)* | Public *(CSRF, IP-limited)* | Returns neutral **`202 Accepted`**; ignores any supplied password (stores `!UNSET!` sentinel). Reissues `#token=` link for unverified accounts; never modifies verified accounts. *(Legacy `201` password mode only when `EMAIL_VERIFICATION_REQUIRED=false`.)* |
| `POST` | `/api/v1/auth/email-verification/confirm` | Public *(CSRF, IP-limited)* | Accepts `{ token, password }` (`12–128` chars). Atomically consumes token, sets Argon2id password, verifies email, kills pre-existing sessions, invalidates other tokens, and refuses already-verified accounts. |
| `POST` | `/api/v1/auth/email-verification/resend` | Public or Session *(CSRF, IP-limited)* | Invalidates previous unused tokens, enforces `60s` cooldown + hourly cap; anonymous calls always return neutral `202` (no enumeration). |

- **Phase 05 / 05.2 error codes (RFC 9457, non-disclosing):**
  - `403 Forbidden` — `EMAIL_NOT_VERIFIED`: storage **and** privileged `/api/v1/admin/**` endpoints blocked until email ownership is verified (self-recovery/auth routes stay open).
  - `409 Conflict` — `EMAIL_NOT_VERIFIED`: admin approval/bulk-approval blocked for unverified accounts.
  - `400 Bad Request` — `INVALID_OR_EXPIRED_TOKEN`: generic error for malformed, expired, invalidated, replayed, or already-verified claim token (never echoes raw token).
  - `429 Too Many Requests` — `RESEND_COOLDOWN` / `RESEND_LIMIT_EXCEEDED`: authenticated resend throttled (`Retry-After` header included).
  - `503 Service Unavailable` — `EMAIL_DELIVERY_UNAVAILABLE`: SMTP temporarily unreachable during authenticated resend.

### Forgot Password & Password Recovery (`PasswordResetController` — `2`, Phase 06)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `POST` | `/api/v1/auth/password-reset/request` | Public *(CSRF, IP-limited)* | Always returns generic `202 Accepted` (anti-enumeration, async SMTP). Issues `15m` `#token=` reset link strictly for verified, active, non-suspended, non-rejected accounts (`60s` cooldown + hourly cap). |
| `POST` | `/api/v1/auth/password-reset/confirm` | Public *(CSRF, IP-limited)* | Accepts `{ token, password }` (`12–128` chars). Atomically consumes token, updates Argon2id password, revokes all sessions & remaining reset tokens, never auto-authenticates, and sends a change notification email. |

### TOTP Two-Factor Authentication (`MfaController` — `6`, Phase 07)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `GET` | `/api/v1/auth/mfa/status` | Session | Returns MFA availability, enabled/pending state, remaining recovery codes, and last `20` secret-free `mfa_audit_events`. |
| `POST` | `/api/v1/auth/mfa/enroll/start` | Session *(CSRF)* | Verified/approved/active users only. Requires current password; creates `10m` `PENDING` AES-256-GCM secret and returns `{ manualKey, otpauthUri, expiresAt }` once (issuer `OBSTRIX`). |
| `POST` | `/api/v1/auth/mfa/enroll/confirm` | Session *(CSRF)* | Verifies 6-digit OTP, marks `ENABLED`, records `last_used_time_step`, revokes other sessions, emails notice, and returns `10` single-use recovery codes once. |
| `POST` | `/api/v1/auth/mfa/recovery-codes/regenerate` | Session *(CSRF)* | Requires current password + fresh OTP; replaces all recovery codes and revokes other sessions. |
| `POST` | `/api/v1/auth/mfa/disable` | Session *(CSRF)* | Requires current password + valid OTP or recovery code; removes MFA state, invalidates challenges, and revokes other sessions (`204`). |
| `POST` | `/api/v1/auth/mfa/verify` | Challenge Session *(CSRF, IP-limited)* | Completes 5-minute login challenge bound to `(userId, sessionId)` with OTP or single-use recovery code. Re-checks `REJECTED`/`SUSPENDED`, rotates session ID & CSRF token on success, and locks after `5` failed attempts (`429 MFA_CHALLENGE_LOCKED`). |

- **Phase 07 error codes (RFC 9457, non-disclosing):** `MFA_ALREADY_ENABLED` (`409`), `MFA_NOT_ENABLED` (`409`), `MFA_NO_PENDING_ENROLLMENT` (`400`), `MFA_ENROLLMENT_EXPIRED` (`400`), `MFA_NOT_ELIGIBLE` (`403`), `MFA_UNAVAILABLE` (`503`), `INVALID_OTP` (`400`), `INVALID_RECOVERY_CODE` (`400`), `INVALID_MFA_CHALLENGE` (`401`), `MFA_CHALLENGE_LOCKED` (`429`), `INVALID_MFA_REQUEST` (`400`).

### Device & Session Management (`UserSessionController` — `5`, Phase 08)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `GET` | `/api/v1/auth/sessions` | Session | Lists caller's active, non-revoked sessions joined against `SPRING_SESSION` with opaque `sessionId`, `current` flag, browser/OS/device category, masked IP, auth method, login/last-activity/expiry times. |
| `GET` | `/api/v1/auth/sessions/history` | Session | Paginated `login_history_events` (`page>=1`, `1<=size<=100`) covering success, failure, MFA, recovery code, logout, revocation, reset, and expiry events. |
| `DELETE` | `/api/v1/auth/sessions/{publicSessionId}` | Session *(CSRF)* | Idempotently revokes one owned session (`404` missing/foreign; `409 USE_NORMAL_LOGOUT` for caller's current session). |
| `POST` | `/api/v1/auth/sessions/revoke-others` | Session *(CSRF)* | Requires current password (+ OTP/recovery code if MFA enabled). Revokes all other sessions while preserving current; sends async email alert. |
| `POST` | `/api/v1/auth/sessions/revoke-all` | Session *(CSRF)* | Requires current password (+ OTP/recovery code if MFA enabled). Revokes all sessions everywhere including current, clears cookie & pending MFA challenges; sends async email alert. |

- **Phase 08 error codes (RFC 9457):** `SESSION_NOT_FOUND` (`404`), `SESSION_REVOKED` (`401`), `USE_NORMAL_LOGOUT` (`409`).

### Distributed Rate Limiting Policy Matrix (Phase 09)
| Endpoint / Operation | Algorithm | Key Dimension | Limit & Window |
| --- | --- | --- | --- |
| `POST /api/v1/auth/register` | Strict window | Trusted client IP (HMAC) | `10 / 15 min` |
| `POST /api/v1/auth/login` | Atomic permit window | Trusted IP + Email (HMAC) | `5 failures / 15 min` each (+ `10 / 15m` MFA challenge/user) |
| `POST /api/v1/auth/email-verification/confirm` | Strict window | Trusted IP (HMAC) | `30 / 15 min` |
| `POST /api/v1/auth/email-verification/resend` | Strict window | Trusted IP (HMAC) + DB cooldown | `20 / 1 hr` (+ `60s` / `5/hr` account) |
| `POST /api/v1/auth/password-reset/request` | Strict window | Trusted IP (HMAC) + DB cooldown | `20 / 1 hr` (+ `60s` / `5/hr` account) |
| `POST /api/v1/auth/password-reset/confirm` | Strict window | Trusted IP (HMAC) | `30 / 15 min` |
| `POST /api/v1/auth/mfa/*` | Strict window | User / Trusted IP (HMAC) | Enroll/confirm `10/15m`, regen/disable `5/15m`, verify `20/15m/IP` |
| `DELETE/POST /api/v1/auth/sessions/*` | Strict window | User (HMAC) | Single `30/15m`, bulk `10/15m` |
| `GET /api/v1/public/shares/{token}` | Token bucket | Trusted IP (HMAC) | `30 / 1 min` burst+refill |
| `POST /api/v1/shares` | Token bucket | User (HMAC) | `10 / 1 min` burst+refill |
| `POST /api/v1/files`, `/versions`, `/uploads/multipart` | Token bucket | User (HMAC) | `20 / 1 min` init burst+refill |
| `POST /uploads/multipart/{id}/parts/{n}/presign` | Token bucket | User (HMAC) | `240 / 1 min` burst+refill |
| `POST /uploads/multipart/{id}/verify` | Token bucket | User (HMAC) | `60 / 1 min` burst+refill |
| `/api/v1/admin/**` mutations | Token bucket | Admin actor (HMAC) | `60 / 1 min` burst+refill |

- **Responses:** `429 Too Many Requests` (`RATE_LIMIT_EXCEEDED`, accurate `Retry-After` seconds); `503 Service Unavailable` (`RATE_LIMITER_UNAVAILABLE`, fail-closed on PostgreSQL outage, `Retry-After: 5`).

### Notifications & Admin Security (`NotificationController` — `6`, `AdminSecurityController` — `3`, Phase 10)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `GET` | `/api/v1/notifications` | Session | Paginated owner-scoped notifications (`unreadOnly`, `page`, `size`). |
| `GET` | `/api/v1/notifications/unread-count` | Session | Caller's unread count for header bell badge. |
| `POST` | `/api/v1/notifications/{id}/read` | Session *(CSRF)* | Mark owned notification read (`404` foreign/missing). |
| `POST` | `/api/v1/notifications/read-all` | Session *(CSRF)* | Mark all caller's unread notifications read. |
| `GET` / `PUT` | `/api/v1/notifications/preferences` | Session *(CSRF on PUT)* | Optional quota/suspicious email preferences; essential security alerts stay mandatory. |
| `GET` | `/api/v1/admin/security/summary` | `ADMIN` | Last 24h KPIs + real 7d & 30d daily trend series. |
| `GET` | `/api/v1/admin/security/events` | `ADMIN` | Filterable paginated security events & incidents. |
| `PATCH` | `/api/v1/admin/security/events/{id}` | `ADMIN` *(CSRF)* | Update incident status (`OPEN`/`INVESTIGATING`/`RESOLVED`/`FALSE_POSITIVE`) + sanitized notes, logged to `admin_audit_logs`. |

### Account Deletion & 7-Day Recovery (`AccountDeletionController` - `3`, Phase 11)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `POST` | `/api/v1/account/delete` | Session *(CSRF)* | Requires current password, TOTP/recovery code (when MFA enabled), and literal `"DELETE"`. Protects last active approved admin (`409 LAST_ADMIN_PROTECTED`). Immediately revokes sessions, MFA challenges, verification/reset/recovery tokens, sharing links, and active uploads; preserves files, versions, trash, and quota for a 7-day window. Idempotent for already-`DISABLED` accounts. |
| `POST` | `/api/v1/auth/account-recovery/request` | Public *(CSRF)* | Generic non-enumerating response. Sends single-use 256-bit `#token=` recovery link (SHA-256 hashed in `recovery_tokens`) only to eligible `DISABLED` accounts inside their 7-day window (not suspended/rejected). Enforces 60s cooldown and hourly cap. |
| `POST` | `/api/v1/auth/account-recovery/confirm` | Public *(CSRF)* | Atomically consumes token, sets new Argon2id password, requires MFA when enabled, preserves role/MFA/approval/files/versions/quota, never restores revoked sessions or sharing links, and never auto-authenticates. |

- **Admin Users (`GET /api/v1/admin/users`):** extended with `status=PENDING_DELETION|PURGING|PURGED` filters plus `disabledAt`, `purgeAfter`, `purgeStartedAt`, `purgeCompletedAt`, `purgeAttempts`, and `purgeLastError`.
- **Presigned URL limitation:** Previously issued short-lived presigned S3 GET URLs remain valid until their natural expiry; OBSTRIX revokes all new downloads, API access, sessions, and sharing links immediately.

### Nested Folders & Directory Management (`FolderController` - `9`, Phase 12)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `GET` | `/api/v1/folders/contents` | Session | Combined folders-first paginated listing (`folderId`, `q`, `sort`, `page`, `size`) with breadcrumbs. |
| `POST` | `/api/v1/folders` | Session *(CSRF)* | Create root or nested folder (`{ name, parentFolderId? }`). Enforces NFC normalization, depth limit (`50`), file-vs-folder collision policy (`409 NAME_CONFLICT`). |
| `GET` | `/api/v1/folders/trash` | Session | List top-level trashed folders (`deleted_by_folder_id IS NULL`) with affected counts. |
| `GET` | `/api/v1/folders/{folderId}` | Session | Folder metadata + ordered root-to-current breadcrumbs. |
| `GET` | `/api/v1/folders/{folderId}/properties` | Session | On-demand recursive subfolder/file counts and logical active file size (excludes historical/trashed/quarantined/reserved bytes). |
| `PATCH` | `/api/v1/folders/{folderId}` | Session *(CSRF)* | Rename folder (`{ name }`, optional `If-Match` optimistic lock). |
| `DELETE` | `/api/v1/folders/{folderId}` | Session *(CSRF)* | Move folder subtree to recycle bin, revoke affected share links, record `deleted_by_folder_id` provenance. |
| `POST` | `/api/v1/folders/{folderId}/restore` | Session *(CSRF)* | Restore folder subtree (never resurrects independently deleted descendants; restores to root if parent removed; suffixes on name conflict). |
| `DELETE` | `/api/v1/folders/{folderId}/permanent` | Session *(CSRF)* | Transition subtree to `PENDING_PURGE`, enqueue durable `OBJECT_CLEANUP` jobs (`202 Accepted`). |

- **Upload integration:** `POST /api/v1/files` accepts optional `X-Folder-Id` UUID header; `POST /api/v1/uploads/multipart` accepts optional `folderId` JSON field. Finalization re-checks ancestor folder availability (`409 DESTINATION_FOLDER_UNAVAILABLE`, never silently redirects to root).

### Advanced File & Folder Operations (`FileOperationsController` - `9` + Paginated Tree Endpoint, Phase 13 & 13.1)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `GET` | `/api/v1/folders/tree` | Session | Paginated lazy-loaded immediate active child folders (`?parentId=...&page=1&size=50`) returning `{ items, page, size, totalItems, totalPages, hasMore }`. |
| `POST` | `/api/v1/operations/move` | Session *(CSRF)* | Metadata-only move (`200 OK` small sync / `202 Accepted` async large workloads; `Idempotency-Key`, `30/min`). Preserves `object_key`, quota, and share links. |
| `POST` | `/api/v1/operations/copy` | Session *(CSRF)* | Independent S3 `CopyObject` / recursive folder copy (`200 OK` small file sync / `202 Accepted` recursive or large; `Idempotency-Key`, `30/min`). |
| `POST` | `/api/v1/operations/delete` | Session *(CSRF)* | Bulk soft-delete with parent+descendant deduplication (`200 OK` / `202 Accepted`; `30/min`). |
| `POST` | `/api/v1/operations/restore` | Session *(CSRF)* | Bulk restore (`200 OK` / `202 Accepted`; `30/min`). |
| `GET` | `/api/v1/operations` | Session | List caller's 20 operations (active first for refresh recovery). |
| `GET` | `/api/v1/operations/{operationId}` | Session | Operation status, `executionMode`, counts (`completed`/`skipped`/`failed`/`cancelled`), and up to 100 item results (`404` foreign/missing). |
| `POST` | `/api/v1/operations/{operationId}/cancel` | Session *(CSRF)* | Race-safe cancellation of `QUEUED`/`RUNNING` operations (`200 OK`, returns updated `OperationResultDto`). |
| `POST` | `/api/v1/operations/{operationId}/retry` | Session *(CSRF)* | Reset strictly `FAILED` items of `FAILED`/`PARTIALLY_COMPLETED` op and re-enqueue async (`202 Accepted`, `15/min`). |
| `POST` | `/api/v1/operations/{operationId}/advance` | Session *(CSRF)* | Bounded authenticated single-batch advancement for cloud scale-to-zero deployments (`200 OK`, `60/min`). |

### Recursive Folder Uploads (`FolderController` - `2` new endpoints, Phase 14)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `POST` | `/api/v1/folders/ensure-batch` | Session *(CSRF)* | Idempotent parent-first batch directory creation & preflight conflict detection (`checkConflictsOnly=true`, max `500` paths/batch, `MERGE`/`KEEP_BOTH`/`SKIP`). Accepts optional `batchId` (generated if omitted, returned in response) so `>500`-path multi-batch uploads share consistent conflict resolution and record authoritative provenance (`V25`). Validates every segment via `RelativePathValidator` (rejects absolute, drive-letter, UNC, `\`, `..`, `.`, null/control chars, depth `> 50`). Never overwrites existing files with folders. |
| `POST` | `/api/v1/folders/cleanup-empty` | Session *(CSRF)* | Deepest-first safe removal of empty directories created strictly by the caller's upload `batchId` (required, `V25`). Optional `folderIds` narrows within that batch only. Never deletes pre-existing empty folders, folders from other batches/accounts, concurrently modified folders (`lock_version > 0`), or folders containing any child folders or files. |

### Personalised Navigation (`NavigationController` - `14` new endpoints, Phase 15)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `GET` | `/api/v1/starred` | Session | Paginated starred items (`type=ALL/FILE/FOLDER`, `q`, `sort`, `page`, `size`). Only caller-owned active, non-trashed-ancestor, scan-`CLEAN` items returned. |
| `PUT` | `/api/v1/starred/{itemType}/{itemId}` | Session *(CSRF)* | Idempotent star (`FILE`/`FOLDER`, `120/min`). Validates active ownership; never grants access. |
| `DELETE` | `/api/v1/starred/{itemType}/{itemId}` | Session *(CSRF)* | Idempotent unstar (`120/min`). |
| `POST` | `/api/v1/starred/bulk` | Session *(CSRF)* | Bulk `STAR`/`UNSTAR` up to `200` items (`30/min`). Skips duplicates and inaccessible IDs safely. |
| `GET` | `/api/v1/recent` | Session | Paginated latest meaningful access per file within `90d` retention (`max 500`/user) plus tracking state. |
| `DELETE` | `/api/v1/recent/{fileId}` | Session *(CSRF)* | Remove single file from personal Recent list (`60/min`). |
| `DELETE` | `/api/v1/recent` | Session *(CSRF)* | Clear caller's personal Recent history (`15/min`). Never clears security or admin audit logs. |
| `GET` | `/api/v1/preferences/navigation` | Session | Get `recentTrackingEnabled`, `quickAccessVisible`, `quickAccessCollapsed`, and configured limits. |
| `PATCH` | `/api/v1/preferences/navigation` | Session *(CSRF)* | Update navigation preferences (`60/min`). |
| `GET` | `/api/v1/pinned-folders` | Session | Ordered active pinned folders (max `10`, live renamed names, trashed ancestors hidden). |
| `PUT` | `/api/v1/pinned-folders/{folderId}` | Session *(CSRF)* | Idempotent pin under per-user advisory lock enforcing max `10` (`409 PIN_LIMIT_EXCEEDED`, `60/min`). |
| `DELETE` | `/api/v1/pinned-folders/{folderId}` | Session *(CSRF)* | Idempotent unpin (`60/min`). |
| `PUT` | `/api/v1/pinned-folders/order` | Session *(CSRF)* | Atomically persist manual pinned folder order (`60/min`). |
| `GET` | `/api/v1/quick-access` | Session | Bounded root Quick Access snapshot (`preferences`, `pinnedFolders`, up to `6` `recentFiles`, up to `6` `recentlyModifiedFiles`). |

### Secure Online Preview & Admin Quota Approval (`FileController` / `AdminUserManagementController`, Phase 17)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `GET` | `/api/v1/files/{fileId}/preview` | Session | Authenticated streaming preview (`?versionId=`, `?recordAccess=true`). Supports RFC 9110 single byte-range (`Range` → `206 Partial Content`, `Accept-Ranges: bytes`, `Content-Range`, `416` on out-of-bounds). Enforces active account, ownership, active ancestor chain, and `scan_status = 'CLEAN'`. Sets `X-Content-Type-Options: nosniff`, `Cache-Control: private, no-store`, `Referrer-Policy: no-referrer`, `Content-Security-Policy: default-src 'none'; sandbox`, and `Content-Disposition: inline` strictly for validated safe preview MIMEs (`image/png`, `image/jpeg`, `image/webp`, `application/pdf`, `video/mp4`, `text/plain`, `text/csv`). |
| `POST` | `/api/v1/files/{fileId}/preview-url` | Session *(CSRF)* | Issues short-lived (`<= 5 min`) inline SigV4 pre-signed GET URL strictly for binary preview types (`image/png`, `image/jpeg`, `image/webp`, `application/pdf`, `video/mp4`). Optional `{ versionId }`, `?renewal=true` skips duplicate `Recent` update. Returns `415 PREVIEW_UNSUPPORTED` for non-eligible MIMEs and `409 DIRECT_TRANSFER_DISABLED` when direct transfers are off. |
| `POST` | `/api/v1/admin/users/{userId}/approve` | Admin *(CSRF)* | Extended with optional `maxQuotaBytes` (`> 0`). Atomically validates/updates the account's storage quota inside the same approval transaction and records both `APPROVE` and `QUOTA_UPDATE` entries in `admin_audit_logs`. |

### Global Search & Filtering (`SearchController`, Phase 18)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `POST` | `/api/v1/search` | Session *(CSRF)* | Owner-scoped global search across active files and nested folders (`60/min`). Accepts `{ query, filters, sort, direction, page, size }` in JSON body so sensitive search terms never enter URLs, browser history, or access logs. Deterministic relevance ranking (`EXACT > STEM > PREFIX > WORD > SUBSTRING > FUZZY`), recursive active-ancestor breadcrumbs in one SQL round trip, `COUNT(*) OVER()` pagination, and strict `400 INVALID_SEARCH_SYNTAX` validation. Excludes deleted items, files under deleted ancestors, quarantined (`PENDING_SCAN`/non-`CLEAN`) versions, incomplete uploads, and other users' resources. Sets `Cache-Control: private, no-store` and `Referrer-Policy: no-referrer`. |
| `POST` | `/api/v1/search/suggest` | Session *(CSRF)* | Fast bounded suggestion query for the `Ctrl+K`/`Cmd+K` palette (`limit` capped at `10`, default `8`; `120/min`). Reuses the exact same authorization, syntax validation, and ranking engine. |

**Supported Search Syntax:** free-text terms, `"quoted phrases"`, `type:pdf|document|spreadsheet|presentation|image|video|text|folder|other`, `is:starred|recent|file|folder`, `size:>10MB|<1MB|>=500KB|<=1GB`, `before:YYYY-MM-DD`, `after:YYYY-MM-DD`. Unsupported keys/values return `400 INVALID_SEARCH_SYNTAX` rather than being silently ignored.

### Advanced Secure File Sharing (`ShareController` & `PublicShareController`, Phase 19 — requires `V28`)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `POST` | `/api/v1/shares` | Session *(CSRF)* | Create revocable share pinned to immutable `CLEAN` version (`10/min`). Supports `accessMode` (`PREVIEW_AND_DOWNLOAD`, `PREVIEW_ONLY`, `DOWNLOAD_ONLY`), `expiresIn` (`1h`/`6h`/`24h`/`3d`/`7d`/`30d`) or custom ISO UTC `expiresAt` (capped `30d`), `maxDownloads` (`1..1,000,000` or `null` unlimited), optional Argon2id `password`/`confirmPassword` (`8..128` chars, hashed outside DB tx). Returns branded `/s/<token>` URL strictly once (`Cache-Control: no-store`). |
| `GET` | `/api/v1/shares` | Session | Paginated caller links with `?status=ALL|ACTIVE|EXPIRED|EXHAUSTED|REVOKED`, `?q=`, `?sort=NEWEST|OLDEST|EXPIRING_SOON|MOST_DOWNLOADED|MOST_VIEWED|NAME_ASC`, analytics (`downloadsConsumed`, `remainingDownloads`, `viewCount`, `lastAccessedAt`, `versionPublicDownloads`), and tab `counts`. Never returns raw tokens or password hashes. |
| `PATCH` | `/api/v1/shares/{shareLinkId}` | Session *(CSRF)* | Update permissions, expiration, download limit (`>= downloadsConsumed`), or set/change/remove password (`30/min`). Rejects expired/revoked links (`409`). Increments `policy_revision` to immediately invalidate active visitor session grants. |
| `POST` | `/api/v1/shares/{shareLinkId}/regenerate` | Session *(CSRF)* | Rotate 256-bit token hash and bump `policy_revision` (`10/min`), invalidating the previous URL and active visitor sessions. Returns new raw `/s/<token>` URL strictly once for copy/QR. |
| `DELETE` | `/api/v1/shares/{shareLinkId}` | Session *(CSRF)* | Idempotently revoke share link and bump `policy_revision` (`204`). |
| `GET` | `/api/v1/public/shares/{token}/meta` | Public *(rate-limited `60/min/IP`)* | Returns `{ locked: true, passwordProtected: true }` with **zero** filename, size, expiry, or access metadata while locked. When unlocked/unprotected, returns safe metadata and increments `view_count` once when `recordView=true`. Headers: `private, no-store`, `no-referrer`, `X-Robots-Tag: noindex, nofollow`. |
| `POST` | `/api/v1/public/shares/{token}/unlock` | Public *(CSRF, `10/min/IP`, `20/15m/link`)* | Rate-limits **before** Argon2id check. Issues short-lived `HttpSession`-bound grant (`<= min(15m, remainingShareLifetime)`) keyed by `(shareLinkId, policyRevision)`. |
| `GET` | `/api/v1/public/shares/{token}/preview` | Public *(rate-limited `120/min/IP`)* | Sandboxed inline preview stream (`CSP: default-src 'none'; sandbox`) with RFC 9110 `Range` (`206`/`416`). Enforces password grant and blocks `DOWNLOAD_ONLY` (`403`). Never consumes downloads or views. |
| `POST` | `/api/v1/public/shares/{token}/download` | Public *(CSRF, `30/min/IP`)* | Atomically consumes `downloads_consumed` (`WHERE revoked_at IS NULL AND expires_at > now AND (max_downloads IS NULL OR downloads_consumed < max_downloads)`) with optional `Idempotency-Key` (`share_download_redemptions`, scoped per `share_link_id`, **`5m` replay window** — stale replays return `409 SHARE_IDEMPOTENCY_EXPIRED`). Rolls back counter/key on storage signing or open failure (`503`). Blocks `PREVIEW_ONLY` (`403`). Returns short-lived direct SigV4 GET (`<= min(120s, remaining)`) in direct-only cloud mode or single-use `60s` proxy nonce (`/stream?grant=...`). |
| `GET` | `/api/v1/public/shares/{token}/stream` | Public *(rate-limited `30/min/IP`)* | Consumes single-use session-bound stream nonce (`401` on replay) and streams attachment with zero DB tx held. |
| `GET` | `/api/v1/public/shares/{token}` | Public *(rate-limited `30/min/IP`)* | Backward-compatible direct download route strictly enforcing password grant (`401`), `PREVIEW_ONLY` (`403`), lifecycle/scan gates (`410`), and atomic download limits (`410 SHARE_DOWNLOAD_LIMIT_REACHED`). |

**Direct-transfer caveat:** Pre-signed GET URLs issued in cloud direct-only mode (`<= 120s` and `<= remaining share lifetime`) are stateless bearer signatures evaluated by B2/S3, so a URL issued before a share reaches its limit or is revoked may remain usable briefly until expiry. Download counts track **authorizations issued**, not guaranteed single physical downloads.

**Version pinning behavior:** Creating a new version of a shared file does **not** move existing share links to the new version — links remain pinned to their immutable `file_version_id` (`ACTIVE` or `SUPERSEDED`) until expired, revoked, deleted, or pruned past the 5-version retention cap.

**Maintenance cleanup:** `GET /api/internal/maintenance` invokes `ShareService.cleanupOldRedemptionsBatch()` and includes `expiredShareRedemptionsDeleted` in its JSON report.

### Private User-to-User Sharing & Shared with Me (`PrivateShareController` & `SharedWithMeController`, Phase 20.1 — live on Neon `V29`)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `POST` | `/api/v1/private-shares` | Session *(CSRF, `30/min`)* | Owner invites `1..20` exact normalized emails to an active owned `FILE` or `FOLDER` (`VIEWER` or `DOWNLOADER`, optional `message <= 280` chars). Returns generic `PROCESSED` outcome for unknown, suspended, unverified, pending-deletion, and duplicate recipients (anti-enumeration); `SELF_NOT_ALLOWED` for self. |
| `GET` | `/api/v1/private-shares/resource/{resourceType}/{resourceId}` | Session *(Owner only)* | Lists active direct collaborators, owner identity, and whether inherited parent folder grants apply (`DIRECT` / `DIRECT_AND_INHERITED`). |
| `PATCH` | `/api/v1/private-shares/{shareId}` | Session *(CSRF, `60/min`)* | Owner changes direct permission (`VIEWER` / `DOWNLOADER`), bumping `revision`. |
| `DELETE` | `/api/v1/private-shares/{shareId}` | Session *(CSRF, `60/min`)* | Owner revokes direct grant; response reports `{ stillHasInheritedAccess, inheritedPermission }`. |
| `GET` | `/api/v1/shared-with-me` | Session *(`120/min`)* | Paginated root-level direct shares (excludes inherited descendants from root clutter). Supports `q`, `type`, `sort`, `page`, `size`. |
| `GET` | `/api/v1/shared-with-me/folders/{folderId}` | Session *(`120/min`)* | Lists authorized shared folder contents. Breadcrumbs start strictly at the caller's authorized shared root (private ancestors are never exposed). |
| `GET` | `/api/v1/shared-with-me/files/{fileId}` | Session *(`120/min`)* | Authorized shared file metadata (zero bucket name or object key leaked). |
| `GET` | `/api/v1/shared-with-me/files/{fileId}/preview` | Session *(`120/min`)* | Sandboxed streaming preview (`CSP: default-src 'none'; sandbox`, `no-store`, `no-referrer`, `nosniff`) with RFC 9110 `Range` (`206`/`416`). Allowed for `VIEWER` & `DOWNLOADER`. |
| `POST` | `/api/v1/shared-with-me/files/{fileId}/download` | Session *(CSRF, `60/min`)* | Strictly `DOWNLOADER` (`403 SHARED_DOWNLOAD_FORBIDDEN` for `VIEWER`). Returns short-lived direct SigV4 GET (`<= 120s`) or `{ mode: "PROXY", downloadUrl: ".../stream" }`. |
| `GET` | `/api/v1/shared-with-me/files/{fileId}/stream` | Session *(`60/min`)* | Strictly `DOWNLOADER`. Streams attachment with zero DB tx held during transfer. |
| `DELETE` | `/api/v1/shared-with-me/{shareId}/leave` | Session *(CSRF, `120/min`)* | Recipient leaves their own direct grant (never removes inherited parent grants; reports if inherited access remains). |

- **Search integration (`POST /api/v1/search`):** Optional `accessScope`: `MY_FILES` *(default, strictly owner-only)*, `SHARED_WITH_ME`, or `ALL_ACCESSIBLE`. Shared results redact private ancestor breadcrumbs outside the authorized shared root and never expose owner stars/recent activity.
- **Role boundary:** `ADMIN` grants zero implicit access to private user files. Browser-rendered preview content cannot be guaranteed impossible to copy.

### Collaborative Editor Write Operations (`SharedWithMeController`, Phase 20.2 — live on Neon `V30`)
| Method | Route | Auth | Purpose |
| --- | --- | --- | --- |
| `POST` | `/api/v1/shared-with-me/folders/{folderId}/subfolders` | Session *(CSRF, `EDITOR`)* | Create a subfolder owned by the folder owner; stamps contributor attribution (`created_by_user_id`, `last_modified_by_user_id`). |
| `PATCH` | `/api/v1/shared-with-me/folders/{folderId}/rename` | Session *(CSRF, `EDITOR`, `If-Match`)* | Rename a **non-root** subfolder inside the shared boundary. Renaming the shared root folder is blocked (`403 CANNOT_RENAME_SHARED_ROOT`). |
| `PATCH` | `/api/v1/shared-with-me/files/{fileId}/rename` | Session *(CSRF, `EDITOR`, `If-Match`)* | Rename an authorized file (same extension rules & optimistic lock `"vN"`). |
| `POST` | `/api/v1/shared-with-me/folders/{folderId}/files` | Session *(CSRF, `EDITOR`)* | Simple streaming upload into shared folder (rejected when `DIRECT_ONLY_TRANSFERS=true`). Charges **owner** quota atomically; translates owner `QUOTA_EXCEEDED` to `409 SHARED_STORAGE_FULL` without exposing byte limits. |
| `POST` | `/api/v1/shared-with-me/files/{fileId}/versions` | Session *(CSRF, `EDITOR`, `If-Match`)* | Upload a new version of an authorized shared file (`412` on concurrent conflict). Charges **owner** quota atomically. |
| `POST` | `/api/v1/shared-with-me/uploads/multipart` | Session *(CSRF, `EDITOR`, `Idempotency-Key`)* | Initiate collaborative multipart upload (`folderId` or `targetFileId`; never accepts client `ownerUserId`). Enforces per-actor concurrency cap (`3`). |
| `POST` | `/api/v1/shared-with-me/uploads/multipart/{uploadId}/parts/{partNumber}/presign` | Session *(CSRF, `EDITOR`)* | Issue short-lived direct SigV4 `UploadPart` URL. |
| `POST` | `/api/v1/shared-with-me/uploads/multipart/{uploadId}/parts/{partNumber}/confirm` | Session *(CSRF, `EDITOR`)* | Authoritatively confirm directly uploaded part via provider `ListParts`. |
| `PUT` | `/api/v1/shared-with-me/uploads/multipart/{uploadId}/parts/{partNumber}` | Session *(CSRF, `EDITOR`)* | Proxied binary part upload (disabled when `DIRECT_ONLY_TRANSFERS=true`). |
| `POST` | `/api/v1/shared-with-me/uploads/multipart/{uploadId}/resume` | Session *(CSRF, `EDITOR`)* | Reconcile collaborative multipart session against storage inventory. |
| `POST` | `/api/v1/shared-with-me/uploads/multipart/{uploadId}/complete` | Session *(CSRF, `EDITOR`)* | Re-checks live `EDITOR` grant before completion; cancels & cleans up with `403 SHARED_ACCESS_REVOKED` if revoked. |
| `POST` | `/api/v1/shared-with-me/uploads/multipart/{uploadId}/verify` | Session *(CSRF, actor/owner)* | Trigger bounded single-upload SHA-256 verification and malware scan. |
| `DELETE` | `/api/v1/shared-with-me/uploads/multipart/{uploadId}` | Session *(CSRF, actor/owner)* | Cancel collaborative multipart session and schedule cleanup before quota release. |

- **Deferred scope:** Real-time document content editing (co-editing text/office bodies) and per-grant storage sub-quotas remain intentionally deferred; the resource owner's quota + platform cap remain authoritative and atomic.
