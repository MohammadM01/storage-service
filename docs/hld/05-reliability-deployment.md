# HLD Part 06 — Reliability, Scalability, Observability, Backup & Deployment

> **Document Status:** Design Reference (**Isolated Local Docker Compose, Nginx, ClamAV 1.5.5 & Windows Dev Scripts Implemented; Public Cloud Deployment, HA, Backups & Observability Stack Remain Future Work**)
> **Navigation:** [← HLD Part 01 (Overview)](../03-hld.md) · [← Part 02 (Core File Flows)](01-core-file-flows.md) · [← Part 03 (Multipart)](02-multipart-uploads.md) · [← Part 04 (Security & Sharing)](03-security-sharing.md) · [← Part 05 (File Lifecycle)](04-file-lifecycle.md) · [Capacity](../02-capacity-estimation.md)
> **Scope:** Deployment topologies, fault tolerance, scaling triggers, minimal observability, backup/DR (RPO/RTO), testing strategy (including SeaweedFS gate), limitations, and final HLD consistency review. Docker configs, SQL, REST contracts, and code are excluded.

**Contents:** [1. Deployment](#1-deployment-architecture) · [2. Reliability](#2-reliability-and-fault-tolerance) · [3. Scalability](#3-scalability) · [4. Observability](#4-observability) · [5. Backup & DR](#5-backup-and-disaster-recovery) · [6. Testing](#6-testing-strategy) · [7. Limitations](#7-architecture-limitations) · [8. Final Review](#8-final-hld-consistency-review)

---

## 1. Deployment Architecture

Three clearly separated topologies share one modular-monolith design:

| Aspect | 1. Local Development | 2. Budget Portfolio Deployment *(Proposed)* | 3. Hypothetical Future Scale *(Conceptual)* |
| --- | --- | --- | --- |
| **Frontend** | Vite dev server (HMR, dev proxy) | Static React build served by Nginx | Static build via CDN / edge + Nginx |
| **Edge / TLS** | Localhost HTTP (Nginx optional) | Nginx reverse proxy (`80/443`, TLS) | Load balancer + TLS termination |
| **Backend** | Spring Boot (Temurin JDK 21) | Single Spring Boot container (`internal`) | `2–4+` stateless Spring Boot instances |
| **PostgreSQL** | Docker container + named volume | Single container + named volume (`private`) | Managed/dedicated Postgres + read replica |
| **Object Storage** | SeaweedFS (`weed mini`) + named volume | Single-node SeaweedFS + named volume *(internal API; controlled HTTPS endpoint only for Phase 3+)* | Distributed S3-compatible cluster or cloud S3 |
| **Config & Secrets** | Untracked `.env` (`.env.example` in Git) | Externalized env/secrets, never committed | Managed secrets store |
| **High Availability** | None | **None (single-node SPoF)** | Multi-AZ / redundant nodes |

```mermaid
flowchart TB
    subgraph local["1. Local Development (16 GiB Laptop)"]
        vite["Vite Dev Server (HMR)"] -->|"HTTP proxy"| sb_dev["Spring Boot (JDK 21)"]
        sb_dev --> pg_dev[("PostgreSQL 17 (Named Volume)")]
        sb_dev --> s3_dev[("SeaweedFS weed mini (Named Volume)")]
    end

    subgraph prod["2. Budget Portfolio VPS (Single-Node, Proposed)"]
        u1["Browser"] -->|"HTTPS 443 (Same Origin)"| ng["Nginx (Static SPA + /api Proxy + TLS)"]
        ng -->|"Internal HTTP"| sb_p["Spring Boot Container"]
        sb_p --> pg_p[("PostgreSQL 17 (Private Net + Volume)")]
        sb_p --> s3_p[("SeaweedFS (Private API + Volume)")]
        u1 -.->|"Phase 3+: Controlled HTTPS S3 Endpoint"| s3_p
    end

    subgraph future["3. Hypothetical Scaled (Conceptual Only)"]
        u2["Browser"] -->|"HTTPS"| lb["Load Balancer"]
        lb --> a1["App Node 1"]
        lb --> a2["App Node 2"]
        a1 --> pg_m[("Managed Postgres Primary + Replica")]
        a2 --> pg_m
        a1 --> s3_d[("Distributed S3 / Cloud S3")]
        a2 --> s3_d
        u2 -.->|"Direct Pre-signed + CDN"| s3_d
    end
```

*Internal administration interfaces (PostgreSQL port, SeaweedFS master/filer/admin UIs) must remain inaccessible from the public internet in all deployments.*

---

## 2. Reliability and Fault Tolerance

**No high availability is claimed** for local dev or single-node VPS deployment.

- **Single points of failure (budget VPS):** Nginx, Spring Boot JVM, PostgreSQL, and single-node SeaweedFS are each SPoFs. Mitigation relies on container restart policies, health checks, durable job recovery, and off-host backups.
- **Restart recovery:** Persisted upload intents, leases/fencing tokens, `PENDING_VERIFICATION`, `PENDING_CLEANUP`, and Spring Session JDBC rows survive JVM restarts; workers re-claim expired leases after startup.
- **Failure blast radius (independent degradation):**

| Failed Dependency | Uploads | Downloads | Metadata / Auth / Listings |
| --- | --- | --- | --- |
| **Object storage down** | Fail fast (new/in-flight stay pending or retry) | Fail fast (`503` unavailable) | **Continue working** (listings, auth, metadata, link revocations) |
| **PostgreSQL down** | **Fail fast** (no untracked uploads accepted) | **Fail fast** (auth/ownership cannot be verified) | **Unavailable** |
| **Background workers stalled** | Simple uploads still work; direct multipart stays `PENDING_VERIFICATION` | Active files unaffected | Core API unaffected; pending cleanup/quota release lags |

- **Timeouts, retries & anti-amplification:** Configure bounded connect/read timeouts on DB and storage clients; assign **one retry owner per layer** (avoid multiplying app × SDK retries) with capped exponential backoff + jitter and `Retry-After` handling ([Part 03](02-multipart-uploads.md#9-retry-classification-and-failure-recovery)).
- **Graceful shutdown:** On `SIGTERM`, stop accepting new uploads/job claims, allow brief drain for in-flight short transactions/streams, and release active leases cleanly where possible so remaining work recovers fast on restart.
- **Liveness vs. readiness:** **Liveness** confirms the JVM process is alive (never fails on transient storage outages, avoiding restart loops). **Readiness** checks essential dependencies (PostgreSQL required; storage status exposed clearly so degradations surface without crashing listings).
- **Resource exhaustion:** Guarded via streaming I/O (`~4 MiB`/stream est.), max `3` concurrent uploads/user, max `2` verification workers, rate limits, Argon2id concurrency awareness, and WSL 2 / container memory caps.

---

## 3. Scalability

Grounded in [Capacity Estimation](../02-capacity-estimation.md) (Scen. A: `0.033` peak HTTP RPS, `~27 MiB` DB, `66.1 GiB`/yr; Scen. B: `16.7` peak HTTP RPS, `~13.1 GiB` DB, `32.3 TiB`/yr, `20.45 TB/mo` combined external transfer).

- **Vertical first:** Increasing VPS RAM, CPU, SSD, and NIC handles Scenario A and moderate growth far more cheaply than distributing services early.
- **Horizontal app scaling (ready by design):** Spring Boot holds no local file state or sticky in-memory sessions — multiple instances can sit behind a load balancer sharing **PostgreSQL-backed Spring Session JDBC**.
- **Bottleneck-aware controls:** Keep HikariCP DB pool small (`10–20`/instance) and never hold connections across storage I/O; use DB row-lease claiming (e.g., `SKIP LOCKED`-style semantics) so multiple instances safely share durable jobs without duplicating work; add targeted DB indexes only for proven query patterns (owner listings, stale leases, due jobs).
- **Bandwidth & storage scaling:** Offload transfers via **direct pre-signed downloads & multipart** (`-81.6%` peak app-server traffic in Scen. B). Expand object storage independently from PostgreSQL (larger disk, distributed SeaweedFS cluster, or cloud S3), and consider CDN caching later only for heavily read shared/public content.

### Measurable Triggers for Future Infrastructure *(Not Added Now)*

| Deferred Technology | Concrete Trigger to Adopt |
| --- | --- |
| **Additional app instances + LB** | Sustained CPU `> 70%`, p95 API latency above target, or thread-pool saturation after direct transfers |
| **Redis (cache / rate limits)** | Measured session/rate-limit DB contention across multiple app nodes or need for shared ephemeral throttling |
| **PostgreSQL read replica** | Heavy listing/search/analytics reads visibly degrading write/quota transaction latency |
| **Message queue (e.g., RabbitMQ/Kafka)** | Durable DB job polling causes measurable DB CPU/I/O pressure or sub-second dispatch becomes required |
| **Microservices** | Verification/cleanup workers starve API nodes *after* direct transfers, or independent team cadence emerges |

---

## 4. Observability

Minimal initial stack (**proposed**, deferred full Grafana/Prometheus stack until traffic justifies operational cost):

- **Tools:** **Spring Boot Actuator** (restricted management port), **Micrometer** (meter hooks ready for future export), and **structured JSON logging** (with **request correlation IDs** propagated through Nginx → Spring Boot → background job logs).
- **Essential metrics:**
  - *API:* request latency (p50/p95/p99), error rate (`4xx`/`5xx`), thread pool utilization, JVM heap/GC.
  - *Transfers:* active uploads, upload throughput, download throughput, failed SHA-256 verification count.
  - *Storage & quotas:* available host/storage disk, aggregate quota utilization.
  - *DB & jobs:* HikariCP active/pending connections, pending cleanup job count, background job failures/retries.
- **Redaction rules:** Never log passwords, session IDs, raw sharing tokens, recovery tokens, storage credentials, full pre-signed URLs, or file contents.
- **Security:** Expose Actuator health/metrics only on an internal/private interface (public edge exposes minimal health check only if needed).

---

## 5. Backup and Disaster Recovery

> **Docker volumes are NOT backups.** Named volumes survive container restarts, but they sit on the same host disk — disk failure, accidental deletion, ransomware, or VPS loss destroys both live data and volumes simultaneously.

- **RPO & RTO (plain terms):**
  - **RPO (Recovery Point Objective):** Maximum acceptable data loss measured in time (how old the last backup can be).
  - **RTO (Recovery Time Objective):** Maximum acceptable downtime to restore service after an outage.
- **Proposed initial targets (*unverified planning objectives — not SLAs*):**
  - Budget portfolio VPS: **`RPO ≤ 24 hours`**, **`RTO ≤ 4 hours`**.
- **What must be backed up off-host:**
  - **PostgreSQL:** Automated daily logical dumps (plus encrypted copy to off-host storage), retained e.g. `7–30 days`.
  - **Object storage:** Incremental/synced off-host copy of SeaweedFS volume data (size-bounded by budget — disclose clearly if large demo files exceed backup allowance).
- **Cross-system backup consistency:** Because PostgreSQL and object storage are backed up independently without a global snapshot, a restored pair can slightly diverge. **Post-restore sequence:**
  1. Restore PostgreSQL and object storage to an isolated environment.
  2. Start application in maintenance/reconciliation mode.
  3. Run orphan & missing-object checks (flag metadata rows whose objects are absent; quarantine/clean unreferenced blobs after grace review).
  4. Verify sample SHA-256 downloads before re-opening traffic.
- **Restore testing:** Untested backups are unreliable — run a periodic test restore onto a clean environment before relying on them.

---

## 6. Testing Strategy

*(No tests implemented yet.)*

| Test Type | Primary Purpose | Priority Correctness Scenarios |
| --- | --- | --- |
| **Unit tests** | Fast domain rule verification | Quota math, state-machine guards, filename sanitization, suffixing, backoff/jitter |
| **Integration tests** | Wiring across Spring, Security, JPA, Flyway | Auth/session rotation, CSRF, ownership filtering, migrations, transactions |
| **Testcontainers** | Real PostgreSQL 17 + object storage containers | Queries, row locks, Flyway migrations, session persistence |
| **Storage compatibility gate** | **Validate SeaweedFS + AWS SDK v2 *before* locking adoption** | All `14` items in [Part 03 checklist](02-multipart-uploads.md#11-provider-compatibility-checklist-unverified) (incl. `RD-05` absence, HTTP `200` errors, checksums, CORS) |
| **Concurrency tests** | Prove race safety under parallel load | Competing quota reservations, duplicate completion, restore vs. purge, stale cleanup worker |
| **Failure-injection tests** | Verify recovery & consistency | Storage OK / DB fail, timeouts, checksum mismatch, account delete mid-upload, partial cleanup |
| **Security tests** | Verify threat controls | IDOR cross-user denial, MIME spoofing, path traversal, expired/revoked links, log redaction |
| **End-to-end tests** | Key user journeys (deferred until core stabilizes) | Signup → upload → resume → share → version → recycle bin → restore |
| **Load tests** | Replace capacity assumptions with measurements | Streaming heap profile, thread/DB pool limits, `4` parallel parts, Argon2id login load |

---

## 7. Architecture Limitations

- **Single-node deployment:** No automatic failover, zero-downtime guarantee, or multi-AZ/multi-region durability.
- **Unverified provider compatibility:** SeaweedFS + AWS SDK v2 behaviour (`14` checklist items) remains untested.
- **Unmeasured performance:** All capacity figures, latency targets, rate limits, and Argon2id tuning are planning assumptions.
- **Limited budget:** Disk/egress caps constrain maximum quotas and backup retention on a small VPS.
- **Security scope limits:** No antivirus/malware scanning, no MFA, and no client-side E2E encryption yet.
- **Deferred improvements:** Direct pre-signed transfers (Phase 3+), email provider selection (`RD-02`), HTTP Range requests, Prometheus/Grafana, cursor pagination, and automated off-host DR drills.

---

## 8. Final HLD Consistency Review

Cross-checked all `6` HLD public documents (`docs/03-hld.md` + `docs/hld/01`–`05`):

| Check Area | Result |
| --- | --- |
| **Component responsibilities** | Consistent — `7` acyclic modules; `Background Job Infrastructure` free of domain logic; local `S3Presigner` in Spring Boot |
| **State transitions** | Consistent — upload (`8` persistent states; `PAUSED` UI-only) cleanly separated from logical file, version, and cleanup states |
| **Data ownership** | Consistent — PostgreSQL owns metadata, manifest, quotas, sessions, and durable jobs; storage owns bytes, physical parts, and existence |
| **Quota consistency** | Consistent — mutually exclusive `5`-bucket accounting; pessimistic per-user lock; single release **only** on confirmed delete/absence |
| **Cleanup safety** | **Refined in Part 05:** requires `PENDING_CLEANUP` + valid lease/token + matching key + no active refs + irreversible eligibility before physical deletion |
| **Security boundaries** | Consistent — same-origin Nginx, Spring Session JDBC, Argon2id, ownership-only authz, `SHA-256`-hashed tokens, `min(5 min, remaining)` URL TTL |
| **Failure recovery** | Consistent — pre-persisted intents, fencing tokens, late-write sweeps, `RD-05` failure taxonomy, at-least-once idempotent jobs |
| **Deployment assumptions** | Consistent — local Vite vs. prod Nginx clearly distinguished; no HA claimed; internal DB/admin ports private |
| **Links, anchors & Mermaid** | Static check passed across all `6` docs (details in completion report); rendered visuals remain **`UNVERIFIED`** (`mmdc` absent) |
| **Material contradictions found** | **None remaining** (prior `version != PURGED` cleanup-guard weakness corrected in Part 05) |
