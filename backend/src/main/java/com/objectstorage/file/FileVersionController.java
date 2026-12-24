package com.objectstorage.file;

import com.objectstorage.activity.ActivityEventType;
import com.objectstorage.activity.ActivityService;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.validation.FilenameSanitizer;
import com.objectstorage.file.FileLifecycleService.FileMetadataDto;
import com.objectstorage.identity.AuthService;
import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.navigation.NavigationService;
import com.objectstorage.navigation.NavigationService.AccessSource;
import com.objectstorage.quota.QuotaService;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.ObjectStreamHandle;
import com.objectstorage.storage.PutReceipt;
import com.objectstorage.storage.StorageOutcome;
import com.objectstorage.storage.StorageResult;
import com.objectstorage.upload.LimitedDigestInputStream;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Owner-scoped file version listing, historical version streaming download, and version restore
 * (always streams bytes to a brand-new immutable object key outside any DB transaction, verifies
 * exact size + SHA-256, and prunes past 5 visible versions safely only after activation).
 *
 * Upload of new versions ({@code POST /api/v1/files/{fileId}/versions}) lives in
 * {@code com.objectstorage.upload.FileUploadController} to keep {@code upload -> file} acyclic.
 */
@RestController
@RequestMapping("/api/v1/files/{fileId}/versions")
class FileVersionController {

    private static final int STREAM_BUFFER_BYTES = 16_384;

    private final FileLifecycleService fileLifecycleService;
    private final QuotaService quotaService;
    private final AuthService authService;
    private final ActivityService activityService;
    private final ObjectProvider<ObjectStoragePort> storagePortProvider;
    private final ObjectProvider<NavigationService> navigationServiceProvider;
    private final TransactionTemplate tx;

    FileVersionController(FileLifecycleService fileLifecycleService,
                          QuotaService quotaService,
                          AuthService authService,
                          ActivityService activityService,
                          ObjectProvider<ObjectStoragePort> storagePortProvider,
                          ObjectProvider<NavigationService> navigationServiceProvider,
                          PlatformTransactionManager transactionManager) {
        this.fileLifecycleService = Objects.requireNonNull(fileLifecycleService);
        this.quotaService = Objects.requireNonNull(quotaService);
        this.authService = Objects.requireNonNull(authService);
        this.activityService = Objects.requireNonNull(activityService);
        this.storagePortProvider = Objects.requireNonNull(storagePortProvider);
        this.navigationServiceProvider = Objects.requireNonNull(navigationServiceProvider);
        this.tx = new TransactionTemplate(Objects.requireNonNull(transactionManager));
    }

    @GetMapping
    ResponseEntity<FileLifecycleService.VersionHistoryDto> listVersions(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(fileLifecycleService.getVersionHistory(principal.userId(), fileId));
    }

    @GetMapping("/{versionId}/content")
    ResponseEntity<StreamingResponseBody> downloadVersion(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @PathVariable("versionId") UUID versionId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");

        FileLifecycleService.FileDownloadRef ref =
                fileLifecycleService.getDownloadInfoForVersion(principal.userId(), fileId, versionId);

        ObjectStoragePort storage = storagePortProvider.getIfAvailable();
        if (storage == null) {
            throw storageUnavailable();
        }

        long startNanos = System.nanoTime();
        NavigationService nav = navigationServiceProvider.getIfAvailable();
        if (nav != null) {
            nav.recordMeaningfulAccessBestEffort(principal.userId(), fileId, AccessSource.VERSION_ACCESS);
        }
        activityService.recordEventBestEffort(
                principal.userId(), fileId, versionId, null, ref.displayName(),
                ActivityEventType.DOWNLOAD_REQUESTED, ref.sizeBytes(), null, null);

        StorageResult<ObjectStreamHandle> result = storage.getObject(ref.objectKey());
        if (!result.isSuccess()) {
            long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            activityService.recordEventBestEffort(
                    principal.userId(), fileId, versionId, null, ref.displayName(),
                    ActivityEventType.DOWNLOAD_FAILED, 0L, durationMs, "GET_" + result.outcome().name());
            throw storageUnavailable();
        }

        ObjectStreamHandle handle = result.value();
        String fallback = FilenameSanitizer.asciiFallback(ref.displayName());
        String encodedUtf8 = URLEncoder.encode(ref.displayName(), StandardCharsets.UTF_8).replace("+", "%20");
        String disposition = "attachment; filename=\"" + fallback + "\"; filename*=UTF-8''" + encodedUtf8;
        final UUID ownerId = principal.userId();

        StreamingResponseBody body = outputStream -> {
            long streamedBytes = 0L;
            boolean ok = false;
            String errCode = null;
            try (ObjectStreamHandle autoClose = handle) {
                byte[] buffer = new byte[STREAM_BUFFER_BYTES];
                int read;
                while ((read = autoClose.inputStream().read(buffer)) != -1) {
                    outputStream.write(buffer, 0, read);
                    streamedBytes += read;
                }
                outputStream.flush();
                ok = true;
            } catch (Exception ex) {
                errCode = "STREAM_INTERRUPTED";
                throw ex;
            } finally {
                long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
                activityService.recordEventBestEffort(
                        ownerId,
                        fileId,
                        versionId,
                        null,
                        ref.displayName(),
                        ok ? ActivityEventType.VERSION_DOWNLOADED : ActivityEventType.DOWNLOAD_FAILED,
                        streamedBytes,
                        durationMs,
                        errCode);
                if (ok) {
                    activityService.recordEventBestEffort(
                            ownerId, fileId, versionId, null, ref.displayName(),
                            ActivityEventType.DOWNLOAD_STREAM_COMPLETED, streamedBytes, durationMs, null);
                }
            }
        };

        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(ref.contentType()))
                .contentLength(ref.sizeBytes())
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(body);
    }

    /**
     * Restores a historical version as a brand-new immutable version copy:
     * Tx #1 (reserve quota + pending destination version) -> streaming GET+verify+PUT outside DB tx
     * -> Tx #2 (verify If-Match, swap ACTIVE->SUPERSEDED, activate new, prune > 5, convert reservation).
     */
    @PostMapping("/{versionId}/restore")
    ResponseEntity<FileMetadataDto> restoreVersion(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @PathVariable("versionId") UUID sourceVersionId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        UUID ownerId = principal.userId();
        ObjectStoragePort storage = storagePortProvider.getIfAvailable();
        if (storage == null) {
            throw storageUnavailable();
        }
        long startNanos = System.nanoTime();

        record PreparedRestore(
                UUID reservationId,
                FileLifecycleService.PendingVersionHandle destination,
                String sourceObjectKey,
                long sourceSizeBytes,
                String sourceContentType,
                String sourceSha256Hex,
                UUID expectedActiveVersionId,
                long expectedLockVersion
        ) {
        }

        // Tx #1: validate source/owner/If-Match, reserve quota upfront, create PENDING destination version.
        PreparedRestore prepared = tx.execute(status -> {
            if (!authService.isUserActive(ownerId)) {
                throw accountDisabled();
            }
            var plan = fileLifecycleService.prepareVersionRestore(ownerId, fileId, sourceVersionId, ifMatch);
            var reservation = quotaService.reserveForVersionRestore(ownerId, sourceVersionId, plan.sourceSizeBytes());
            return new PreparedRestore(
                    reservation.reservationId(),
                    plan.destination(),
                    plan.sourceObjectKey(),
                    plan.sourceSizeBytes(),
                    plan.sourceContentType(),
                    plan.sourceSha256Hex(),
                    plan.expectedActiveVersionId(),
                    plan.expectedLockVersion());
        });
        if (prepared == null) {
            throw new IllegalStateException("Restore preparation returned null");
        }

        // Streaming copy + SHA-256 verification strictly OUTSIDE any DB transaction.
        String expectedBase64 = Base64.getEncoder().encodeToString(
                HexFormat.of().parseHex(prepared.sourceSha256Hex()));
        StorageResult<ObjectStreamHandle> getRes = storage.getObject(prepared.sourceObjectKey());
        if (!getRes.isSuccess()) {
            compensateRestoreFailure(ownerId, prepared.reservationId(), fileId,
                    prepared.destination().versionId(), false, "RESTORE_SOURCE_GET_FAILED");
            throw storageUnavailable();
        }

        String actualSha256Hex;
        long bytesCopied;
        try (ObjectStreamHandle handle = getRes.value();
             LimitedDigestInputStream counting = new LimitedDigestInputStream(
                     handle.inputStream(), prepared.sourceSizeBytes())) {
            StorageResult<PutReceipt> putRes = storage.putObject(
                    prepared.destination().objectKey(),
                    counting,
                    prepared.sourceSizeBytes(),
                    prepared.sourceContentType(),
                    expectedBase64);
            if (!putRes.isSuccess()) {
                boolean needsCleanup = putRes.outcome() != StorageOutcome.ACCESS_DENIED
                        && putRes.outcome() != StorageOutcome.MISSING_BUCKET
                        && putRes.outcome() != StorageOutcome.PERMANENT_CONFIG_ERROR;
                compensateRestoreFailure(ownerId, prepared.reservationId(), fileId,
                        prepared.destination().versionId(), needsCleanup, "RESTORE_PUT_" + putRes.outcome().name());
                throw storageUnavailable();
            }
            bytesCopied = counting.bytesRead();
            actualSha256Hex = counting.sha256Hex();
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            compensateRestoreFailure(ownerId, prepared.reservationId(), fileId,
                    prepared.destination().versionId(), true, "RESTORE_STREAM_ERROR");
            throw storageUnavailable();
        }

        if (bytesCopied != prepared.sourceSizeBytes() || !prepared.sourceSha256Hex().equals(actualSha256Hex)) {
            compensateRestoreFailure(ownerId, prepared.reservationId(), fileId,
                    prepared.destination().versionId(), true, "RESTORE_INTEGRITY_MISMATCH");
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "checksum-mismatch",
                    "Restore Integrity Failed",
                    "Restored version bytes did not match the original SHA-256 checksum.",
                    "CHECKSUM_MISMATCH");
        }

        // Tx #2: atomic swap ACTIVE->SUPERSEDED, activate new copy, prune > 5, convert reservation, record event.
        long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        try {
            FileMetadataDto result = tx.execute(status -> {
                if (!authService.isUserActive(ownerId)) {
                    throw accountDisabled();
                }
                var activation = fileLifecycleService.activateReplacementVersion(
                        ownerId,
                        fileId,
                        prepared.destination().versionId(),
                        actualSha256Hex,
                        prepared.expectedActiveVersionId(),
                        prepared.expectedLockVersion());
                quotaService.convertRestoreReservationAndReplaceActive(
                        ownerId,
                        prepared.reservationId(),
                        prepared.destination().versionId(),
                        activation.previousActiveBytes());
                if (activation.prunedBytes() > 0L) {
                    quotaService.moveHistoricalToPendingCleanup(ownerId, activation.prunedBytes());
                }
                activityService.recordVersionRestored(
                        ownerId, fileId, prepared.destination().versionId(),
                        activation.metadata().displayName(), bytesCopied, durationMs);
                return activation.metadata();
            });
            return ResponseEntity.status(HttpStatus.CREATED)
                    .header(HttpHeaders.ETAG, "\"v" + result.lockVersion() + "\"")
                    .body(result);
        } catch (ApiException ex) {
            compensateRestoreFailure(ownerId, prepared.reservationId(), fileId,
                    prepared.destination().versionId(), true, ex.getErrorCode());
            throw ex;
        } catch (RuntimeException ex) {
            compensateRestoreFailure(ownerId, prepared.reservationId(), fileId,
                    prepared.destination().versionId(), true, "RESTORE_FINALIZE_ERROR");
            throw ex;
        }
    }

    private void compensateRestoreFailure(UUID ownerId,
                                          UUID reservationId,
                                          UUID fileId,
                                          UUID destinationVersionId,
                                          boolean requiresCleanup,
                                          String reasonCode) {
        try {
            tx.executeWithoutResult(status -> {
                fileLifecycleService.markReplacementVersionFailed(
                        ownerId, fileId, destinationVersionId, requiresCleanup, reasonCode);
                if (requiresCleanup) {
                    quotaService.holdRestoreReservationAsPendingCleanup(ownerId, reservationId, destinationVersionId);
                } else {
                    quotaService.releaseRestoreReservationIfHeld(ownerId, reservationId);
                }
            });
        } catch (RuntimeException ignored) {
        }
    }

    private static ApiException accountDisabled() {
        return new ApiException(
                HttpStatus.FORBIDDEN, "account-disabled", "Account Disabled",
                "This account is not active.", "ACCOUNT_DISABLED");
    }

    private static ApiException storageUnavailable() {
        return new ApiException(
                HttpStatus.SERVICE_UNAVAILABLE, "storage-unavailable", "Storage Unavailable",
                "Object storage is temporarily unavailable. Please try again later.", "STORAGE_UNAVAILABLE");
    }
}
