package com.objectstorage.file;

import com.objectstorage.activity.ActivityService;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.validation.FilenameSanitizer;
import com.objectstorage.job.CleanupJobScheduler;
import com.objectstorage.quota.QuotaService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Order;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Public facade for logical file and version operations so other modules (e.g. {@code upload})
 * never access package-private {@link FileEntity}, {@link FileVersionEntity}, or repositories.
 */
@Service
public class FileLifecycleService {

    static final Duration RECYCLE_BIN_RETENTION = Duration.ofDays(7);
    static final int MAX_SUFFIX_ATTEMPTS = 1_000;
    static final int MAX_PAGE_SIZE = 100;

    private final FileRepository fileRepository;
    private final FileVersionRepository versionRepository;
    private final FolderHierarchyService folderHierarchyService;
    private final QuotaService quotaService;
    private final CleanupJobScheduler cleanupJobScheduler;
    private final ActivityService activityService;
    private final EntityManager entityManager;
    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;
    private final boolean malwareScanEnabled;

    FileLifecycleService(FileRepository fileRepository,
                         FileVersionRepository versionRepository,
                         FolderHierarchyService folderHierarchyService,
                         QuotaService quotaService,
                         CleanupJobScheduler cleanupJobScheduler,
                         ActivityService activityService,
                         EntityManager entityManager,
                         JdbcTemplate jdbcTemplate,
                         Clock clock,
                         @org.springframework.beans.factory.annotation.Value("${malware.scan.enabled:true}") boolean malwareScanEnabled) {
        this.fileRepository = Objects.requireNonNull(fileRepository);
        this.versionRepository = Objects.requireNonNull(versionRepository);
        this.folderHierarchyService = Objects.requireNonNull(folderHierarchyService);
        this.quotaService = Objects.requireNonNull(quotaService);
        this.cleanupJobScheduler = Objects.requireNonNull(cleanupJobScheduler);
        this.activityService = Objects.requireNonNull(activityService);
        this.entityManager = Objects.requireNonNull(entityManager);
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.clock = Objects.requireNonNull(clock);
        this.malwareScanEnabled = malwareScanEnabled;
    }

    // --- Public Boundary DTOs (never expose internal objectKey to REST responses) ---

    public record PendingFileHandle(UUID fileId, UUID versionId, String objectKey, String displayName) {
    }

    public record FileUploadResponse(
            UUID fileId,
            String displayName,
            UUID versionId,
            int versionNumber,
            long sizeBytes,
            String contentType,
            String sha256,
            long lockVersion,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    public record FileMetadataDto(
            UUID fileId,
            String displayName,
            String fileState,
            UUID versionId,
            int versionNumber,
            int versionCount,
            long sizeBytes,
            String contentType,
            String sha256,
            long lockVersion,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    public record FileListItemDto(
            UUID fileId,
            String displayName,
            long sizeBytes,
            String contentType,
            int versionCount,
            long lockVersion,
            Instant updatedAt
    ) {
    }

    public record TrashItemDto(
            UUID fileId,
            String displayName,
            long sizeBytes,
            String contentType,
            int versionCount,
            Instant deletedAt,
            Instant purgeAfter,
            long remainingSeconds,
            boolean expired,
            long lockVersion
    ) {
    }

    public record TrashPageDto(
            List<TrashItemDto> items,
            int page,
            int size,
            long totalItems,
            int totalPages
    ) {
    }

    public record PermanentDeleteResponse(
            UUID fileId,
            String fileState,
            int cleanupJobsEnqueued
    ) {
    }

    public record FilePageDto(
            List<FileListItemDto> items,
            int page,
            int size,
            long totalItems,
            int totalPages
    ) {
    }

    public record FileDownloadRef(
            UUID fileId,
            String displayName,
            String objectKey,
            String contentType,
            long sizeBytes,
            String sha256
    ) {
    }

    public record VersionItemDto(
            UUID versionId,
            int versionNumber,
            String versionState,
            long sizeBytes,
            String contentType,
            String sha256,
            boolean isCurrent,
            Instant createdAt
    ) {
    }

    public record VersionHistoryDto(
            UUID fileId,
            String displayName,
            long lockVersion,
            int maxRetainedVersions,
            List<VersionItemDto> versions
    ) {
    }

    public record PendingVersionHandle(
            UUID fileId,
            UUID versionId,
            int versionNumber,
            String objectKey,
            String displayName,
            UUID expectedActiveVersionId,
            long expectedLockVersion
    ) {
    }

    public record RestorePlan(
            PendingVersionHandle destination,
            String sourceObjectKey,
            long sourceSizeBytes,
            String sourceContentType,
            String sourceSha256Hex,
            UUID expectedActiveVersionId,
            long expectedLockVersion
    ) {
    }

    public record ActivationResult(
            FileMetadataDto metadata,
            long previousActiveBytes,
            long prunedBytes,
            int versionsPruned
    ) {
    }

    static final int MAX_VISIBLE_VERSIONS = 5;

    // --- Upload Lifecycle Hooks (MANDATORY tx; called by upload module) ---

    /**
     * Resolves an available active display name under the caller's duplicate policy.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public String resolveDisplayName(UUID ownerUserId, String sanitizedName, boolean keepBoth) {
        return resolveDisplayName(ownerUserId, null, sanitizedName, keepBoth);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public String resolveDisplayName(UUID ownerUserId, UUID folderId, String sanitizedName, boolean keepBoth) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(sanitizedName, "sanitizedName must not be null");
        folderHierarchyService.lockDirectory(ownerUserId, folderId);
        if (!isDirectoryEntryNameTaken(ownerUserId, folderId, sanitizedName)) {
            return sanitizedName;
        }
        if (!keepBoth) {
            throw duplicateFilenameConflict();
        }
        for (int suffix = 1; suffix <= MAX_SUFFIX_ATTEMPTS; suffix++) {
            String candidate = FilenameSanitizer.appendNumericSuffix(sanitizedName, suffix);
            if (!isDirectoryEntryNameTaken(ownerUserId, folderId, candidate)) {
                return candidate;
            }
        }
        throw duplicateFilenameConflict();
    }

    private boolean isDirectoryEntryNameTaken(UUID ownerUserId, UUID folderId, String displayName) {
        if (fileRepository.existsActiveByOwnerAndFolderAndDisplayNameIgnoreCase(ownerUserId, folderId, displayName)) {
            return true;
        }
        String norm = displayName.toLowerCase(Locale.ROOT);
        Long folderMatches = folderId == null
                ? jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM folders WHERE owner_user_id = ? AND folder_state = 'ACTIVE' AND parent_folder_id IS NULL AND normalized_name = ?",
                        Long.class, ownerUserId, norm)
                : jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM folders WHERE owner_user_id = ? AND folder_state = 'ACTIVE' AND parent_folder_id = ? AND normalized_name = ?",
                        Long.class, ownerUserId, folderId, norm);
        return folderMatches != null && folderMatches > 0L;
    }

    public boolean isDestinationFolderActive(UUID ownerUserId, UUID folderId) {
        return folderHierarchyService.isFolderChainActive(ownerUserId, folderId);
    }

    /**
     * Creates a PENDING_CREATION logical file and its PENDING version #1 in the current tx.
     * Flushes parent {@code FileEntity} before persisting child {@code FileVersionEntity} so
     * Hibernate never executes the child INSERT before its parent FK row exists.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PendingFileHandle createPendingFileAndVersion(UUID ownerUserId,
                                                         String displayName,
                                                         long expectedSizeBytes,
                                                         String contentType,
                                                         String expectedSha256Hex) {
        return createPendingFileAndVersion(ownerUserId, null, displayName, expectedSizeBytes, contentType, expectedSha256Hex);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public PendingFileHandle createPendingFileAndVersion(UUID ownerUserId,
                                                         UUID folderId,
                                                         String displayName,
                                                         long expectedSizeBytes,
                                                         String contentType,
                                                         String expectedSha256Hex) {
        folderHierarchyService.lockDirectory(ownerUserId, folderId);
        if (folderId != null && !folderHierarchyService.isFolderChainActive(ownerUserId, folderId)) {
            throw new ApiException(HttpStatus.CONFLICT, "destination-folder-unavailable",
                    "Destination Folder Unavailable",
                    "The destination folder was deleted or is no longer available.",
                    "DESTINATION_FOLDER_UNAVAILABLE");
        }
        Instant now = nowMicros();
        FileEntity file = FileEntity.createPending(ownerUserId, folderId, displayName, now);
        file = fileRepository.saveAndFlush(file);

        UUID versionId = UUID.randomUUID();
        String objectKey = "objects/" + ownerUserId + "/" + file.getFileId() + "/" + versionId;
        FileVersionEntity version = FileVersionEntity.createPending(
                file.getFileId(),
                ownerUserId,
                1,
                objectKey,
                expectedSizeBytes,
                contentType,
                expectedSha256Hex,
                now);
        versionRepository.saveAndFlush(version);

        return new PendingFileHandle(file.getFileId(), version.getVersionId(), objectKey, file.getDisplayName());
    }

    /**
     * Records the optional provider version ID returned by versioned S3-compatible providers
     * (e.g., Backblaze B2) on an existing version row inside the caller's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordProviderVersionId(UUID ownerUserId, UUID versionId, String providerVersionId) {
        if (providerVersionId == null || providerVersionId.isBlank() || "null".equalsIgnoreCase(providerVersionId.trim())) {
            return;
        }
        versionRepository.findByVersionIdAndOwnerUserId(versionId, ownerUserId)
                .ifPresent(v -> {
                    v.recordProviderVersionId(providerVersionId);
                    versionRepository.saveAndFlush(v);
                });
    }

    /**
     * Activates a pending file and version after verified storage confirmation.
     * Caller translates unique active display-name conflicts (e.g., racing uploads) cleanly.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public FileUploadResponse finalizeSimpleUpload(UUID ownerUserId,
                                                   UUID fileId,
                                                   UUID versionId,
                                                   String verifiedSha256Hex) {
        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId)
                .orElseThrow(() -> new IllegalStateException("Pending file record not found"));
        if (file.getFolderId() != null && !folderHierarchyService.isFolderChainActive(ownerUserId, file.getFolderId())) {
            throw new ApiException(HttpStatus.CONFLICT, "destination-folder-unavailable",
                    "Destination Folder Unavailable",
                    "The destination folder was deleted while the upload was in progress.",
                    "DESTINATION_FOLDER_UNAVAILABLE");
        }
        FileVersionEntity version = versionRepository.findByVersionIdAndOwnerUserId(versionId, ownerUserId)
                .orElseThrow(() -> new IllegalStateException("Pending file version record not found"));

        Instant now = monotonic(file.getUpdatedAt());
        file.activate(now);
        version.activate(verifiedSha256Hex);
        file = fileRepository.saveAndFlush(file);
        version = versionRepository.saveAndFlush(version);

        return toUploadResponse(file, version);
    }

    /**
     * Marks a failed upload's file as FAILED and its version as either FAILED (guaranteed no bytes
     * written to storage) or PENDING_CLEANUP (storage write may have occurred / unknown outcome),
     * enqueueing a durable {@code OBJECT_CLEANUP} job when physical cleanup is required.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void markUploadFailed(UUID ownerUserId,
                                 UUID fileId,
                                 UUID versionId,
                                 boolean requiresPhysicalCleanup,
                                 String reasonCode) {
        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId)
                .orElseThrow(() -> new IllegalStateException("Pending file record not found"));
        if (file.getFolderId() != null && !folderHierarchyService.isFolderChainActive(ownerUserId, file.getFolderId())) {
            throw new ApiException(HttpStatus.CONFLICT, "destination-folder-unavailable",
                    "Destination Folder Unavailable",
                    "The destination folder was deleted while the upload was in progress.",
                    "DESTINATION_FOLDER_UNAVAILABLE");
        }
        FileVersionEntity version = versionRepository.findByVersionIdAndOwnerUserId(versionId, ownerUserId)
                .orElseThrow(() -> new IllegalStateException("Pending file version record not found"));

        Instant now = monotonic(file.getUpdatedAt());
        if (file.getFileState() == FileState.PENDING_CREATION) {
            file.markFailed(now);
            fileRepository.saveAndFlush(file);
        }
        if (version.getVersionState() == FileVersionState.PENDING) {
            version.markFailed();
            if (requiresPhysicalCleanup) {
                version.markPendingCleanup(version.getFencingToken() + 1L);
                cleanupJobScheduler.enqueueObjectCleanup(version.getVersionId(), reasonCode);
            }
            versionRepository.saveAndFlush(version);
        }
    }

    // --- Read Operations (owner-scoped, read-only tx, zero N+1) ---

    @Transactional(readOnly = true)
    public FileUploadResponse getCompletedUploadResult(UUID ownerUserId, UUID fileId, UUID versionId) {
        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId)
                .orElseThrow(FileLifecycleService::fileNotFound);
        FileVersionEntity version = versionRepository.findByVersionIdAndOwnerUserId(versionId, ownerUserId)
                .orElseThrow(FileLifecycleService::fileNotFound);
        return toUploadResponse(file, version);
    }

    @Transactional(readOnly = true)
    public FileMetadataDto getActiveFileMetadata(UUID ownerUserId, UUID fileId) {
        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId)
                .filter(f -> f.getFileState() == FileState.ACTIVE)
                .filter(f -> folderHierarchyService.isFolderChainActive(ownerUserId, f.getFolderId()))
                .orElseThrow(FileLifecycleService::fileNotFound);
        List<FileVersionEntity> visible = versionRepository.findVisibleHistoryByFileIdAndOwnerUserId(fileId, ownerUserId);
        FileVersionEntity active = visible.stream()
                .filter(v -> v.getVersionState() == FileVersionState.ACTIVE)
                .findFirst()
                .orElseThrow(FileLifecycleService::fileNotFound);

        return new FileMetadataDto(
                file.getFileId(),
                file.getDisplayName(),
                file.getFileState().name(),
                active.getVersionId(),
                active.getVersionNumber(),
                visible.size(),
                active.getSizeBytes(),
                active.getContentType(),
                active.getSha256Hex(),
                file.getLockVersion(),
                file.getCreatedAt(),
                file.getUpdatedAt());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordScanClean(UUID ownerUserId,
                                UUID versionId,
                                Instant completedAt,
                                String engineVersion,
                                Instant signatureDate) {
        versionRepository.findByVersionIdAndOwnerUserId(versionId, ownerUserId)
                .ifPresent(v -> {
                    v.markScanClean(completedAt, engineVersion, signatureDate);
                    versionRepository.saveAndFlush(v);
                });
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void markScanSkipped(UUID ownerUserId, UUID versionId) {
        versionRepository.findByVersionIdAndOwnerUserId(versionId, ownerUserId)
                .ifPresent(v -> {
                    v.markScanSkipped();
                    versionRepository.saveAndFlush(v);
                });
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordScanQueued(UUID ownerUserId, UUID versionId, String verifiedSha256Hex, Instant requestedAt) {
        jdbcTemplate.update("""
                UPDATE file_versions
                SET sha256_hex = COALESCE(sha256_hex, ?),
                    scan_status = 'PENDING_SCAN',
                    scan_requested_at = ?
                WHERE version_id = ? AND owner_user_id = ? AND version_state = 'PENDING'
                """, verifiedSha256Hex, java.sql.Timestamp.from(requestedAt), versionId, ownerUserId);
    }

    @Transactional(readOnly = true)
    public FileDownloadRef getActiveDownloadInfo(UUID ownerUserId, UUID fileId) {
        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId)
                .filter(f -> f.getFileState() == FileState.ACTIVE)
                .filter(f -> folderHierarchyService.isFolderChainActive(ownerUserId, f.getFolderId()))
                .orElseThrow(FileLifecycleService::fileNotFound);
        FileVersionEntity active = versionRepository.findActiveByFileIdAndOwnerUserId(fileId, ownerUserId)
                .filter(v -> isVersionReadableByScanPolicy(v.getScanStatus()))
                .orElseThrow(FileLifecycleService::fileNotFound);

        return new FileDownloadRef(
                file.getFileId(),
                file.getDisplayName(),
                active.getObjectKey(),
                active.getContentType(),
                active.getSizeBytes(),
                active.getSha256Hex());
    }

    /**
     * Lists active files owned by {@code ownerUserId} with strict allow-listed sorting,
     * deterministic {@code fileId ASC} tie-breaker, escaped substring search, and zero N+1.
     */
    @Transactional(readOnly = true)
    public FilePageDto listActiveFiles(UUID ownerUserId, String searchQuery, int page, int size, String sortSpec) {
        if (page < 1) {
            throw invalidParameter("Page number must be at least 1.");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw invalidParameter("Page size must be between 1 and " + MAX_PAGE_SIZE + ".");
        }
        SortSpec parsedSort = parseSort(sortSpec);
        String normalizedPattern = buildLikePattern(searchQuery);

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();

        // 1. Total count query (owner-scoped active files with active version).
        CriteriaQuery<Long> countCq = cb.createQuery(Long.class);
        Root<FileEntity> countFile = countCq.from(FileEntity.class);
        Root<FileVersionEntity> countVer = countCq.from(FileVersionEntity.class);
        List<Predicate> countPreds = buildActivePredicates(cb, countFile, countVer, ownerUserId, normalizedPattern);
        countCq.select(cb.count(countFile)).where(countPreds.toArray(Predicate[]::new));
        long totalItems = entityManager.createQuery(countCq).getSingleResult();
        int totalPages = totalItems == 0L ? 0 : (int) ((totalItems + size - 1L) / size);

        if (totalItems == 0L || (long) (page - 1) * size >= totalItems) {
            return new FilePageDto(List.of(), page, size, totalItems, totalPages);
        }

        // 2. Page rows query (joined with ACTIVE version, deterministic tie-break on fileId ASC).
        CriteriaQuery<Object[]> rowCq = cb.createQuery(Object[].class);
        Root<FileEntity> f = rowCq.from(FileEntity.class);
        Root<FileVersionEntity> v = rowCq.from(FileVersionEntity.class);
        List<Predicate> preds = buildActivePredicates(cb, f, v, ownerUserId, normalizedPattern);
        rowCq.multiselect(f.get("fileId"), f.get("displayName"), v.get("sizeBytes"), v.get("contentType"), f.get("lockVersion"), f.get("updatedAt"))
                .where(preds.toArray(Predicate[]::new))
                .orderBy(buildOrders(cb, f, v, parsedSort));

        TypedQuery<Object[]> query = entityManager.createQuery(rowCq);
        query.setFirstResult((page - 1) * size);
        query.setMaxResults(size);
        List<Object[]> rows = query.getResultList();

        // 3. Single batched version-count query (zero N+1).
        List<UUID> fileIds = rows.stream().map(r -> (UUID) r[0]).toList();
        Map<UUID, Integer> versionCounts = fetchVisibleVersionCounts(ownerUserId, fileIds);

        List<FileListItemDto> items = new ArrayList<>(rows.size());
        for (Object[] r : rows) {
            UUID fid = (UUID) r[0];
            items.add(new FileListItemDto(
                    fid,
                    (String) r[1],
                    (Long) r[2],
                    (String) r[3],
                    versionCounts.getOrDefault(fid, 1),
                    (Long) r[4],
                    (Instant) r[5]));
        }
        return new FilePageDto(items, page, size, totalItems, totalPages);
    }

    // --- Rename (owner-only, immutable object key, optimistic If-Match, extension policy) ---

    @Transactional
    public FileMetadataDto renameFile(UUID ownerUserId, UUID fileId, String rawNewName, String ifMatchHeader) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(fileId, "fileId must not be null");
        String validatedName = FilenameSanitizer.validate(rawNewName);
        Long expectedLockVersion = parseIfMatch(ifMatchHeader);

        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId)
                .filter(f -> f.getFileState() == FileState.ACTIVE)
                .orElseThrow(FileLifecycleService::fileNotFound);
        if (expectedLockVersion != null && !Objects.equals(file.getLockVersion(), expectedLockVersion)) {
            throw preconditionFailed();
        }

        String oldExt = FilenameSanitizer.extensionOf(file.getDisplayName());
        String newExt = FilenameSanitizer.extensionOf(validatedName);
        if (!oldExt.equals(newExt)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "extension-change-not-allowed",
                    "Extension Change Not Allowed",
                    "Renaming cannot change the file extension because content was verified for ." + oldExt + ".",
                    "EXTENSION_CHANGE_NOT_ALLOWED");
        }

        if (file.getDisplayName().equals(validatedName)) {
            return getActiveFileMetadata(ownerUserId, fileId);
        }

        boolean sameIgnoreCase = file.getDisplayName().equalsIgnoreCase(validatedName);
        if (!sameIgnoreCase) {
            folderHierarchyService.lockDirectory(ownerUserId, file.getFolderId());
            if (isDirectoryEntryNameTaken(ownerUserId, file.getFolderId(), validatedName)) {
                throw duplicateFilenameConflict();
            }
        }

        file.rename(validatedName, monotonic(file.getUpdatedAt()));
        try {
            fileRepository.saveAndFlush(file);
        } catch (ObjectOptimisticLockingFailureException ex) {
            throw preconditionFailed();
        } catch (DataIntegrityViolationException ex) {
            if (isUniqueConstraint(ex, "uq_files_active_owner_root_name")
                    || isUniqueConstraint(ex, "uq_files_active_owner_folder_name")
                    || isUniqueConstraint(ex, "uq_files_active_owner_lower_name")) {
                throw duplicateFilenameConflict();
            }
            throw ex;
        }
        activityService.recordRenamed(ownerUserId, fileId, validatedName);
        return getActiveFileMetadata(ownerUserId, fileId);
    }

    // --- Soft Delete (7-day Recycle Bin, revoke links, quota stays charged) ---

    @Transactional
    public void softDeleteFile(UUID ownerUserId, UUID fileId, String ifMatchHeader) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(fileId, "fileId must not be null");

        Long expectedLockVersion = parseIfMatch(ifMatchHeader);
        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId)
                .orElseThrow(FileLifecycleService::fileNotFound);

        if (file.getFileState() == FileState.SOFT_DELETED) {
            if (expectedLockVersion != null && !Objects.equals(file.getLockVersion(), expectedLockVersion)) {
                throw preconditionFailed();
            }
            return; // Idempotent 204.
        }
        if (file.getFileState() != FileState.ACTIVE) {
            throw fileNotFound();
        }
        if (expectedLockVersion != null && !Objects.equals(file.getLockVersion(), expectedLockVersion)) {
            throw preconditionFailed();
        }

        List<FileVersionEntity> visible =
                versionRepository.findVisibleHistoryByFileIdAndOwnerUserId(fileId, ownerUserId);
        long activeBytes = 0L;
        long historicalBytes = 0L;
        for (FileVersionEntity ver : visible) {
            if (ver.getVersionState() == FileVersionState.ACTIVE) {
                activeBytes = Math.addExact(activeBytes, ver.getSizeBytes());
            } else if (ver.getVersionState() == FileVersionState.SUPERSEDED) {
                historicalBytes = Math.addExact(historicalBytes, ver.getSizeBytes());
            }
        }

        Instant now = monotonic(file.getUpdatedAt());
        file.softDelete(now, now.plus(RECYCLE_BIN_RETENTION));
        try {
            // Flush optimistic lock check on files BEFORE locking storage_quotas.
            fileRepository.saveAndFlush(file);
        } catch (ObjectOptimisticLockingFailureException ex) {
            throw preconditionFailed();
        }
        revokeShareLinksForFile(ownerUserId, fileId, now);
        quotaService.moveToRecycleBin(ownerUserId, activeBytes, historicalBytes);
        activityService.recordSoftDeleted(ownerUserId, fileId, file.getDisplayName(), activeBytes + historicalBytes);
    }

    // --- Recycle Bin (list, restore, permanent delete -> durable cleanup) ---

    @Transactional(readOnly = true)
    public TrashPageDto listTrash(UUID ownerUserId, int page, int size) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        if (page < 1) {
            throw invalidParameter("Page number must be at least 1.");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw invalidParameter("Page size must be between 1 and " + MAX_PAGE_SIZE + ".");
        }

        Long totalBoxed = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM files
                WHERE owner_user_id = ? AND file_state = 'SOFT_DELETED' AND deleted_by_folder_id IS NULL
                """, Long.class, ownerUserId);
        long total = totalBoxed != null ? totalBoxed : 0L;
        int totalPages = total == 0L ? 0 : (int) ((total + size - 1L) / size);
        int offset = (page - 1) * size;
        if (total == 0L || offset >= total) {
            return new TrashPageDto(List.of(), page, size, total, totalPages);
        }

        Instant now = nowMicros();
        List<TrashItemDto> items = jdbcTemplate.query("""
                SELECT
                    f.file_id,
                    f.display_name,
                    f.deleted_at,
                    f.purge_after,
                    f.lock_version,
                    COALESCE(v.size_bytes, 0) AS size_bytes,
                    COALESCE(v.content_type, 'application/octet-stream') AS content_type,
                    COALESCE(vc.version_count, 0) AS version_count
                FROM files f
                LEFT JOIN file_versions v
                  ON v.file_id = f.file_id AND v.owner_user_id = f.owner_user_id AND v.version_state = 'ACTIVE'
                LEFT JOIN (
                    SELECT file_id, COUNT(*) AS version_count
                    FROM file_versions
                    WHERE owner_user_id = ? AND version_state IN ('ACTIVE', 'SUPERSEDED')
                    GROUP BY file_id
                ) vc ON vc.file_id = f.file_id
                WHERE f.owner_user_id = ? AND f.file_state = 'SOFT_DELETED' AND f.deleted_by_folder_id IS NULL
                ORDER BY f.purge_after ASC, f.file_id ASC
                LIMIT ? OFFSET ?
                """,
                (rs, rowNum) -> {
                    Instant purgeAfter = rs.getTimestamp("purge_after").toInstant();
                    long remaining = Math.max(0L, Duration.between(now, purgeAfter).getSeconds());
                    boolean expired = !now.isBefore(purgeAfter);
                    return new TrashItemDto(
                            rs.getObject("file_id", UUID.class),
                            rs.getString("display_name"),
                            rs.getLong("size_bytes"),
                            rs.getString("content_type"),
                            rs.getInt("version_count"),
                            rs.getTimestamp("deleted_at").toInstant(),
                            purgeAfter,
                            remaining,
                            expired,
                            rs.getLong("lock_version"));
                },
                ownerUserId, ownerUserId, size, offset);

        return new TrashPageDto(items, page, size, total, totalPages);
    }

    @Transactional
    public FileMetadataDto restoreFromTrash(UUID ownerUserId, UUID fileId, String ifMatchHeader) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(fileId, "fileId must not be null");
        Long expectedLockVersion = parseIfMatch(ifMatchHeader);

        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId)
                .orElseThrow(FileLifecycleService::fileNotFound);
        if (file.getFileState() != FileState.SOFT_DELETED) {
            throw fileNotFound();
        }
        if (expectedLockVersion != null && !Objects.equals(file.getLockVersion(), expectedLockVersion)) {
            throw preconditionFailed();
        }

        Instant now = monotonic(file.getUpdatedAt());
        if (!now.isBefore(file.getPurgeAfter())) {
            throw new ApiException(
                    HttpStatus.GONE,
                    "trash-expired",
                    "Retention Period Expired",
                    "This file has passed its 7-day recycle bin retention window and can no longer be restored.",
                    "TRASH_EXPIRED");
        }

        if (file.getDeletedByFolderId() != null) {
            throw new ApiException(HttpStatus.CONFLICT, "trashed-with-folder",
                    "Restore Parent Folder",
                    "This file was deleted as part of a folder. Restore the parent folder to recover it.",
                    "TRASHED_WITH_PARENT_FOLDER");
        }
        if (file.getFolderId() != null && !folderHierarchyService.isFolderChainActive(ownerUserId, file.getFolderId())) {
            file.moveToRoot();
        }
        String resolvedName = resolveDisplayName(ownerUserId, file.getFolderId(), file.getDisplayName(), true);
        List<FileVersionEntity> visible =
                versionRepository.findVisibleHistoryByFileIdAndOwnerUserId(fileId, ownerUserId);
        long activeBytes = 0L;
        long historicalBytes = 0L;
        for (FileVersionEntity ver : visible) {
            if (ver.getVersionState() == FileVersionState.ACTIVE) {
                activeBytes = Math.addExact(activeBytes, ver.getSizeBytes());
            } else if (ver.getVersionState() == FileVersionState.SUPERSEDED) {
                historicalBytes = Math.addExact(historicalBytes, ver.getSizeBytes());
            }
        }

        file.restoreFromTrash(resolvedName, now);
        try {
            fileRepository.saveAndFlush(file);
        } catch (ObjectOptimisticLockingFailureException ex) {
            throw preconditionFailed();
        } catch (DataIntegrityViolationException ex) {
            if (isUniqueConstraint(ex, "uq_files_active_owner_root_name")
                    || isUniqueConstraint(ex, "uq_files_active_owner_folder_name")
                    || isUniqueConstraint(ex, "uq_files_active_owner_lower_name")) {
                throw duplicateFilenameConflict();
            }
            throw ex;
        }
        quotaService.restoreFromRecycleBin(ownerUserId, activeBytes, historicalBytes);
        activityService.recordRestored(ownerUserId, fileId, resolvedName, activeBytes + historicalBytes);
        return getActiveFileMetadata(ownerUserId, fileId);
    }

    @Transactional
    public PermanentDeleteResponse permanentlyDeleteTrashFile(UUID ownerUserId, UUID fileId, String ifMatchHeader) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(fileId, "fileId must not be null");
        Long expectedLockVersion = parseIfMatch(ifMatchHeader);

        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId)
                .orElseThrow(FileLifecycleService::fileNotFound);
        if (file.getFileState() == FileState.PENDING_PURGE || file.getFileState() == FileState.PURGED) {
            return new PermanentDeleteResponse(fileId, file.getFileState().name(), 0); // Idempotent 202.
        }
        if (file.getFileState() != FileState.SOFT_DELETED) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "invalid-file-state",
                    "File Not In Recycle Bin",
                    "Move the file to the recycle bin before permanently deleting it.",
                    "INVALID_FILE_STATE");
        }
        if (expectedLockVersion != null && !Objects.equals(file.getLockVersion(), expectedLockVersion)) {
            throw preconditionFailed();
        }

        int jobs = initiatePermanentDeleteFromTrash(file, "MANUAL_PERMANENT_DELETE");
        return new PermanentDeleteResponse(fileId, FileState.PENDING_PURGE.name(), jobs);
    }

    @Transactional
    public boolean purgeExpiredTrashFileIfDue(UUID fileId, UUID ownerUserId) {
        var opt = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId);
        if (opt.isEmpty()) {
            return false;
        }
        FileEntity file = opt.get();
        if (file.getFileState() != FileState.SOFT_DELETED) {
            return false;
        }
        Instant now = nowMicros();
        if (now.isBefore(file.getPurgeAfter())) {
            return false;
        }
        initiatePermanentDeleteFromTrash(file, "TRASH_RETENTION_EXPIRED");
        return true;
    }

    private int initiatePermanentDeleteFromTrash(FileEntity file, String reasonCode) {
        UUID fileId = file.getFileId();
        UUID ownerUserId = file.getOwnerUserId();
        Instant now = monotonic(file.getUpdatedAt());

        file.beginPurge(now);
        try {
            fileRepository.saveAndFlush(file);
        } catch (ObjectOptimisticLockingFailureException ex) {
            throw preconditionFailed();
        }
        // Remove personal navigation metadata cleanly when entering irreversible permanent purge.
        jdbcTemplate.update(
                "DELETE FROM user_stars WHERE user_id = ? AND item_type = 'FILE' AND item_id = ?",
                ownerUserId, fileId);
        jdbcTemplate.update(
                "DELETE FROM user_recent_files WHERE user_id = ? AND file_id = ?",
                ownerUserId, fileId);

        revokeShareLinksForFile(ownerUserId, fileId, now);
        jdbcTemplate.update(
                "DELETE FROM resource_shares WHERE owner_user_id = ? AND resource_type = 'FILE' AND file_id = ?",
                ownerUserId, fileId);

        List<FileVersionEntity> versions = entityManager.createQuery("""
                        SELECT v FROM FileVersionEntity v
                        WHERE v.fileId = :fileId
                          AND v.ownerUserId = :ownerUserId
                          AND v.versionState IN (
                              com.objectstorage.file.FileVersionState.ACTIVE,
                              com.objectstorage.file.FileVersionState.SUPERSEDED,
                              com.objectstorage.file.FileVersionState.FAILED
                          )
                        """, FileVersionEntity.class)
                .setParameter("fileId", fileId)
                .setParameter("ownerUserId", ownerUserId)
                .getResultList();

        long recycleBytesToShift = 0L;
        int jobsEnqueued = 0;
        for (FileVersionEntity ver : versions) {
            if (ver.getVersionState() == FileVersionState.ACTIVE
                    || ver.getVersionState() == FileVersionState.SUPERSEDED) {
                recycleBytesToShift = Math.addExact(recycleBytesToShift, ver.getSizeBytes());
            }
            ver.markPendingCleanup(ver.getFencingToken() + 1L);
            versionRepository.saveAndFlush(ver);
            if (cleanupJobScheduler.enqueueObjectCleanupIfAbsent(ver.getVersionId(), reasonCode)) {
                jobsEnqueued++;
            }
        }

        if (recycleBytesToShift > 0L) {
            quotaService.moveRecycleBinToPendingCleanup(ownerUserId, recycleBytesToShift);
        }
        activityService.recordPermanentlyDeleted(ownerUserId, fileId, file.getDisplayName(), recycleBytesToShift);
        return jobsEnqueued;
    }

    private void revokeShareLinksForFile(UUID ownerUserId, UUID fileId, Instant now) {
        jdbcTemplate.update("""
                UPDATE share_links
                SET revoked_at = GREATEST(created_at, ?)
                WHERE file_version_id IN (
                    SELECT version_id FROM file_versions WHERE file_id = ? AND owner_user_id = ?
                )
                  AND revoked_at IS NULL
                """, Timestamp.from(now), fileId, ownerUserId);
        jdbcTemplate.update("""
                UPDATE resource_shares
                SET revoked_at = GREATEST(created_at, ?),
                    revision = revision + 1,
                    updated_at = GREATEST(updated_at, ?)
                WHERE owner_user_id = ?
                  AND resource_type = 'FILE'
                  AND file_id = ?
                  AND revoked_at IS NULL
                """, Timestamp.from(now), Timestamp.from(now), ownerUserId, fileId);
    }

    private static boolean isUniqueConstraint(Throwable ex, String constraintName) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof ConstraintViolationException cve
                    && "23505".equals(cve.getSQLState())
                    && constraintName.equals(cve.getConstraintName())) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    // --- File Versioning (max 5 visible retained versions, immutable object keys) ---

    @Transactional(readOnly = true)
    public java.util.Optional<UUID> findActiveFileIdByNameIgnoreCase(UUID ownerUserId, String displayName) {
        List<UUID> ids = jdbcTemplate.query("""
                SELECT file_id FROM files
                WHERE owner_user_id = ?
                  AND file_state = 'ACTIVE'
                  AND LOWER(display_name) = LOWER(?)
                LIMIT 1
                """, (rs, rowNum) -> rs.getObject(1, UUID.class), ownerUserId, displayName);
        return ids.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(ids.get(0));
    }

    @Transactional(readOnly = true)
    public VersionHistoryDto getVersionHistory(UUID ownerUserId, UUID fileId) {
        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId)
                .filter(f -> f.getFileState() == FileState.ACTIVE)
                .filter(f -> folderHierarchyService.isFolderChainActive(ownerUserId, f.getFolderId()))
                .orElseThrow(FileLifecycleService::fileNotFound);
        List<FileVersionEntity> visible =
                versionRepository.findVisibleHistoryByFileIdAndOwnerUserId(fileId, ownerUserId);
        List<VersionItemDto> items = visible.stream()
                .map(v -> new VersionItemDto(
                        v.getVersionId(),
                        v.getVersionNumber(),
                        v.getVersionState().name(),
                        v.getSizeBytes(),
                        v.getContentType(),
                        v.getSha256Hex(),
                        v.getVersionState() == FileVersionState.ACTIVE,
                        v.getCreatedAt()))
                .toList();
        return new VersionHistoryDto(
                file.getFileId(),
                file.getDisplayName(),
                file.getLockVersion(),
                MAX_VISIBLE_VERSIONS,
                items);
    }

    @Transactional(readOnly = true)
    public FileDownloadRef getDownloadInfoForVersion(UUID ownerUserId, UUID fileId, UUID versionId) {
        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId)
                .filter(f -> f.getFileState() == FileState.ACTIVE)
                .filter(f -> folderHierarchyService.isFolderChainActive(ownerUserId, f.getFolderId()))
                .orElseThrow(FileLifecycleService::fileNotFound);
        FileVersionEntity version = versionRepository.findByVersionIdAndOwnerUserId(versionId, ownerUserId)
                .filter(v -> v.getFileId().equals(fileId))
                .filter(v -> v.getVersionState() == FileVersionState.ACTIVE
                        || v.getVersionState() == FileVersionState.SUPERSEDED)
                .filter(v -> isVersionReadableByScanPolicy(v.getScanStatus()))
                .orElseThrow(FileLifecycleService::fileNotFound);
        return new FileDownloadRef(
                file.getFileId(),
                file.getDisplayName(),
                version.getObjectKey(),
                version.getContentType(),
                version.getSizeBytes(),
                version.getSha256Hex());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public PendingVersionHandle prepareNewVersion(UUID ownerUserId,
                                                  UUID fileId,
                                                  String sanitizedFilename,
                                                  long expectedSizeBytes,
                                                  String contentType,
                                                  String expectedSha256Hex,
                                                  String ifMatchHeader) {
        Long expectedLock = parseIfMatch(ifMatchHeader);
        lockFileRowIfPresent(fileId, ownerUserId);
        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId)
                .filter(f -> f.getFileState() == FileState.ACTIVE)
                .orElseThrow(FileLifecycleService::fileNotFound);
        if (file.getFolderId() != null && !folderHierarchyService.isFolderChainActive(ownerUserId, file.getFolderId())) {
            throw new ApiException(HttpStatus.CONFLICT, "destination-folder-unavailable",
                    "Destination Folder Unavailable",
                    "The destination folder was deleted while the version upload was in progress.",
                    "DESTINATION_FOLDER_UNAVAILABLE");
        }
        if (expectedLock != null && !Objects.equals(file.getLockVersion(), expectedLock)) {
            throw preconditionFailed();
        }
        String existingExt = FilenameSanitizer.extensionOf(file.getDisplayName());
        String incomingExt = FilenameSanitizer.extensionOf(sanitizedFilename);
        if (!existingExt.equals(incomingExt)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "extension-change-not-allowed",
                    "Extension Mismatch",
                    "New version must use the same ." + existingExt + " extension as the existing file.",
                    "EXTENSION_CHANGE_NOT_ALLOWED");
        }

        FileVersionEntity currentActive = versionRepository.findActiveByFileIdAndOwnerUserId(fileId, ownerUserId)
                .orElseThrow(FileLifecycleService::fileNotFound);
        int nextVersionNumber = nextVersionNumber(fileId);
        UUID newVersionId = UUID.randomUUID();
        String newObjectKey = "objects/" + ownerUserId + "/" + fileId + "/" + newVersionId;

        FileVersionEntity pending = FileVersionEntity.createPending(
                fileId, ownerUserId, nextVersionNumber, newObjectKey,
                expectedSizeBytes, contentType, expectedSha256Hex, nowMicros());
        versionRepository.saveAndFlush(pending);

        return new PendingVersionHandle(
                fileId, pending.getVersionId(), nextVersionNumber, newObjectKey,
                file.getDisplayName(), currentActive.getVersionId(), file.getLockVersion());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public RestorePlan prepareVersionRestore(UUID ownerUserId,
                                             UUID fileId,
                                             UUID sourceVersionId,
                                             String ifMatchHeader) {
        Long expectedLock = parseIfMatch(ifMatchHeader);
        lockFileRowIfPresent(fileId, ownerUserId);
        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId)
                .filter(f -> f.getFileState() == FileState.ACTIVE)
                .orElseThrow(FileLifecycleService::fileNotFound);
        if (file.getFolderId() != null && !folderHierarchyService.isFolderChainActive(ownerUserId, file.getFolderId())) {
            throw new ApiException(HttpStatus.CONFLICT, "destination-folder-unavailable",
                    "Destination Folder Unavailable",
                    "The destination folder was deleted while the version upload was in progress.",
                    "DESTINATION_FOLDER_UNAVAILABLE");
        }
        if (expectedLock != null && !Objects.equals(file.getLockVersion(), expectedLock)) {
            throw preconditionFailed();
        }
        FileVersionEntity source = versionRepository.findByVersionIdAndOwnerUserId(sourceVersionId, ownerUserId)
                .filter(v -> v.getFileId().equals(fileId))
                .filter(v -> v.getVersionState() == FileVersionState.SUPERSEDED
                        || v.getVersionState() == FileVersionState.ACTIVE)
                .filter(v -> isVersionReadableByScanPolicy(v.getScanStatus()))
                .orElseThrow(FileLifecycleService::fileNotFound);
        if (source.getVersionState() == FileVersionState.ACTIVE) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "version-already-current",
                    "Version Already Current",
                    "This version is already the current active version.",
                    "INVALID_FILE_STATE");
        }
        FileVersionEntity currentActive = versionRepository.findActiveByFileIdAndOwnerUserId(fileId, ownerUserId)
                .orElseThrow(FileLifecycleService::fileNotFound);

        int nextVersionNumber = nextVersionNumber(fileId);
        UUID newVersionId = UUID.randomUUID();
        String newObjectKey = "objects/" + ownerUserId + "/" + fileId + "/" + newVersionId;

        FileVersionEntity pending = FileVersionEntity.createPending(
                fileId, ownerUserId, nextVersionNumber, newObjectKey,
                source.getSizeBytes(), source.getContentType(), source.getSha256Hex(), nowMicros());
        if (!malwareScanEnabled) {
            pending.markScanSkipped();
        }
        versionRepository.saveAndFlush(pending);

        PendingVersionHandle dest = new PendingVersionHandle(
                fileId, pending.getVersionId(), nextVersionNumber, newObjectKey,
                file.getDisplayName(), currentActive.getVersionId(), file.getLockVersion());
        return new RestorePlan(
                dest, source.getObjectKey(), source.getSizeBytes(),
                source.getContentType(), source.getSha256Hex(),
                currentActive.getVersionId(), file.getLockVersion());
    }

    /**
     * Atomically swaps ACTIVE -> SUPERSEDED, activates the new PENDING version, revokes share links
     * & enqueues cleanup for any versions displaced past MAX_VISIBLE_VERSIONS (5), and updates
     * files.lock_version + updated_at.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ActivationResult activateReplacementVersion(UUID ownerUserId,
                                                       UUID fileId,
                                                       UUID newVersionId,
                                                       String verifiedSha256Hex,
                                                       UUID expectedActiveVersionId,
                                                       long expectedLockVersion) {
        lockFileRowIfPresent(fileId, ownerUserId);
        FileEntity file = fileRepository.findByFileIdAndOwnerUserId(fileId, ownerUserId)
                .filter(f -> f.getFileState() == FileState.ACTIVE)
                .orElseThrow(FileLifecycleService::fileNotFound);
        if (file.getFolderId() != null && !folderHierarchyService.isFolderChainActive(ownerUserId, file.getFolderId())) {
            throw new ApiException(HttpStatus.CONFLICT, "destination-folder-unavailable",
                    "Destination Folder Unavailable",
                    "The destination folder was deleted while the version upload was in progress.",
                    "DESTINATION_FOLDER_UNAVAILABLE");
        }
        if (file.getLockVersion() != expectedLockVersion) {
            throw preconditionFailed();
        }
        FileVersionEntity currentActive = versionRepository.findActiveByFileIdAndOwnerUserId(fileId, ownerUserId)
                .orElseThrow(FileLifecycleService::fileNotFound);
        if (!currentActive.getVersionId().equals(expectedActiveVersionId)) {
            throw preconditionFailed();
        }
        FileVersionEntity incoming = versionRepository.findByVersionIdAndOwnerUserId(newVersionId, ownerUserId)
                .filter(v -> v.getFileId().equals(fileId))
                .orElseThrow(() -> new IllegalStateException("Pending replacement version missing"));
        if (incoming.getVersionState() != FileVersionState.PENDING) {
            throw preconditionFailed();
        }

        long previousActiveBytes = currentActive.getSizeBytes();
        Instant now = monotonic(file.getUpdatedAt());

        // 1. Demote current ACTIVE -> SUPERSEDED FIRST to satisfy partial unique index immediately.
        currentActive.markSuperseded();
        versionRepository.saveAndFlush(currentActive);

        // 2. Activate the new version.
        incoming.activate(verifiedSha256Hex);
        versionRepository.saveAndFlush(incoming);

        // 3. Enforce max 5 visible retained versions — prune oldest SUPERSEDED only (never new ACTIVE).
        List<FileVersionEntity> visibleDesc =
                versionRepository.findVisibleHistoryByFileIdAndOwnerUserId(fileId, ownerUserId);
        List<FileVersionEntity> toPrune = new ArrayList<>();
        if (visibleDesc.size() > MAX_VISIBLE_VERSIONS) {
            for (int i = visibleDesc.size() - 1; i >= MAX_VISIBLE_VERSIONS; i--) {
                FileVersionEntity candidate = visibleDesc.get(i);
                if (candidate.getVersionState() == FileVersionState.SUPERSEDED) {
                    toPrune.add(candidate);
                }
            }
        }

        long prunedBytes = 0L;
        for (FileVersionEntity pruned : toPrune) {
            pruned.markPendingCleanup(pruned.getFencingToken() + 1L);
            versionRepository.saveAndFlush(pruned);
            revokeShareLinksForVersion(ownerUserId, pruned.getVersionId(), now);
            cleanupJobScheduler.enqueueObjectCleanupIfAbsent(pruned.getVersionId(), "VERSION_RETENTION_PRUNED");
            prunedBytes = Math.addExact(prunedBytes, pruned.getSizeBytes());
            activityService.recordVersionPruned(
                    ownerUserId, fileId, pruned.getVersionId(), file.getDisplayName(), pruned.getSizeBytes());
        }

        // 4. Touch logical file and bump @Version lock_version atomically.
        file.touchUpdatedAt(now);
        try {
            file = fileRepository.saveAndFlush(file);
        } catch (ObjectOptimisticLockingFailureException ex) {
            throw preconditionFailed();
        }

        FileMetadataDto metadata = new FileMetadataDto(
                file.getFileId(),
                file.getDisplayName(),
                file.getFileState().name(),
                incoming.getVersionId(),
                incoming.getVersionNumber(),
                Math.min(MAX_VISIBLE_VERSIONS, visibleDesc.size() - toPrune.size()),
                incoming.getSizeBytes(),
                incoming.getContentType(),
                incoming.getSha256Hex(),
                file.getLockVersion(),
                file.getCreatedAt(),
                file.getUpdatedAt());
        return new ActivationResult(metadata, previousActiveBytes, prunedBytes, toPrune.size());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void markReplacementVersionFailed(UUID ownerUserId,
                                             UUID fileId,
                                             UUID versionId,
                                             boolean requiresPhysicalCleanup,
                                             String reasonCode) {
        var opt = versionRepository.findByVersionIdAndOwnerUserId(versionId, ownerUserId);
        if (opt.isEmpty() || !opt.get().getFileId().equals(fileId)) {
            return;
        }
        FileVersionEntity version = opt.get();
        if (version.getVersionState() == FileVersionState.PENDING) {
            version.markFailed();
            if (requiresPhysicalCleanup) {
                version.markPendingCleanup(version.getFencingToken() + 1L);
                cleanupJobScheduler.enqueueObjectCleanupIfAbsent(version.getVersionId(), reasonCode);
            }
            versionRepository.saveAndFlush(version);
        }
    }

    private void lockFileRowIfPresent(UUID fileId, UUID ownerUserId) {
        // Serialize concurrent version numbering & optimistic activation per logical file without
        // blocking child FK checks (FOR NO KEY UPDATE).
        jdbcTemplate.query(
                "SELECT file_id FROM files WHERE file_id = ? AND owner_user_id = ? FOR NO KEY UPDATE",
                rs -> null, fileId, ownerUserId);
    }

    private int nextVersionNumber(UUID fileId) {
        Integer max = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(version_number), 0) FROM file_versions WHERE file_id = ?",
                Integer.class, fileId);
        return (max != null ? max : 0) + 1;
    }

    private void revokeShareLinksForVersion(UUID ownerUserId, UUID versionId, Instant now) {
        jdbcTemplate.update("""
                UPDATE share_links
                SET revoked_at = GREATEST(created_at, ?)
                WHERE file_version_id = ?
                  AND owner_user_id = ?
                  AND revoked_at IS NULL
                """, Timestamp.from(now), versionId, ownerUserId);
    }

    // --- Helpers ---

    private Map<UUID, Integer> fetchVisibleVersionCounts(UUID ownerUserId, List<UUID> fileIds) {
        if (fileIds.isEmpty()) {
            return Map.of();
        }
        List<Object[]> counts = entityManager.createQuery("""
                        SELECT v.fileId, COUNT(v)
                        FROM FileVersionEntity v
                        WHERE v.ownerUserId = :ownerUserId
                          AND v.fileId IN :fileIds
                          AND v.versionState IN (
                              com.objectstorage.file.FileVersionState.ACTIVE,
                              com.objectstorage.file.FileVersionState.SUPERSEDED
                          )
                        GROUP BY v.fileId
                        """, Object[].class)
                .setParameter("ownerUserId", ownerUserId)
                .setParameter("fileIds", fileIds)
                .getResultList();
        Map<UUID, Integer> result = new HashMap<>(counts.size());
        for (Object[] row : counts) {
            result.put((UUID) row[0], Math.toIntExact((Long) row[1]));
        }
        return result;
    }

    private List<Predicate> buildActivePredicates(CriteriaBuilder cb,
                                                  Root<FileEntity> f,
                                                  Root<FileVersionEntity> v,
                                                  UUID ownerUserId,
                                                  String likePattern) {
        List<Predicate> preds = new ArrayList<>();
        preds.add(cb.equal(f.get("ownerUserId"), ownerUserId));
        preds.add(cb.equal(f.get("fileState"), FileState.ACTIVE));
        preds.add(cb.equal(v.get("fileId"), f.get("fileId")));
        preds.add(cb.equal(v.get("ownerUserId"), ownerUserId));
        preds.add(cb.equal(v.get("versionState"), FileVersionState.ACTIVE));
        if (likePattern != null) {
            preds.add(cb.like(cb.lower(f.get("displayName")), likePattern, '\\'));
        }
        return preds;
    }

    private List<Order> buildOrders(CriteriaBuilder cb,
                                    Root<FileEntity> f,
                                    Root<FileVersionEntity> v,
                                    SortSpec spec) {
        var path = switch (spec.field()) {
            case "updatedAt" -> f.get("updatedAt");
            case "createdAt" -> f.get("createdAt");
            case "displayName" -> cb.lower(f.get("displayName"));
            case "sizeBytes" -> v.get("sizeBytes");
            default -> throw invalidParameter("Unsupported sort field.");
        };
        Order primary = spec.descending() ? cb.desc(path) : cb.asc(path);
        return List.of(primary, cb.asc(f.get("fileId")));
    }

    private record SortSpec(String field, boolean descending) {
    }

    private static SortSpec parseSort(String sortSpec) {
        if (sortSpec == null || sortSpec.isBlank()) {
            return new SortSpec("updatedAt", true);
        }
        String[] parts = sortSpec.split(",");
        if (parts.length > 2) {
            throw invalidParameter("Invalid sort parameter.");
        }
        String field = parts[0].trim();
        if (!field.equals("updatedAt") && !field.equals("createdAt")
                && !field.equals("displayName") && !field.equals("sizeBytes")) {
            throw invalidParameter("Unsupported sort field.");
        }
        boolean desc = true;
        if (parts.length == 2) {
            String dir = parts[1].trim().toLowerCase(Locale.ROOT);
            if ("asc".equals(dir)) {
                desc = false;
            } else if ("desc".equals(dir)) {
                desc = true;
            } else {
                throw invalidParameter("Sort direction must be 'asc' or 'desc'.");
            }
        }
        return new SortSpec(field, desc);
    }

    private static String buildLikePattern(String searchQuery) {
        if (searchQuery == null || searchQuery.isBlank()) {
            return null;
        }
        String trimmed = searchQuery.trim();
        if (trimmed.length() > 100) {
            throw invalidParameter("Search query must not exceed 100 characters.");
        }
        String escaped = trimmed.toLowerCase(Locale.ROOT)
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped + "%";
    }

    private static Long parseIfMatch(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String trimmed = header.trim();
        if (!trimmed.startsWith("\"v") || !trimmed.endsWith("\"") || trimmed.length() < 4) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "invalid-if-match",
                    "Invalid If-Match Header",
                    "If-Match header must be a quoted version token such as \"v0\".",
                    "INVALID_IF_MATCH");
        }
        String digits = trimmed.substring(2, trimmed.length() - 1);
        try {
            long version = Long.parseLong(digits);
            if (version < 0L) {
                throw new NumberFormatException("negative");
            }
            return version;
        } catch (NumberFormatException ex) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "invalid-if-match",
                    "Invalid If-Match Header",
                    "If-Match header must contain a non-negative integer version.",
                    "INVALID_IF_MATCH");
        }
    }

    private static FileUploadResponse toUploadResponse(FileEntity file, FileVersionEntity version) {
        return new FileUploadResponse(
                file.getFileId(),
                file.getDisplayName(),
                version.getVersionId(),
                version.getVersionNumber(),
                version.getSizeBytes(),
                version.getContentType(),
                version.getSha256Hex(),
                file.getLockVersion(),
                file.getCreatedAt(),
                file.getUpdatedAt());
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private Instant monotonic(Instant floor) {
        Instant now = nowMicros();
        return now.isBefore(floor) ? floor : now;
    }

    private boolean isVersionReadableByScanPolicy(String scanStatus) {
        return malwareScanEnabled
                ? "CLEAN".equals(scanStatus)
                : ("CLEAN".equals(scanStatus) || "SKIPPED".equals(scanStatus));
    }

    static ApiException fileNotFound() {
        return new ApiException(
                HttpStatus.NOT_FOUND, "file-not-found", "File Not Found",
                "The requested file was not found.", "FILE_NOT_FOUND");
    }

    static ApiException duplicateFilenameConflict() {
        return new ApiException(
                HttpStatus.CONFLICT, "duplicate-filename", "Duplicate Filename",
                "An active file with this name already exists.", "DUPLICATE_FILENAME");
    }

    private static ApiException preconditionFailed() {
        return new ApiException(
                HttpStatus.PRECONDITION_FAILED, "precondition-failed", "Precondition Failed",
                "The file was modified concurrently. Refresh and try again.", "PRECONDITION_FAILED");
    }

    private static ApiException invalidParameter(String detail) {
        return new ApiException(
                HttpStatus.BAD_REQUEST, "invalid-parameter", "Invalid Request Parameter",
                detail, "INVALID_PARAMETER");
    }
}
