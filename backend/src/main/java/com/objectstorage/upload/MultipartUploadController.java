package com.objectstorage.upload;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.scanning.UploadAvailabilityGuard;
import com.objectstorage.storage.StorageProperties;
import com.objectstorage.upload.DirectMultipartService.BatchConfirmResult;
import com.objectstorage.upload.DirectMultipartService.BatchPresignResult;
import com.objectstorage.upload.DirectMultipartService.ConfirmBatchItem;
import com.objectstorage.upload.DirectMultipartService.ConfirmPartResult;
import com.objectstorage.upload.DirectMultipartService.PresignBatchItem;
import com.objectstorage.upload.DirectMultipartService.PresignedPartDto;
import com.objectstorage.upload.DirectMultipartService.TransferConfigDto;
import com.objectstorage.upload.MultipartUploadService.CompleteResult;
import com.objectstorage.upload.MultipartUploadService.InitiateCommand;
import com.objectstorage.upload.MultipartUploadService.InitiateResult;
import com.objectstorage.upload.MultipartUploadService.MultipartSessionDto;
import com.objectstorage.upload.MultipartUploadService.PartUploadResult;
import com.objectstorage.upload.MultipartUploadService.ResumableSessionItemDto;
import com.objectstorage.upload.MultipartUploadService.UploadPartCommand;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Authenticated, CSRF-protected application-proxied multipart & resumable upload endpoints.
 *
 * Never accepts raw provider upload IDs or storage object keys from clients, and never exposes
 * them in JSON responses.
 */
@RestController
@RequestMapping("/api/v1/uploads/multipart")
class MultipartUploadController {

    private static final int MAX_INIT_PER_MIN = 20;
    private static final int MAX_VERIFY_POLLS_PER_MIN = 60;
    private static final Duration VERIFY_RATE_WINDOW = Duration.ofMinutes(1);

    private final MultipartUploadService multipartService;
    private final DirectMultipartService directMultipartService;
    private final MultipartVerificationWorker verificationWorker;
    private final MalwareScanWorker malwareScanWorker;
    private final RateLimiter rateLimiter;
    private final ObjectProvider<StorageProperties> storagePropertiesProvider;
    private final ObjectProvider<UploadAvailabilityGuard> uploadAvailabilityGuardProvider;
    private final long inlineVerifyMaxBytes;

    MultipartUploadController(MultipartUploadService multipartService,
                              DirectMultipartService directMultipartService,
                              MultipartVerificationWorker verificationWorker,
                              MalwareScanWorker malwareScanWorker,
                              RateLimiter rateLimiter,
                              ObjectProvider<StorageProperties> storagePropertiesProvider,
                              ObjectProvider<UploadAvailabilityGuard> uploadAvailabilityGuardProvider,
                              @Value("${app.multipart.inline-verification-max-bytes:67108864}") long inlineVerifyMaxBytes) {
        this.multipartService = Objects.requireNonNull(multipartService);
        this.directMultipartService = Objects.requireNonNull(directMultipartService);
        this.verificationWorker = Objects.requireNonNull(verificationWorker);
        this.malwareScanWorker = Objects.requireNonNull(malwareScanWorker);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.storagePropertiesProvider = Objects.requireNonNull(storagePropertiesProvider);
        this.uploadAvailabilityGuardProvider = Objects.requireNonNull(uploadAvailabilityGuardProvider);
        this.inlineVerifyMaxBytes = Math.max(0L, inlineVerifyMaxBytes);
    }

    private void requireUploadsAvailable() {
        UploadAvailabilityGuard guard = uploadAvailabilityGuardProvider.getIfAvailable();
        if (guard != null) {
            guard.requireUploadsAvailable();
        }
    }

    private boolean isDirectOnlyMode() {
        StorageProperties props = storagePropertiesProvider.getIfAvailable();
        return props != null && props.directOnlyTransfers();
    }

    private void rejectIfDirectOnlyMode() {
        if (isDirectOnlyMode()) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "direct-transfer-required",
                    "Direct Upload Required",
                    "Use direct pre-signed multipart upload in this cloud environment.",
                    "DIRECT_TRANSFER_REQUIRED");
        }
    }

    record PresignPartRequest(
            Long expectedPartSizeBytes,
            @NotBlank(message = "partSha256 is required.")
            String partSha256
    ) {
    }

    record ConfirmPartRequest(
            String etag,
            String partSha256
    ) {
    }

    record PresignBatchRequest(
            List<PresignBatchItem> parts
    ) {
    }

    record ConfirmBatchRequest(
            List<ConfirmBatchItem> parts
    ) {
    }

    @GetMapping("/config")
    ResponseEntity<TransferConfigDto> getTransferConfig(
            @AuthenticationPrincipal AuthenticatedUser principal) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(directMultipartService.getTransferConfig());
    }

    record InitiateRequest(
            @NotBlank(message = "filename is required.")
            String filename,
            @NotNull(message = "expectedSizeBytes is required.")
            @Positive(message = "expectedSizeBytes must be positive.")
            Long expectedSizeBytes,
            @NotBlank(message = "expectedSha256 is required.")
            String expectedSha256,
            String contentType,
            String duplicatePolicy,
            UUID targetFileId,
            Integer partSizeBytes,
            UUID folderId
    ) {
    }

    @PostMapping
    ResponseEntity<MultipartSessionDto> initiate(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @Valid @RequestBody InitiateRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        requireUploadsAvailable();
        var limit = rateLimiter.tryConsumeTokenBucket(
                "upload:mp-init:user:" + principal.userId(), MAX_INIT_PER_MIN, VERIFY_RATE_WINDOW);
        if (!limit.allowed()) {
            throw new RateLimitExceededException(limit.retryAfterSeconds());
        }

        InitiateResult result = multipartService.initiate(new InitiateCommand(
                principal.userId(),
                request.filename(),
                request.expectedSizeBytes(),
                request.expectedSha256(),
                request.contentType(),
                request.duplicatePolicy(),
                request.targetFileId(),
                ifMatch,
                idempotencyKey,
                request.partSizeBytes(),
                request.folderId()));

        MultipartSessionDto body = result.session();
        URI location = URI.create("/api/v1/uploads/multipart/" + body.uploadId());
        return ResponseEntity
                .status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .location(location)
                .body(body);
    }

    @GetMapping
    ResponseEntity<List<ResumableSessionItemDto>> listResumable(
            @AuthenticationPrincipal AuthenticatedUser principal) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(multipartService.listResumableSessions(principal.userId()));
    }

    @GetMapping("/{uploadId}")
    ResponseEntity<MultipartSessionDto> getSession(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(multipartService.getSession(principal.userId(), uploadId));
    }

    @PutMapping("/{uploadId}/parts/{partNumber}")
    ResponseEntity<PartUploadResult> uploadPart(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId,
            @PathVariable("partNumber") int partNumber,
            @RequestHeader(value = "X-Expected-Part-Size", required = false) String expectedPartSize,
            @RequestHeader(value = "X-Part-SHA256", required = false) String expectedPartSha256,
            @RequestHeader(value = "X-Content-Type", required = false) String declaredContentType,
            HttpServletRequest request) throws IOException {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        requireUploadsAvailable();
        rejectIfDirectOnlyMode();

        PartUploadResult result = multipartService.uploadPart(new UploadPartCommand(
                principal.userId(),
                uploadId,
                partNumber,
                expectedPartSize,
                request.getContentLengthLong(),
                expectedPartSha256,
                declaredContentType,
                request.getInputStream()));
        return ResponseEntity.ok(result);
    }

    @PostMapping("/{uploadId}/parts/{partNumber}/presign")
    ResponseEntity<PresignedPartDto> presignPart(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId,
            @PathVariable("partNumber") int partNumber,
            @Valid @RequestBody PresignPartRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        requireUploadsAvailable();
        PresignedPartDto signed = directMultipartService.presignPart(
                principal.userId(),
                uploadId,
                partNumber,
                request.expectedPartSizeBytes(),
                request.partSha256());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Pragma", "no-cache")
                .body(signed);
    }

    @PostMapping("/{uploadId}/parts/{partNumber}/confirm")
    ResponseEntity<ConfirmPartResult> confirmPart(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId,
            @PathVariable("partNumber") int partNumber,
            @RequestBody(required = false) ConfirmPartRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        ConfirmPartResult result = directMultipartService.confirmPart(
                principal.userId(),
                uploadId,
                partNumber,
                request != null ? request.partSha256() : null,
                request != null ? request.etag() : null);
        return ResponseEntity.ok(result);
    }

    @PostMapping("/{uploadId}/parts/presign-batch")
    ResponseEntity<BatchPresignResult> presignPartsBatch(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId,
            @RequestBody PresignBatchRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        requireUploadsAvailable();
        BatchPresignResult signed = directMultipartService.presignPartsBatch(
                principal.userId(),
                uploadId,
                request != null ? request.parts() : List.of());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Pragma", "no-cache")
                .body(signed);
    }

    @PostMapping("/{uploadId}/parts/confirm-batch")
    ResponseEntity<BatchConfirmResult> confirmPartsBatch(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId,
            @RequestBody ConfirmBatchRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        BatchConfirmResult result = directMultipartService.confirmPartsBatch(
                principal.userId(),
                uploadId,
                request != null ? request.parts() : List.of());
        return ResponseEntity.ok(result);
    }

    @PostMapping("/{uploadId}/pause")
    ResponseEntity<Void> pause(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        multipartService.recordPause(principal.userId(), uploadId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{uploadId}/resume")
    ResponseEntity<MultipartSessionDto> resume(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(multipartService.resume(principal.userId(), uploadId));
    }

    @PostMapping("/{uploadId}/complete")
    ResponseEntity<MultipartSessionDto> complete(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        CompleteResult result = multipartService.complete(principal.userId(), uploadId);
        MultipartSessionDto body = result.session();
        int httpStatus = result.httpStatus();
        URI location = URI.create("/api/v1/uploads/multipart/" + body.uploadId());
        if (httpStatus == 202) {
            if (isDirectOnlyMode() && verificationWorker.verifySingleUploadInlineIfEligible(uploadId, inlineVerifyMaxBytes)) {
                body = multipartService.getSession(principal.userId(), uploadId);
                // Preserve documented contract: 201 Created only when verified/COMPLETED, 202 otherwise.
                if ("COMPLETED".equals(body.sessionState())) {
                    httpStatus = HttpStatus.CREATED.value();
                }
            } else {
                // Wake async verification promptly when enabled (no-op if disabled in tests).
                verificationWorker.triggerAsyncWake();
            }
        }
        return ResponseEntity
                .status(httpStatus)
                .location(location)
                .body(body);
    }

    /**
     * Authenticated, idempotent verification trigger for scale-to-zero cloud polling.
     * Ensures uploads larger than the inline completion threshold verify immediately
     * using durable {@code background_jobs} locking, fencing, and retries instead of
     * waiting for daily cron recovery.
     */
    @PostMapping("/{uploadId}/verify")
    ResponseEntity<MultipartSessionDto> verify(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        requireUploadsAvailable();
        var limit = rateLimiter.tryConsumeTokenBucket(
                "mp:verify:user:" + principal.userId(), MAX_VERIFY_POLLS_PER_MIN, VERIFY_RATE_WINDOW);
        if (!limit.allowed()) {
            throw new RateLimitExceededException(limit.retryAfterSeconds());
        }
        MultipartSessionDto current = multipartService.getSession(principal.userId(), uploadId);
        String state = current.sessionState();
        if ("COMPLETED".equals(state) || "FAILED".equals(state) || "CANCELLED".equals(state)) {
            return ResponseEntity.ok(current);
        }
        if ("UPLOADING".equals(state)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "upload-state-conflict",
                    "Upload Not Ready For Verification",
                    "Complete the multipart upload before triggering verification.",
                    "UPLOAD_STATE_CONFLICT");
        }
        if ("PENDING_SCAN".equals(state)) {
            if (current.targetVersionId() != null) {
                malwareScanWorker.scanSingleVersion(current.targetVersionId());
            }
            return ResponseEntity.ok(multipartService.getSession(principal.userId(), uploadId));
        }
        verificationWorker.verifySingleUpload(uploadId);
        return ResponseEntity.ok(multipartService.getSession(principal.userId(), uploadId));
    }

    @DeleteMapping("/{uploadId}")
    ResponseEntity<Void> cancel(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        multipartService.cancel(principal.userId(), uploadId);
        return ResponseEntity.noContent().build();
    }
}
