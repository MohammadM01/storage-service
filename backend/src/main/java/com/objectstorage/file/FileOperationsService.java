package com.objectstorage.file;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.validation.FilenameSanitizer;
import com.objectstorage.common.validation.FolderNameValidator;
import com.objectstorage.quota.QuotaService;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.PutReceipt;
import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Phase 13 & 13.1 file and folder management service.
 *
 * <p>Small non-recursive operations execute synchronously ({@code 200 OK}); large or recursive
 * operations expand topologically into {@code bulk_operation_items}, enqueue a durable
 * {@code BULK_OPERATION} row in {@code background_jobs}, and return immediately ({@code 202 Accepted})
 * for processing by {@link BulkOperationWorker}.
 */
@Service
public class FileOperationsService {

    private static final Logger log = LoggerFactory.getLogger(FileOperationsService.class);
    private static final int MAX_SUFFIX_ATTEMPTS = 500;
    private static final int MAX_ITEMS_RETURNED = 100;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate tx;
    private final FolderHierarchyService hierarchyService;
    private final FolderService folderService;
    private final FileLifecycleService fileLifecycleService;
    private final QuotaService quotaService;
    private final ObjectProvider<ObjectStoragePort> storagePortProvider;
    private final BulkOperationProperties bulkProperties;
    private final Clock clock;
    private final boolean malwareScanEnabled;

    public FileOperationsService(JdbcTemplate jdbcTemplate,
                                 PlatformTransactionManager txManager,
                                 FolderHierarchyService hierarchyService,
                                 FolderService folderService,
                                 FileLifecycleService fileLifecycleService,
                                 QuotaService quotaService,
                                 ObjectProvider<ObjectStoragePort> storagePortProvider,
                                 BulkOperationProperties bulkProperties,
                                 Clock clock,
                                 @Value("${malware.scan.enabled:true}") boolean malwareScanEnabled) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.tx = new TransactionTemplate(Objects.requireNonNull(txManager));
        this.hierarchyService = Objects.requireNonNull(hierarchyService);
        this.folderService = Objects.requireNonNull(folderService);
        this.fileLifecycleService = Objects.requireNonNull(fileLifecycleService);
        this.quotaService = Objects.requireNonNull(quotaService);
        this.storagePortProvider = Objects.requireNonNull(storagePortProvider);
        this.bulkProperties = Objects.requireNonNull(bulkProperties);
        this.clock = Objects.requireNonNull(clock);
        this.malwareScanEnabled = malwareScanEnabled;
    }

    public enum EntryType { FILE, FOLDER }
    public enum ConflictPolicy { KEEP_BOTH, SKIP, REPLACE }

    public record OperationTarget(EntryType entryType, UUID id) {}

    public record OperationItemDto(
            UUID itemId,
            String entryType,
            UUID sourceId,
            String sourceName,
            String itemState,
            UUID resultId,
            String resultName,
            String errorCode,
            String errorMessage
    ) {}

    public record OperationResultDto(
            UUID operationId,
            String operationType,
            String operationState,
            String executionMode,
            UUID destinationFolderId,
            String conflictPolicy,
            int totalItems,
            int completedItems,
            int skippedItems,
            int failedItems,
            int cancelledItems,
            String errorSummary,
            Instant createdAt,
            Instant completedAt,
            List<OperationItemDto> items
    ) {
        public boolean isAsyncPending() {
            return "ASYNC".equals(executionMode)
                    && ("QUEUED".equals(operationState) || "RUNNING".equals(operationState) || "CANCELLING".equals(operationState));
        }
    }

    record OperationOutcomeInternal(
            String sourceName,
            String state,
            UUID resultId,
            String resultName,
            String code,
            String message
    ) {
        static OperationOutcomeInternal completed(String src, UUID resId, String resName) {
            return new OperationOutcomeInternal(src, "COMPLETED", resId, resName, null, null);
        }
        static OperationOutcomeInternal skipped(String src, UUID resId, String resName, String code, String msg) {
            return new OperationOutcomeInternal(src, "SKIPPED", resId, resName, code, msg);
        }
        static OperationOutcomeInternal failed(String src, String code, String msg) {
            return new OperationOutcomeInternal(src, "FAILED", null, null, code, msg);
        }
    }

    record CopySourceFile(
            UUID fileId,
            UUID folderId,
            String displayName,
            UUID versionId,
            String objectKey,
            long sizeBytes,
            String contentType,
            String sha256Hex
    ) {}

    record PreparedItemCopy(
            boolean abortedForCancel,
            boolean skipped,
            boolean isReplace,
            String failedCode,
            String failedMessage,
            UUID targetFileId,
            UUID targetVersionId,
            UUID existingActiveVersionId,
            long existingLockVersion,
            String targetName,
            String dstKey,
            UUID reservationId
    ) {}

    // --- Public API Entry Points ---

    public OperationResultDto moveItems(UUID ownerUserId,
                                        List<OperationTarget> requestedItems,
                                        UUID destinationFolderId,
                                        String rawConflictPolicy,
                                        String idempotencyKey) {
        validateTargets(requestedItems);
        ConflictPolicy policy = parseConflictPolicy(rawConflictPolicy);
        String idem = normalizeIdempotency(idempotencyKey);
        OperationResultDto existing = findByIdempotency(ownerUserId, idem);
        if (existing != null) return existing;

        List<OperationTarget> deduped = deduplicateSelection(ownerUserId, requestedItems);
        if (destinationFolderId != null && !hierarchyService.isFolderChainActive(ownerUserId, destinationFolderId)) {
            throw new ApiException(HttpStatus.CONFLICT, "destination-folder-unavailable",
                    "Destination Folder Unavailable",
                    "The destination folder was deleted or is unavailable.",
                    "DESTINATION_FOLDER_UNAVAILABLE");
        }

        // Bounded workload inspection decides sync vs async (never relies only on root item count).
        int workload = estimateWorkload(ownerUserId, deduped, bulkProperties.syncMaxItems() + 1);
        if (workload > bulkProperties.syncMaxItems()) {
            return enqueueAsyncOperation(ownerUserId, "MOVE", deduped, destinationFolderId, policy, idem, false);
        }

        UUID opId = tryCreateSyncOperationRecord(ownerUserId, "MOVE", destinationFolderId, policy, idem, deduped.size());
        if (opId == null) {
            return findByIdempotency(ownerUserId, idem);
        }
        int completed = 0, skipped = 0, failed = 0;
        int seq = 0;
        for (OperationTarget target : deduped) {
            if (isCancelledOrCancelling(opId)) {
                recordSyncItem(opId, seq++, target, null, "CANCELLED", null, null, "CANCELLED", "Operation cancelled.");
                continue;
            }
            OperationOutcomeInternal out = executeMoveItem(ownerUserId, target.entryType(), target.id(), destinationFolderId, policy);
            recordSyncItem(opId, seq++, target, out.sourceName(), out.state(), out.resultId(), out.resultName(), out.code(), out.message());
            switch (out.state()) {
                case "COMPLETED" -> completed++;
                case "SKIPPED" -> skipped++;
                default -> failed++;
            }
        }
        finishSyncOperation(opId, completed, skipped, failed);
        return getOperation(ownerUserId, opId);
    }

    public OperationResultDto copyItems(UUID ownerUserId,
                                        List<OperationTarget> requestedItems,
                                        UUID destinationFolderId,
                                        String rawConflictPolicy,
                                        String idempotencyKey) {
        validateTargets(requestedItems);
        ConflictPolicy policy = parseConflictPolicy(rawConflictPolicy);
        String idem = normalizeIdempotency(idempotencyKey);
        OperationResultDto existing = findByIdempotency(ownerUserId, idem);
        if (existing != null) return existing;

        ObjectStoragePort storage = storagePortProvider.getIfAvailable();
        if (storage == null) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "storage-unavailable",
                    "Storage Unavailable", "Object storage is temporarily unavailable.", "STORAGE_UNAVAILABLE");
        }

        List<OperationTarget> deduped = deduplicateSelection(ownerUserId, requestedItems);
        if (destinationFolderId != null && !hierarchyService.isFolderChainActive(ownerUserId, destinationFolderId)) {
            throw new ApiException(HttpStatus.CONFLICT, "destination-folder-unavailable",
                    "Destination Folder Unavailable",
                    "The destination folder was deleted or is unavailable.",
                    "DESTINATION_FOLDER_UNAVAILABLE");
        }

        // Prevent copying any selected folder into itself or its own descendants up front.
        for (OperationTarget t : deduped) {
            if (t.entryType() == EntryType.FOLDER && destinationFolderId != null) {
                hierarchyService.assertCanMoveInto(ownerUserId, t.id(), destinationFolderId);
            }
        }

        boolean hasFolder = deduped.stream().anyMatch(t -> t.entryType() == EntryType.FOLDER);
        int workload = estimateWorkload(ownerUserId, deduped, bulkProperties.syncMaxItems() + 1);
        // Recursive folder copies and large selections ALWAYS execute asynchronously!
        if (hasFolder || workload > bulkProperties.syncMaxItems()) {
            return enqueueAsyncOperation(ownerUserId, "COPY", deduped, destinationFolderId, policy, idem, true);
        }

        UUID opId = tryCreateSyncOperationRecord(ownerUserId, "COPY", destinationFolderId, policy, idem, deduped.size());
        if (opId == null) {
            return findByIdempotency(ownerUserId, idem);
        }
        int completed = 0, skipped = 0, failed = 0;
        int seq = 0;
        for (OperationTarget target : deduped) {
            if (isCancelledOrCancelling(opId)) {
                recordSyncItem(opId, seq++, target, null, "CANCELLED", null, null, "CANCELLED", "Operation cancelled.");
                continue;
            }
            OperationOutcomeInternal out = copySingleFileSync(ownerUserId, target.id(), destinationFolderId, policy, storage);
            recordSyncItem(opId, seq++, target, out.sourceName(), out.state(), out.resultId(), out.resultName(), out.code(), out.message());
            switch (out.state()) {
                case "COMPLETED" -> completed++;
                case "SKIPPED" -> skipped++;
                default -> failed++;
            }
        }
        finishSyncOperation(opId, completed, skipped, failed);
        return getOperation(ownerUserId, opId);
    }

    public OperationResultDto bulkSoftDelete(UUID ownerUserId, List<OperationTarget> requestedItems) {
        validateTargets(requestedItems);
        List<OperationTarget> deduped = deduplicateSelection(ownerUserId, requestedItems);
        int workload = estimateWorkload(ownerUserId, deduped, bulkProperties.syncMaxItems() + 1);
        if (workload > bulkProperties.syncMaxItems()) {
            return enqueueAsyncOperation(ownerUserId, "DELETE", deduped, null, ConflictPolicy.SKIP, null, false);
        }
        UUID opId = tryCreateSyncOperationRecord(ownerUserId, "DELETE", null, ConflictPolicy.SKIP, null, deduped.size());
        int completed = 0, skipped = 0, failed = 0;
        int seq = 0;
        for (OperationTarget target : deduped) {
            OperationOutcomeInternal out = executeSoftDeleteItem(ownerUserId, target.entryType(), target.id());
            recordSyncItem(opId, seq++, target, out.sourceName(), out.state(), out.resultId(), out.resultName(), out.code(), out.message());
            switch (out.state()) {
                case "COMPLETED" -> completed++;
                case "SKIPPED" -> skipped++;
                default -> failed++;
            }
        }
        finishSyncOperation(opId, completed, skipped, failed);
        return getOperation(ownerUserId, opId);
    }

    public OperationResultDto bulkRestore(UUID ownerUserId, List<OperationTarget> requestedItems) {
        validateTargets(requestedItems);
        if (requestedItems.size() > bulkProperties.syncMaxItems()) {
            return enqueueAsyncOperation(ownerUserId, "RESTORE", requestedItems, null, ConflictPolicy.KEEP_BOTH, null, false);
        }
        UUID opId = tryCreateSyncOperationRecord(ownerUserId, "RESTORE", null, ConflictPolicy.KEEP_BOTH, null, requestedItems.size());
        int completed = 0, skipped = 0, failed = 0;
        int seq = 0;
        for (OperationTarget target : requestedItems) {
            OperationOutcomeInternal out = executeRestoreItem(ownerUserId, target.entryType(), target.id());
            recordSyncItem(opId, seq++, target, out.sourceName(), out.state(), out.resultId(), out.resultName(), out.code(), out.message());
            switch (out.state()) {
                case "COMPLETED" -> completed++;
                case "SKIPPED" -> skipped++;
                default -> failed++;
            }
        }
        finishSyncOperation(opId, completed, skipped, failed);
        return getOperation(ownerUserId, opId);
    }

    // --- Bounded Subtree Workload Inspection & Topological Async Enqueue ---

    /**
     * Estimates total affected items using a bounded recursive CTE stopping at {@code cap}.
     * Never loads full directory hierarchies into JVM memory.
     */
    int estimateWorkload(UUID ownerUserId, List<OperationTarget> deduped, int cap) {
        int total = 0;
        int bound = hierarchyService.getMaxDepth() + 2;
        for (OperationTarget t : deduped) {
            if (t.entryType() == EntryType.FILE) {
                total++;
            } else {
                Integer sub = jdbcTemplate.queryForObject("""
                        WITH RECURSIVE sub AS (
                            SELECT folder_id, 0 AS depth, ARRAY[folder_id] AS visited
                            FROM folders
                            WHERE folder_id = ? AND owner_user_id = ? AND folder_state = 'ACTIVE'
                            UNION ALL
                            SELECT c.folder_id, s.depth + 1, s.visited || c.folder_id
                            FROM folders c
                            JOIN sub s ON c.parent_folder_id = s.folder_id
                            WHERE c.owner_user_id = ? AND c.folder_state = 'ACTIVE'
                              AND NOT (c.folder_id = ANY(s.visited)) AND s.depth < ?
                        )
                        SELECT LEAST(?, (
                            (SELECT COUNT(*) FROM sub) +
                            (SELECT COUNT(*) FROM files f JOIN sub s ON s.folder_id = f.folder_id
                             WHERE f.owner_user_id = ? AND f.file_state = 'ACTIVE')
                        ))
                        """, Integer.class, t.id(), ownerUserId, ownerUserId, bound, cap, ownerUserId);
                total += (sub != null && sub > 0) ? sub : 1;
            }
            if (total >= cap) {
                return cap;
            }
        }
        return total;
    }

    private OperationResultDto enqueueAsyncOperation(UUID ownerUserId,
                                                     String opType,
                                                     List<OperationTarget> deduped,
                                                     UUID destinationFolderId,
                                                     ConflictPolicy policy,
                                                     String idem,
                                                     boolean expandRecursive) {
        int maxExpanded = bulkProperties.maxExpandedItems();
        record PlannedItem(UUID itemId, int seqNo, EntryType entryType, UUID sourceId, String sourceName, UUID dependsOnItemId) {}
        List<PlannedItem> planned = new ArrayList<>();
        int seq = 0;
        int bound = hierarchyService.getMaxDepth() + 2;

        for (OperationTarget target : deduped) {
            if (!expandRecursive || target.entryType() == EntryType.FILE) {
                String name = lookupSourceName(ownerUserId, target.entryType(), target.id());
                planned.add(new PlannedItem(UUID.randomUUID(), seq++, target.entryType(), target.id(), name, null));
            } else {
                // Bounded top-down recursive folder expansion (parents strictly before children & files).
                List<Map<String, Object>> tree = jdbcTemplate.queryForList("""
                        WITH RECURSIVE sub AS (
                            SELECT folder_id, parent_folder_id, display_name, 0 AS depth, ARRAY[folder_id] AS visited
                            FROM folders
                            WHERE folder_id = ? AND owner_user_id = ? AND folder_state = 'ACTIVE'
                            UNION ALL
                            SELECT c.folder_id, c.parent_folder_id, c.display_name, s.depth + 1, s.visited || c.folder_id
                            FROM folders c
                            JOIN sub s ON c.parent_folder_id = s.folder_id
                            WHERE c.owner_user_id = ? AND c.folder_state = 'ACTIVE'
                              AND NOT (c.folder_id = ANY(s.visited)) AND s.depth < ?
                        )
                        SELECT folder_id, parent_folder_id, display_name, depth
                        FROM sub
                        ORDER BY depth ASC, display_name ASC, folder_id ASC
                        LIMIT ?
                        """, target.id(), ownerUserId, ownerUserId, bound, maxExpanded + 1);

                if (tree.isEmpty()) {
                    planned.add(new PlannedItem(UUID.randomUUID(), seq++, EntryType.FOLDER, target.id(), null, null));
                    continue;
                }
                Map<UUID, UUID> folderToItemId = new HashMap<>();
                for (Map<String, Object> node : tree) {
                    if (planned.size() >= maxExpanded) {
                        throw expandedLimitExceeded(maxExpanded);
                    }
                    UUID fid = (UUID) node.get("folder_id");
                    UUID parentFid = (UUID) node.get("parent_folder_id");
                    String fname = (String) node.get("display_name");
                    UUID depItem = fid.equals(target.id()) ? null : folderToItemId.get(parentFid);
                    UUID itemId = UUID.randomUUID();
                    folderToItemId.put(fid, itemId);
                    planned.add(new PlannedItem(itemId, seq++, EntryType.FOLDER, fid, fname, depItem));
                }

                // Expand all ACTIVE files inside the captured folders in deterministic order.
                for (Map<String, Object> node : tree) {
                    UUID srcFolderId = (UUID) node.get("folder_id");
                    UUID parentItemId = folderToItemId.get(srcFolderId);
                    int remaining = maxExpanded - planned.size();
                    if (remaining <= 0) {
                        throw expandedLimitExceeded(maxExpanded);
                    }
                    List<Map<String, Object>> files = jdbcTemplate.queryForList("""
                            SELECT file_id, display_name FROM files
                            WHERE owner_user_id = ? AND folder_id = ? AND file_state = 'ACTIVE'
                            ORDER BY display_name ASC, file_id ASC
                            LIMIT ?
                            """, ownerUserId, srcFolderId, remaining + 1);
                    if (files.size() > remaining) {
                        throw expandedLimitExceeded(maxExpanded);
                    }
                    for (Map<String, Object> f : files) {
                        planned.add(new PlannedItem(
                                UUID.randomUUID(), seq++, EntryType.FILE,
                                (UUID) f.get("file_id"), (String) f.get("display_name"), parentItemId));
                    }
                }
            }
            if (planned.size() > maxExpanded) {
                throw expandedLimitExceeded(maxExpanded);
            }
        }

        UUID opId = UUID.randomUUID();
        Timestamp ts = Timestamp.from(nowMicros());
        try {
            tx.executeWithoutResult(s -> {
                jdbcTemplate.update("""
                        INSERT INTO bulk_operations (
                            operation_id, owner_user_id, operation_type, operation_state, execution_mode,
                            destination_folder_id, conflict_policy, idempotency_key,
                            total_items, completed_items, skipped_items, failed_items, cancelled_items,
                            created_at, updated_at
                        ) VALUES (?, ?, ?, 'QUEUED', 'ASYNC', ?, ?, ?, ?, 0, 0, 0, 0, ?, ?)
                        """, opId, ownerUserId, opType, destinationFolderId, policy.name(), idem, planned.size(), ts, ts);

                List<Object[]> batchArgs = new ArrayList<>(planned.size());
                for (PlannedItem p : planned) {
                    batchArgs.add(new Object[]{
                            p.itemId(), opId, p.seqNo(), p.entryType().name(), p.sourceId(), p.sourceName(),
                            p.dependsOnItemId(), destinationFolderId, bulkProperties.maxAttempts(), ts, ts
                    });
                }
                jdbcTemplate.batchUpdate("""
                        INSERT INTO bulk_operation_items (
                            item_id, operation_id, seq_no, entry_type, source_id, source_name,
                            item_state, depends_on_item_id, target_folder_id,
                            fencing_token, attempts, max_attempts, next_run_at, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?, ?, 0, 0, ?, ?, ?)
                        """, batchArgs);

                enqueueBulkJobInTx(opId, ts);
            });
        } catch (DataIntegrityViolationException ex) {
            if (idem != null) {
                OperationResultDto replay = findByIdempotency(ownerUserId, idem);
                if (replay != null) return replay;
            }
            throw ex;
        }
        return getOperation(ownerUserId, opId);
    }

    private void enqueueBulkJobInTx(UUID opId, Timestamp ts) {
        jdbcTemplate.update("""
                INSERT INTO background_jobs (
                    job_id, job_type, target_type, target_id, payload,
                    job_state, fencing_token, lease_expires_at, attempts, max_attempts,
                    next_run_at, last_error, created_at, updated_at
                ) VALUES (?, 'BULK_OPERATION', 'BULK_OPERATION', ?, '{}'::jsonb,
                        'PENDING', 0, NULL, 0, 3, ?, NULL, ?, ?)
                ON CONFLICT (job_type, target_type, target_id)
                WHERE job_state IN ('PENDING', 'CLAIMED')
                DO NOTHING
                """, UUID.randomUUID(), opId, ts, ts, ts);
    }

    // --- Shared Atomic Item Execution Primitives (reused by BulkOperationWorker) ---

    OperationOutcomeInternal executeMoveItem(UUID ownerUserId, EntryType type, UUID id, UUID destId, ConflictPolicy policy) {
        try {
            OperationOutcomeInternal out = tx.execute(s ->
                    type == EntryType.FOLDER
                            ? moveSingleFolderTx(ownerUserId, id, destId, policy)
                            : moveSingleFileTx(ownerUserId, id, destId, policy));
            return out != null ? out : OperationOutcomeInternal.failed(null, "MOVE_FAILED", "Move returned empty result.");
        } catch (ApiException ex) {
            return OperationOutcomeInternal.failed(null, ex.getErrorCode(), ex.getMessage());
        } catch (RuntimeException ex) {
            log.warn("Move item failed (type={}, id={}, ex={})", type, id, ex.getClass().getSimpleName());
            return OperationOutcomeInternal.failed(null, "MOVE_FAILED", "Item could not be moved.");
        }
    }

    OperationOutcomeInternal executeSoftDeleteItem(UUID ownerUserId, EntryType type, UUID id) {
        try {
            if (type == EntryType.FOLDER) {
                folderService.softDeleteFolder(ownerUserId, id, null);
            } else {
                fileLifecycleService.softDeleteFile(ownerUserId, id, null);
            }
            return OperationOutcomeInternal.completed(null, id, null);
        } catch (ApiException ex) {
            return OperationOutcomeInternal.failed(null, ex.getErrorCode(), ex.getMessage());
        }
    }

    OperationOutcomeInternal executeRestoreItem(UUID ownerUserId, EntryType type, UUID id) {
        try {
            if (type == EntryType.FOLDER) {
                var res = folderService.restoreFolder(ownerUserId, id, null);
                return OperationOutcomeInternal.completed(res.displayName(), res.folderId(), res.displayName());
            }
            var res = fileLifecycleService.restoreFromTrash(ownerUserId, id, null);
            return OperationOutcomeInternal.completed(res.displayName(), res.fileId(), res.displayName());
        } catch (ApiException ex) {
            return OperationOutcomeInternal.failed(null, ex.getErrorCode(), ex.getMessage());
        }
    }

    OperationOutcomeInternal executeCreateCopiedFolder(UUID ownerUserId, UUID sourceFolderId, UUID destParentId, ConflictPolicy policy) {
        try {
            if (destParentId != null) {
                hierarchyService.assertCanMoveInto(ownerUserId, sourceFolderId, destParentId);
            }
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                    SELECT display_name, folder_state FROM folders
                    WHERE folder_id = ? AND owner_user_id = ?
                    """, sourceFolderId, ownerUserId);
            if (rows.isEmpty() || !"ACTIVE".equals(rows.get(0).get("folder_state"))) {
                return OperationOutcomeInternal.failed(null, "FOLDER_NOT_FOUND", "Source folder not found or deleted.");
            }
            String srcName = (String) rows.get(0).get("display_name");
            String resolved = tx.execute(s -> {
                hierarchyService.lockDirectory(ownerUserId, destParentId);
                return resolveConflictName(ownerUserId, destParentId, srcName, true, policy);
            });
            if (resolved == null) {
                return OperationOutcomeInternal.skipped(srcName, null, srcName, "NAME_CONFLICT_SKIPPED", "Skipped due to existing folder name.");
            }
            var created = folderService.createFolder(ownerUserId, destParentId, resolved);
            return OperationOutcomeInternal.completed(srcName, created.folderId(), created.displayName());
        } catch (ApiException ex) {
            return OperationOutcomeInternal.failed(null, ex.getErrorCode(), ex.getMessage());
        }
    }

    CopySourceFile loadCopyableSourceFile(UUID ownerUserId, UUID sourceFileId) {
        String scanFilter = malwareScanEnabled ? " AND fv.scan_status = 'CLEAN' " : "";
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT f.file_id, f.folder_id, f.display_name, fv.version_id, fv.object_key,
                       fv.size_bytes, fv.content_type, fv.sha256_hex
                FROM files f
                JOIN file_versions fv ON fv.file_id = f.file_id AND fv.owner_user_id = f.owner_user_id
                WHERE f.file_id = ? AND f.owner_user_id = ? AND f.file_state = 'ACTIVE'
                  AND fv.version_state = 'ACTIVE'
                """ + scanFilter, sourceFileId, ownerUserId);
        if (rows.isEmpty()) return null;
        Map<String, Object> src = rows.get(0);
        UUID srcFolder = (UUID) src.get("folder_id");
        if (!hierarchyService.isFolderChainActive(ownerUserId, srcFolder)) return null;
        return new CopySourceFile(
                (UUID) src.get("file_id"),
                srcFolder,
                (String) src.get("display_name"),
                (UUID) src.get("version_id"),
                (String) src.get("object_key"),
                ((Number) src.get("size_bytes")).longValue(),
                (String) src.get("content_type"),
                (String) src.get("sha256_hex"));
    }

    PreparedItemCopy prepareCopyFileAndPersistOnItem(UUID ownerUserId,
                                                     UUID itemId,
                                                     long fencingToken,
                                                     CopySourceFile src,
                                                     UUID destFolderId,
                                                     ConflictPolicy policy) {
        try {
            return Objects.requireNonNull(tx.execute(s -> {
                // Re-check cancellation & fencing before creating pending metadata or reserving quota!
                List<String> opStates = jdbcTemplate.query("""
                        SELECT o.operation_state
                        FROM bulk_operation_items i
                        JOIN bulk_operations o ON o.operation_id = i.operation_id
                        WHERE i.item_id = ? AND i.item_state = 'CLAIMED' AND i.fencing_token = ?
                        FOR SHARE OF o
                        """, (rs, i) -> rs.getString(1), itemId, fencingToken);
                if (opStates.isEmpty() || "CANCELLING".equals(opStates.get(0)) || "CANCELLED".equals(opStates.get(0))) {
                    return new PreparedItemCopy(true, false, false, null, null, null, null, null, 0L, src.displayName(), null, null);
                }

                PreparedItemCopy prep = prepareCopyTargetInTx(ownerUserId, src, destFolderId, policy);
                if (prep.skipped() || prep.failedCode() != null) {
                    return prep;
                }

                // Persist pending copy coordinates on bulk_operation_items BEFORE releasing tx
                // so crashes between S3 CopyObject and DB finalize recover cleanly without duplicates.
                jdbcTemplate.update("""
                        UPDATE bulk_operation_items
                        SET pending_file_id = ?,
                            pending_version_id = ?,
                            pending_object_key = ?,
                            pending_reservation_id = ?,
                            pending_is_replace = ?,
                            pending_expected_active_version_id = ?,
                            pending_expected_lock_version = ?,
                            pending_sha256_hex = ?,
                            pending_size_bytes = ?,
                            source_name = COALESCE(source_name, ?),
                            updated_at = ?
                        WHERE item_id = ? AND item_state = 'CLAIMED' AND fencing_token = ?
                        """,
                        prep.targetFileId(), prep.targetVersionId(), prep.dstKey(), prep.reservationId(),
                        prep.isReplace(), prep.existingActiveVersionId(),
                        prep.isReplace() ? prep.existingLockVersion() : null,
                        src.sha256Hex(), src.sizeBytes(), src.displayName(),
                        Timestamp.from(nowMicros()), itemId, fencingToken);
                return prep;
            }));
        } catch (ApiException ex) {
            return new PreparedItemCopy(false, false, false, ex.getErrorCode(), ex.getMessage(),
                    null, null, null, 0L, src.displayName(), null, null);
        }
    }

    private PreparedItemCopy prepareCopyTargetInTx(UUID ownerUserId, CopySourceFile src, UUID destFolderId, ConflictPolicy policy) {
        hierarchyService.lockDirectory(ownerUserId, destFolderId);
        if (destFolderId != null && !hierarchyService.isFolderChainActive(ownerUserId, destFolderId)) {
            throw new ApiException(HttpStatus.CONFLICT, "destination-folder-unavailable",
                    "Destination Folder Unavailable", "Destination folder was deleted.", "DESTINATION_FOLDER_UNAVAILABLE");
        }

        UUID existingFileId = findActiveFileIdInDir(ownerUserId, destFolderId, src.displayName());
        UUID existingFolderId = findActiveFolderIdInDir(ownerUserId, destFolderId, src.displayName());

        if (policy == ConflictPolicy.SKIP && (existingFileId != null || existingFolderId != null)) {
            return new PreparedItemCopy(false, true, false, null, null, null, null, null, 0L, src.displayName(), null, null);
        }
        boolean replacing = policy == ConflictPolicy.REPLACE && existingFileId != null;
        if (policy == ConflictPolicy.REPLACE && existingFolderId != null) {
            throw new ApiException(HttpStatus.CONFLICT, "cannot-replace-folder",
                    "Cannot Replace Folder", "A file cannot overwrite an existing folder.", "NAME_CONFLICT");
        }
        String targetName = replacing
                ? src.displayName()
                : resolveConflictName(ownerUserId, destFolderId, src.displayName(), false, ConflictPolicy.KEEP_BOTH);

        UUID newFileId;
        UUID newVersionId;
        UUID existingActiveVerId = null;
        long existingLockVer = 0L;
        String dstKey;
        if (replacing) {
            var handle = fileLifecycleService.prepareNewVersion(
                    ownerUserId, existingFileId, targetName, src.sizeBytes(), src.contentType(), src.sha256Hex(), null);
            newFileId = handle.fileId();
            newVersionId = handle.versionId();
            existingActiveVerId = handle.expectedActiveVersionId();
            existingLockVer = handle.expectedLockVersion();
            dstKey = handle.objectKey();
        } else {
            var handle = fileLifecycleService.createPendingFileAndVersion(
                    ownerUserId, destFolderId, targetName, src.sizeBytes(), src.contentType(), src.sha256Hex());
            newFileId = handle.fileId();
            newVersionId = handle.versionId();
            dstKey = handle.objectKey();
        }

        var reservation = quotaService.reserveForVersionRestore(ownerUserId, src.versionId(), src.sizeBytes());
        return new PreparedItemCopy(false, false, replacing, null, null,
                newFileId, newVersionId, existingActiveVerId, existingLockVer, targetName, dstKey, reservation.reservationId());
    }

    private OperationOutcomeInternal copySingleFileSync(UUID ownerUserId,
                                                        UUID sourceFileId,
                                                        UUID destFolderId,
                                                        ConflictPolicy policy,
                                                        ObjectStoragePort storage) {
        CopySourceFile src = loadCopyableSourceFile(ownerUserId, sourceFileId);
        if (src == null) {
            return OperationOutcomeInternal.failed(null, "SOURCE_UNAVAILABLE", "File is unavailable, deleted, or not scan-clean.");
        }
        PreparedItemCopy prep;
        try {
            prep = tx.execute(s -> prepareCopyTargetInTx(ownerUserId, src, destFolderId, policy));
        } catch (ApiException ex) {
            return OperationOutcomeInternal.failed(src.displayName(), ex.getErrorCode(), ex.getMessage());
        }
        if (prep == null) return OperationOutcomeInternal.failed(src.displayName(), "COPY_FAILED", "Copy preparation failed.");
        if (prep.skipped()) {
            return OperationOutcomeInternal.skipped(src.displayName(), null, src.displayName(), "NAME_CONFLICT_SKIPPED", "Skipped due to existing name.");
        }

        StorageResult<PutReceipt> copyRes;
        try {
            copyRes = storage.copyObject(src.objectKey(), prep.dstKey());
        } catch (RuntimeException ex) {
            cleanupFailedSyncCopy(ownerUserId, prep, true, "COPY_RUNTIME_ERROR");
            return OperationOutcomeInternal.failed(src.displayName(), "STORAGE_COPY_FAILED", "Object copy failed.");
        }
        if (!copyRes.isSuccess()) {
            boolean unknown = copyRes.outcome() == StorageOutcome.UNKNOWN_OUTCOME;
            cleanupFailedSyncCopy(ownerUserId, prep, unknown, "COPY_" + copyRes.outcome().name());
            return OperationOutcomeInternal.failed(src.displayName(), "STORAGE_COPY_FAILED", "Object copy failed.");
        }
        String providerVerId = copyRes.value() != null ? copyRes.value().versionId() : null;

        try {
            tx.executeWithoutResult(s -> {
                if (prep.isReplace()) {
                    var act = fileLifecycleService.activateReplacementVersion(
                            ownerUserId, prep.targetFileId(), prep.targetVersionId(), src.sha256Hex(),
                            prep.existingActiveVersionId(), prep.existingLockVersion());
                    fileLifecycleService.recordProviderVersionId(ownerUserId, prep.targetVersionId(), providerVerId);
                    markCopiedScanState(ownerUserId, prep.targetVersionId());
                    quotaService.convertRestoreReservationAndReplaceActive(
                            ownerUserId, prep.reservationId(), prep.targetVersionId(), act.previousActiveBytes());
                    if (act.prunedBytes() > 0L) {
                        quotaService.moveHistoricalToPendingCleanup(ownerUserId, act.prunedBytes());
                    }
                } else {
                    fileLifecycleService.finalizeSimpleUpload(ownerUserId, prep.targetFileId(), prep.targetVersionId(), src.sha256Hex());
                    fileLifecycleService.recordProviderVersionId(ownerUserId, prep.targetVersionId(), providerVerId);
                    markCopiedScanState(ownerUserId, prep.targetVersionId());
                    quotaService.convertRestoreReservationToActive(ownerUserId, prep.reservationId(), prep.targetVersionId());
                }
            });
            return OperationOutcomeInternal.completed(src.displayName(), prep.targetFileId(), prep.targetName());
        } catch (RuntimeException ex) {
            cleanupFailedSyncCopy(ownerUserId, prep, true, "COPY_FINALIZE_FAILED");
            throw ex;
        }
    }

    private void cleanupFailedSyncCopy(UUID ownerUserId, PreparedItemCopy prep, boolean maybeWritten, String reason) {
        try {
            tx.executeWithoutResult(s -> {
                if (prep.isReplace()) {
                    fileLifecycleService.markReplacementVersionFailed(ownerUserId, prep.targetFileId(), prep.targetVersionId(), maybeWritten, reason);
                } else {
                    fileLifecycleService.markUploadFailed(ownerUserId, prep.targetFileId(), prep.targetVersionId(), maybeWritten, reason);
                }
                if (maybeWritten) {
                    quotaService.holdRestoreReservationAsPendingCleanup(ownerUserId, prep.reservationId(), prep.targetVersionId());
                } else {
                    quotaService.releaseRestoreReservationIfHeld(ownerUserId, prep.reservationId());
                }
            });
        } catch (RuntimeException ex) {
            log.warn("Failed to compensate failed sync copy (versionId={}, ex={})", prep.targetVersionId(), ex.getClass().getSimpleName());
        }
    }

    void markCopiedScanState(UUID ownerUserId, UUID versionId) {
        Instant now = nowMicros();
        if (malwareScanEnabled) {
            fileLifecycleService.recordScanClean(ownerUserId, versionId, now, "copied-from-verified-clean", now);
        } else {
            fileLifecycleService.markScanSkipped(ownerUserId, versionId);
        }
    }

    // --- Operation Status, Cancel, Retry & Account Lifecycle Hooks ---

    public OperationResultDto getOperation(UUID ownerUserId, UUID operationId) {
        List<Map<String, Object>> ops = jdbcTemplate.queryForList("""
                SELECT operation_id, operation_type, operation_state, execution_mode,
                       destination_folder_id, conflict_policy, total_items,
                       completed_items, skipped_items, failed_items, cancelled_items,
                       error_summary, created_at, completed_at
                FROM bulk_operations
                WHERE operation_id = ? AND owner_user_id = ?
                """, operationId, ownerUserId);
        if (ops.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "operation-not-found",
                    "Operation Not Found", "The requested operation was not found.", "OPERATION_NOT_FOUND");
        }
        List<OperationItemDto> items = jdbcTemplate.query("""
                SELECT item_id, entry_type, source_id, source_name, item_state,
                       result_id, result_name, error_code, error_message
                FROM bulk_operation_items
                WHERE operation_id = ?
                ORDER BY seq_no ASC, item_id ASC
                LIMIT ?
                """, (rs, i) -> new OperationItemDto(
                rs.getObject("item_id", UUID.class),
                rs.getString("entry_type"),
                rs.getObject("source_id", UUID.class),
                rs.getString("source_name"),
                rs.getString("item_state"),
                rs.getObject("result_id", UUID.class),
                rs.getString("result_name"),
                rs.getString("error_code"),
                rs.getString("error_message")), operationId, MAX_ITEMS_RETURNED);

        Map<String, Object> r = ops.get(0);
        Timestamp done = (Timestamp) r.get("completed_at");
        return new OperationResultDto(
                (UUID) r.get("operation_id"),
                (String) r.get("operation_type"),
                (String) r.get("operation_state"),
                (String) r.get("execution_mode"),
                (UUID) r.get("destination_folder_id"),
                (String) r.get("conflict_policy"),
                ((Number) r.get("total_items")).intValue(),
                ((Number) r.get("completed_items")).intValue(),
                ((Number) r.get("skipped_items")).intValue(),
                ((Number) r.get("failed_items")).intValue(),
                ((Number) r.get("cancelled_items")).intValue(),
                (String) r.get("error_summary"),
                ((Timestamp) r.get("created_at")).toInstant(),
                done != null ? done.toInstant() : null,
                items);
    }

    public List<OperationResultDto> listRecentOperations(UUID ownerUserId) {
        // Active operations strictly first so page refresh recovery always displays ongoing work.
        List<UUID> ids = jdbcTemplate.query("""
                SELECT operation_id FROM bulk_operations
                WHERE owner_user_id = ?
                ORDER BY
                    CASE WHEN operation_state IN ('QUEUED', 'RUNNING', 'CANCELLING') THEN 0 ELSE 1 END ASC,
                    created_at DESC
                LIMIT 20
                """, (rs, i) -> rs.getObject(1, UUID.class), ownerUserId);
        List<OperationResultDto> out = new ArrayList<>(ids.size());
        for (UUID id : ids) out.add(getOperation(ownerUserId, id));
        return out;
    }

    /**
     * Cancels a {@code QUEUED} or {@code RUNNING} operation safely without racing completing workers.
     * Already-completed items are strictly preserved; pending items stop immediately.
     */
    public OperationResultDto cancelOperation(UUID ownerUserId, UUID operationId) {
        tx.executeWithoutResult(s -> {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                    SELECT operation_state FROM bulk_operations
                    WHERE operation_id = ? AND owner_user_id = ?
                    FOR UPDATE
                    """, operationId, ownerUserId);
            if (rows.isEmpty()) {
                throw new ApiException(HttpStatus.NOT_FOUND, "operation-not-found",
                        "Operation Not Found", "The requested operation was not found.", "OPERATION_NOT_FOUND");
            }
            String state = (String) rows.get(0).get("operation_state");
            if (!"QUEUED".equals(state) && !"RUNNING".equals(state)) {
                return;
            }
            Timestamp ts = Timestamp.from(nowMicros());

            // Clean up any pending destination copies stored on still-PENDING items.
            List<Map<String, Object>> pendingWithCopy = jdbcTemplate.queryForList("""
                    SELECT pending_is_replace, pending_file_id, pending_version_id, pending_reservation_id
                    FROM bulk_operation_items
                    WHERE operation_id = ? AND item_state = 'PENDING' AND pending_version_id IS NOT NULL
                    """, operationId);
            for (Map<String, Object> r : pendingWithCopy) {
                UUID verId = (UUID) r.get("pending_version_id");
                UUID fileId = (UUID) r.get("pending_file_id");
                UUID resId = (UUID) r.get("pending_reservation_id");
                boolean isReplace = Boolean.TRUE.equals(r.get("pending_is_replace"));
                if (verId != null && resId != null) {
                    if (isReplace) {
                        fileLifecycleService.markReplacementVersionFailed(ownerUserId, fileId, verId, true, "BULK_CANCELLED");
                    } else {
                        fileLifecycleService.markUploadFailed(ownerUserId, fileId, verId, true, "BULK_CANCELLED");
                    }
                    quotaService.holdRestoreReservationAsPendingCleanup(ownerUserId, resId, verId);
                }
            }

            jdbcTemplate.update("""
                    UPDATE bulk_operation_items
                    SET item_state = 'CANCELLED',
                        lease_expires_at = NULL,
                        error_code = 'CANCELLED',
                        error_message = 'Operation cancelled by user.',
                        pending_file_id = NULL,
                        pending_version_id = NULL,
                        pending_object_key = NULL,
                        pending_reservation_id = NULL,
                        pending_is_replace = FALSE,
                        pending_expected_active_version_id = NULL,
                        pending_expected_lock_version = NULL,
                        pending_sha256_hex = NULL,
                        pending_size_bytes = NULL,
                        updated_at = ?
                    WHERE operation_id = ? AND item_state = 'PENDING'
                    """, ts, operationId);

            Integer claimedCount = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM bulk_operation_items
                    WHERE operation_id = ? AND item_state = 'CLAIMED'
                    """, Integer.class, operationId);
            int cancelledCnt = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM bulk_operation_items
                    WHERE operation_id = ? AND item_state = 'CANCELLED'
                    """, Integer.class, operationId);

            if (claimedCount == null || claimedCount == 0) {
                jdbcTemplate.update("""
                        UPDATE bulk_operations
                        SET operation_state = 'CANCELLED',
                            cancelled_items = ?,
                            updated_at = ?,
                            completed_at = COALESCE(completed_at, ?)
                        WHERE operation_id = ?
                        """, cancelledCnt, ts, ts, operationId);
                jdbcTemplate.update("""
                        UPDATE background_jobs
                        SET job_state = 'SUCCEEDED', lease_expires_at = NULL, updated_at = ?
                        WHERE job_type = 'BULK_OPERATION' AND target_type = 'BULK_OPERATION'
                          AND target_id = ? AND job_state = 'PENDING'
                        """, ts, operationId);
            } else {
                // Active worker will abort commit in Tx #3 and finalize CANCELLING -> CANCELLED.
                jdbcTemplate.update("""
                        UPDATE bulk_operations
                        SET operation_state = 'CANCELLING',
                            cancelled_items = ?,
                            updated_at = ?
                        WHERE operation_id = ?
                        """, cancelledCnt, ts, operationId);
            }
        });
        return getOperation(ownerUserId, operationId);
    }

    /**
     * Retries strictly {@code FAILED} items of a terminal operation without duplicating already
     * {@code COMPLETED} or {@code SKIPPED} items.
     */
    public OperationResultDto retryFailedItems(UUID ownerUserId, UUID operationId) {
        tx.executeWithoutResult(s -> {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                    SELECT operation_state FROM bulk_operations
                    WHERE operation_id = ? AND owner_user_id = ?
                    FOR UPDATE
                    """, operationId, ownerUserId);
            if (rows.isEmpty()) {
                throw new ApiException(HttpStatus.NOT_FOUND, "operation-not-found",
                        "Operation Not Found", "The requested operation was not found.", "OPERATION_NOT_FOUND");
            }
            String state = (String) rows.get(0).get("operation_state");
            if (!"FAILED".equals(state) && !"PARTIALLY_COMPLETED".equals(state)) {
                throw new ApiException(HttpStatus.CONFLICT, "operation-not-retryable",
                        "Operation Not Retryable",
                        "Only failed or partially completed operations can retry failed items.",
                        "OPERATION_NOT_RETRYABLE");
            }
            Timestamp ts = Timestamp.from(nowMicros());
            int reset = jdbcTemplate.update("""
                    UPDATE bulk_operation_items
                    SET item_state = 'PENDING',
                        attempts = 0,
                        lease_expires_at = NULL,
                        next_run_at = ?,
                        error_code = NULL,
                        error_message = NULL,
                        updated_at = ?
                    WHERE operation_id = ? AND item_state = 'FAILED'
                    """, ts, ts, operationId);
            if (reset == 0) {
                throw new ApiException(HttpStatus.CONFLICT, "no-failed-items",
                        "No Failed Items", "There are no failed items eligible for retry.", "NO_FAILED_ITEMS");
            }
            jdbcTemplate.update("""
                    UPDATE bulk_operations
                    SET operation_state = 'QUEUED',
                        execution_mode = 'ASYNC',
                        failed_items = 0,
                        error_summary = NULL,
                        completed_at = NULL,
                        updated_at = ?
                    WHERE operation_id = ?
                    """, ts, operationId);
            enqueueBulkJobInTx(operationId, ts);
        });
        return getOperation(ownerUserId, operationId);
    }

    /**
     * Hook called on account suspension or deletion request so active operations halt promptly.
     */
    public int cancelActiveOperationsForUser(UUID ownerUserId, Timestamp ts, String reason) {
        List<UUID> opIds = jdbcTemplate.query("""
                SELECT operation_id FROM bulk_operations
                WHERE owner_user_id = ? AND operation_state IN ('QUEUED', 'RUNNING')
                """, (rs, i) -> rs.getObject(1, UUID.class), ownerUserId);
        int affected = 0;
        for (UUID opId : opIds) {
            jdbcTemplate.update("""
                    UPDATE bulk_operation_items
                    SET item_state = 'CANCELLED',
                        lease_expires_at = NULL,
                        error_code = ?,
                        error_message = 'Account became unavailable.',
                        updated_at = ?
                    WHERE operation_id = ? AND item_state = 'PENDING'
                    """, reason, ts, opId);
            Integer claimed = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM bulk_operation_items
                    WHERE operation_id = ? AND item_state = 'CLAIMED'
                    """, Integer.class, opId);
            String nextState = (claimed != null && claimed > 0) ? "CANCELLING" : "CANCELLED";
            jdbcTemplate.update("""
                    UPDATE bulk_operations
                    SET operation_state = ?,
                        error_summary = 'Stopped because account is unavailable.',
                        updated_at = ?,
                        completed_at = CASE WHEN ? = 'CANCELLED' THEN COALESCE(completed_at, ?) ELSE completed_at END
                    WHERE operation_id = ? AND operation_state IN ('QUEUED', 'RUNNING')
                    """, nextState, ts, nextState, ts, opId);
            if ("CANCELLED".equals(nextState)) {
                jdbcTemplate.update("""
                        UPDATE background_jobs
                        SET job_state = 'SUCCEEDED', lease_expires_at = NULL, updated_at = ?
                        WHERE job_type = 'BULK_OPERATION' AND target_type = 'BULK_OPERATION'
                          AND target_id = ? AND job_state = 'PENDING'
                        """, ts, opId);
            }
            affected++;
        }
        return affected;
    }

    // --- Move Helpers ---

    private OperationOutcomeInternal moveSingleFolderTx(UUID ownerUserId, UUID folderId, UUID destId, ConflictPolicy policy) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT folder_id, parent_folder_id, display_name, normalized_name, folder_state
                FROM folders WHERE folder_id = ? AND owner_user_id = ?
                """, folderId, ownerUserId);
        if (rows.isEmpty() || !"ACTIVE".equals(rows.get(0).get("folder_state"))) {
            return OperationOutcomeInternal.failed(null, "FOLDER_NOT_FOUND", "Folder not found or deleted.");
        }
        UUID srcParent = (UUID) rows.get(0).get("parent_folder_id");
        String displayName = (String) rows.get(0).get("display_name");
        if (Objects.equals(srcParent, destId)) {
            return OperationOutcomeInternal.skipped(displayName, folderId, displayName, "SAME_DIRECTORY", "Already in destination folder.");
        }
        lockDirectoriesInOrder(ownerUserId, srcParent, destId);
        hierarchyService.assertCanMoveInto(ownerUserId, folderId, destId);

        String resolved = resolveConflictName(ownerUserId, destId, displayName, true, policy);
        if (resolved == null) {
            return OperationOutcomeInternal.skipped(displayName, folderId, displayName, "NAME_CONFLICT_SKIPPED", "Skipped due to existing name.");
        }
        jdbcTemplate.update("""
                UPDATE folders
                SET parent_folder_id = ?, display_name = ?, normalized_name = ?,
                    lock_version = lock_version + 1, updated_at = GREATEST(updated_at, ?)
                WHERE folder_id = ? AND owner_user_id = ? AND folder_state = 'ACTIVE'
                """, destId, resolved, resolved.toLowerCase(Locale.ROOT), Timestamp.from(nowMicros()), folderId, ownerUserId);
        return OperationOutcomeInternal.completed(displayName, folderId, resolved);
    }

    private OperationOutcomeInternal moveSingleFileTx(UUID ownerUserId, UUID fileId, UUID destId, ConflictPolicy policy) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT file_id, folder_id, display_name, file_state
                FROM files WHERE file_id = ? AND owner_user_id = ?
                """, fileId, ownerUserId);
        if (rows.isEmpty() || !"ACTIVE".equals(rows.get(0).get("file_state"))) {
            return OperationOutcomeInternal.failed(null, "FILE_NOT_FOUND", "File not found or deleted.");
        }
        UUID srcFolder = (UUID) rows.get(0).get("folder_id");
        String displayName = (String) rows.get(0).get("display_name");
        if (!hierarchyService.isFolderChainActive(ownerUserId, srcFolder)) {
            return OperationOutcomeInternal.failed(displayName, "SOURCE_UNAVAILABLE", "Source folder is deleted or unavailable.");
        }
        if (Objects.equals(srcFolder, destId)) {
            return OperationOutcomeInternal.skipped(displayName, fileId, displayName, "SAME_DIRECTORY", "Already in destination folder.");
        }
        lockDirectoriesInOrder(ownerUserId, srcFolder, destId);
        if (destId != null && !hierarchyService.isFolderChainActive(ownerUserId, destId)) {
            return OperationOutcomeInternal.failed(displayName, "DESTINATION_FOLDER_UNAVAILABLE", "Destination folder is unavailable.");
        }
        String resolved = resolveConflictName(ownerUserId, destId, displayName, false, policy);
        if (resolved == null) {
            return OperationOutcomeInternal.skipped(displayName, fileId, displayName, "NAME_CONFLICT_SKIPPED", "Skipped due to existing name.");
        }
        jdbcTemplate.update("""
                UPDATE files
                SET folder_id = ?, display_name = ?, lock_version = lock_version + 1, updated_at = GREATEST(updated_at, ?)
                WHERE file_id = ? AND owner_user_id = ? AND file_state = 'ACTIVE'
                """, destId, resolved, Timestamp.from(nowMicros()), fileId, ownerUserId);
        return OperationOutcomeInternal.completed(displayName, fileId, resolved);
    }

    // --- Shared Helpers ---

    private void lockDirectoriesInOrder(UUID ownerUserId, UUID a, UUID b) {
        TreeSet<String> keys = new TreeSet<>();
        keys.add("obstrix:dir:" + ownerUserId + ":" + (a != null ? a : "ROOT"));
        keys.add("obstrix:dir:" + ownerUserId + ":" + (b != null ? b : "ROOT"));
        for (String key : keys) {
            jdbcTemplate.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class, key);
        }
    }

    private List<OperationTarget> deduplicateSelection(UUID ownerUserId, List<OperationTarget> raw) {
        Set<UUID> selectedFolders = new HashSet<>();
        Set<String> seen = new HashSet<>();
        List<OperationTarget> unique = new ArrayList<>();
        for (OperationTarget t : raw) {
            if (t == null || t.entryType() == null || t.id() == null) continue;
            if (seen.add(t.entryType() + ":" + t.id())) {
                unique.add(t);
                if (t.entryType() == EntryType.FOLDER) selectedFolders.add(t.id());
            }
        }
        if (selectedFolders.isEmpty()) return unique;

        List<OperationTarget> filtered = new ArrayList<>(unique.size());
        for (OperationTarget t : unique) {
            if (t.entryType() == EntryType.FOLDER) {
                var crumbs = tryGetAncestors(ownerUserId, t.id());
                boolean covered = crumbs.stream().anyMatch(id -> !id.equals(t.id()) && selectedFolders.contains(id));
                if (!covered) filtered.add(t);
            } else {
                List<UUID> fRows = jdbcTemplate.query(
                        "SELECT folder_id FROM files WHERE file_id = ? AND owner_user_id = ?",
                        (rs, i) -> rs.getObject(1, UUID.class), t.id(), ownerUserId);
                UUID parent = fRows.isEmpty() ? null : fRows.get(0);
                boolean covered = parent != null && tryGetAncestors(ownerUserId, parent).stream().anyMatch(selectedFolders::contains);
                if (!covered) filtered.add(t);
            }
        }
        return filtered;
    }

    private List<UUID> tryGetAncestors(UUID ownerUserId, UUID folderId) {
        try {
            return hierarchyService.getBreadcrumbs(ownerUserId, folderId).stream()
                    .map(FolderHierarchyService.BreadcrumbDto::folderId)
                    .toList();
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private String lookupSourceName(UUID ownerUserId, EntryType type, UUID id) {
        List<String> names = type == EntryType.FOLDER
                ? jdbcTemplate.query("SELECT display_name FROM folders WHERE folder_id = ? AND owner_user_id = ?",
                (rs, i) -> rs.getString(1), id, ownerUserId)
                : jdbcTemplate.query("SELECT display_name FROM files WHERE file_id = ? AND owner_user_id = ?",
                (rs, i) -> rs.getString(1), id, ownerUserId);
        return names.isEmpty() ? null : names.get(0);
    }

    private String resolveConflictName(UUID ownerUserId, UUID dirId, String baseName, boolean isFolder, ConflictPolicy policy) {
        if (!isNameTaken(ownerUserId, dirId, baseName)) return baseName;
        if (policy == ConflictPolicy.SKIP) return null;
        if (policy == ConflictPolicy.REPLACE && !isFolder) {
            if (findActiveFolderIdInDir(ownerUserId, dirId, baseName) != null) {
                throw new ApiException(HttpStatus.CONFLICT, "cannot-replace-folder",
                        "Cannot Replace Folder", "Cannot replace an existing folder with a file.", "NAME_CONFLICT");
            }
            return baseName;
        }
        for (int i = 1; i <= MAX_SUFFIX_ATTEMPTS; i++) {
            String candidate = isFolder
                    ? FolderNameValidator.appendNumericSuffix(baseName, i)
                    : FilenameSanitizer.appendNumericSuffix(baseName, i);
            if (!isNameTaken(ownerUserId, dirId, candidate)) return candidate;
        }
        throw new ApiException(HttpStatus.CONFLICT, "name-conflict",
                "Name Conflict", "Could not resolve a unique name in the destination directory.", "NAME_CONFLICT");
    }

    private boolean isNameTaken(UUID ownerUserId, UUID dirId, String displayName) {
        return findActiveFolderIdInDir(ownerUserId, dirId, displayName) != null
                || findActiveFileIdInDir(ownerUserId, dirId, displayName) != null;
    }

    private UUID findActiveFolderIdInDir(UUID ownerUserId, UUID dirId, String name) {
        String norm = name.toLowerCase(Locale.ROOT);
        List<UUID> ids = dirId == null
                ? jdbcTemplate.query("SELECT folder_id FROM folders WHERE owner_user_id = ? AND folder_state = 'ACTIVE' AND parent_folder_id IS NULL AND normalized_name = ?",
                (rs, i) -> rs.getObject(1, UUID.class), ownerUserId, norm)
                : jdbcTemplate.query("SELECT folder_id FROM folders WHERE owner_user_id = ? AND folder_state = 'ACTIVE' AND parent_folder_id = ? AND normalized_name = ?",
                (rs, i) -> rs.getObject(1, UUID.class), ownerUserId, dirId, norm);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private UUID findActiveFileIdInDir(UUID ownerUserId, UUID dirId, String name) {
        List<UUID> ids = dirId == null
                ? jdbcTemplate.query("SELECT file_id FROM files WHERE owner_user_id = ? AND file_state = 'ACTIVE' AND folder_id IS NULL AND LOWER(display_name) = LOWER(?)",
                (rs, i) -> rs.getObject(1, UUID.class), ownerUserId, name)
                : jdbcTemplate.query("SELECT file_id FROM files WHERE owner_user_id = ? AND file_state = 'ACTIVE' AND folder_id = ? AND LOWER(display_name) = LOWER(?)",
                (rs, i) -> rs.getObject(1, UUID.class), ownerUserId, dirId, name);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private UUID tryCreateSyncOperationRecord(UUID owner, String type, UUID destId, ConflictPolicy policy, String idem, int total) {
        UUID id = UUID.randomUUID();
        Timestamp ts = Timestamp.from(nowMicros());
        try {
            jdbcTemplate.update("""
                    INSERT INTO bulk_operations (
                        operation_id, owner_user_id, operation_type, operation_state, execution_mode,
                        destination_folder_id, conflict_policy, idempotency_key,
                        total_items, completed_items, skipped_items, failed_items, cancelled_items,
                        created_at, updated_at
                    ) VALUES (?, ?, ?, 'RUNNING', 'SYNC', ?, ?, ?, ?, 0, 0, 0, 0, ?, ?)
                    """, id, owner, type, destId, policy.name(), idem, total, ts, ts);
            return id;
        } catch (DataIntegrityViolationException ex) {
            if (idem != null) return null;
            throw ex;
        }
    }

    private void recordSyncItem(UUID opId, int seq, OperationTarget t, String srcName, String state, UUID resId, String resName, String code, String msg) {
        String safeMsg = msg != null && msg.length() > 300 ? msg.substring(0, 300) : msg;
        jdbcTemplate.update("""
                INSERT INTO bulk_operation_items (
                    item_id, operation_id, seq_no, entry_type, source_id, source_name,
                    item_state, result_id, result_name, error_code, error_message,
                    fencing_token, attempts, max_attempts, next_run_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 1, 3, ?, ?)
                """, UUID.randomUUID(), opId, seq, t.entryType().name(), t.id(), srcName,
                state, resId, resName, code, safeMsg, Timestamp.from(nowMicros()), Timestamp.from(nowMicros()));
    }

    private void finishSyncOperation(UUID opId, int completed, int skipped, int failed) {
        String state = failed == 0 ? "COMPLETED" : (completed > 0 || skipped > 0 ? "PARTIALLY_COMPLETED" : "FAILED");
        Timestamp ts = Timestamp.from(nowMicros());
        jdbcTemplate.update("""
                UPDATE bulk_operations
                SET operation_state = ?, completed_items = ?, skipped_items = ?, failed_items = ?,
                    updated_at = ?, completed_at = ?
                WHERE operation_id = ?
                """, state, completed, skipped, failed, ts, ts, opId);
    }

    private boolean isCancelledOrCancelling(UUID opId) {
        String st = jdbcTemplate.queryForObject("SELECT operation_state FROM bulk_operations WHERE operation_id = ?", String.class, opId);
        return "CANCELLED".equals(st) || "CANCELLING".equals(st);
    }

    private OperationResultDto findByIdempotency(UUID owner, String idem) {
        if (idem == null) return null;
        List<UUID> ids = jdbcTemplate.query(
                "SELECT operation_id FROM bulk_operations WHERE owner_user_id = ? AND idempotency_key = ?",
                (rs, i) -> rs.getObject(1, UUID.class), owner, idem);
        return ids.isEmpty() ? null : getOperation(owner, ids.get(0));
    }

    private void validateTargets(List<OperationTarget> items) {
        if (items == null || items.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "empty-selection",
                    "Empty Selection", "Select at least one file or folder.", "EMPTY_SELECTION");
        }
        if (items.size() > bulkProperties.maxItems()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "bulk-limit-exceeded",
                    "Too Many Items", "Select at most " + bulkProperties.maxItems() + " items per operation.", "BULK_LIMIT_EXCEEDED");
        }
    }

    private static ApiException expandedLimitExceeded(int limit) {
        return new ApiException(HttpStatus.BAD_REQUEST, "bulk-expanded-limit-exceeded",
                "Operation Too Large",
                "The selected folders contain more than " + limit + " items. Select smaller subfolders instead.",
                "BULK_EXPANDED_LIMIT_EXCEEDED");
    }

    private static ConflictPolicy parseConflictPolicy(String raw) {
        if (raw == null || raw.isBlank()) return ConflictPolicy.KEEP_BOTH;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "SKIP" -> ConflictPolicy.SKIP;
            case "REPLACE" -> ConflictPolicy.REPLACE;
            default -> ConflictPolicy.KEEP_BOTH;
        };
    }

    private static String normalizeIdempotency(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String t = raw.trim();
        return t.length() > 128 ? t.substring(0, 128) : t;
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
