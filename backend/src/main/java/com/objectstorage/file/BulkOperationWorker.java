package com.objectstorage.file;

import com.objectstorage.file.FileOperationsService.ConflictPolicy;
import com.objectstorage.file.FileOperationsService.EntryType;
import com.objectstorage.quota.QuotaService;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.PutReceipt;
import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Durable asynchronous bulk-operation processor backed by PostgreSQL {@code background_jobs},
 * {@code bulk_operations}, and {@code bulk_operation_items}.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>{@code FOR UPDATE SKIP LOCKED} job & item claiming with expiring leases and monotonic fencing tokens.</li>
 *   <li>External S3 {@code CopyObject} / {@code HeadObject} executes strictly outside DB transactions.</li>
 *   <li>Crash recovery between S3 copy and DB finalization via persisted {@code pending_*} columns
 *       (checks {@code headObject} on retry so duplicate physical objects are never created).</li>
 *   <li>Race-safe cancellation and live account status/approval revalidation before committing each item.</li>
 *   <li>Bounded batches with exponential backoff and scale-to-zero support via {@link #processOwnedOperationBatch}.</li>
 * </ul>
 */
@Component
@EnableConfigurationProperties(BulkOperationProperties.class)
public class BulkOperationWorker {

    private static final Logger log = LoggerFactory.getLogger(BulkOperationWorker.class);

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate tx;
    private final FileOperationsService ops;
    private final QuotaService quotaService;
    private final FileLifecycleService fileLifecycleService;
    private final ObjectProvider<ObjectStoragePort> storagePortProvider;
    private final BulkOperationProperties properties;
    private final Clock clock;

    public BulkOperationWorker(JdbcTemplate jdbcTemplate,
                               PlatformTransactionManager txManager,
                               FileOperationsService ops,
                               QuotaService quotaService,
                               FileLifecycleService fileLifecycleService,
                               ObjectProvider<ObjectStoragePort> storagePortProvider,
                               BulkOperationProperties properties,
                               Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.tx = new TransactionTemplate(Objects.requireNonNull(txManager));
        this.ops = Objects.requireNonNull(ops);
        this.quotaService = Objects.requireNonNull(quotaService);
        this.fileLifecycleService = Objects.requireNonNull(fileLifecycleService);
        this.storagePortProvider = Objects.requireNonNull(storagePortProvider);
        this.properties = Objects.requireNonNull(properties);
        this.clock = Objects.requireNonNull(clock);
    }

    public record BulkRunSummary(
            int jobLeasesRecovered,
            int itemLeasesRecovered,
            int itemsExhausted,
            int jobsClaimed,
            int itemsProcessed,
            int itemsCompleted,
            int itemsSkipped,
            int itemsFailed,
            int itemsCancelled
    ) {
    }

    @Scheduled(fixedDelayString = "${app.bulk.poll-interval-ms:2000}", initialDelay = 3_000)
    public void scheduledPoll() {
        if (!properties.workerEnabled()) {
            return;
        }
        try {
            runBatch();
        } catch (RuntimeException ex) {
            log.warn("Bulk operation scheduled poll failed (ex={})", ex.getClass().getSimpleName());
        }
    }

    /**
     * Executes one bounded maintenance/worker sweep across due {@code BULK_OPERATION} jobs.
     */
    public BulkRunSummary runBatch() {
        int jobRec = recoverExpiredJobLeases();
        int[] itemRec = recoverExpiredItemLeases();
        ClaimedJob job = claimNextJob(null);
        if (job == null) {
            return new BulkRunSummary(jobRec, itemRec[0], itemRec[1], 0, 0, 0, 0, 0, 0);
        }
        int[] stats = executeOperationSlice(job);
        return new BulkRunSummary(
                jobRec, itemRec[0], itemRec[1], 1,
                stats[0], stats[1], stats[2], stats[3], stats[4]);
    }

    /**
     * Executes at most one bounded batch strictly for an owned operation (cloud scale-to-zero support).
     */
    public BulkRunSummary processOwnedOperationBatch(UUID ownerUserId, UUID operationId) {
        int jobRec = recoverExpiredJobLeases();
        int[] itemRec = recoverExpiredItemLeases();
        Boolean owned = jdbcTemplate.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM bulk_operations WHERE operation_id = ? AND owner_user_id = ?)",
                Boolean.class, operationId, ownerUserId);
        if (!Boolean.TRUE.equals(owned)) {
            return new BulkRunSummary(jobRec, itemRec[0], itemRec[1], 0, 0, 0, 0, 0, 0);
        }
        ClaimedJob job = claimNextJob(operationId);
        if (job == null) {
            // Also check if operation is CANCELLING with zero claimed items so it settles promptly.
            settleOperationIfDone(operationId);
            return new BulkRunSummary(jobRec, itemRec[0], itemRec[1], 0, 0, 0, 0, 0, 0);
        }
        int[] stats = executeOperationSlice(job);
        return new BulkRunSummary(
                jobRec, itemRec[0], itemRec[1], 1,
                stats[0], stats[1], stats[2], stats[3], stats[4]);
    }

    /**
     * Recovers expired {@code BULK_OPERATION} leases in {@code background_jobs}.
     */
    public int recoverExpiredJobLeases() {
        return Objects.requireNonNullElse(tx.execute(s -> {
            Instant now = nowMicros();
            Timestamp ts = Timestamp.from(now);
            int requeued = jdbcTemplate.update("""
                    UPDATE background_jobs
                    SET job_state = 'PENDING',
                        lease_expires_at = NULL,
                        fencing_token = fencing_token + 1,
                        next_run_at = ?,
                        last_error = 'LEASE_EXPIRED_RECOVERED',
                        updated_at = ?
                    WHERE job_type = 'BULK_OPERATION'
                      AND job_state = 'CLAIMED'
                      AND lease_expires_at < ?
                      AND attempts < max_attempts
                    """, ts, ts, ts);
            jdbcTemplate.update("""
                    UPDATE background_jobs
                    SET job_state = 'FAILED',
                        lease_expires_at = NULL,
                        fencing_token = fencing_token + 1,
                        last_error = 'LEASE_EXPIRED_EXHAUSTED',
                        updated_at = ?
                    WHERE job_type = 'BULK_OPERATION'
                      AND job_state = 'CLAIMED'
                      AND lease_expires_at < ?
                      AND attempts >= max_attempts
                    """, ts, ts);
            return requeued;
        }), 0);
    }

    /**
     * Recovers expired {@code CLAIMED} item leases in {@code bulk_operation_items}.
     * Preserves {@code pending_*} copy metadata when retrying so crash recovery checks
     * {@code headObject} instead of duplicating objects; cleans up when retries are exhausted.
     */
    public int[] recoverExpiredItemLeases() {
        Instant now = nowMicros();
        Timestamp ts = Timestamp.from(now);
        int requeued = Objects.requireNonNullElse(tx.execute(s -> jdbcTemplate.update("""
                UPDATE bulk_operation_items
                SET item_state = 'PENDING',
                    lease_expires_at = NULL,
                    fencing_token = fencing_token + 1,
                    next_run_at = ?,
                    error_code = 'LEASE_EXPIRED_RECOVERED',
                    updated_at = ?
                WHERE item_state = 'CLAIMED'
                  AND lease_expires_at < ?
                  AND attempts < max_attempts
                """, ts, ts, ts)), 0);

        // Exhausted claimed items must clean up any pending destination copy before marking FAILED.
        List<Map<String, Object>> exhaustedRows = jdbcTemplate.queryForList("""
                SELECT i.item_id, i.operation_id, i.fencing_token, o.owner_user_id,
                       i.pending_is_replace, i.pending_file_id, i.pending_version_id, i.pending_reservation_id
                FROM bulk_operation_items i
                JOIN bulk_operations o ON o.operation_id = i.operation_id
                WHERE i.item_state = 'CLAIMED'
                  AND i.lease_expires_at < ?
                  AND i.attempts >= i.max_attempts
                ORDER BY i.lease_expires_at ASC
                LIMIT 50
                """, ts);

        int exhausted = 0;
        for (Map<String, Object> r : exhaustedRows) {
            UUID itemId = (UUID) r.get("item_id");
            UUID opId = (UUID) r.get("operation_id");
            long token = ((Number) r.get("fencing_token")).longValue();
            UUID ownerId = (UUID) r.get("owner_user_id");
            UUID pendingVerId = (UUID) r.get("pending_version_id");
            UUID pendingFileId = (UUID) r.get("pending_file_id");
            UUID pendingResId = (UUID) r.get("pending_reservation_id");
            boolean isReplace = Boolean.TRUE.equals(r.get("pending_is_replace"));

            Integer updated = tx.execute(s -> {
                int n = jdbcTemplate.update("""
                        UPDATE bulk_operation_items
                        SET item_state = 'FAILED',
                            lease_expires_at = NULL,
                            fencing_token = fencing_token + 1,
                            error_code = 'LEASE_EXPIRED_EXHAUSTED',
                            error_message = 'Worker lease expired after maximum retry attempts.',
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
                        WHERE item_id = ? AND item_state = 'CLAIMED' AND fencing_token = ?
                        """, ts, itemId, token);
                if (n == 1 && pendingVerId != null && pendingResId != null) {
                    if (isReplace) {
                        fileLifecycleService.markReplacementVersionFailed(
                                ownerId, pendingFileId, pendingVerId, true, "BULK_LEASE_EXHAUSTED");
                    } else {
                        fileLifecycleService.markUploadFailed(
                                ownerId, pendingFileId, pendingVerId, true, "BULK_LEASE_EXHAUSTED");
                    }
                    quotaService.holdRestoreReservationAsPendingCleanup(ownerId, pendingResId, pendingVerId);
                }
                return n;
            });
            if (updated != null && updated == 1) {
                exhausted++;
                settleOperationIfDone(opId);
            }
        }
        return new int[]{requeued, exhausted};
    }

    private record ClaimedJob(UUID jobId, UUID operationId, long jobFencingToken) {}

    private ClaimedJob claimNextJob(UUID specificOperationId) {
        return tx.execute(s -> {
            Instant now = nowMicros();
            Timestamp nowTs = Timestamp.from(now);
            Timestamp leaseTs = Timestamp.from(now.plusSeconds(properties.leaseDurationSeconds()));

            List<UUID> jobIds;
            if (specificOperationId != null) {
                jobIds = jdbcTemplate.query("""
                        SELECT job_id FROM background_jobs
                        WHERE job_type = 'BULK_OPERATION'
                          AND target_type = 'BULK_OPERATION'
                          AND target_id = ?
                          AND job_state = 'PENDING'
                          AND next_run_at <= ?
                          AND attempts < max_attempts
                        ORDER BY next_run_at ASC, job_id ASC
                        LIMIT 1
                        FOR UPDATE SKIP LOCKED
                        """, (rs, i) -> rs.getObject(1, UUID.class), specificOperationId, nowTs);
            } else {
                jobIds = jdbcTemplate.query("""
                        SELECT job_id FROM background_jobs
                        WHERE job_type = 'BULK_OPERATION'
                          AND target_type = 'BULK_OPERATION'
                          AND job_state = 'PENDING'
                          AND next_run_at <= ?
                          AND attempts < max_attempts
                        ORDER BY next_run_at ASC, job_id ASC
                        LIMIT 1
                        FOR UPDATE SKIP LOCKED
                        """, (rs, i) -> rs.getObject(1, UUID.class), nowTs);
            }
            if (jobIds.isEmpty()) return null;
            UUID jobId = jobIds.get(0);

            // Reset attempts on orchestration job claim so multi-batch operations never hit max_attempts=3.
            // Individual item failures enforce item.max_attempts strictly.
            var row = jdbcTemplate.queryForMap("""
                    UPDATE background_jobs
                    SET job_state = 'CLAIMED',
                        fencing_token = fencing_token + 1,
                        lease_expires_at = ?,
                        updated_at = ?
                    WHERE job_id = ?
                    RETURNING job_id, target_id, fencing_token
                    """, leaseTs, nowTs, jobId);

            return new ClaimedJob(
                    (UUID) row.get("job_id"),
                    (UUID) row.get("target_id"),
                    ((Number) row.get("fencing_token")).longValue());
        });
    }

    private int[] executeOperationSlice(ClaimedJob job) {
        UUID opId = job.operationId();
        Map<String, Object> op = loadOperation(opId);
        if (op == null) {
            markJobSucceeded(job);
            return new int[]{0, 0, 0, 0, 0};
        }

        UUID ownerUserId = (UUID) op.get("owner_user_id");
        String opType = (String) op.get("operation_type");
        String opState = (String) op.get("operation_state");
        UUID rootDestFolderId = (UUID) op.get("destination_folder_id");
        ConflictPolicy policy = parsePolicy((String) op.get("conflict_policy"));

        // Account availability check (suspension or pending deletion / purge stops execution cleanly).
        if (!isAccountActiveAndApproved(ownerUserId)) {
            int cancelledNow = cancelOperationForUnavailableAccount(opId, ownerUserId, "ACCOUNT_UNAVAILABLE");
            markJobSucceeded(job);
            return new int[]{cancelledNow, 0, 0, 0, cancelledNow};
        }

        if ("CANCELLING".equals(opState) || "CANCELLED".equals(opState)) {
            int cancelledNow = cancelRemainingPendingItems(opId, ownerUserId, "OPERATION_CANCELLED");
            settleOperationIfDone(opId);
            markJobSucceeded(job);
            return new int[]{cancelledNow, 0, 0, 0, cancelledNow};
        }

        // Transition QUEUED -> RUNNING.
        if ("QUEUED".equals(opState)) {
            jdbcTemplate.update("""
                    UPDATE bulk_operations
                    SET operation_state = 'RUNNING', updated_at = ?
                    WHERE operation_id = ? AND operation_state = 'QUEUED'
                    """, Timestamp.from(nowMicros()), opId);
        }

        int processed = 0, completed = 0, skipped = 0, failed = 0, cancelled = 0;

        for (int i = 0; i < properties.batchSize(); i++) {
            // Re-check cancellation & account status between items.
            if (!isAccountActiveAndApproved(ownerUserId)) {
                cancelled += cancelOperationForUnavailableAccount(opId, ownerUserId, "ACCOUNT_UNAVAILABLE");
                break;
            }
            String curState = currentOperationState(opId);
            if ("CANCELLING".equals(curState) || "CANCELLED".equals(curState)) {
                cancelled += cancelRemainingPendingItems(opId, ownerUserId, "OPERATION_CANCELLED");
                break;
            }

            ClaimedItem item = claimNextItem(opId);
            if (item == null) {
                break;
            }
            processed++;

            // If item depends on a parent folder item, check parent's outcome first.
            UUID effectiveDestFolderId = rootDestFolderId;
            if (item.dependsOnItemId() != null) {
                Map<String, Object> dep = jdbcTemplate.queryForMap(
                        "SELECT item_state, result_id FROM bulk_operation_items WHERE item_id = ?",
                        item.dependsOnItemId());
                String depState = (String) dep.get("item_state");
                if (!"COMPLETED".equals(depState)) {
                    String skipCode = "CANCELLED".equals(depState) ? "CANCELLED" : "PARENT_NOT_COPIED";
                    String skipState = "CANCELLED".equals(depState) ? "CANCELLED" : "SKIPPED";
                    finishItem(item, skipState, null, null, null, skipCode,
                            "Skipped because parent folder was not created (" + depState + ").");
                    if ("CANCELLED".equals(skipState)) cancelled++;
                    else skipped++;
                    continue;
                }
                effectiveDestFolderId = (UUID) dep.get("result_id");
            }

            try {
                ItemOutcome out = executeSingleItem(ownerUserId, opType, item, effectiveDestFolderId, policy);
                if ("RETRY".equals(out.state())) {
                    scheduleItemRetry(item, out.code(), out.message());
                } else {
                    finishItem(item, out.state(), out.sourceName(), out.resultId(), out.resultName(), out.code(), out.message());
                    switch (out.state()) {
                        case "COMPLETED" -> completed++;
                        case "SKIPPED" -> skipped++;
                        case "CANCELLED" -> cancelled++;
                        default -> failed++;
                    }
                }
            } catch (RuntimeException ex) {
                log.warn("Bulk item execution error (opId={}, itemId={}, ex={})",
                        opId, item.itemId(), ex.getClass().getSimpleName());
                if (item.attempts() < item.maxAttempts()) {
                    scheduleItemRetry(item, "EXECUTION_ERROR", "Temporary error; will retry.");
                } else {
                    cleanupItemPendingCopy(ownerUserId, item, true, "BULK_ITEM_FAILED");
                    finishItem(item, "FAILED", item.sourceName(), null, null, "EXECUTION_ERROR", "Item failed after retries.");
                    failed++;
                }
            }
        }

        // Refresh counts and either finish operation or reschedule next bounded batch.
        boolean done = settleOperationIfDone(opId);
        if (done) {
            markJobSucceeded(job);
        } else {
            Timestamp nextRun = findEarliestPendingItemTime(opId);
            rescheduleJob(job, nextRun);
        }
        return new int[]{processed, completed, skipped, failed, cancelled};
    }

    private record ClaimedItem(
            UUID itemId,
            UUID operationId,
            EntryType entryType,
            UUID sourceId,
            String sourceName,
            UUID dependsOnItemId,
            UUID targetFolderId,
            long fencingToken,
            int attempts,
            int maxAttempts,
            UUID pendingFileId,
            UUID pendingVersionId,
            String pendingObjectKey,
            UUID pendingReservationId,
            boolean pendingIsReplace,
            UUID pendingExpectedActiveVersionId,
            Long pendingExpectedLockVersion,
            String pendingSha256Hex,
            Long pendingSizeBytes
    ) {}

    private record ItemOutcome(String state, String sourceName, UUID resultId, String resultName, String code, String message) {
        static ItemOutcome from(FileOperationsService.OperationOutcomeInternal o) {
            return new ItemOutcome(o.state(), o.sourceName(), o.resultId(), o.resultName(), o.code(), o.message());
        }
        static ItemOutcome retry(String code, String msg) {
            return new ItemOutcome("RETRY", null, null, null, code, msg);
        }
        static ItemOutcome cancelled(String src) {
            return new ItemOutcome("CANCELLED", src, null, null, "CANCELLED", "Operation cancelled.");
        }
    }

    private ClaimedItem claimNextItem(UUID opId) {
        return tx.execute(s -> {
            Instant now = nowMicros();
            Timestamp nowTs = Timestamp.from(now);
            Timestamp leaseTs = Timestamp.from(now.plusSeconds(properties.leaseDurationSeconds()));

            // Only claim PENDING items whose dependency (if any) is already terminal.
            List<UUID> ids = jdbcTemplate.query("""
                    SELECT i.item_id
                    FROM bulk_operation_items i
                    LEFT JOIN bulk_operation_items dep ON dep.item_id = i.depends_on_item_id
                    WHERE i.operation_id = ?
                      AND i.item_state = 'PENDING'
                      AND i.next_run_at <= ?
                      AND i.attempts < i.max_attempts
                      AND (i.depends_on_item_id IS NULL OR dep.item_state IN ('COMPLETED', 'FAILED', 'SKIPPED', 'CANCELLED'))
                    ORDER BY i.seq_no ASC, i.item_id ASC
                    LIMIT 1
                    FOR UPDATE OF i SKIP LOCKED
                    """, (rs, i) -> rs.getObject(1, UUID.class), opId, nowTs);
            if (ids.isEmpty()) return null;
            UUID itemId = ids.get(0);

            var r = jdbcTemplate.queryForMap("""
                    UPDATE bulk_operation_items
                    SET item_state = 'CLAIMED',
                        fencing_token = fencing_token + 1,
                        lease_expires_at = ?,
                        attempts = attempts + 1,
                        updated_at = ?
                    WHERE item_id = ?
                    RETURNING item_id, operation_id, entry_type, source_id, source_name,
                              depends_on_item_id, target_folder_id, fencing_token, attempts, max_attempts,
                              pending_file_id, pending_version_id, pending_object_key, pending_reservation_id,
                              pending_is_replace, pending_expected_active_version_id, pending_expected_lock_version,
                              pending_sha256_hex, pending_size_bytes
                    """, leaseTs, nowTs, itemId);

            return new ClaimedItem(
                    (UUID) r.get("item_id"),
                    (UUID) r.get("operation_id"),
                    EntryType.valueOf((String) r.get("entry_type")),
                    (UUID) r.get("source_id"),
                    (String) r.get("source_name"),
                    (UUID) r.get("depends_on_item_id"),
                    (UUID) r.get("target_folder_id"),
                    ((Number) r.get("fencing_token")).longValue(),
                    ((Number) r.get("attempts")).intValue(),
                    ((Number) r.get("max_attempts")).intValue(),
                    (UUID) r.get("pending_file_id"),
                    (UUID) r.get("pending_version_id"),
                    (String) r.get("pending_object_key"),
                    (UUID) r.get("pending_reservation_id"),
                    Boolean.TRUE.equals(r.get("pending_is_replace")),
                    (UUID) r.get("pending_expected_active_version_id"),
                    r.get("pending_expected_lock_version") != null ? ((Number) r.get("pending_expected_lock_version")).longValue() : null,
                    (String) r.get("pending_sha256_hex"),
                    r.get("pending_size_bytes") != null ? ((Number) r.get("pending_size_bytes")).longValue() : null);
        });
    }

    private ItemOutcome executeSingleItem(UUID ownerUserId,
                                          String opType,
                                          ClaimedItem item,
                                          UUID effectiveDestFolderId,
                                          ConflictPolicy policy) {
        return switch (opType) {
            case "MOVE" -> ItemOutcome.from(ops.executeMoveItem(ownerUserId, item.entryType(), item.sourceId(), effectiveDestFolderId, policy));
            case "DELETE" -> ItemOutcome.from(ops.executeSoftDeleteItem(ownerUserId, item.entryType(), item.sourceId()));
            case "RESTORE" -> ItemOutcome.from(ops.executeRestoreItem(ownerUserId, item.entryType(), item.sourceId()));
            case "COPY" -> {
                if (item.entryType() == EntryType.FOLDER) {
                    // For nested folders inside an async copy, use KEEP_BOTH (never destructively replace folders).
                    ConflictPolicy folderPolicy = (policy == ConflictPolicy.REPLACE) ? ConflictPolicy.KEEP_BOTH : policy;
                    // For child folders of a copied root folder, preserve exact name inside the brand-new parent folder.
                    yield ItemOutcome.from(ops.executeCreateCopiedFolder(ownerUserId, item.sourceId(), effectiveDestFolderId,
                            item.dependsOnItemId() == null ? folderPolicy : ConflictPolicy.KEEP_BOTH));
                }
                yield executeDurableCopyFileItem(ownerUserId, item, effectiveDestFolderId, policy);
            }
            default -> new ItemOutcome("FAILED", item.sourceName(), null, null, "UNSUPPORTED_OP", "Unsupported operation type.");
        };
    }

    /**
     * Crash-safe 3-phase file copy bound to {@code bulk_operation_items.pending_*} columns.
     * On retry after a crash between S3 CopyObject and DB finalization, checks {@code headObject}
     * first so zero duplicate physical objects are ever written!
     */
    private ItemOutcome executeDurableCopyFileItem(UUID ownerUserId,
                                                   ClaimedItem item,
                                                   UUID destFolderId,
                                                   ConflictPolicy policy) {
        ObjectStoragePort storage = storagePortProvider.getIfAvailable();
        if (storage == null) {
            return retryOrFail(ownerUserId, item, false, "STORAGE_UNAVAILABLE", "Object storage unavailable.");
        }

        // Source metadata lookup (ensures source still exists, active, and scan-clean).
        var srcOpt = ops.loadCopyableSourceFile(ownerUserId, item.sourceId());
        if (srcOpt == null) {
            cleanupItemPendingCopy(ownerUserId, item, true, "SOURCE_UNAVAILABLE");
            return new ItemOutcome("FAILED", item.sourceName(), null, null, "SOURCE_UNAVAILABLE",
                    "File is unavailable, deleted, or not scan-clean.");
        }

        ConflictPolicy effectivePolicy = item.dependsOnItemId() != null ? ConflictPolicy.KEEP_BOTH : policy;
        UUID pendingFileId = item.pendingFileId();
        UUID pendingVersionId = item.pendingVersionId();
        String pendingKey = item.pendingObjectKey();
        UUID pendingResId = item.pendingReservationId();
        boolean isReplace = item.pendingIsReplace();
        UUID expectedActiveVerId = item.pendingExpectedActiveVersionId();
        long expectedLockVer = item.pendingExpectedLockVersion() != null ? item.pendingExpectedLockVersion() : 0L;
        String targetName = item.sourceName();
        long sizeBytes = item.pendingSizeBytes() != null ? item.pendingSizeBytes() : srcOpt.sizeBytes();
        String sha256 = item.pendingSha256Hex() != null ? item.pendingSha256Hex() : srcOpt.sha256Hex();

        // Phase 1 (Tx #1): Prepare pending destination metadata + quota reservation if not already persisted.
        if (pendingKey == null || pendingVersionId == null || pendingResId == null) {
            var prep = ops.prepareCopyFileAndPersistOnItem(
                    ownerUserId, item.itemId(), item.fencingToken(), srcOpt, destFolderId, effectivePolicy);
            if (prep.abortedForCancel()) {
                return ItemOutcome.cancelled(srcOpt.displayName());
            }
            if (prep.skipped()) {
                return new ItemOutcome("SKIPPED", srcOpt.displayName(), null, srcOpt.displayName(),
                        "NAME_CONFLICT_SKIPPED", "Skipped due to existing name.");
            }
            if (prep.failedCode() != null) {
                return new ItemOutcome("FAILED", srcOpt.displayName(), null, null, prep.failedCode(), prep.failedMessage());
            }
            pendingFileId = prep.targetFileId();
            pendingVersionId = prep.targetVersionId();
            pendingKey = prep.dstKey();
            pendingResId = prep.reservationId();
            isReplace = prep.isReplace();
            expectedActiveVerId = prep.existingActiveVersionId();
            expectedLockVer = prep.existingLockVersion();
            targetName = prep.targetName();
            sizeBytes = srcOpt.sizeBytes();
            sha256 = srcOpt.sha256Hex();
        }

        // Phase 2 (strictly OUTSIDE any DB transaction):
        // Crash recovery check — if object ALREADY exists in storage with exact expected size, skip CopyObject!
        boolean objectAlreadyCopied = false;
        String providerVerId = null;
        if (item.pendingObjectKey() != null) {
            var head = storage.headObject(pendingKey);
            if (head.isSuccess() && head.value() != null && head.value().sizeBytes() == sizeBytes) {
                objectAlreadyCopied = true;
                log.info("Recovered already-copied S3 object without re-copying (itemId={})", item.itemId());
            }
        }

        if (!objectAlreadyCopied) {
            StorageResult<PutReceipt> copyRes;
            try {
                copyRes = storage.copyObject(srcOpt.objectKey(), pendingKey);
            } catch (RuntimeException ex) {
                return handleCopyIoFailure(ownerUserId, item, isReplace, pendingFileId, pendingVersionId, pendingResId,
                        "COPY_RUNTIME_ERROR", "Object copy encountered a runtime error.");
            }
            if (!copyRes.isSuccess()) {
                return handleCopyIoFailure(ownerUserId, item, isReplace, pendingFileId, pendingVersionId, pendingResId,
                        "COPY_" + copyRes.outcome().name(), "Object copy failed.");
            }
            providerVerId = copyRes.value() != null ? copyRes.value().versionId() : null;
        }

        // Phase 3 (Tx #2, fenced): Verify cancellation & account status did NOT win the race before committing!
        final UUID fFileId = pendingFileId;
        final UUID fVerId = pendingVersionId;
        final UUID fResId = pendingResId;
        final boolean fReplace = isReplace;
        final UUID fExpActiveVer = expectedActiveVerId;
        final long fExpLockVer = expectedLockVer;
        final String fTargetName = targetName;
        final String fSha = sha256;
        final String fProviderVer = providerVerId;

        return Objects.requireNonNullElse(tx.execute(s -> {
            // Re-lock operation & item to close cancellation / suspension races atomically.
            List<String> opStates = jdbcTemplate.query(
                    "SELECT operation_state FROM bulk_operations WHERE operation_id = ? FOR SHARE",
                    (rs, i) -> rs.getString(1), item.operationId());
            boolean cancelled = opStates.isEmpty() || "CANCELLING".equals(opStates.get(0)) || "CANCELLED".equals(opStates.get(0));
            boolean accountBad = !isAccountActiveAndApproved(ownerUserId);

            if (cancelled || accountBad) {
                cleanupCopyPendingInTx(ownerUserId, fReplace, fFileId, fVerId, fResId, true,
                        cancelled ? "BULK_CANCELLED_MID_COPY" : "ACCOUNT_UNAVAILABLE_MID_COPY");
                clearItemPendingInTx(item.itemId());
                return new ItemOutcome(
                        "CANCELLED", srcOpt.displayName(), null, null,
                        cancelled ? "CANCELLED" : "ACCOUNT_UNAVAILABLE",
                        cancelled ? "Operation cancelled before commit; copy cleaned up." : "Account unavailable; copy cleaned up.");
            }

            // Fencing check: stale worker must NOT finalize!
            Integer stillOwned = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM bulk_operation_items
                    WHERE item_id = ? AND item_state = 'CLAIMED' AND fencing_token = ?
                    """, Integer.class, item.itemId(), item.fencingToken());
            if (stillOwned == null || stillOwned != 1) {
                return new ItemOutcome("SKIPPED", srcOpt.displayName(), null, null, "FENCE_LOST", "Lease superseded.");
            }

            if (fReplace) {
                var act = fileLifecycleService.activateReplacementVersion(
                        ownerUserId, fFileId, fVerId, fSha, fExpActiveVer, fExpLockVer);
                fileLifecycleService.recordProviderVersionId(ownerUserId, fVerId, fProviderVer);
                ops.markCopiedScanState(ownerUserId, fVerId);
                quotaService.convertRestoreReservationAndReplaceActive(
                        ownerUserId, fResId, fVerId, act.previousActiveBytes());
                if (act.prunedBytes() > 0L) {
                    quotaService.moveHistoricalToPendingCleanup(ownerUserId, act.prunedBytes());
                }
            } else {
                fileLifecycleService.finalizeSimpleUpload(ownerUserId, fFileId, fVerId, fSha);
                fileLifecycleService.recordProviderVersionId(ownerUserId, fVerId, fProviderVer);
                ops.markCopiedScanState(ownerUserId, fVerId);
                quotaService.convertRestoreReservationToActive(ownerUserId, fResId, fVerId);
            }
            clearItemPendingInTx(item.itemId());
            return new ItemOutcome("COMPLETED", srcOpt.displayName(), fFileId, fTargetName, null, null);
        }), new ItemOutcome("FAILED", srcOpt.displayName(), null, null, "FINALIZE_NULL", "Finalization failed."));
    }

    private ItemOutcome handleCopyIoFailure(UUID ownerUserId,
                                            ClaimedItem item,
                                            boolean isReplace,
                                            UUID pendingFileId,
                                            UUID pendingVersionId,
                                            UUID pendingResId,
                                            String code,
                                            String msg) {
        if (item.attempts() < item.maxAttempts()) {
            // Keep pending_* intact so retry reuses the exact same object key (zero duplicate objects).
            return ItemOutcome.retry(code, msg);
        }
        // Retries exhausted: clean up potential partial object via OBJECT_CLEANUP & hold/release quota safely.
        tx.executeWithoutResult(s -> {
            cleanupCopyPendingInTx(ownerUserId, isReplace, pendingFileId, pendingVersionId, pendingResId, true, code);
            clearItemPendingInTx(item.itemId());
        });
        return new ItemOutcome("FAILED", item.sourceName(), null, null, code, msg);
    }

    private ItemOutcome retryOrFail(UUID ownerUserId, ClaimedItem item, boolean maybeWritten, String code, String msg) {
        if (item.attempts() < item.maxAttempts()) {
            return ItemOutcome.retry(code, msg);
        }
        cleanupItemPendingCopy(ownerUserId, item, maybeWritten, code);
        return new ItemOutcome("FAILED", item.sourceName(), null, null, code, msg);
    }

    private void cleanupItemPendingCopy(UUID ownerUserId, ClaimedItem item, boolean maybeWritten, String reason) {
        if (item.pendingVersionId() == null || item.pendingReservationId() == null) return;
        tx.executeWithoutResult(s -> {
            cleanupCopyPendingInTx(ownerUserId, item.pendingIsReplace(), item.pendingFileId(),
                    item.pendingVersionId(), item.pendingReservationId(), maybeWritten, reason);
            clearItemPendingInTx(item.itemId());
        });
    }

    private void cleanupCopyPendingInTx(UUID ownerUserId,
                                        boolean isReplace,
                                        UUID fileId,
                                        UUID versionId,
                                        UUID reservationId,
                                        boolean maybeWritten,
                                        String reason) {
        if (isReplace) {
            fileLifecycleService.markReplacementVersionFailed(ownerUserId, fileId, versionId, maybeWritten, reason);
        } else {
            fileLifecycleService.markUploadFailed(ownerUserId, fileId, versionId, maybeWritten, reason);
        }
        if (maybeWritten) {
            quotaService.holdRestoreReservationAsPendingCleanup(ownerUserId, reservationId, versionId);
        } else {
            quotaService.releaseRestoreReservationIfHeld(ownerUserId, reservationId);
        }
    }

    private void clearItemPendingInTx(UUID itemId) {
        jdbcTemplate.update("""
                UPDATE bulk_operation_items
                SET pending_file_id = NULL,
                    pending_version_id = NULL,
                    pending_object_key = NULL,
                    pending_reservation_id = NULL,
                    pending_is_replace = FALSE,
                    pending_expected_active_version_id = NULL,
                    pending_expected_lock_version = NULL,
                    pending_sha256_hex = NULL,
                    pending_size_bytes = NULL
                WHERE item_id = ?
                """, itemId);
    }

    private void finishItem(ClaimedItem item, String state, String srcName, UUID resId, String resName, String code, String msg) {
        String safeMsg = msg != null && msg.length() > 300 ? msg.substring(0, 300) : msg;
        jdbcTemplate.update("""
                UPDATE bulk_operation_items
                SET item_state = ?,
                    source_name = COALESCE(?, source_name),
                    result_id = ?,
                    result_name = ?,
                    error_code = ?,
                    error_message = ?,
                    lease_expires_at = NULL,
                    updated_at = ?
                WHERE item_id = ? AND item_state = 'CLAIMED' AND fencing_token = ?
                """, state, srcName, resId, resName, code, safeMsg,
                Timestamp.from(nowMicros()), item.itemId(), item.fencingToken());
    }

    private void scheduleItemRetry(ClaimedItem item, String code, String msg) {
        long backoffSec = Math.min(
                properties.maxBackoffSeconds(),
                properties.baseBackoffSeconds() * (1L << Math.min(item.attempts(), 10)));
        Instant now = nowMicros();
        Timestamp nextRun = Timestamp.from(now.plusSeconds(backoffSec));
        String safeMsg = msg != null && msg.length() > 300 ? msg.substring(0, 300) : msg;
        jdbcTemplate.update("""
                UPDATE bulk_operation_items
                SET item_state = 'PENDING',
                    lease_expires_at = NULL,
                    next_run_at = ?,
                    error_code = ?,
                    error_message = ?,
                    updated_at = ?
                WHERE item_id = ? AND item_state = 'CLAIMED' AND fencing_token = ?
                """, nextRun, code, safeMsg, Timestamp.from(now), item.itemId(), item.fencingToken());
    }

    private int cancelOperationForUnavailableAccount(UUID opId, UUID ownerUserId, String reason) {
        int cancelled = cancelRemainingPendingItems(opId, ownerUserId, reason);
        jdbcTemplate.update("""
                UPDATE bulk_operations
                SET operation_state = 'CANCELLING', error_summary = ?, updated_at = ?
                WHERE operation_id = ? AND operation_state IN ('QUEUED', 'RUNNING')
                """, "Operation stopped because account is unavailable.", Timestamp.from(nowMicros()), opId);
        settleOperationIfDone(opId);
        return cancelled;
    }

    private int cancelRemainingPendingItems(UUID opId, UUID ownerUserId, String code) {
        List<Map<String, Object>> pendingWithCopy = jdbcTemplate.queryForList("""
                SELECT item_id, pending_is_replace, pending_file_id, pending_version_id, pending_reservation_id
                FROM bulk_operation_items
                WHERE operation_id = ? AND item_state = 'PENDING' AND pending_version_id IS NOT NULL
                """, opId);

        Timestamp ts = Timestamp.from(nowMicros());
        return Objects.requireNonNullElse(tx.execute(s -> {
            for (Map<String, Object> r : pendingWithCopy) {
                UUID verId = (UUID) r.get("pending_version_id");
                UUID fileId = (UUID) r.get("pending_file_id");
                UUID resId = (UUID) r.get("pending_reservation_id");
                boolean isReplace = Boolean.TRUE.equals(r.get("pending_is_replace"));
                if (verId != null && resId != null) {
                    cleanupCopyPendingInTx(ownerUserId, isReplace, fileId, verId, resId, true, code);
                }
            }
            return jdbcTemplate.update("""
                    UPDATE bulk_operation_items
                    SET item_state = 'CANCELLED',
                        lease_expires_at = NULL,
                        error_code = ?,
                        error_message = 'Operation cancelled before item ran.',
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
                    """, code, ts, opId);
        }), 0);
    }

    /**
     * Recomputes aggregate counts authoritatively from {@code bulk_operation_items} and transitions
     * the operation to its terminal state once zero {@code PENDING}/{@code CLAIMED} items remain.
     *
     * @return {@code true} if the operation is now in a terminal state
     */
    boolean settleOperationIfDone(UUID opId) {
        return Boolean.TRUE.equals(tx.execute(s -> {
            var counts = jdbcTemplate.queryForMap("""
                    SELECT
                        COUNT(*) FILTER (WHERE item_state = 'PENDING')   AS pending_cnt,
                        COUNT(*) FILTER (WHERE item_state = 'CLAIMED')   AS claimed_cnt,
                        COUNT(*) FILTER (WHERE item_state = 'COMPLETED') AS completed_cnt,
                        COUNT(*) FILTER (WHERE item_state = 'SKIPPED')   AS skipped_cnt,
                        COUNT(*) FILTER (WHERE item_state = 'FAILED')    AS failed_cnt,
                        COUNT(*) FILTER (WHERE item_state = 'CANCELLED') AS cancelled_cnt
                    FROM bulk_operation_items
                    WHERE operation_id = ?
                    """, opId);

            int pending = ((Number) counts.get("pending_cnt")).intValue();
            int claimed = ((Number) counts.get("claimed_cnt")).intValue();
            int completed = ((Number) counts.get("completed_cnt")).intValue();
            int skipped = ((Number) counts.get("skipped_cnt")).intValue();
            int failed = ((Number) counts.get("failed_cnt")).intValue();
            int cancelled = ((Number) counts.get("cancelled_cnt")).intValue();
            Timestamp ts = Timestamp.from(nowMicros());

            if (pending > 0 || claimed > 0) {
                jdbcTemplate.update("""
                        UPDATE bulk_operations
                        SET completed_items = ?, skipped_items = ?, failed_items = ?, cancelled_items = ?, updated_at = ?
                        WHERE operation_id = ?
                        """, completed, skipped, failed, cancelled, ts, opId);
                return false;
            }

            String cur = currentOperationState(opId);
            String finalState;
            if ("CANCELLING".equals(cur) || "CANCELLED".equals(cur) || cancelled > 0) {
                finalState = "CANCELLED";
            } else if (failed == 0) {
                finalState = "COMPLETED";
            } else if (completed > 0 || skipped > 0) {
                finalState = "PARTIALLY_COMPLETED";
            } else {
                finalState = "FAILED";
            }

            jdbcTemplate.update("""
                    UPDATE bulk_operations
                    SET operation_state = ?,
                        completed_items = ?, skipped_items = ?, failed_items = ?, cancelled_items = ?,
                        updated_at = ?, completed_at = COALESCE(completed_at, ?)
                    WHERE operation_id = ?
                    """, finalState, completed, skipped, failed, cancelled, ts, ts, opId);
            return true;
        }));
    }

    private Timestamp findEarliestPendingItemTime(UUID opId) {
        Timestamp earliest = jdbcTemplate.queryForObject("""
                SELECT MIN(next_run_at) FROM bulk_operation_items
                WHERE operation_id = ? AND item_state = 'PENDING'
                """, Timestamp.class, opId);
        Instant now = nowMicros();
        if (earliest == null || earliest.toInstant().isBefore(now)) {
            return Timestamp.from(now);
        }
        return earliest;
    }

    private void rescheduleJob(ClaimedJob job, Timestamp nextRunAt) {
        jdbcTemplate.update("""
                UPDATE background_jobs
                SET job_state = 'PENDING',
                    lease_expires_at = NULL,
                    next_run_at = ?,
                    updated_at = ?
                WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = ?
                """, nextRunAt, Timestamp.from(nowMicros()), job.jobId(), job.jobFencingToken());
    }

    private void markJobSucceeded(ClaimedJob job) {
        jdbcTemplate.update("""
                UPDATE background_jobs
                SET job_state = 'SUCCEEDED',
                    lease_expires_at = NULL,
                    last_error = NULL,
                    updated_at = ?
                WHERE job_id = ? AND job_state = 'CLAIMED' AND fencing_token = ?
                """, Timestamp.from(nowMicros()), job.jobId(), job.jobFencingToken());
    }

    private Map<String, Object> loadOperation(UUID opId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT operation_id, owner_user_id, operation_type, operation_state,
                       destination_folder_id, conflict_policy
                FROM bulk_operations WHERE operation_id = ?
                """, opId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private String currentOperationState(UUID opId) {
        List<String> rows = jdbcTemplate.query(
                "SELECT operation_state FROM bulk_operations WHERE operation_id = ?",
                (rs, i) -> rs.getString(1), opId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private boolean isAccountActiveAndApproved(UUID userId) {
        Boolean ok = jdbcTemplate.queryForObject("""
                SELECT EXISTS(
                    SELECT 1 FROM users
                    WHERE user_id = ? AND account_status = 'ACTIVE' AND approval_status = 'APPROVED'
                )
                """, Boolean.class, userId);
        return Boolean.TRUE.equals(ok);
    }

    private static ConflictPolicy parsePolicy(String raw) {
        if (raw == null || raw.isBlank()) return ConflictPolicy.KEEP_BOTH;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "SKIP" -> ConflictPolicy.SKIP;
            case "REPLACE" -> ConflictPolicy.REPLACE;
            default -> ConflictPolicy.KEEP_BOTH;
        };
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
