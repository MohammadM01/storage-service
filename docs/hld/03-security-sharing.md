# HLD Part 04 — Authentication, Authorization & Secure File Sharing

> **Document Status:** Design Reference (**Auth, CSRF, RBAC, Approval, Audit & Sharing Implemented; Phase 03/04 Content Validation & ClamAV Quarantine Added; Email Recovery & MFA Remain Deferred**)
> **Navigation:** [← HLD Part 01 (Overview)](../03-hld.md) · [← Part 02 (Core File Flows)](01-core-file-flows.md) · [← Part 03 (Multipart Uploads)](02-multipart-uploads.md) · [Requirements](../01-requirements.md)
> **Scope:** Server-side session authentication, Argon2id password hashing, ownership-based authorization, revocable sharing links, account recovery/deletion security boundaries, and threat controls. Database schemas, REST API contracts, physical purge workflows, and Spring Security configuration code are excluded.

**Contents:** [1. Authentication](#1-authentication-architecture) · [2. Authorization](#2-authorization-and-access-control) · [3. Secure Sharing](#3-secure-file-sharing) · [4. Account Recovery & Deletion](#4-account-recovery-and-deletion) · [5. Security Controls](#5-security-controls) · [6. Risks & Open Decisions](#6-remaining-risks-and-open-decisions)

---

## 1. Authentication Architecture

Covers `FR-01`, `FR-02`, `NFR-05`, and same-origin [`RD-01`](../03-hld.md#10-key-architectural-decisions--finalized-rd-01rd-05).

- **Approved stack:** Spring Security + **Spring Session JDBC** backed by PostgreSQL 17, **Argon2id** password hashing, same-origin **Nginx** reverse proxy (TLS in production), CSRF protection, and `HttpOnly` / `Secure` / `SameSite=Lax` session cookies. *(Exact versions and Bouncy Castle native/JVM Argon2id runtime compatibility will be verified during initialization.)*
- **Registration:** Validates normalized unique email, enforces sensible password length/strength rules, hashes the password with **Argon2id** (OWASP baseline minimum: `19 MiB` memory, `2` iterations, `1` parallelism — tunable upward on target hardware), creates an active account, and returns a generic conflict/verification response without leaking unnecessary account details.
- **Login & session fixation prevention:** Verifies credentials against Argon2id hash (protecting against brute-force with `5` failed attempts / `15 min` per account + IP limits). Rejects disabled accounts. On success, Spring Security **invalidates any pre-existing session and rotates to a brand-new session identifier** to prevent session fixation.
- **Session validation, expiration & logout:** Every protected request resolves the session ID from the `HttpOnly` cookie against PostgreSQL via Spring Session JDBC, confirming the session is unexpired and the account remains active. **Logout** explicitly deletes the server-side session row and clears the browser cookie.
- **Configurable session lifetime defaults:** Proposed **`24 hours` idle timeout** and **`7 days` absolute maximum lifetime** (externalized config; shorter for sensitive deployments).
- **Account disablement:** Disabling an account immediately deletes/invalidates all active PostgreSQL sessions for that user so subsequent requests fail instantly.

### Why Server-Side Sessions Instead of JWT

| Criterion | **Server-Side Sessions *(Selected)*** | Stateless JWT |
| --- | --- | --- |
| **Immediate revocation (logout / disable)** | **Instant** (delete session row in PostgreSQL) | Requires token denylist/short TTL + refresh-token store |
| **Credential exposure risk** | Opaque random ID in `HttpOnly` cookie | Payload often readable; `localStorage` vulnerable to XSS |
| **State & DB cost** | `1` indexed lookup/request *(negligible at `0.033–16.7` peak HTTP RPS)* | Lower DB read *until* revocation is added |
| **CSRF exposure** | Requires explicit CSRF token (**mitigated** with same-origin Spring Security) | Reduced if sent in `Authorization` header |
| **Horizontal scaling** | Shared PostgreSQL session store works across stateless app nodes | No shared session store needed |

**Decision:** Our requirements mandate instant revocation on logout and account deletion (`FR-01`, `FR-29`), and our capacity estimates confirm PostgreSQL easily handles session lookups alongside metadata. Server-side sessions avoid building a second stateful denylist on top of JWTs.

```mermaid
sequenceDiagram
    actor User as Browser
    participant Nginx as Nginx (Same-Origin TLS)
    participant App as Spring Security + Session JDBC
    participant DB as PostgreSQL

    User->>Nginx: HTTPS POST login (email, password, CSRF token)
    Nginx->>App: Forward request
    App->>DB: Check account active + rate limit (5/15m) + load Argon2id hash
    DB-->>App: Account record (or missing/disabled)
    App->>App: Verify Argon2id hash (constant-time)
    alt Valid credentials & active account
        App->>DB: Rotate session ID (fixation guard) & persist session row (24h idle / 7d max)
        DB-->>App: Session created
        App-->>Nginx: Set-Cookie (HttpOnly, Secure, SameSite=Lax) + user summary
        Nginx-->>User: Authenticated
    else Invalid credentials or disabled account
        App->>DB: Record failed login attempt
        App-->>Nginx: Generic authentication failure (no enumeration)
        Nginx-->>User: 401/403 generic error
    end
```

---

## 2. Authorization and Access Control

Covers `FR-02`, `FR-05`, `FR-08`, `FR-25`, `NFR-05`.

- **Ownership-based model (no unnecessary RBAC):** Every user resource belongs to a single owner account. Adding roles/permission hierarchies before a real multi-tenant or admin requirement exists would violate YAGNI.
- **Never trust obscurity or UI hiding:** UUID unpredictability and hiding buttons in React are **not** security controls. Every backend command and query scopes resource lookup by **both resource ID and authenticated owner ID**.
- **Anti-IDOR denial behaviour:** Cross-user access attempts return a non-disclosing denial (typically `404` or uniform `403` without revealing whether the file exists, its name, size, or owner).
- **Disabled accounts & revoked sessions during ongoing operations:** Checked on each new control request and inside conditional upload finalization/completion transactions (see [Part 02](01-core-file-flows.md#1-simple-file-upload-proxied--phase-12) and [Part 03](02-multipart-uploads.md#6-upload-state-machine)). Previously issued short-lived storage URLs remain bounded solely by their TTL (`5 min` download / `15 min` part).

### Access Control Matrix

| Resource | Authenticated Owner | Other Authenticated User | Anonymous Visitor | Disabled Owner |
| --- | --- | --- | --- | --- |
| **Active files & metadata** | Read, list, upload, rename/version, soft-delete | **Denied** | **Denied** | **Denied** |
| **File versions (`≤ 5` visible)** | List, download, restore as new version | **Denied** | **Denied** | **Denied** |
| **Upload sessions & multipart parts** | Initiate, upload, resume, renew URL, complete, cancel | **Denied** | **Denied** | **Denied** *(in-flight blocked)* |
| **Downloads (private)** | Stream or receive `5-min` pre-signed URL | **Denied** | **Denied** | **Denied** |
| **Recycle bin (`7-day`)** | List, restore, permanently delete *(no normal download)* | **Denied** | **Denied** | **Denied** |
| **Sharing link management** | Create, list, revoke | **Denied** | **Denied** | **Denied** |
| **Valid application sharing link** | Download target version | Download target version | **Read-only download** *(rate-limited)* | **Revoked automatically** |
| **Storage usage summary** | Read own usage & reservations | **Denied** | **Denied** | **Denied** |

---

## 3. Secure File Sharing

Covers `FR-19`–`FR-21`, `NFR-05`, and [`RD-03`](../03-hld.md#10-key-architectural-decisions--finalized-rd-01rd-05).

- **Token generation & hashed storage:** Generate sharing tokens with a cryptographically secure random generator (`≥ 256` bits entropy, URL-safe encoding). Store **only the SHA-256 digest** of the token in PostgreSQL — never the raw token — so a database leak cannot expose active share links. Return the raw link once at creation.
- **Approved durations & revocation:** Owners select **`1 hour`**, **`24 hours`**, or **`7 days`**. Links are revocable immediately at any time and are auto-revoked on file deletion (recycle bin) or account deletion.
- **Anonymous access & rate limiting:** Recipients need no account. Control requests enforce **`30` download authorizations/min/IP** plus configurable per-link abuse limits to cap runaway bandwidth on a limited-budget VPS.
- **Preventing token leakage in logs:** Never log raw sharing tokens, query strings containing tokens, `Cookie` headers, or full pre-signed URLs in Nginx or Spring Boot access/application logs; log only opaque internal link IDs and outcomes. Use `Referrer-Policy: no-referrer` on share pages so outbound links do not leak tokens.
- **Immutable version-specific sharing (Recommended Default):** Pin each sharing link to a **specific immutable file version** rather than "always latest." This prevents a future sensitive overwrite from being unintentionally exposed to prior link recipients.
  - *If that pinned version is deleted or pruned* (e.g., displaced beyond `5` visible versions or file soft-deleted): mark/treat the sharing link as **unavailable/revoked** cleanly without silently redirecting to a different version.
- **Bounded download URL lifetime:** When issuing a storage pre-signed GET URL for a shared download (Phase 3+), enforce:
  $$\text{URL TTL} = \min\big(5\text{ minutes},\; \text{remaining sharing link lifetime}\big)$$
  Never knowingly issue a storage URL that outlives the application sharing link's eligibility.

### Three Distinct Credentials (Never Conflated)

| Credential | Purpose & Scope | Stored As | Revocable Immediately? | Typical Lifetime |
| --- | --- | --- | --- | --- |
| **Auth Session ID** | Proves user identity for all private actions | Server-side row (Spring Session JDBC) | **Yes** | `24h` idle / `7d` max |
| **Application Sharing Token** | Grants read-only access to **one** pinned file version | **SHA-256 digest** in PostgreSQL | **Yes** *(instant)* | `1h` / `24h` / `7d` |
| **Pre-signed Storage URL** | Authorizes object storage to serve **one** object key | **Not stored** *(signed locally via `S3Presigner`)* | **No** *(valid until expiry)* | `≤ 5 min` download *(or `15 min` upload part)* |

*Revocation asymmetry:* Revoking an application sharing link blocks all future download authorizations immediately, whereas an already-issued `5-minute` storage pre-signed URL cannot be pulled back from a recipient and may remain usable until it expires.

```mermaid
sequenceDiagram
    actor Rec as Link Recipient (Browser)
    participant Nginx as Nginx Proxy
    participant App as Spring Boot (Local S3Presigner)
    participant DB as PostgreSQL
    participant S3 as Object Storage

    Rec->>Nginx: HTTPS GET share link (raw token; redacted from logs)
    Nginx->>App: Forward request (per-IP 30/min limit)
    App->>App: Compute SHA-256 digest of raw token
    App->>DB: Lookup link by digest (check not revoked, not expired, owner active, pinned version Active)
    alt Valid & eligible
        DB-->>App: Pinned version object key, sanitized metadata, remaining link TTL
        alt Phase 1-2: Proxied download
            App->>S3: Stream object bytes (DB connection released first)
            S3-->>App: Bytes
            App-->>Rec: Streamed download (attachment, nosniff, no-referrer)
        else Phase 3+: Direct pre-signed GET
            Note over App: TTL = min(5 min, remaining link TTL) — local S3Presigner
            App-->>Rec: Short-lived pre-signed GET URL
            Rec->>S3: HTTPS GET directly (valid until TTL even if link revoked right after)
        end
    else Invalid, expired, revoked, deleted or pruned
        App-->>Rec: Generic unavailable error (no metadata leaked)
    end
```

---

## 4. Account Recovery and Deletion

Covers `FR-29` and finalized [`RD-02`](../03-hld.md#10-key-architectural-decisions--finalized-rd-01rd-05). *(Physical data purge workflows are deferred to the upcoming file lifecycle HLD.)*

- **Deletion initiation (immediate effects):** Require fresh re-authentication/confirmation. Inside **one local PostgreSQL transaction**: disable account, invalidate all active sessions, revoke all active application sharing links, invalidate any outstanding recovery tokens, and enqueue durable cleanup work (cancelling active uploads & blocking finalization — [Part 03](02-multipart-uploads.md#6-upload-state-machine)).
- **`7-day` recovery window vs. `15-minute` token lifetime:** The disabled account remains eligible for recovery for **`7 days`** before permanent purge. Each recovery request generates a **single-use, `15-minute` token** (stored only as a SHA-256 digest) delivered via verified email.
- **Anti-enumeration & invalidation:** Recovery request responses stay identical whether or not the email exists or is disabled. Requesting a new token invalidates prior unused tokens; successful recovery marks the token consumed, re-enables the account, cancels the scheduled purge job, and leaves **previously revoked sharing links revoked** (users must explicitly recreate any desired shares).
- **Pending dependency:** Email delivery provider selection remains open (`RD-02`); email integration is **not** implemented yet.

---

## 5. Security Controls

Based on OWASP ASVS / Cheat Sheet and Spring Security principles. *No control below is implemented or verified yet — do not claim the application is secure until tested.*

| Threat / Risk | Preventive Control | Remaining Limitation |
| --- | --- | --- |
| **Authentication failures** | Generic login errors, Argon2id verification, server-side sessions | Timing/UX edge cases still need testing |
| **Credential stuffing** | `5` failed logins / `15 min` per account + IP-level throttling | Distributed botnets can bypass simple per-IP caps without WAF/CDN |
| **Cross-user access (IDOR)** | Every DB query & command filters by authenticated owner ID + non-disclosing errors | Logic bugs require thorough negative integration tests |
| **CSRF** | Spring Security CSRF tokens + `SameSite=Lax` cookie + same-origin Nginx | Must verify SPA header propagation on every state-changing route |
| **XSS** | React output escaping, `Content-Disposition: attachment`, `nosniff`, strict CSP | User-uploaded HTML/SVG served as attachment only — never rendered inline |
| **Session theft** | `HttpOnly`, `Secure` (HTTPS only), `SameSite=Lax`, session rotation on login | Compromised browser/device extensions can still act as the user |
| **Unsafe filenames** | Sanitize display names, strip control chars/newlines, length cap; UUID storage keys | Display names may differ slightly from client OS names |
| **Malicious file uploads** | Configurable `10`-type allow-list (`PDF`–`MP4`), size caps, attachment serving | **No antivirus/malware scanning** (explicitly out of scope) |
| **MIME type spoofing** | Inspect file signatures/container magic bytes alongside extension (note Office ZIP containers) | Deep polyglot/corrupted-document detection is limited without full parsers |
| **Path traversal** | Never use user filenames in object keys or filesystem paths | Must test URL-encoded/Unicode traversal attempts |
| **Sensitive URL/token leakage** | Log redaction (Nginx + Spring), `Referrer-Policy: no-referrer`, hashed DB tokens | Recipient can still intentionally forward a valid link |
| **Excessive download requests** | Per-user (`60/min`) & anonymous share (`30/min/IP` + per-link) limits | Initial tuning assumptions; may need tightening against bandwidth abuse on budget VPS |
| **Storage credential exposure** | Secret keys live only in backend env/secret store; local signing only; private admin UIs | Backend JVM compromise exposes signing key (rotate via config if leaked) |

---

## 6. Remaining Risks and Open Decisions

1. **Email delivery provider (`RD-02`):** Must be selected before implementing `15-minute` verified recovery tokens (and optional email verification).
2. **Argon2id memory budgeting:** OWASP's `19 MiB`/hash baseline means `10` simultaneous logins consume `~190 MiB` RAM — monitor login concurrency on a `2–4 GiB` VPS.
3. **Anonymous share abuse vs. legitimate NAT users:** `30 DL-auth/min/IP` may throttle shared campus/office IPs while not stopping distributed scrapers; tune after testing.
4. **Pre-signed URL non-revocability & CORS:** Phase 3+ direct HTTPS endpoint must enforce strict CORS and short TTLs (`≤ 5 min` download).
5. **No malware scanning / no MFA yet:** Explicitly accepted scope limits for Phase 1–4 portfolio deployment; disclose honestly in public documentation.
6. **Visual Mermaid rendering:** Checked statically (`2` diagrams, balanced fences, `0` HTML tags); rendered visuals are **`UNVERIFIED`** (`mmdc` not installed locally).
