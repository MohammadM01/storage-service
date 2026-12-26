package com.objectstorage.upload;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.file.FileLifecycleService.FileUploadResponse;
import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.scanning.UploadAvailabilityGuard;
import com.objectstorage.storage.StorageProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/**
 * Raw binary streaming upload endpoints ({@code POST /api/v1/files} and
 * {@code POST /api/v1/files/{fileId}/versions}).
 * Placed in {@code com.objectstorage.upload} to preserve acyclic dependencies ({@code upload -> file}).
 */
@RestController
@RequestMapping("/api/v1/files")
class FileUploadController {

    private static final int MAX_UPLOAD_INITS_PER_MIN = 20;
    private static final Duration UPLOAD_INIT_WINDOW = Duration.ofMinutes(1);

    private final SimpleUploadService simpleUploadService;
    private final RateLimiter rateLimiter;
    private final ObjectProvider<StorageProperties> storagePropertiesProvider;
    private final ObjectProvider<UploadAvailabilityGuard> uploadAvailabilityGuardProvider;

    FileUploadController(SimpleUploadService simpleUploadService,
                         RateLimiter rateLimiter,
                         ObjectProvider<StorageProperties> storagePropertiesProvider,
                         ObjectProvider<UploadAvailabilityGuard> uploadAvailabilityGuardProvider) {
        this.simpleUploadService = Objects.requireNonNull(simpleUploadService);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.storagePropertiesProvider = Objects.requireNonNull(storagePropertiesProvider);
        this.uploadAvailabilityGuardProvider = Objects.requireNonNull(uploadAvailabilityGuardProvider);
    }

    private void requireUploadsAvailable() {
        UploadAvailabilityGuard guard = uploadAvailabilityGuardProvider.getIfAvailable();
        if (guard != null) {
            guard.requireUploadsAvailable();
        }
    }

    private void rejectIfDirectOnlyMode() {
        StorageProperties props = storagePropertiesProvider.getIfAvailable();
        if (props != null && props.directOnlyTransfers()) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "direct-transfer-required",
                    "Direct Upload Required",
                    "Use direct pre-signed multipart upload in this cloud environment.",
                    "DIRECT_TRANSFER_REQUIRED");
        }
    }

    @PostMapping
    ResponseEntity<FileUploadResponse> uploadFile(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestHeader(value = "X-Upload-Filename", required = false) String filenameHeader,
            @RequestHeader(value = "X-Expected-File-Size", required = false) String expectedFileSizeHeader,
            @RequestHeader(value = "X-Duplicate-Policy", required = false) String duplicatePolicyHeader,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKeyHeader,
            @RequestHeader(value = "X-Content-SHA256", required = false) String expectedSha256Header,
            @RequestHeader(value = "X-Content-Type", required = false) String declaredContentTypeHeader,
            @RequestHeader(value = "X-Folder-Id", required = false) String folderIdHeader,
            HttpServletRequest request) throws IOException {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        requireUploadsAvailable();
        rejectIfDirectOnlyMode();
        var limit = rateLimiter.tryConsumeTokenBucket(
                "upload:simple:user:" + principal.userId(), MAX_UPLOAD_INITS_PER_MIN, UPLOAD_INIT_WINDOW);
        if (!limit.allowed()) {
            throw new RateLimitExceededException(limit.retryAfterSeconds());
        }

        UUID destinationFolderId = null;
        if (folderIdHeader != null && !folderIdHeader.isBlank()) {
            try {
                destinationFolderId = UUID.fromString(folderIdHeader.trim());
            } catch (IllegalArgumentException ex) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-folder-id",
                        "Invalid Folder ID", "X-Folder-Id must be a valid UUID.", "INVALID_FOLDER_ID");
            }
        }

        long contentLength = request.getContentLengthLong();
        String declaredType = (declaredContentTypeHeader != null && !declaredContentTypeHeader.isBlank())
                ? declaredContentTypeHeader
                : request.getContentType();

        SimpleUploadService.UploadResult result = simpleUploadService.upload(
                new SimpleUploadService.UploadCommand(
                        principal.userId(),
                        filenameHeader,
                        expectedFileSizeHeader,
                        contentLength,
                        duplicatePolicyHeader,
                        idempotencyKeyHeader,
                        expectedSha256Header,
                        declaredType,
                        request.getInputStream(),
                        destinationFolderId));

        FileUploadResponse body = result.response();
        URI location = URI.create("/api/v1/files/" + body.fileId());
        String etag = "\"v" + body.lockVersion() + "\"";
        HttpStatus status = result.replayed()
                ? HttpStatus.OK
                : (result.quarantined() ? HttpStatus.ACCEPTED : HttpStatus.CREATED);

        var respBuilder = ResponseEntity
                .status(status)
                .location(location)
                .header(HttpHeaders.ETAG, etag);
        if (result.quarantined()) {
            respBuilder.header("X-Scan-Status", "PENDING_SCAN");
        }
        return respBuilder.body(body);
    }

    @PostMapping("/{fileId}/versions")
    ResponseEntity<FileUploadResponse> uploadNewVersion(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @RequestHeader(value = "X-Upload-Filename", required = false) String filenameHeader,
            @RequestHeader(value = "X-Expected-File-Size", required = false) String expectedFileSizeHeader,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKeyHeader,
            @RequestHeader(value = "X-Content-SHA256", required = false) String expectedSha256Header,
            @RequestHeader(value = "X-Content-Type", required = false) String declaredContentTypeHeader,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatchHeader,
            HttpServletRequest request) throws IOException {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        requireUploadsAvailable();
        rejectIfDirectOnlyMode();
        var limit = rateLimiter.tryConsumeTokenBucket(
                "upload:simple:user:" + principal.userId(), MAX_UPLOAD_INITS_PER_MIN, UPLOAD_INIT_WINDOW);
        if (!limit.allowed()) {
            throw new RateLimitExceededException(limit.retryAfterSeconds());
        }

        long contentLength = request.getContentLengthLong();
        String declaredType = (declaredContentTypeHeader != null && !declaredContentTypeHeader.isBlank())
                ? declaredContentTypeHeader
                : request.getContentType();

        SimpleUploadService.UploadResult result = simpleUploadService.uploadNewVersion(
                new SimpleUploadService.UploadCommand(
                        principal.userId(),
                        filenameHeader,
                        expectedFileSizeHeader,
                        contentLength,
                        DuplicatePolicy.NEW_VERSION.name(),
                        idempotencyKeyHeader,
                        expectedSha256Header,
                        declaredType,
                        request.getInputStream()),
                fileId,
                ifMatchHeader);

        FileUploadResponse body = result.response();
        URI location = URI.create("/api/v1/files/" + body.fileId() + "/versions/" + body.versionId());
        String etag = "\"v" + body.lockVersion() + "\"";
        HttpStatus status = result.replayed()
                ? HttpStatus.OK
                : (result.quarantined() ? HttpStatus.ACCEPTED : HttpStatus.CREATED);

        var respBuilder = ResponseEntity
                .status(status)
                .location(location)
                .header(HttpHeaders.ETAG, etag);
        if (result.quarantined()) {
            respBuilder.header("X-Scan-Status", "PENDING_SCAN");
        }
        return respBuilder.body(body);
    }
}
