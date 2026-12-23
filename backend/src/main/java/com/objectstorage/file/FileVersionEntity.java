package com.objectstorage.file;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.hibernate.Hibernate;
import org.hibernate.proxy.HibernateProxy;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * JPA entity mapped to {@code file_versions} (source of truth: V3__init_files_and_versions.sql).
 *
 * Uses {@link Persistable} for newness detection because {@code fencing_token} is intentionally
 * NOT a JPA {@code @Version} field (it is a monotonic background cleanup/recovery guard enforced
 * via conditional SQL updates).
 *
 * Immutable identifiers, object storage keys, sizes, and content types are marked
 * {@code updatable = false}. {@link #toString()} excludes internal {@code objectKey}.
 */
@Entity
@Table(name = "file_versions")
class FileVersionEntity implements Persistable<UUID> {

    static final int MAX_OBJECT_KEY_LENGTH = 1024;
    static final int MAX_CONTENT_TYPE_LENGTH = 255;
    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-f]{64}$");

    @Id
    @Column(name = "version_id", nullable = false, updatable = false)
    private UUID versionId;

    @Column(name = "file_id", nullable = false, updatable = false)
    private UUID fileId;

    @Column(name = "owner_user_id", nullable = false, updatable = false)
    private UUID ownerUserId;

    @Column(name = "version_number", nullable = false, updatable = false)
    private int versionNumber;

    @Column(name = "object_key", nullable = false, updatable = false)
    private String objectKey;

    @Column(name = "size_bytes", nullable = false, updatable = false)
    private long sizeBytes;

    @Column(name = "content_type", nullable = false, updatable = false)
    private String contentType;

    @Column(name = "sha256_hex")
    private String sha256Hex;

    @Column(name = "provider_version_id", length = MAX_OBJECT_KEY_LENGTH)
    private String providerVersionId;

    @Column(name = "scan_status", nullable = false)
    private String scanStatus = "PENDING_SCAN";

    @Column(name = "scan_attempts", nullable = false)
    private int scanAttempts;

    @Column(name = "scan_requested_at")
    private Instant scanRequestedAt;

    @Column(name = "scan_started_at")
    private Instant scanStartedAt;

    @Column(name = "scan_completed_at")
    private Instant scanCompletedAt;

    @Column(name = "scan_engine_version")
    private String scanEngineVersion;

    @Column(name = "scan_signature_date")
    private Instant scanSignatureDate;

    @Column(name = "scan_threat_name")
    private String scanThreatName;

    @Column(name = "scan_error_code")
    private String scanErrorCode;

    @Enumerated(EnumType.STRING)
    @Column(name = "version_state", nullable = false)
    private FileVersionState versionState;

    // Monotonic cleanup/recovery ownership guard — intentionally NOT JPA @Version.
    @Column(name = "fencing_token", nullable = false)
    private long fencingToken;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "purged_at")
    private Instant purgedAt;

    @Transient
    private boolean isNew = true;

    protected FileVersionEntity() {
        // Required by JPA specification.
    }

    private FileVersionEntity(UUID versionId,
                              UUID fileId,
                              UUID ownerUserId,
                              int versionNumber,
                              String objectKey,
                              long sizeBytes,
                              String contentType,
                              String sha256Hex,
                              Instant createdAt) {
        this.versionId = Objects.requireNonNull(versionId, "versionId must not be null");
        this.fileId = Objects.requireNonNull(fileId, "fileId must not be null");
        this.ownerUserId = Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        if (versionNumber <= 0) {
            throw new IllegalArgumentException("versionNumber must be positive");
        }
        this.versionNumber = versionNumber;
        this.objectKey = requireTrimmedBounded(objectKey, "objectKey", MAX_OBJECT_KEY_LENGTH);
        if (sizeBytes <= 0L) {
            throw new IllegalArgumentException("sizeBytes must be positive");
        }
        this.sizeBytes = sizeBytes;
        this.contentType = requireTrimmedBounded(contentType, "contentType", MAX_CONTENT_TYPE_LENGTH);
        if (sha256Hex != null) {
            this.sha256Hex = validateSha256(sha256Hex);
        }
        this.versionState = FileVersionState.PENDING;
        this.fencingToken = 0L;
        this.createdAt = truncateToMicros(createdAt, "createdAt");
        this.purgedAt = null;
        this.isNew = true;
    }

    static FileVersionEntity createPending(UUID fileId,
                                           UUID ownerUserId,
                                           int versionNumber,
                                           String objectKey,
                                           long sizeBytes,
                                           String contentType,
                                           String sha256Hex,
                                           Instant createdAt) {
        return new FileVersionEntity(
                UUID.randomUUID(),
                fileId,
                ownerUserId,
                versionNumber,
                objectKey,
                sizeBytes,
                contentType,
                sha256Hex,
                createdAt);
    }

    // --- Guarded Lifecycle Transitions ---

    /**
     * Promotes a PENDING version to ACTIVE with a validated lowercase SHA-256 digest.
     * Note: entity validation checks format only; caller must verify actual storage integrity.
     */
    void activate(String verifiedSha256Hex) {
        if (this.versionState != FileVersionState.PENDING) {
            throw new IllegalStateException("Only PENDING versions can be activated; current=" + this.versionState);
        }
        String validated = validateSha256(verifiedSha256Hex);
        this.sha256Hex = validated;
        this.versionState = FileVersionState.ACTIVE;
    }

    void markSuperseded() {
        if (this.versionState != FileVersionState.ACTIVE) {
            throw new IllegalStateException("Only ACTIVE versions can be superseded; current=" + this.versionState);
        }
        if (this.sha256Hex == null || !SHA256_HEX_PATTERN.matcher(this.sha256Hex).matches()) {
            throw new IllegalStateException("SUPERSEDED version must retain a valid SHA-256 digest");
        }
        this.versionState = FileVersionState.SUPERSEDED;
    }

    void markFailed() {
        if (this.versionState != FileVersionState.PENDING) {
            throw new IllegalStateException("Only PENDING versions can be marked FAILED; current=" + this.versionState);
        }
        this.versionState = FileVersionState.FAILED;
    }

    /**
     * Irreversible transition authorizing durable physical object cleanup.
     */
    void markPendingCleanup(long nextFencingToken) {
        if (this.versionState != FileVersionState.ACTIVE
                && this.versionState != FileVersionState.SUPERSEDED
                && this.versionState != FileVersionState.FAILED) {
            throw new IllegalStateException(
                    "Version state cannot transition to PENDING_CLEANUP; current=" + this.versionState);
        }
        if (nextFencingToken < this.fencingToken || nextFencingToken < 0L) {
            throw new IllegalArgumentException("fencingToken must be non-negative and monotonic");
        }
        this.fencingToken = nextFencingToken;
        this.versionState = FileVersionState.PENDING_CLEANUP;
    }

    /**
     * Marks a PENDING_CLEANUP version as permanently PURGED after confirmed storage deletion/absence.
     */
    void markPurged(Instant purgedAt, long expectedFencingToken) {
        if (this.versionState != FileVersionState.PENDING_CLEANUP) {
            throw new IllegalStateException(
                    "Only PENDING_CLEANUP versions can be marked PURGED; current=" + this.versionState);
        }
        if (expectedFencingToken != this.fencingToken) {
            throw new IllegalStateException("Stale fencing token cannot purge version");
        }
        Instant ts = truncateToMicros(purgedAt, "purgedAt");
        if (ts.isBefore(this.createdAt)) {
            throw new IllegalArgumentException("purgedAt must not precede createdAt");
        }
        this.versionState = FileVersionState.PURGED;
        this.purgedAt = ts;
    }

    // --- Validation Helpers ---

    private static String validateSha256(String sha256Hex) {
        if (sha256Hex == null || !SHA256_HEX_PATTERN.matcher(sha256Hex).matches()) {
            throw new IllegalArgumentException("sha256Hex must be a 64-character lowercase hex string");
        }
        return sha256Hex;
    }

    private static String requireTrimmedBounded(String value, String name, int maxLength) {
        if (value == null || value.isEmpty() || !value.trim().equals(value)) {
            throw new IllegalArgumentException(name + " must not be blank or have leading/trailing whitespace");
        }
        if (value.length() > maxLength) {
            throw new IllegalArgumentException(name + " length must not exceed " + maxLength);
        }
        return value;
    }

    private static Instant truncateToMicros(Instant value, String name) {
        return Objects.requireNonNull(value, name + " must not be null")
                .truncatedTo(ChronoUnit.MICROS);
    }

    // --- Persistable & Lifecycle ---

    @PostLoad
    @PostPersist
    private void markNotNew() {
        this.isNew = false;
    }

    @Override
    public UUID getId() {
        return versionId;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    // --- Read-Only Accessors ---

    UUID getVersionId() {
        return versionId;
    }

    UUID getFileId() {
        return fileId;
    }

    UUID getOwnerUserId() {
        return ownerUserId;
    }

    int getVersionNumber() {
        return versionNumber;
    }

    String getObjectKey() {
        return objectKey;
    }

    long getSizeBytes() {
        return sizeBytes;
    }

    String getContentType() {
        return contentType;
    }

    String getSha256Hex() {
        return sha256Hex;
    }

    String getProviderVersionId() {
        return providerVersionId;
    }

    void recordProviderVersionId(String rawVersionId) {
        if (rawVersionId == null) {
            return;
        }
        String trimmed = rawVersionId.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) {
            return;
        }
        if (trimmed.length() > MAX_OBJECT_KEY_LENGTH) {
            throw new IllegalArgumentException("providerVersionId exceeds maximum length");
        }
        this.providerVersionId = trimmed;
    }

    FileVersionState getVersionState() {
        return versionState;
    }

    long getFencingToken() {
        return fencingToken;
    }

    Instant getCreatedAt() {
        return createdAt;
    }

    Instant getPurgedAt() {
        return purgedAt;
    }

    String getScanStatus() {
        return scanStatus;
    }

    int getScanAttempts() {
        return scanAttempts;
    }

    Instant getScanRequestedAt() {
        return scanRequestedAt;
    }

    Instant getScanStartedAt() {
        return scanStartedAt;
    }

    Instant getScanCompletedAt() {
        return scanCompletedAt;
    }

    String getScanEngineVersion() {
        return scanEngineVersion;
    }

    Instant getScanSignatureDate() {
        return scanSignatureDate;
    }

    String getScanThreatName() {
        return scanThreatName;
    }

    String getScanErrorCode() {
        return scanErrorCode;
    }

    void markScanSkipped() {
        this.scanStatus = "SKIPPED";
    }

    void markScanClean(Instant completedAt, String engineVersion, Instant signatureDate) {
        this.scanStatus = "CLEAN";
        this.scanCompletedAt = truncateToMicros(completedAt, "scanCompletedAt");
        this.scanEngineVersion = engineVersion;
        this.scanSignatureDate = signatureDate != null ? signatureDate.truncatedTo(ChronoUnit.MICROS) : null;
        this.scanThreatName = null;
        this.scanErrorCode = null;
    }

    // --- Proxy-Safe Identity Equality ---

    @Override
    public final boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (other == null || Hibernate.getClassLazy(this) != Hibernate.getClassLazy(other)) {
            return false;
        }
        UUID thisId = extractId(this);
        return thisId != null && thisId.equals(extractId(other));
    }

    @Override
    public final int hashCode() {
        return Objects.hashCode(extractId(this));
    }

    private static UUID extractId(Object entity) {
        if (entity instanceof HibernateProxy proxy) {
            return (UUID) proxy.getHibernateLazyInitializer().getIdentifier();
        }
        return ((FileVersionEntity) entity).versionId;
    }

    @Override
    public String toString() {
        // Internal objectKey intentionally excluded from logs and diagnostics.
        return "FileVersionEntity{versionId=" + versionId
                + ", fileId=" + fileId
                + ", versionNumber=" + versionNumber
                + ", versionState=" + versionState
                + ", sizeBytes=" + sizeBytes + "}";
    }
}
