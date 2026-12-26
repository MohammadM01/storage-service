# Low-Level Design (LLD) — OBSTRIX

> **Document Status:** Implemented Reference — Java 21 / Spring Boot 4 modular monolith (`V1`–`V30`, `30` controllers, `155` mappings). Historical section labels reflect incremental evolution.
> **Inputs:** [Requirements](01-requirements.md) · [Capacity Estimation](02-capacity-estimation.md) · [HLD Overview](03-hld.md) · [Core Flows](hld/01-core-file-flows.md) · [Multipart Uploads](hld/02-multipart-uploads.md) · [Security & Sharing](hld/03-security-sharing.md) · [File Lifecycle](hld/04-file-lifecycle.md) · [Reliability & Deployment](hld/05-reliability-deployment.md) · [Database Design](04-database-design.md)
> **Scope:** Java 21 / Spring Boot 4 package layout, class responsibilities, module boundaries, segregated storage ports, OOP/SOLID application, transaction boundaries, Phase 3 advanced file validation (**[Section 12](#12-obstrix-phase-3--advanced-file-validation-commonvalidation)**), and Phase 04 ClamAV malware scanning & quarantine (**[Section 13](#13-obstrix-phase-04--malware-scanning--quarantine-comobjectstoragescanning)**).

**Contents:** [1. Package Structure](#1-java-project-structure) · [2. Class Responsibilities](#2-class-responsibility-design) · [3. Module Boundaries](#3-module-boundaries) · [4. Storage Abstraction](#4-storage-abstraction) · [5. OOP](#5-object-oriented-programming) · [6. SOLID](#6-solid-principles) · [7. Design Patterns](#7-design-patterns) · [8. Transaction Boundaries](#8-transaction-boundaries) · [9. UML Class Diagrams](#9-uml-class-diagrams) · [10. Implementation Roadmap](#10-implementation-roadmap) · [11. Validation & Risks](#11-validation-summary-and-limitations) · [12. Phase 3 Validation](#12-obstrix-phase-3--advanced-file-validation-commonvalidation) · [13. Phase 04 Scanning](#13-obstrix-phase-04--malware-scanning--quarantine-comobjectstoragescanning)

---

## 1. Java Project Structure

### Package-by-Feature vs. Package-by-Layer

A **package-by-layer** layout groups every controller, service, entity, and repository into global horizontal packages (`controllers/`, `services/`, `repositories/`). That forces developers to jump across four distant packages to trace one feature, encourages accidental cross-module repository imports, and makes Java `package-private` visibility useless because every class must be `public` to reach other layers.

We choose **package-by-feature** aligned one-to-one with the seven approved HLD modules. Each module keeps its controllers, application services, entities, repositories, validators, and background handlers together. Internal collaborators can stay `package-private`, leaving only each module's intentional service facade and DTOs/records `public`. This enforces modular-monolith boundaries using plain Java compiler visibility without adding Spring Modulith or extra frameworks.

### Proposed Backend Package Layout *(Documentation Only — Not Created)*

```text
backend/
└── src/
    ├── main/java/com/objectstorage/
    │   ├── ObjectStorageApplication.java
    │   ├── RegistrationController.java   (Routes POST /api/v1/auth/register to coordinator)
    │   ├── RegistrationCoordinator.java  (Single-tx orchestration: identity + quota init)
    │   ├── common/
    │   │   ├── config/          (Clock, security/Jackson/async/Actuator config)
    │   │   ├── exception/       (AppException hierarchy, GlobalExceptionHandler)
    │   │   ├── web/             (CorrelationIdFilter, error response envelope)
    │   │   └── validation/      (FilenameSanitizer, ContentTypeValidator)
    │   ├── storage/             (Storage Integration — no DB tables)
    │   │   ├── ObjectStoragePort.java
    │   │   ├── MultipartStoragePort.java
    │   │   ├── StorageUrlSigner.java
    │   │   ├── model/           (ObjectHandle, StorageResult, StorageOutcome, part records)
    │   │   └── s3/              (S3StorageAdapter, S3UrlSignerAdapter, S3ErrorClassifier, S3Properties)
    │   ├── job/                 (Background Job Infrastructure — no domain logic)
    │   │   ├── JobType.java
    │   │   ├── JobHandler.java
    │   │   ├── JobSchedulerService.java
    │   │   ├── JobWorkerRunner.java
    │   │   ├── BackgroundJobEntity.java
    │   │   └── BackgroundJobRepository.java
    │   ├── identity/            (Identity & Access)
    │   │   ├── AuthController.java, AccountController.java
    │   │   ├── AuthService.java, AccountLifecycleService.java, AccountPurgeJobHandler.java
    │   │   ├── UserEntity.java, RecoveryTokenEntity.java
    │   │   ├── UserRepository.java, RecoveryTokenRepository.java
    │   │   ├── SecurityConfig.java, LoginRateLimiter.java
    │   │   └── dto/
    │   ├── quota/               (Quota Management)
    │   │   ├── QuotaController.java, QuotaService.java
    │   │   ├── StorageQuotaEntity.java, QuotaReservationEntity.java
    │   │   ├── StorageQuotaRepository.java, QuotaReservationRepository.java
    │   │   └── dto/
    │   ├── file/                (File & Version Management)
    │   │   ├── FileController.java, FileService.java, FileDownloadService.java
    │   │   ├── VersionService.java, RecycleBinService.java
    │   │   ├── ObjectCleanupJobHandler.java, TrashExpiryJobHandler.java
    │   │   ├── FileEntity.java, FileVersionEntity.java
    │   │   ├── FileRepository.java, FileVersionRepository.java
    │   │   └── dto/
    │   ├── upload/              (Upload Management)
    │   │   ├── UploadController.java, SimpleUploadService.java
    │   │   ├── MultipartUploadService.java, UploadRecoveryService.java
    │   │   ├── UploadSessionEntity.java, UploadPartEntity.java
    │   │   ├── UploadSessionRepository.java, UploadPartRepository.java
    │   │   ├── LimitedDigestInputStream.java, UploadVerificationJobHandler.java
    │   │   ├── UploadExpiryJobHandler.java, OrphanReconciliationJobHandler.java
    │   │   └── dto/
    │   └── sharing/             (Sharing)
    │       ├── ShareController.java, PublicShareController.java
    │       ├── ShareService.java, ShareRevocationJobHandler.java
    │       ├── ShareLinkEntity.java, ShareLinkRepository.java
    │       └── dto/
    └── main/resources/
        ├── application.yml
        └── db/migration/        (Planned V1–V5 Flyway scripts — not created yet)
```

Empty speculative sub-packages (such as `events/`, `mappers/`, `helpers/`, or `domain/services/`) are intentionally omitted. Introduce sub-packages only when a module's file count genuinely warrants separation.

---

## 2. Class Responsibility Design

We deliberately avoid generating a one-to-one interface for every service class. Concrete Spring services (`FileService`, `QuotaService`, `AuthService`) are clear, mockable with Mockito, and have only one implementation. Interfaces are reserved for true substitution or plugin boundaries: storage ports, `JobHandler`, and (later) an email-sender port once `RD-02` selects a provider.

| Class / Interface | Module | Phase | Primary Responsibility | Key Methods | Direct Dependencies |
| --- | --- | --- | --- | --- | --- |
| `FilenameSanitizer` / `ContentTypeValidator` | `common` | MVP | Strip path/control chars; verify magic bytes against `10`-type allow-list | `sanitize(raw)`, `validate(headerBytes, ext)` | *None* |
| `GlobalExceptionHandler` | `common` | MVP | Map `AppException` hierarchy to safe, uniform error responses (no stack/key leaks) | `handleAppException(...)`, `handleUnexpected(...)` | *None* |
| `ObjectStoragePort` | `storage` | MVP | Segregated port for object CRUD, inspection, and streaming reads | `putObject`, `getObject`, `headObject`, `copyObject`, `deleteObject` | *None* |
| `MultipartStoragePort` | `storage` | Phase 2 | Segregated port for multipart lifecycle calls | `createMultipart`, `uploadPart`, `listParts`, `completeMultipart`, `abortMultipart` | *None* |
| `StorageUrlSigner` | `storage` | Phase 3+ | Local SigV4 URL generation (zero storage RPC) | `presignGet`, `presignUploadPart` | *None* |
| `S3StorageAdapter` | `storage` | MVP / P2 | Implements `ObjectStoragePort` + `MultipartStoragePort` via AWS SDK v2 `S3Client` | Port methods; resource wrapping | `S3Client`, `S3ErrorClassifier`, `S3Properties` |
| `S3UrlSignerAdapter` | `storage` | Phase 3+ | Implements `StorageUrlSigner` via `S3Presigner` (public HTTPS endpoint) | `presignGet`, `presignUploadPart` | `S3Presigner`, `S3Properties` |
| `S3ErrorClassifier` | `storage` | MVP | Translates SDK/IO exceptions into `7`-outcome `RD-05` taxonomy + retry hints | `classify(Throwable)` | *None* |
| `JobHandler` *(interface)* | `job` | MVP | Plugin contract implemented by each business module's durable handlers | `supportedType()`, `execute(job)` | *None* |
| `JobSchedulerService` | `job` | MVP | Persists durable job rows inside the caller's existing local DB transaction | `enqueue(type, targetType, targetId, payload, runAt)` | `BackgroundJobRepository`, `Clock` |
| `JobWorkerRunner` | `job` | MVP | Scheduled poller using `FOR UPDATE SKIP LOCKED`, leases, retries, backoff | `pollAndDispatch()`, `claimDueJob()` | `BackgroundJobRepository`, `List<JobHandler>`, `TransactionTemplate` |
| `RegistrationController` / `RegistrationCoordinator` | *(root app)* | MVP | Orchestrates mandatory `1:1` user + default `2 GiB` quota creation in **one local tx** (no new module, no cycle) | `register(cmd)` | `AuthService`, `QuotaService` |
| `AuthController` / `AuthService` | `identity` | MVP | User row creation, Argon2id login, session rotation, logout | `createUser`, `login`, `logout`, `requireActiveUser` | `UserRepository`, `PasswordEncoder` |
| `AccountLifecycleService` | `identity` | Deferred | Account disable, `7d` recovery (`15-min` hashed token), purge enqueue | `requestDeletion`, `requestRecovery`, `confirmRecovery` | `UserRepository`, `RecoveryTokenRepository`, `JobSchedulerService` |
| `AccountPurgeJobHandler` | `identity` | Deferred | Enqueues downstream purge jobs after `7d` recovery window closes | `execute(job)` | `UserRepository`, `JobSchedulerService` |
| `QuotaController` / `QuotaService` | `quota` | MVP | Default quota init, pessimistic-lock check/reserve, convert, release, usage summary | `initializeDefaultQuota`, `reserveForUpload`, `reserveForRestore`, `convertToActive`, `releaseOnce`, `moveBucket` | `StorageQuotaRepository`, `QuotaReservationRepository`, `Identity` lookup |
| `FileController` / `FileService` | `file` | MVP | Active listing, search/sort/page, metadata, duplicate suffixing, creation/finalize | `listActive`, `getMetadata`, `createPendingFile`, `activateFirstVersion`, `resolveDisplayName` | `FileRepository`, `FileVersionRepository`, `QuotaService`, `JobSchedulerService` |
| `FileDownloadService` | `file` | MVP | Authz check (DB released first) + streamed download (`P3+`: pre-signed GET) | `openDownloadStream`, `issuePresignedDownload` *(P3+)* | `FileRepository`, `FileVersionRepository`, `ObjectStoragePort`, `StorageUrlSigner` *(P3+)* |
| `VersionService` | `file` | Phase 2 | `V1`–`V6` new version promotion, restore-as-new-version, oldest-version pruning | `promoteNewVersion`, `restoreVersion`, `pruneExcessVersions` | `FileRepository`, `FileVersionRepository`, `QuotaService`, `ObjectStoragePort`, `JobSchedulerService` |
| `RecycleBinService` | `file` | Phase 2 | `7d` soft delete, restore with suffix check, manual permanent delete | `softDelete`, `restoreFromTrash`, `permanentlyDelete` | `FileRepository`, `FileVersionRepository`, `JobSchedulerService` |
| `ObjectCleanupJobHandler` | `file` | MVP | Enforces `6`-point pre-delete gate, calls storage delete, releases quota once | `execute(job)` | `FileVersionRepository`, `ObjectStoragePort`, `QuotaService` |
| `TrashExpiryJobHandler` | `file` | Phase 2 | Transitions expired `SOFT_DELETED` files to `PENDING_PURGE` + enqueues deletes | `execute(job)` | `FileRepository`, `RecycleBinService` |
| `UploadController` | `upload` | MVP / P2 | Simple upload endpoint (`≤100 MiB`); multipart init/part/resume/complete/cancel | `uploadSimple`, `initiateMultipart`, `uploadPart`, `complete` | `SimpleUploadService`, `MultipartUploadService` |
| `SimpleUploadService` | `upload` | MVP | `3`-phase proxied simple upload (Tx #1 → stream + SHA-256 → conditional Tx #2) | `upload(cmd, inputStream)` | `UploadSessionRepository`, `FileService`, `QuotaService`, `ObjectStoragePort`, `JobSchedulerService` |
| `LimitedDigestInputStream` | `upload` | MVP | Streaming wrapper enforcing exact byte cap, sniffing header bytes, computing SHA-256 | `read(...)`, `bytesRead()`, `sha256Hex()`, `headerSnapshot()` | *None* |
| `MultipartUploadService` | `upload` | Phase 2 / P3+ | Initiation, proxied/direct parts, resume via `ListParts`, `8`-point manifest complete | `initiate`, `uploadPart`, `resume`, `complete`, `cancel` | `UploadSessionRepository`, `UploadPartRepository`, `MultipartStoragePort`, `QuotaService`, `FileService`, `StorageUrlSigner` *(P3+)* |
| `UploadVerificationJobHandler` | `upload` | Phase 3+ | Streams direct uploads from storage (max `2` concurrent, `10-min` timeout) to verify SHA-256 | `execute(job)` | `UploadSessionRepository`, `ObjectStoragePort`, `FileService`, `QuotaService`, `JobSchedulerService` |
| `UploadRecoveryService` / `Expiry` / `Orphan` Handlers | `upload` | Phase 2 | Lease-expired recovery, `24h` abort cleanup, late-write orphan sweeps | `recoverStale`, `expireIdle`, `sweepOrphans` | `UploadSessionRepository`, `ObjectStoragePort`, `MultipartStoragePort`, `QuotaService` |
| `ShareController` / `PublicShareController` / `ShareService` | `sharing` | Phase 2 | Create/revoke SHA-256-hashed links (`1h`/`24h`/`7d`); anon rate-limited download | `createLink`, `revokeLink`, `resolveAndDownload` | `ShareLinkRepository`, `FileService`, `FileDownloadService`, `ObjectStoragePort` |
| `ShareRevocationJobHandler` | `sharing` | Phase 2 | Bulk-revokes links asynchronously on account deletion or version pruning | `execute(job)` | `ShareLinkRepository` |

> **Registration coordination (`1:1` mandatory quota):** The database model requires every `users` row to have a matching `storage_quotas` row (`2 GiB` default). Rather than lazy initialization, async quota creation, or an `identity → quota` dependency cycle, `RegistrationCoordinator` sits at the root application package (`com.objectstorage`) alongside a thin `RegistrationController` and calls `AuthService.createUser(...)` plus `QuotaService.initializeDefaultQuota(...)` inside **one local PostgreSQL transaction**. Both modules stay decoupled and no new business module is introduced.

---

## 3. Module Boundaries

Module boundaries follow the strict acyclic DAG approved in [HLD Part 01](03-hld.md#module-dependency-diagram-strict-acyclic-dag):

| Module | Public Entry Points | Internal (`package-private`) | Allowed Dependencies | Forbidden Dependencies | Transaction Owner For |
| --- | --- | --- | --- | --- | --- |
| **`storage`** | `ObjectStoragePort`, `MultipartStoragePort`, `StorageUrlSigner`, `model/*` | `S3StorageAdapter`, `S3UrlSignerAdapter`, `S3ErrorClassifier`, `S3Properties` | *None* | All business modules, DB/JPA | *None* (stateless I/O) |
| **`job`** | `JobSchedulerService`, `JobHandler`, `JobType` | `JobWorkerRunner`, `BackgroundJobEntity`, `BackgroundJobRepository` | *None* | All business modules, `storage` | Job claiming, lease renewal, retry/complete updates |
| **`identity`** | `AuthService`, `AccountLifecycleService`, user-status queries | `UserEntity`, `RecoveryTokenEntity`, repos, `LoginRateLimiter` | `job` | `quota`, `file`, `upload`, `sharing`, `storage` | User row creation, token consumption, account disable |
| **`quota`** | `QuotaService`, `QuotaSummary` DTO | `StorageQuotaEntity`, `QuotaReservationEntity`, repos | `identity` | `file`, `upload`, `sharing`, `storage`, `job` | Default quota init, atomic reserve/convert/release/bucket moves |
| **`file`** | `FileService`, `FileDownloadService`, `VersionService`, `RecycleBinService` | `FileEntity`, `FileVersionEntity`, repos, cleanup/trash handlers | `identity`, `quota`, `storage`, `job` | `upload`, `sharing` | File creation, version swap, soft/perm delete, purge finalize |
| **`upload`** | `UploadController` DTOs *(leaf module — rarely called directly)* | `UploadSessionEntity`, `UploadPartEntity`, repos, stream/job handlers | `identity`, `quota`, `file`, `storage`, `job` | `sharing` | Upload intent/lease/manifest transitions, upload finalize |
| **`sharing`** | `ShareService` *(leaf module)* | `ShareLinkEntity`, repo, revocation handler | `identity`, `file`, `storage`, `job` | `quota`, `upload` | Share link create, revoke |

**Cross-module rules:**
1. **No foreign repository or entity exposure:** Only a module's own services read or mutate its JPA entities and repositories. Cross-module calls pass and return small immutable DTOs/records or UUIDs — never JPA entities (for example, `SimpleUploadService` calls `QuotaService.reserveForUpload(...)` and `FileService.createPendingFile(...)`, receiving a `PendingFileRef` record instead of `FileEntity`). That prevents lazy-loading surprises, accidental dirty-checking writes across module boundaries, and hidden Hibernate coupling.
2. **No circular references:** Compile-time imports mirror the table above strictly. Normal registration is orchestrated from the root `RegistrationCoordinator` (above all modules) so neither `identity` nor `quota` references the other improperly. When `identity` disables an account, it updates `users` and enqueues durable work via `job`; downstream handlers inside `sharing`, `upload`, and `file` implement `JobHandler` and react asynchronously via Spring's `List<JobHandler>` injection.
3. **Why plain constructor injection suffices:** Spring resolves all collaborators at startup and fails immediately if a cycle exists. Combined with `package-private` entities and repositories, plain Java compiler visibility enforces modular-monolith boundaries without adopting Spring Modulith or adding extra annotation processors.

---

## 4. Storage Abstraction

The HLD's conceptual `StorageProvider` boundary is intentionally **segregated into three focused ports** rather than one monolithic interface:

1. **`ObjectStoragePort`** (MVP): Core byte operations — `putObject`, `getObject`, `headObject`, `copyObject`, `deleteObject`.
2. **`MultipartStoragePort`** (Phase 2): Multipart lifecycle — `createMultipart`, `uploadPart`, `listParts`, `completeMultipart`, `abortMultipart`.
3. **`StorageUrlSigner`** (Phase 3+): Local SigV4 signing — `presignGet`, `presignUploadPart`.

**Why segregate?** `ObjectCleanupJobHandler` and `FileDownloadService` never need multipart methods. More importantly, `S3UrlSignerAdapter` wraps `S3Presigner` (zero network call, distinct public HTTPS endpoint configuration in Phase 3+), whereas `S3StorageAdapter` wraps `S3Client` (pooled HTTP client targeting the internal endpoint). Separating them respects both Interface Segregation and Single Responsibility.

### Conceptual Port Signatures & Contracts *(No Implementation Code)*

| Port & Method | Application Request Model | Return / Result Model | Error & Ownership Semantics |
| --- | --- | --- | --- |
| `ObjectStoragePort.putObject` | `PutObjectCommand(key, stream, exactLength, contentType, expectedSha256)` | `StorageResult<PutReceipt(etag, providerChecksum)>` | Throws nothing on expected `RD-05` failures; caller owns closing input stream |
| `ObjectStoragePort.getObject` | `GetObjectCommand(key)` | `StorageResult<ObjectStreamHandle>` | **`ObjectStreamHandle` implements `AutoCloseable`**; caller *must* close in `try-with-resources` |
| `ObjectStoragePort.headObject` | `ObjectKey(key)` | `StorageResult<ObjectMetadata(size, etag)>` | Maps verified missing key → `CONFIRMED_ABSENT`; timeout/403 ≠ absent |
| `ObjectStoragePort.copyObject` | `CopyObjectCommand(sourceKey, destinationKey)` | `StorageResult<PutReceipt>` | Used for version restoration copy without buffering bytes in JVM |
| `ObjectStoragePort.deleteObject` | `ObjectKey(key)` | `StorageResult<Void>` | `SUCCESS` or `CONFIRMED_ABSENT` permits single quota release; errors hold quota |
| `MultipartStoragePort.createMultipart` | `InitMultipartCommand(key, contentType)` | `StorageResult<ProviderUploadRef(providerUploadId)>` | Returns opaque provider ID; timeout leaves session `INITIATING` |
| `MultipartStoragePort.uploadPart` | `UploadPartCommand(key, providerUploadId, partNumber, stream, length)` | `StorageResult<PartReceipt(partNumber, etag, size)>` | Caller owns input stream; only `SUCCESS` records manifest ETag |
| `MultipartStoragePort.listParts` | `ListPartsCommand(key, providerUploadId, marker)` | `StorageResult<ListedPartsPage(parts, nextMarker, truncated)>` | Handles pagination explicitly for reconciliation & `8`-point verify |
| `MultipartStoragePort.completeMultipart` | `CompleteMultipartCommand(key, providerUploadId, orderedManifest)` | `StorageResult<PutReceipt>` | Adapter relies on **parsed AWS SDK object**, never raw HTTP `200` |
| `MultipartStoragePort.abortMultipart` | `AbortMultipartCommand(key, providerUploadId)` | `StorageResult<Void>` | Idempotent cleanup; `SUCCESS`/`CONFIRMED_ABSENT` closes job |
| `StorageUrlSigner.presignGet` | `PresignGetCommand(key, filename, contentType, ttl)` | `SignedUrl(uri, expiresAt)` | Pure local signing; `ttl` capped at `5 min` (or remaining share TTL) |
| `StorageUrlSigner.presignUploadPart` | `PresignPartCommand(key, providerUploadId, partNumber, length, ttl)` | `SignedUrl(uri, expiresAt)` | Pure local signing; `ttl` capped at `15 min` |

**No AWS SDK leakage:** Zero `software.amazon.awssdk.*` types appear in any port signature, service, or controller. `StorageResult<T>` carries a `StorageOutcome` enum matching the exact seven `RD-05` outcomes (`SUCCESS`, `CONFIRMED_ABSENT`, `ACCESS_DENIED`, `TRANSIENT_FAILURE`, `UNKNOWN_OUTCOME`, `INTEGRITY_MISMATCH`, `PERMANENT_CONFIG_ERROR`), an optional retry-after duration, and a redacted diagnostic message. Internally, `S3StorageAdapter` bounds or disables default SDK auto-retries for operations already retried by `JobWorkerRunner` or client-driven multipart loops so stacked retries never trigger a retry storm.

**Closing streamed download resources:** `FileDownloadService` opens `ObjectStreamHandle` only *after* the database read finishes and releases the JDBC connection. If opening the stream fails before response headers are sent (for example, `CONFIRMED_ABSENT`), the controller returns a clean error JSON with no internal keys. Once opened, the handle is passed into Spring MVC's `StreamingResponseBody` inside a `try-with-resources` block. Whether the transfer completes normally, hits an I/O exception mid-stream, or the browser closes the tab, `ObjectStreamHandle.close()` closes the underlying SDK `ResponseInputStream` and returns the HTTP connection to the pool immediately.

**Why `S3UrlSignerAdapter` stands alone:** `S3Presigner` computes HMAC-SHA256 signatures purely in memory without an HTTP pool or network call, and in Phase 3+ it must sign against the browser-accessible public HTTPS endpoint rather than the internal container endpoint used by `S3Client`. Isolating it avoids coupling signing lifecycle, credentials rotation, and endpoint configuration to blocking I/O code.

---

## 5. Object-Oriented Programming

- **Encapsulation:** `StorageQuotaEntity` keeps bucket mutation logic inside domain methods (`reserve`, `convertReservation`, `moveToPendingCleanup`, `releasePendingCleanup`) that validate non-negative invariants before updating fields — callers cannot arbitrarily overwrite `activeBytes`. `FileVersionEntity` exposes guarded state transitions (`markActive`, `markSuperseded`, `markPendingCleanup`, `markPurged`) rather than public setters.
- **Abstraction:** Business services depend on `ObjectStoragePort`, `MultipartStoragePort`, `StorageUrlSigner`, and `JobHandler`, hiding SigV4 signing, HTTP pooling, XML parsing, and `RD-05` exception translation.
- **Inheritance *(used sparingly)*:** Justified for the `AppException` hierarchy (shared error code, HTTP status, and safe client message) and JPA mapped timestamps only if genuinely identical across entities. Domain services and entities avoid deep class hierarchies.
- **Polymorphism:** `JobWorkerRunner` dispatches any registered `JobHandler` implementation solely through `supportedType()` and `execute(job)` without `if/else` chains over domain logic. Tests swap `S3StorageAdapter` with an in-memory or Mockito fake implementing the same ports.
- **Composition *(preferred over inheritance)*:** `SimpleUploadService` composes `QuotaService`, `FileService`, `ObjectStoragePort`, and `JobSchedulerService`. `LimitedDigestInputStream` wraps a standard `InputStream` (decorator-style composition) rather than subclassing servlet or SDK streams.
- **Dependency Injection:** Required collaborators are passed via constructor injection into `final` fields, guaranteeing immutable dependencies and trivial unit testing without a Spring context.

---

## 6. SOLID Principles

| Principle | Project Example | Class / Interface | Design Benefit | Misuse to Avoid |
| --- | --- | --- | --- | --- |
| **SRP** | Separate URL signing from object transfer and HTTP error translation | `S3UrlSignerAdapter` vs. `S3StorageAdapter` vs. `S3ErrorClassifier` | Independent configs, lifecycles, and focused tests | One `S3Manager` class doing I/O, signing, retries, and DB updates |
| **OCP** | Register new background job types by adding a `JobHandler` bean | `JobWorkerRunner`, `JobHandler` | Zero edits to runner when adding `upload`, `file`, or `sharing` jobs | Hard-coded `switch(jobType)` inside `JobWorkerRunner` |
| **LSP** | Any `ObjectStoragePort` implementation honors `RD-05` outcome contracts | `S3StorageAdapter`, future `RustFS`/test fakes | Services behave identically regardless of storage backend | A fake throwing raw `RuntimeException` or treating timeouts as absent |
| **ISP** | Split object, multipart, and signing operations into 3 small ports | `ObjectStoragePort`, `MultipartStoragePort`, `StorageUrlSigner` | Cleanup/download classes stay ignorant of multipart & presigning | One `12`-method `StorageProvider` forcing unused stubs |
| **DIP** | High-level services depend on app-owned ports, not AWS SDK classes | `FileDownloadService` → `ObjectStoragePort` | Swappable storage engine, fast unit tests | Injecting `S3Client` directly into controllers/services |

---

## 7. Design Patterns

| Pattern | Classification | Project Usage & Justification |
| --- | --- | --- |
| **Adapter** | **Required initially** | `S3StorageAdapter` and `S3UrlSignerAdapter` translate AWS SDK v2 APIs and exceptions into app-owned ports and `RD-05` outcomes |
| **Repository** | **Required initially** | Spring Data JPA repositories isolate SQL/locking queries (`@Lock`, partial-index queries, conditional updates) per module |
| **Dependency Injection** | **Required initially** | Constructor injection enforces acyclic boundaries and clean unit testing |
| **Strategy** | **Useful later** | `JobHandler` already provides lightweight plugin dispatch; duplicate-filename policy or future verification strategies fit cleanly *if* variants grow |
| **Builder** | **Useful later** | Use Java `record`s for small DTOs; adopt builders only when optional fields explode (e.g., complex search/filter specs or AWS SDK calls internally) |
| **Factory** | **Unnecessary initially** | Only one storage adapter exists today (`S3StorageAdapter`); a factory adds indirection with zero runtime switching requirement |
| **State Pattern** | **Unnecessary initially** | An `enum` with explicit guarded transition methods (`switch` / allowed-source checks + DB conditional `WHERE`) handles `6–8` states cleanly without exploding into `15+` state classes |

---

## 8. Transaction Boundaries

Every operation separates fast local PostgreSQL ACID work from slow external object storage I/O. **No database transaction or connection may ever stay open during byte streaming or S3 network calls.**

| Operation | Owning Service | Transaction Shape | Locking / Guards |
| --- | --- | --- | --- |
| **User registration** | `RegistrationCoordinator` *(root)* | Single local tx (`@Transactional`) | Calls `AuthService.createUser` + `QuotaService.initializeDefaultQuota` (`2 GiB`); rolls back both on any failure (unique email / DB error) |
| **Quota reservation** | `QuotaService` | Single short tx | `SELECT ... FOR UPDATE` on `storage_quotas`; `CHECK` sum `<= max_quota_bytes`; non-null counters |
| **Upload initiation** | `SimpleUploadService` / `MultipartUploadService` | Tx #1 (intent + reserve) → *S3 init* → Tx #2 (attach provider ID) | Active-upload cap (`3`), idempotency key, initial `fencing_token` |
| **File finalization** | `FileService` (called by `Upload`) | Short conditional Tx #2 *after* S3 confirms | Checks `session_state`, `fencing_token`, active account; converts reservation once |
| **Version switching (`V1`–`V6`)** | `VersionService` | Tx #1 (reserve) → *S3 put/copy* → Tx #2 (atomic swap + prune) | Optimistic `lock_version` check; demotes old `ACTIVE → SUPERSEDED`; moves `V1 → PENDING_CLEANUP` + enqueues job |
| **Sharing link creation & update** | `ShareService` | Argon2id outside tx → `TransactionTemplate` short tx | Composite owner + active ancestor folder + scan (`CLEAN` or `CLEAN`/`SKIPPED` when disabled) check; stores SHA-256 `token_hash` only; `policy_revision` bumped on policy/password/regeneration changes to invalidate `ShareSessionGrantManager` `HttpSession` grants immediately |
| **Share download auth & rollback** | `ShareService` / `PublicShareController` | Atomic conditional `UPDATE` + `share_download_redemptions` | `ON CONFLICT DO NOTHING` replay bounded to `5m` (`409 SHARE_IDEMPOTENCY_EXPIRED` after); compensating `releaseFailedDownloadAuthorization` rolls back counter/row if storage signing or stream open fails. **New file version behavior:** existing share links stay pinned to their immutable `file_version_id` (`ACTIVE` or `SUPERSEDED`); revoked automatically only if that version is pruned past the 5-version cap, or the file/folder is deleted. |
| **Share redemption cleanup** | `ShareService` / `CloudMaintenanceService` | `DELETE ... FOR UPDATE SKIP LOCKED` | Hourly `@Scheduled` (local) / `GET /api/internal/maintenance` (cloud scale-to-zero). Strict `>= 1h` retention floor (default `168h`), bounded batch (`<= 1000`, default `500`), never mutates `downloads_consumed`, `expires_at`, or `revoked_at`. |
| **Permanent deletion** | `RecycleBinService` | Single short tx | Conditional `ACTIVE`/`SOFT_DELETED → PENDING_PURGE`; versions → `PENDING_CLEANUP`; revokes links + enqueues jobs atomically |
| **Cleanup completion** | `ObjectCleanupJobHandler` | Claim tx → *S3 delete* → conditional release tx | `6`-point gate; `PENDING_CLEANUP → PURGED` requires matching `fencing_token` + `object_key`; releases quota **once** |

- **Spring proxy & self-invocation trap:** `@Transactional` uses AOP proxies — calling `this.otherTransactionalMethod()` inside the same bean **bypasses** the proxy and silently ignores transaction boundaries, running without a transaction or reusing the wrong propagation mode. For multi-phase workflows (`Tx #1 → S3 → Tx #2`), inject **`TransactionTemplate`** directly inside the orchestrator service so each short database phase opens, commits, and releases its JDBC connection explicitly with zero S3 I/O inside.
- **Quota consistency & lock safety:** `QuotaService` acquires `SELECT ... FOR UPDATE` on the single per-user `storage_quotas` row inside the millisecond-level check/reserve/convert/release transaction. All five byte counters remain non-null `BIGINT` values guarded by non-negative and sum-cap `CHECK` constraints, so concurrent uploads serialize cleanly without overcommit or `NullPointerException` math errors.
- **Deadlock order & bounded retries:** Every multi-table transaction follows the approved lock hierarchy (`users` → `storage_quotas` → `files` → `file_versions` → `upload_sessions` → `quota_reservations` → `share_links` → `background_jobs`, ascending PK UUID within each table). A tiny helper wraps short local transactions with `1–3` jittered retries strictly on PostgreSQL deadlock (`40P01`) or serialization failures — **never** retrying external storage calls inside a DB transaction.
- **Read-only download queries:** `FileDownloadService` and `ShareService` execute authorization and object-key resolution inside a short `readOnly = true` transaction, return an immutable DTO carrying the object key and headers, and open the storage stream only *after* that transaction commits.

---

## 9. UML Class Diagrams

### A. File Service and Storage Abstraction

```mermaid
classDiagram
    class ObjectStoragePort {
        <<interface>>
        +putObject(cmd) StorageResult
        +getObject(cmd) StorageResult~ObjectStreamHandle~
        +headObject(key) StorageResult
        +copyObject(cmd) StorageResult
        +deleteObject(key) StorageResult
    }
    class MultipartStoragePort {
        <<interface>>
        +createMultipart(cmd) StorageResult
        +uploadPart(cmd) StorageResult
        +listParts(cmd) StorageResult
        +completeMultipart(cmd) StorageResult
        +abortMultipart(cmd) StorageResult
    }
    class StorageUrlSigner {
        <<interface>>
        +presignGet(cmd) SignedUrl
        +presignUploadPart(cmd) SignedUrl
    }
    class S3StorageAdapter {
        -S3Client s3Client
        -S3ErrorClassifier classifier
    }
    class S3UrlSignerAdapter {
        -S3Presigner presigner
    }
    class S3ErrorClassifier {
        +classify(err) StorageOutcome
    }
    class ObjectStreamHandle {
        <<AutoCloseable>>
        +inputStream() InputStream
        +close() void
    }
    class FileDownloadService {
        +openDownloadStream(userId, fileId, versionId) ObjectStreamHandle
        +issuePresignedDownload(userId, fileId, versionId) SignedUrl
    }
    ObjectStoragePort <|.. S3StorageAdapter
    MultipartStoragePort <|.. S3StorageAdapter
    StorageUrlSigner <|.. S3UrlSignerAdapter
    S3StorageAdapter *-- S3ErrorClassifier
    ObjectStoragePort ..> ObjectStreamHandle : returns
    FileDownloadService --> ObjectStoragePort
    FileDownloadService --> StorageUrlSigner
```

### B. Registration, Upload and Quota Coordination

```mermaid
classDiagram
    class RegistrationCoordinator {
        +register(cmd) UserSummaryDto
    }
    class AuthService {
        +createUser(cmd) UserRef
        +requireActiveUser(userId) UserRef
    }
    class SimpleUploadService {
        +upload(cmd, stream) FileSummaryDto
    }
    class MultipartUploadService {
        +initiate(cmd) UploadSessionDto
        +uploadPart(cmd, stream) PartAckDto
        +resume(userId, uploadId) ResumePlanDto
        +complete(userId, uploadId) UploadSessionDto
        +cancel(userId, uploadId) void
    }
    class LimitedDigestInputStream {
        -InputStream delegate
        +bytesRead() long
        +sha256Hex() String
    }
    class QuotaService {
        +initializeDefaultQuota(userId, maxBytes) void
        +reserveForUpload(userId, uploadId, bytes) QuotaReservationDto
        +reserveForRestore(userId, sourceVerId, bytes) QuotaReservationDto
        +convertToActive(reservationId) void
        +releaseOnce(reservationId) void
    }
    class FileService {
        +createPendingFile(userId, name, policy) PendingFileRef
        +activateFirstVersion(cmd) FileSummaryDto
    }
    RegistrationCoordinator --> AuthService
    RegistrationCoordinator --> QuotaService
    SimpleUploadService ..> LimitedDigestInputStream : wraps stream
    SimpleUploadService --> QuotaService
    SimpleUploadService --> FileService
    MultipartUploadService --> QuotaService
    MultipartUploadService --> FileService
```

### C. File Versioning and Sharing

```mermaid
classDiagram
    class VersionService {
        +promoteNewVersion(cmd) FileVersionDto
        +restoreVersion(userId, fileId, sourceVerId) FileVersionDto
        +pruneExcessVersions(fileId) void
    }
    class RecycleBinService {
        +softDelete(userId, fileId) void
        +restoreFromTrash(userId, fileId) FileSummaryDto
        +permanentlyDelete(userId, fileId) void
    }
    class ShareService {
        +createLink(userId, versionId, ttl) CreatedShareDto
        +revokeLink(userId, shareLinkId) void
        +resolveAndDownload(rawToken) ObjectStreamHandle
    }
    class FileEntity {
        -UUID fileId
        -FileState fileState
        -long lockVersion
    }
    class FileVersionEntity {
        -UUID versionId
        -int versionNumber
        -VersionState versionState
        -long fencingToken
    }
    class ShareLinkEntity {
        -UUID shareLinkId
        -String tokenHash
        -Instant expiresAt
        -Instant revokedAt
    }
    FileEntity "1" *-- "0..*" FileVersionEntity : owns
    ShareLinkEntity --> FileVersionEntity : pins immutable
    VersionService --> FileEntity
    VersionService --> FileVersionEntity
    RecycleBinService --> FileEntity
    ShareService --> ShareLinkEntity
```

### D. Background Job Infrastructure and Handlers

```mermaid
classDiagram
    class JobSchedulerService {
        +enqueue(type, targetType, targetId, payload, runAt) UUID
    }
    class JobWorkerRunner {
        -List~JobHandler~ handlers
        +pollAndDispatch() void
    }
    class JobHandler {
        <<interface>>
        +supportedType() JobType
        +execute(job) void
    }
    class ObjectCleanupJobHandler {
        +execute(job) void
    }
    class UploadVerificationJobHandler {
        +execute(job) void
    }
    class UploadExpiryJobHandler {
        +execute(job) void
    }
    class ShareRevocationJobHandler {
        +execute(job) void
    }
    class AccountPurgeJobHandler {
        +execute(job) void
    }
    JobWorkerRunner o-- JobHandler : dispatches
    JobHandler <|.. ObjectCleanupJobHandler
    JobHandler <|.. UploadVerificationJobHandler
    JobHandler <|.. UploadExpiryJobHandler
    JobHandler <|.. ShareRevocationJobHandler
    JobHandler <|.. AccountPurgeJobHandler
    JobWorkerRunner ..> JobSchedulerService : reschedules retries
```

---

## 10. Implementation Roadmap

Follow dependency order to reach a **working end-to-end upload/download flow early** instead of building isolated layers with no runnable vertical slice:

Starting with Stage 0 prevents locking our adapter design around unverified SeaweedFS quirks — especially `RD-05` confirmed-absence mapping, AWS SDK v2.30+ checksum defaults, and `CompleteMultipartUpload` embedded errors. Stage 4 deliberately stops short of multipart, sharing, and versioning so we can validate end-to-end streaming, inline SHA-256 checking, `AutoCloseable` resource cleanup, and atomic quota accounting against real PostgreSQL 17 and storage containers first. Each subsequent stage then extends one module at a time behind passing automated tests.

| Stage | Components | Exit Check / Testing Focus |
| --- | --- | --- |
| **0. Storage Compatibility Gate** | Minimal SeaweedFS + AWS SDK v2 Testcontainers probe | Verify all `14` [HLD Part 03 checklist items](hld/02-multipart-uploads.md#11-provider-compatibility-checklist-unverified) (esp. `RD-05` absence, HTTP `200` errors, checksums) **before** locking SeaweedFS |
| **1. Skeleton & Common** | Spring Boot 4 / JDK 21 project, Flyway `V1`–`V5`, `common/`, Actuator, Testcontainers PostgreSQL 17 | Migrations run cleanly; exception mapping & `FilenameSanitizer` / `ContentTypeValidator` unit tests |
| **2. Base Ports & Jobs** | `storage/` (`ObjectStoragePort`, `S3StorageAdapter`, `S3ErrorClassifier`) + `job/` (`JobSchedulerService`, `JobWorkerRunner`) | Real-container adapter tests (`RD-05` mapping, stream close); `SKIP LOCKED` claim & backoff tests |
| **3. Identity, Quota & Registration** | `identity/` (Argon2id + Spring Session JDBC), `quota/` (`QuotaService`), root `RegistrationCoordinator` | Atomic `1:1` user + `2 GiB` quota creation & rollback test; session rotation, CSRF, IDOR denial; concurrent quota reservation test |
| **4. End-to-End MVP** | `file/` (`FileService`, `FileDownloadService`, `ObjectCleanupJobHandler`) + `upload/` (`SimpleUploadService`, `LimitedDigestInputStream`) | **First working milestone:** signup → login → streaming simple upload (`≤100 MiB`) → list → download → cleanup |
| **5. Lifecycle & Sharing** | `VersionService` (`V1`–`V6`), `RecycleBinService`, `ShareService`, `ShareRevocationJobHandler` | Concurrent version edit, restore-as-new-version, `7d` trash/restore suffix, hashed token & revocation tests |
| **6. Multipart & Resume (P2)** | `MultipartStoragePort`, `MultipartUploadService`, recovery/expiry/orphan handlers | `8 MiB` parts, `ListParts` reconcile, missing ETag backfill, cancel vs. complete race, late writes |
| **7. Direct Transfers (P3+)** | `StorageUrlSigner`, `S3UrlSignerAdapter`, `UploadVerificationJobHandler`, CORS/HTTPS storage endpoint | Pre-signed TTL caps (`5 min` / `15 min`), background SHA-256 mismatch rejection, `RD-03`/`RD-04` tuning |
| **8. Account Recovery (Deferred)** | `AccountLifecycleService`, `AccountPurgeJobHandler`, email port *(pending `RD-02` vendor)* | `15-min` single-use token, `7d` recovery vs. purge race, revoked links stay revoked |

---

## 11. Validation Summary and Limitations

- **Acyclic dependencies:** Strict DAG preserved (`storage` and `job` have zero internal deps; root `RegistrationCoordinator` orchestrates `identity` + `quota` atomically without cycles or lazy/async quota hacks; `upload` and `sharing` are leaf modules).
- **No bloated abstractions:** No 1-to-1 service interfaces, no Spring Modulith, no forced Factory or State classes, no empty speculative packages.
- **Database & HLD alignment:** Entities map `1:1` to the `10` application tables in [Database Design](04-database-design.md); upload/file/version states, `5`-bucket quotas, `6`-point cleanup gate, `RD-05` taxonomy, and `min(5 min, remaining)` URL TTL match HLD verbatim.
- **Resource-leak & transaction safety:** `ObjectStreamHandle` implements `AutoCloseable`; DB connections release before every storage call; `TransactionTemplate` replaces self-invoked `@Transactional` inside multi-phase flows.
- **Compromises & remaining risks:**
  1. **No runtime verification yet:** Zero Java code, migrations, or tests exist — Spring Boot 4 / AWS SDK v2 / Bouncy Castle Argon2id compatibility will be verified at Stage 0–1.
  2. **Polymorphic `background_jobs`:** Still lacks compile-time/FK enforcement; handler tests must cover missing targets and stale fencing tokens.
  3. **Email provider (`RD-02`)** and **direct HTTPS storage endpoint (Phase 3+)** remain open prerequisites.
  4. **Mermaid visual rendering:** `4` UML class diagrams will be checked statically; rendered appearance remains **`UNVERIFIED`** (`mmdc` absent).

---

## 12. OBSTRIX Phase 3 — Advanced File Validation (`common.validation`)

Strengthened upload content verification across simple, new-version, multipart, and direct pre-signed upload paths without duplicating pipeline logic or introducing unsafe document parsers:

| Component | Responsibility | Security Bounds / Guarantees |
| --- | --- | --- |
| `ContentTypeValidator` | Enforces 10-type extension allowlist (`pdf`, `txt`, `csv`, `png`, `jpg`/`jpeg`, `webp`, `docx`, `xlsx`, `pptx`, `mp4`), declared MIME consistency (`validateDeclaration` upfront before quota reservation), byte-only Apache Tika `tika-core:4.3.0` magic detection, explicit executable/script/markup rejection (`MZ`, `ELF`, `Mach-O`, Java class, shebang, `.lnk`, HTML/SVG/XML with optional BOM), and MP4 ISO BMFF `ftyp` box/brand checks. | Byte-only detection (filename never passed to Tika). No `tika-parsers` bloat or full-file heap buffering. |
| `ImageDimensionValidator` | Metadata-only header parser for PNG (`IHDR`), WEBP (`VP8X`/`VP8`/`VP8L`), and JPEG (`SOF0`–`SOF15`). | `MAX_WIDTH = 16,384`, `MAX_HEIGHT = 16,384`, `MAX_TOTAL_PIXELS = 64,000,000`, `MAX_JPEG_METADATA_SCAN_BYTES = 2 MiB`. Never decodes pixel buffers into heap memory. |
| `OoxmlArchiveValidator` | Bounded streaming ZIP inspection for `docx`, `xlsx`, and `pptx`. Verifies `[Content_Types].xml`, `_rels/.rels`, and type-specific main part (`word/document.xml`, `xl/workbook.xml`, `ppt/presentation.xml`). Rejects generic ZIPs, cross-type spoofing, zip-slip/traversal/duplicate entries, macros (`vbaProject.bin`, `vbaData.xml`), nested archives (`recursion = 0`), active executable/script entries, and `<!DOCTYPE`/`<!ENTITY` (XXE) declarations. | `MAX_ENTRIES = 5,000`, `MAX_ENTRY_NAME_LENGTH = 512`, `MAX_ENTRY_UNCOMPRESSED_BYTES = 100 MiB`, `MAX_TOTAL_UNCOMPRESSED_BYTES = 512 MiB` (simple) / `1,200 MiB` (multipart), `MAX_COMPRESSION_RATIO = 100:1` (enforced above `1 MiB`), `MAX_CONTENT_TYPES_XML_BYTES = 2 MiB`. Never extracts entries to disk. |

### Pipeline Integration
- **Simple & New-Version Uploads (`SimpleUploadService`):** Validates header bytes + image header dimensions (`<= 8 KiB`) before DB writes or quota reservation; scans `txt`/`csv` streams **inline** via `NullByteDetectingInputStream` (zero extra S3 read-back); runs bounded deep stream validation strictly outside DB transactions only for OOXML archives and JPEGs whose `SOF` marker lies past the initial `8 KiB` peek buffer. On rejection, pending records fail cleanly and quota stays safely held in `pending_cleanup` until `ObjectCleanupWorker` confirms deletion.
- **Multipart & Direct Uploads (`MultipartUploadService` + `MultipartVerificationWorker`):** Rejects disallowed extensions and glaring MIME mismatches upfront during `POST /api/v1/uploads/multipart` (zero quota reserved). Part 1 checks magic bytes + image headers. After assembly (`PENDING_VERIFICATION`), the background worker scans `txt`/`csv` for NUL bytes during the SHA-256 read pass and executes bounded deep stream validation for OOXML/image formats before promoting the file to active visibility.

---

## 13. OBSTRIX Phase 04 — Malware Scanning & Quarantine (`com.objectstorage.scanning`)

Adds fail-closed antivirus scanning backed by pinned `clamav/clamav:1.5.5-debian-unprivileged` on private container networking (`127.0.0.1:3310` in dev; internal-only in `compose.deploy.yaml` and `compose.demo.yaml`).

| Component | Responsibility | Security / Failure Guarantees |
| --- | --- | --- |
| `MalwareScanner` *(interface)* | Application-owned scanning port decoupled from ClamAV wire protocol. | Enables future replacement or remote cloud scanner hosting via configuration (`CLAMAV_HOST`, `CLAMAV_PORT`). |
| `ClamAvTcpScanner` | Streams bytes over TCP `INSTREAM` (`zINSTREAM\0`) in bounded chunks (`64 KiB` frames) and parses `PING`/`VERSION` responses. | Never buffers whole files in JVM heap. Detects stale signature databases, timeouts, size-limit responses, and malformed replies — **fails closed** (never marks inconclusive/skipped/partial streams as `CLEAN`). |
| `MalwareScanWorker` | Durable PostgreSQL-backed background worker (`MALWARE_SCAN` jobs) with `FOR UPDATE SKIP LOCKED`, bounded concurrency, leases, and monotonic `fencing_token`. | Streams object bytes from storage outside DB transactions. Retries transient scanner outages/stale signatures with exponential backoff. Promotes to active only on `CLEAN`. On `INFECTED`, marks rejected, shifts bytes to `PENDING_CLEANUP`, and enqueues `OBJECT_CLEANUP` so physical deletion runs **before** quota release. |
| `UserScanStatusController` | Exposes `GET /api/v1/uploads/scans` for authenticated owners. | Owner-scoped only (`401` unauthenticated); surfaces pending/scanning/rejected scan states without exposing internal object keys or scanner hostnames. |

### Quarantine Gates
- `FileLifecycleService` and `ShareService` enforce `scan_status = 'CLEAN'` before download streaming, preview, sharing creation, public share serving, or pre-signed `GET` URL issuance.
- Covers **simple**, **new-version**, **multipart proxied**, and **direct pre-signed** uploads consistently.
- `AdminAnalyticsService` (`/api/v1/admin/health`) reports live ClamAV reachability, engine/signature version, freshness, and aggregate scan counts using real runtime/database state (never fabricated metrics).

---

## 14. OBSTRIX Phase 05 — Email Ownership Verification (`com.objectstorage.identity`)

| Component | Responsibility | Security / Reliability Guarantees |
| --- | --- | --- |
| `EmailVerificationProperties` | Validated `@ConfigurationProperties(prefix = "app.email-verification")` (`required`, `enabled`, `tokenTtlMinutes=30`, `resendCooldownSeconds=60`, `maxResendsPerHour=5`, IP limits, trusted `publicBaseUrl`). | Verification URLs built **strictly** from configured `publicBaseUrl`, never from `Host` or `X-Forwarded-Host` headers. |
| `EmailVerificationTokenEntity` / `Repository` | Persists SHA-256 hex digest only (`email_verification_tokens`). | Raw 256-bit tokens are never stored in PostgreSQL or logged. |
| `EmailVerificationEmailSender` / `SmtpEmailVerificationSender` | Application-owned mail port backed by Spring Mail (`JavaMailSender`). | Sends responsive OBSTRIX HTML + plaintext multipart email. SMTP failures never roll back registration and never log tokens/URLs/credentials. |
| `EmailVerificationService` | Issues hashed tokens inside registration/resend transactions; sends SMTP strictly **outside** DB transactions; consumes tokens atomically via `UPDATE ... WHERE consumed_at IS NULL AND invalidated_at IS NULL AND expires_at > ? RETURNING user_id`. | Concurrent races yield strictly `1` success. Resend invalidates prior unused tokens. Enforces `60s` cooldown and hourly account cap. Anonymous resend returns neutral `202` (no enumeration). Never grants `ADMIN` or bypasses approval. |
| `EmailVerificationController` | `POST /api/v1/auth/email-verification/confirm` and `/resend` (both CSRF-protected, IP rate-limited). | `GET` never mutates state (link-scanner safe); frontend `/verify-email` requires explicit user confirmation button. |

### Enforcement, Hardening & Token Cleanup (Phase 05.2)
- **Email-first passwordless registration:** When `EMAIL_VERIFICATION_REQUIRED=true`, `POST /api/v1/auth/register` ignores any supplied password and stores the unprefixed `!UNSET!` sentinel (which `DelegatingPasswordEncoder` always rejects). No usable password exists until mailbox ownership is proven.
- **Safe duplicate registration:** Uses `INSERT ... ON CONFLICT (email) DO NOTHING RETURNING user_id` (`AuthService.createPendingVerificationUserIfAbsent`) so concurrent/duplicate registrations preserve `uq_users_email` with zero exceptions or email-bearing Hibernate JDBC logs. Colliding with an already-verified email is a neutral `202` no-op (never resets password or sends email). Colliding with an existing unverified email reissues a fresh `#token=` link (strictly respecting `60s` cooldown & hourly cap) and invalidates prior tokens.
- **UI request hygiene:** `UploadProvider` gates `/api/v1/uploads/multipart/config` and `/api/v1/uploads/multipart` strictly on `emailVerified && approvalStatus === 'APPROVED'` to avoid unnecessary `403` calls during auth/verification/approval transitions.

---

## 15. OBSTRIX Phase 06 — Forgot Password & Password Recovery (`com.objectstorage.identity`)

- **Purpose-separated storage (`V16`):** Dedicated `password_reset_tokens` table physically isolates password-reset tokens from `email_verification_tokens` (`V15`) and `recovery_tokens` (`V1`, account deletion recovery).
- **Components:** `PasswordResetProperties`, `PasswordResetTokenEntity`/`Repository`, `PasswordResetEmailSender`/`SmtpPasswordResetSender` (reset link + security change notification), `PasswordResetService`, `PasswordResetController` (`POST /api/v1/auth/password-reset/request` and `/confirm`).
- **Security guarantees:** Only `ACTIVE`, `email_verified = true`, non-`SUSPENDED`, non-`REJECTED` accounts receive or redeem tokens. Generic `202` response + bounded async SMTP executor (`obstrix-password-mail`) minimize timing/enumeration side channels. Uses `256`-bit CSPRNG tokens (SHA-256 hashed), `15m` default TTL, `#token=` URL fragments, `60s` cooldown, hourly cap (`5/hr`), and IP limits. Atomic conditional `UPDATE ... RETURNING user_id` allows strictly one concurrent winner, hashes new password via Argon2id **outside** DB tx, revokes all `SPRING_SESSION` rows + remaining unused reset tokens, never auto-authenticates, and sends a password-changed email notification.
- **Cleanup:** `cleanupExpiredTokensBatch()` (`@Scheduled` every `15 min` + `CloudMaintenanceService.runAll()`) deletes bounded batches (`500`) strictly preserving still-valid tokens and recent `<1h` rate-limit/cooldown rows.
- **Atomic claim (`confirmTokenAndSetPassword`):** Argon2id hashes the owner's password **outside** the DB tx; one atomic transaction consumes the token (`UPDATE ... RETURNING user_id`), rejects already-verified accounts, sets `password_hash` + `email_verified = true`, deletes all pre-existing `SPRING_SESSION` rows, and invalidates all other unused tokens.
- **URL fragments (`#token=...`):** Verification emails place tokens in the URL fragment so browsers never send them in HTTP request URLs, Nginx access logs, or `Referer` headers; `VerifyEmailPage.tsx` scrubs the fragment immediately via `window.history.replaceState`.
- **Admin gate & bounded cleanup:** `SessionValidationFilter` blocks unverified accounts (`403 EMAIL_NOT_VERIFIED`) from both storage and `/api/v1/admin/**`. `AdminUserManagementService` blocks approval (`409 EMAIL_NOT_VERIFIED`). `AdminProvisioningRunner` refuses promoting unverified accounts. `cleanupExpiredTokensBatch()` (every `15 min` + `CloudMaintenanceService.runAll()`) deletes up to `500` rows per batch strictly where `created_at < now - max(2h, 1h + cooldown + 60s)` and never deletes still-valid tokens (`expires_at >= now`).

---

## 16. OBSTRIX Phase 07 — TOTP Two-Factor Authentication (`com.objectstorage.identity`)

- **Components:** `MfaProperties`, `MfaSecretCipher` (JDK `AES/GCM/NoPadding`, 256-bit key, 96-bit CSPRNG nonce, 128-bit tag, user-bound AAD `obstrix:mfa:totp:v1:<userId>`, `key_id` + `MFA_PREVIOUS_KEYS` rotation, fail-closed when enabled without valid key), `Base32Codec`, `TotpVerifier` (`com.eatthepath:java-otp:1.0.0`, HmacSHA1, 6 digits, 30s period, `±1` step skew, constant-time compare), `MfaNotificationSender`/`SmtpMfaNotificationSender`, `MfaService`, `MfaController`.
- **Login & session isolation:** `AuthController.login()` checks `mfaService.isMfaEnabled(userId)` after Argon2id verification; when enabled, it rotates the HTTP session ID (`changeSessionId()`), creates a server-side 5-minute `mfa_challenges` row bound to `(userId, sessionId)`, applies per-account challenge rate limiting (`10/15m`), and returns `{ mfaRequired: true, challengeId, challengeExpiresAt }` with **zero** `SecurityContext` populated. `MfaController.verifyChallenge()` enforces IP limits (`20/15m`), live `REJECTED`/`SUSPENDED` re-checks, atomic OTP replay prevention (`last_used_time_step < matchedStep`), single-use recovery codes, and post-MFA session/CSRF rotation.
- **Cross-service invalidation:** `PasswordResetService` invalidates pending `mfa_challenges` on reset (never disables or bypasses MFA). `AdminUserManagementService` invalidates pending `mfa_challenges` on suspend. `CloudMaintenanceService` runs bounded cleanup of expired `mfa_challenges` (`> 2h`) and expired `PENDING` enrollments.
- **Operational recovery & key management:** Losing `MFA_ENCRYPTION_KEY` makes all stored TOTP secrets permanently unrecoverable (AES-256-GCM). Back up keys separately from PostgreSQL backups, rotate via `MFA_PREVIOUS_KEYS` (`oldId:base64Key`), and handle lost-device recovery (when recovery codes are also lost) only via verified out-of-band operator intervention on the host database.

---

## 17. OBSTRIX Phase 08 — Device & Session Management (`com.objectstorage.identity`)

- **Components:** `SessionProperties`, `DeviceInfoParser` (`com.github.ua-parser:uap-java:1.6.1`, truncates to `512` chars and strips control/`<`/`>` chars before parsing), `IpAddressMasker` (walks `X-Forwarded-For` right-to-left only when immediate socket peer matches `SESSION_TRUSTED_PROXIES`; masks IPv4 `/24` and IPv6 `/48`), `SessionNotificationSender`/`SmtpSessionNotificationSender`, `UserSessionService`, `UserSessionController`.
- **Opaque session identity & zero resurrection:** Exposes only random `public_session_id` UUIDs (never `SPRING_SESSION.SESSION_ID` or cookies). `SessionValidationFilter` verifies `user_sessions.revoked_at IS NULL` & `expires_at > now` on every authenticated request (blocking in-flight resurrection with `401 SESSION_REVOKED`) and throttles `last_activity_at` writes (`SESSION_ACTIVITY_UPDATE_INTERVAL_SECONDS=300`).
- **Consistency & cross-flow revocation:** Single, bulk, logout, password-reset, suspension, rejection, and MFA-security-change revocations update `user_sessions.revoked_at` and delete `SPRING_SESSION` rows inside the same PostgreSQL transaction. Incomplete MFA challenges never create `user_sessions` rows; rotation happens before registration so there are zero duplicate device records.
- **Notifications & retention:** Deduplicated async sign-in alerts (`15m` per `(user, browser, os, maskedIp)` + `5/hr` cap) and bulk-revocation alerts contain safe device metadata, masked IP, and timestamp — **never** one-click revocation links. Bounded maintenance cleanup prunes revoked/expired `user_sessions` (`7d`) and `login_history_events` (`30d`). Pre-signed S3 URLs issued prior to revocation may remain usable until their short expiry (up to `5 min`).

---

## 18. OBSTRIX Phase 09 — Distributed Rate Limiting (`com.objectstorage.identity`)

- **Port & adapters:** `RateLimiter` interface (`tryConsume`, `tryConsumeTokenBucket`, `tryAcquire`/`completeFailure`/`completeSuccess`/`release`, `check`, `clear`, `clearAll`). `PostgresRateLimiter` is the default (`app.rate-limit.store=postgres`); `InMemoryRateLimiter` stays opt-in (`memory`) for isolated tests/local use. Future Redis migration only needs a new adapter bean.
- **Privacy & bounded cardinality:** `RateLimitKeyHasher` derives `CHAR(64)` HMAC-SHA256 digests using `RATE_LIMIT_HMAC_SECRET` (`>= 32` bytes, fails closed if missing) and restricts `policy_scope` strictly to an allow-list of low-cardinality tags.
- **Atomic SQL & rollback isolation:** Single-statement `INSERT ... ON CONFLICT DO UPDATE ... WHERE ... RETURNING` guarantees race-free initialization, zero negative balances, zero heap writes on rejected requests, and DB-clock synchronization (`clock_timestamp()`). Runs in `PROPAGATION_REQUIRES_NEW` so failed login attempts survive rolled-back business transactions.
- **Fail-closed & observability:** Any `DataAccessException` increments `obstrix.rate_limit.decisions{outcome="error"}` and throws `RateLimitServiceUnavailableException` (`503 RATE_LIMITER_UNAVAILABLE`, `Retry-After: 5`) — never silently falls back to local counters. Emits `obstrix.rate_limit.decisions` and `obstrix.rate_limit.latency` Micrometer metrics with zero user/IP tags.
- **Trusted proxy consistency:** All IP-keyed controllers (`Registration`, `Auth`, `EmailVerification`, `PasswordReset`, `Mfa`, `PublicShare`) resolve client IPs through `IpAddressMasker.resolveEffectiveIp(request)` (`SESSION_TRUSTED_PROXIES`).

---

## 19. OBSTRIX Phase 10 — Security Alerts, Monitoring & Notification Centre (`com.objectstorage.security`)

- **Core service:** `SecurityEventService` runs in `PROPAGATION_REQUIRES_NEW` with atomic `INSERT ... ON CONFLICT (dedup_key)` deduplication (`occurrence_count++`), deterministic SQL-backed detection thresholds (no AI claims, no auto-suspension), owner-scoped notifications, and `SKIP LOCKED` durable `security_email_outbox` delivery with exponential backoff retries.
- **Incident management:** Admins inspect 24h metrics, 7d/30d trends, and filterable incidents (`OPEN`, `INVESTIGATING`, `RESOLVED`, `FALSE_POSITIVE`). Every status change writes an immutable `admin_audit_logs` record (`INCIDENT_UPDATE`) while preserving original evidence & timestamps.
- **Retention:** Bounded cleanup deletes aged `RESOLVED`/`FALSE_POSITIVE` events (`90d`), read notifications (`60d`), and completed outbox rows (`30d`), strictly preserving `OPEN` and `INVESTIGATING` incidents. Disabled in `application-cloud.yml` (`worker-enabled: false`) so serverless DB auto-suspend works.

## Phase 12 - Cross-Table Advisory Directory Locking (LLD Addendum)
- Because `folders` and `files` live in separate tables with separate partial unique indexes (`uq_folders_active_*`, `uq_files_active_*`), standard `READ COMMITTED` `SELECT COUNT(*)` checks cannot prevent a concurrent file creation and folder creation from claiming the same normalized name in the same directory (especially virtual root where `parent_folder_id IS NULL`).
- `FolderHierarchyService.lockDirectory(ownerUserId, folderId)` acquires a transaction-scoped PostgreSQL advisory lock (`pg_advisory_xact_lock(hashtextextended('obstrix:dir:<owner>:<folderId|ROOT>', 0))`) before cross-table name checks on folder create/rename/restore and file create/rename/restore. Locks auto-release on commit/rollback with zero cross-directory contention and zero schema changes.

## 20. OBSTRIX Phase 13 — Advanced File & Folder Management (`FileOperationsService`, `V23`)

- **Metadata-only moves:** `moveItems()` updates `files.folder_id` or `folders.parent_folder_id` strictly inside PostgreSQL transactions, preserving physical `object_key`s, version history, SHA-256 digests, active share links, and storage quotas (`0` extra bytes). `lockDirectoriesInOrder()` sorts advisory lock keys (`TreeSet<String>`) so concurrent opposing moves (`A→B` vs `B→A`) never deadlock or create cycles.
- **Independent physical copies:** `copyItems()` uses three-phase execution (Tx #1 directory lock + conflict resolution + pending metadata + atomic `reserveForVersionRestore` quota reservation → external server-side S3 `copyObject` strictly outside any DB transaction → Tx #2 activation + `convertRestoreReservationToActive` or `REPLACE` version promotion preserving prior versions as `SUPERSEDED`). Copies never inherit share links and never copy quarantined/deleted files.
- **Recursive folder copies:** Snapshots active subtree top-down with cycle-guarded recursive CTE (`depth ASC`), preserves empty directories, maps old→new folder IDs without mutating the source, and enforces `KEEP_BOTH`/`SKIP` (never destructive folder replacement).
- **Failure compensation & idempotency:** Copy failures or missing objects mark pending targets failed and release (or hold as `PENDING_CLEANUP` on `UNKNOWN_OUTCOME`) reservations cleanly. Partial unique `(owner_user_id, idempotency_key)` prevents duplicate physical copies on retries.
- **Frontend multi-selection & clipboard:** `FileClipboardContext` stores an strictly in-memory clipboard keyed by `user?.userId ?? "anon"` (auto-cleared on logout/account switch). `FilesPage` supports checkboxes (list & grid), `Ctrl`/`Cmd`+Click, `Shift`+Click range, page-scoped select-all, keyboard shortcuts (`Ctrl`/`Cmd`+`A/C/X/V`, `F2`, `Delete`, `Escape` when unfocused from inputs/dialogs), and `MoveCopyDialog` with paginated lazy-loaded `/api/v1/folders/tree`. `TrashPage` supports multi-select bulk restore.

## 21. OBSTRIX Phase 13.1 — Durable Async Bulk Operations (`BulkOperationWorker`, `V24`)

- **Workload-based sync vs async routing:** `estimateWorkload()` inspects selected folders via a bounded recursive CTE (`LIMIT syncMaxItems + 1`). Small non-recursive ops execute synchronously (`200 OK`); recursive copies and larger ops expand topologically into `bulk_operation_items` (`seq_no`, `depends_on_item_id`), insert a `BULK_OPERATION` job into `background_jobs` inside one transaction, and return `202 Accepted`.
- **Crash recovery between S3 copy and DB commit:** `prepareCopyFileAndPersistOnItem()` stores `pending_*` pointers (`pending_file_id`, `pending_version_id`, `pending_object_key`, `pending_reservation_id`, `pending_sha256_hex`, `pending_size_bytes`) on `bulk_operation_items` before calling `storage.copyObject(...)` outside any DB tx. On retry or lease expiration recovery, `BulkOperationWorker` calls `headObject(pending_object_key)` first — if already present with exact size, it skips re-copying and finalizes directly (zero duplicate physical objects).
- **Concurrency, cancellation & account lifecycle:** Both `background_jobs` and `bulk_operation_items` use `FOR UPDATE SKIP LOCKED`, expiring leases, and monotonic `fencing_token` checks. `cancelOperation()` marks `QUEUED` ops `CANCELLED` or `RUNNING` ops `CANCELLING` and cancels `PENDING` items immediately; in-flight workers re-check `operation_state` (`FOR SHARE`) and `users.account_status`/`approval_status` before committing Tx #3, scheduling `OBJECT_CLEANUP` for any aborted destination copy. `AccountDeletionService` and `AdminUserManagementService.suspendUser()` cancel active bulk operations inside the same transaction.
- **Scale-to-zero & UI:** `CloudMaintenanceService.runAll()` invokes `bulkOperationWorker.runBatch()`; `POST /api/v1/operations/{id}/advance` lets authenticated owners advance one bounded batch when scheduled workers are disabled. `OperationProgressProvider` restores ongoing ops on refresh, polls only while active, and integrates cancel/retry inside the **Ops** tab of `UploadQueuePanel`.
- **Paginated destination picker:** `FolderService.listChildFoldersPage()` replaces the fixed 200-folder limit with `page`/`size`/`totalItems`/`hasMore` pagination (`useInfiniteQuery` + Load more in `MoveCopyDialog`).

## 22. OBSTRIX Phase 14 — Advanced Drag-and-Drop Folder Uploads

- **Zero schema migration:** Reuses `folders`, `files`, `file_versions`, `upload_sessions`, `quota_reservations`, and `background_jobs` (`V1`–`V24` unchanged).
- **Path security (`RelativePathValidator`):** Rejects absolute/drive/UNC/backslash/traversal/control-char/empty segments and enforces Unicode NFC normalization + max depth `50` authoritatively on the backend.
- **Batch directory creation & cleanup:** `FolderService.ensureFolderPaths()` expands intermediate ancestors, sorts strictly parent-first, locks parent directories with Phase 12 advisory locks, supports `checkConflictsOnly` preflight for the preview dialog, and applies `MERGE`/`KEEP_BOTH`/`SKIP` safely without deleting existing contents or overwriting files. `cleanupEmptyFolders()` deletes deepest-first strictly where owned & empty.
- **Browser discovery (`folderDiscovery.ts`):** Feature-detects `DataTransferItem.getAsFileSystemHandle()` -> `webkitGetAsEntry()` (explicitly looping `readEntries()` until empty to read directories with `> 100` entries) -> `<input webkitdirectory>` -> plain file list fallback. Yields every 50 entries, enforces bounded limits (`5,000` files, `2,000` folders, depth `50`), supports cancellation via `AbortSignal`, and never reads file contents into memory during discovery.
- **Grouped upload queue (`UploadContext` + `UploadQueuePanel`):** Captures destination folder at enqueue time; shares the existing upload pipeline (`SHA-256`, Tika, ClamAV quarantine, direct S3 presigned multipart) with `MAX_CONCURRENT_UPLOADS = 3` files and a global `MAX_GLOBAL_MULTIPART_PARTS = 4` part-transfer semaphore. Group and standalone progress are capped at `99%` whenever verification, confirmation, or malware scanning remains pending. Supports pause/resume/cancel group, retry failed only, and dismiss.
- **Authoritative upload-batch provenance & recovery (Phase 14.1, `V25`):**
  - `folder_upload_batches` and `folder_upload_batch_folders` record every `ensure-batch` resolution keyed by server-verified `(batch_id, normalized_path)` with `was_created` / `was_skipped` flags.
  - Multi-batch uploads (`>500` folder paths split across chunks) share one `batchId` so `KEEP_BOTH` renames (e.g., `Photos` → `Photos (1)`), `MERGE`, and `SKIP` decisions stay consistent across every chunk.
  - `cleanupEmptyFolders(ownerUserId, batchId, optionalFilterIds)` rejects missing/cross-account `batchId`, restricts deletion strictly to rows with `was_created = TRUE` in that exact batch, checks `folders.lock_version = 0` (preserving concurrently renamed/modified folders), and checks zero child folders/files under `FOR UPDATE`.
  - `AccountDeletionService.finalizePurge()` removes `folder_upload_batches` before deleting `folders` to honor `ON DELETE RESTRICT`.
  - `UploadContext` persists strictly non-sensitive unfinished group metadata (zero URLs, tokens, or file contents) in `sessionStorage` keyed by `obstrix-upload-groups:${userId}` so a browser refresh surfaces an explicit `"Reselect folder"` recovery card and opens the **Active** tab directly when clicked.

## 22. OBSTRIX Phase 15 — Personalised Navigation (`com.objectstorage.navigation`, `V26`)
- **Zero circular dependencies:** `file`, `identity`, and `maintenance` depend on `navigation` (optional `ObjectProvider<NavigationService>` in controllers); `navigation` depends only on `JdbcTemplate`, `Clock`, `NavigationProperties`, and `RateLimiter`.
- **Single-CTE active-ancestor validation:** Each read (`listStarred`, `listRecent`, `listPinnedFolders`, `getQuickAccess`) runs one bounded recursive CTE (`active_folders`) computing caller-owned non-trashed folder chains and breadcrumb labels once per query. Files must be `ACTIVE` with `scan_status = 'CLEAN'` active version.
- **Inline directory flags (zero N+1):** `FolderService.listDirectoryContents` computes `starred` and `pinned` booleans via indexed `EXISTS` checks inside its existing `UNION ALL` query.
- **Privacy & stale-timestamp protection:** Recent access is recorded strictly on explicit downloads (excluding `Accept: image/*` thumbnails), signed download URL issuance (never claiming transfer completion), version downloads, and `GET /api/v1/files/{id}?recordAccess=true` (never background polling/scans). Upserts use `WHERE EXCLUDED.last_accessed_at > user_recent_files.last_accessed_at`, cap rows at `500`/user, and expire rows `>90d` via `CloudMaintenanceService`. Disabling personal tracking never disables security events or admin audit logs.
- **Pinned folder concurrency:** Per-user `pg_advisory_xact_lock(hashtextextended('pin:' || user_id, 0))` enforces max `10` pinned folders atomically across concurrent requests and persists manual reorder positions across devices/sessions.
- **Lifecycle rules:** Rename/move preserve references; copies never inherit stars/pins; star/pin/recent/pref writes never mutate `files.updated_at` or `folders.updated_at`; trashed items/ancestors are hidden immediately and restored cleanly; permanent deletes and `AccountDeletionService.finalizePurge()` remove personal navigation references cleanly; account recovery preserves preferences.
- **Cross-device consistency:** PostgreSQL is authoritative. TanStack Query invalidates `["navigation"]` after mutations and refetches navigation queries on window focus without aggressive polling or WebSockets; `AuthContext` clears the entire query cache on logout and account switches.

## Phase 20.1 — Private User-to-User Sharing (`com.objectstorage.sharing`, `V29` pending Neon)
- **Centralized authorization (`ResourceAccessService`):** Evaluates owner, direct grant (`resource_shares`), and inherited folder grant via bounded cycle-safe recursive PostgreSQL CTEs (`maxDepth=50`). Enforces active/approved/verified eligibility on both owner and recipient, unbroken active folder chains, and scan-status gates (`CLEAN`, or `CLEAN`/`SKIPPED` when scanning disabled). Strongest grant wins (`DOWNLOADER` > `VIEWER`). Redacts all private ancestor segments above the caller's authorized shared root boundary.
- **Owner & recipient APIs (`PrivateShareService`, `PrivateShareController`, `SharedWithMeController`):** Exact normalized email invites (up to 20 per request) with anti-enumeration `PROCESSED` outcomes; `ShareDialog` two-tab UI (`Share with people` + untouched `Share via link`); `/shared-with-me` root-only direct shares view + nested browsing + sandboxed preview (`CSP: default-src 'none'; sandbox`, `206` Range) + `DOWNLOADER`-only download (`DIRECT <= 120s` SigV4 or `PROXY /stream`).
- **Lifecycle & search integration:** Soft/permanent deletes revoke/delete `resource_shares`; account deletion revokes owned grants and permanent purge deletes grants where caller is owner or recipient. `SearchService` supports optional `accessScope` (`MY_FILES` default, `SHARED_WITH_ME`, `ALL_ACCESSIBLE`) with private-ancestor redaction.
- **Deferred intentionally:** Editor role (Phase 20.2), shared item starring, and live Neon `V29` rollout.

## Phase 20.2 / 20.2.1 / 20.2.2 — Editor Permissions & Collaborative Upload Manager (`V30`, live on Neon)
- **Serialized live finalization (`ResourceAccessService.canCollaborativeActorFinalize`):** Runs inside finalization DB transactions acquiring deterministic `FOR SHARE` row locks on `users` (owner + actor), target `files`/`folders` ancestor chain (verifying unbroken `ACTIVE` chain and unchanged parent pointers), and granting `resource_shares` rows — strictly serializing activation against concurrent revocation, downgrade, move, delete, suspension, and account deletion. Purged/missing contributors (`actor_user_id IS NULL`) always fail closed (`false`) and never fall back to owner authorization.
- **Collaborative upload & batch directory APIs (`CollaborativeWriteService`):** Reuses `SimpleUploadService`, `MultipartUploadService`, `DirectMultipartService`, `MultipartVerificationWorker`, `MalwareScanWorker`, `FolderService.createFolder`, `FolderService.ensureFolderPaths`, `FolderService.renameFolder`, and `FileLifecycleService.renameFile`. Immediate cancellation executes if revocation races with completion (`SHARED_ACCESS_REVOKED`).
- **Unified transfer manager (`UploadContext` + `UploadQueuePanel`):** Routes collaborative uploads through `/api/v1/shared-with-me/**` via optional `sharedTarget?: SharedUploadTarget` on `UploadQueueItem` (supporting individual progress, multiple files, `Upload folder`, new versions, pause/cancel/retry, direct/proxy multipart, and `"Shared · <folder>"` badges). Resumable lists merge personal (`shared: false`) and collaborative (`shared: true`) sessions strictly isolating workspace targets so a shared upload never resumes into personal storage.
- **Contributor purge safety (`AccountDeletionService`):** Nullifies `created_by_user_id`, `last_modified_by_user_id`, `uploaded_by_user_id`, and `actor_user_id` where `owner_user_id <> purgedUserId` so purging a contributor preserves legitimate owner resources.
