package com.objectstorage.sharing;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.common.validation.FilenameSanitizer;
import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.scanning.UploadAvailabilityGuard;
import com.objectstorage.file.FolderService.EnsureFolderBatchResult;
import com.objectstorage.sharing.CollaborativeWriteService.CollaborativeFileMetadataDto;
import com.objectstorage.sharing.CollaborativeWriteService.CollaborativeFolderBatchRequest;
import com.objectstorage.sharing.CollaborativeWriteService.CollaborativeFolderDto;
import com.objectstorage.sharing.CollaborativeWriteService.CollaborativeMultipartInitRequest;
import com.objectstorage.sharing.PrivateShareService.RevokeShareResultDto;
import com.objectstorage.sharing.PrivateShareService.SharedFileDetailDto;
import com.objectstorage.sharing.PrivateShareService.SharedFolderContentsDto;
import com.objectstorage.sharing.PrivateShareService.SharedWithMePageDto;
import com.objectstorage.sharing.ResourceAccessService.ResourceAction;
import com.objectstorage.sharing.ResourceAccessService.SharedFileAccessRef;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.ObjectStreamHandle;
import com.objectstorage.storage.StorageProperties;
import com.objectstorage.storage.StorageResult;
import com.objectstorage.storage.StorageUrlSigner;
import com.objectstorage.upload.DirectMultipartService.BatchConfirmResult;
import com.objectstorage.upload.DirectMultipartService.BatchPresignResult;
import com.objectstorage.upload.DirectMultipartService.ConfirmBatchItem;
import com.objectstorage.upload.DirectMultipartService.ConfirmPartResult;
import com.objectstorage.upload.DirectMultipartService.PresignBatchItem;
import com.objectstorage.upload.DirectMultipartService.PresignedPartDto;
import com.objectstorage.upload.MultipartUploadService.CompleteResult;
import com.objectstorage.upload.MultipartUploadService.InitiateResult;
import com.objectstorage.upload.MultipartUploadService.MultipartSessionDto;
import com.objectstorage.upload.MultipartUploadService.PartUploadResult;
import com.objectstorage.upload.MultipartUploadService.ResumableSessionItemDto;
import com.objectstorage.upload.SimpleUploadService.UploadResult;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Authenticated recipient endpoints for Phase 20.1 Shared with Me collaboration.
 * Every endpoint enforces centralized {@link ResourceAccessService} authorization live,
 * strictly separating VIEWER (metadata/browse/preview) from DOWNLOADER (+ download).
 */
@RestController
@RequestMapping("/api/v1/shared-with-me")
class SharedWithMeController {

    private static final int STREAM_BUFFER_BYTES = 16_384;
    private static final Duration DIRECT_DOWNLOAD_TTL = Duration.ofSeconds(120);
    private static final Duration RATE_WINDOW = Duration.ofMinutes(1);
    private static final int MAX_LIST_PER_MIN = 120;
    private static final int MAX_DOWNLOAD_PER_MIN = 60;
    private static final Pattern RANGE_PATTERN = Pattern.compile("^bytes=(\\d*)-(\\d*)$");

    private static final Set<String> INLINE_PREVIEW_MIMES = Set.of(
            "image/png", "image/jpeg", "image/webp", "image/gif",
            "application/pdf", "text/plain", "text/csv", "video/mp4"
    );

    private final PrivateShareService privateShareService;
    private final CollaborativeWriteService collaborativeWriteService;
    private final ResourceAccessService accessService;
    private final RateLimiter rateLimiter;
    private final ObjectProvider<ObjectStoragePort> storagePortProvider;
    private final ObjectProvider<StorageProperties> storagePropertiesProvider;
    private final ObjectProvider<StorageUrlSigner> urlSignerProvider;
    private final ObjectProvider<UploadAvailabilityGuard> uploadAvailabilityGuardProvider;

    SharedWithMeController(PrivateShareService privateShareService,
                           CollaborativeWriteService collaborativeWriteService,
                           ResourceAccessService accessService,
                           RateLimiter rateLimiter,
                           ObjectProvider<ObjectStoragePort> storagePortProvider,
                           ObjectProvider<StorageProperties> storagePropertiesProvider,
                           ObjectProvider<StorageUrlSigner> urlSignerProvider,
                           ObjectProvider<UploadAvailabilityGuard> uploadAvailabilityGuardProvider) {
        this.privateShareService = Objects.requireNonNull(privateShareService);
        this.collaborativeWriteService = Objects.requireNonNull(collaborativeWriteService);
        this.accessService = Objects.requireNonNull(accessService);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.storagePortProvider = Objects.requireNonNull(storagePortProvider);
        this.storagePropertiesProvider = Objects.requireNonNull(storagePropertiesProvider);
        this.urlSignerProvider = Objects.requireNonNull(urlSignerProvider);
        this.uploadAvailabilityGuardProvider = Objects.requireNonNull(uploadAvailabilityGuardProvider);
    }

    private void requireUploadsAvailable() {
        UploadAvailabilityGuard guard = uploadAvailabilityGuardProvider.getIfAvailable();
        if (guard != null) {
            guard.requireUploadsAvailable();
        }
    }

    record NameRequest(String name) {
    }

    record PresignPartRequest(Long expectedPartSizeBytes, String partSha256) {
    }

    record ConfirmPartRequest(String partSha256, String etag) {
    }

    record PresignBatchRequest(java.util.List<PresignBatchItem> parts) {
    }

    record ConfirmBatchRequest(java.util.List<ConfirmBatchItem> parts) {
    }

    record SharedDownloadResponse(
            String mode, // DIRECT | PROXY
            String downloadUrl,
            Instant expiresAt,
            String displayName,
            String contentType,
            long sizeBytes
    ) {
        @Override
        public String toString() {
            return "SharedDownloadResponse{mode=" + mode + ", downloadUrl=[REDACTED]}";
        }
    }

    @GetMapping
    ResponseEntity<SharedWithMePageDto> listRootShares(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "type", required = false) String type,
            @RequestParam(value = "sort", defaultValue = "shared_desc") String sort,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "24") int size) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        enforceRateLimit("shared:list:user:" + principal.userId(), MAX_LIST_PER_MIN);
        SharedWithMePageDto result = privateShareService.listSharedWithMe(
                principal.userId(), query, type, sort, page, size);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(result);
    }

    @GetMapping("/folders/{folderId}")
    ResponseEntity<SharedFolderContentsDto> listFolderContents(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("folderId") UUID folderId,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "sort", defaultValue = "name_asc") String sort,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "50") int size) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        enforceRateLimit("shared:browse:user:" + principal.userId(), MAX_LIST_PER_MIN);
        SharedFolderContentsDto result = privateShareService.listSharedFolderContents(
                principal.userId(), folderId, query, sort, page, size);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(result);
    }

    @GetMapping("/files/{fileId}")
    ResponseEntity<SharedFileDetailDto> getFileDetail(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        enforceRateLimit("shared:meta:user:" + principal.userId(), MAX_LIST_PER_MIN);
        SharedFileDetailDto detail = privateShareService.getSharedFileDetail(principal.userId(), fileId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(detail);
    }

    @GetMapping("/files/{fileId}/preview")
    ResponseEntity<StreamingResponseBody> previewFile(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        enforceRateLimit("shared:preview:user:" + principal.userId(), MAX_LIST_PER_MIN);
        SharedFileAccessRef ref = accessService.requireFileAccess(principal.userId(), fileId, ResourceAction.PREVIEW);

        ObjectStoragePort storage = storagePortProvider.getIfAvailable();
        if (storage == null) {
            throw storageUnavailable();
        }

        String normalizedMime = ref.contentType() == null
                ? ""
                : ref.contentType().split(";")[0].trim().toLowerCase(Locale.ROOT);
        boolean allowInline = INLINE_PREVIEW_MIMES.contains(normalizedMime);

        long totalSize = ref.sizeBytes();
        boolean isPartial = false;
        long rangeStart = 0L;
        long rangeEnd = totalSize > 0L ? totalSize - 1L : 0L;

        if (rangeHeader != null && !rangeHeader.isBlank()) {
            Matcher matcher = RANGE_PATTERN.matcher(rangeHeader.trim());
            if (!matcher.matches() || totalSize <= 0L) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + Math.max(0L, totalSize))
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .build();
            }
            String startStr = matcher.group(1);
            String endStr = matcher.group(2);
            try {
                if (startStr.isEmpty() && endStr.isEmpty()) {
                    throw new NumberFormatException("Empty range");
                } else if (startStr.isEmpty()) {
                    long suffix = Long.parseLong(endStr);
                    if (suffix <= 0L) throw new NumberFormatException("Invalid suffix");
                    rangeStart = Math.max(0L, totalSize - suffix);
                    rangeEnd = totalSize - 1L;
                } else if (endStr.isEmpty()) {
                    rangeStart = Long.parseLong(startStr);
                    rangeEnd = totalSize - 1L;
                } else {
                    rangeStart = Long.parseLong(startStr);
                    rangeEnd = Math.min(Long.parseLong(endStr), totalSize - 1L);
                }
            } catch (NumberFormatException ex) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + totalSize)
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .build();
            }
            if (rangeStart < 0L || rangeStart >= totalSize || rangeEnd < rangeStart) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + totalSize)
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .build();
            }
            isPartial = true;
        }

        StorageResult<ObjectStreamHandle> result = isPartial
                ? storage.getObjectRange(ref.objectKey(), rangeStart, rangeEnd)
                : storage.getObject(ref.objectKey());
        if (!result.isSuccess()) {
            throw storageUnavailable();
        }

        ObjectStreamHandle handle = result.value();
        long contentLength = isPartial ? (rangeEnd - rangeStart + 1L) : totalSize;
        String fallback = FilenameSanitizer.asciiFallback(ref.displayName());
        String encodedUtf8 = URLEncoder.encode(ref.displayName(), StandardCharsets.UTF_8).replace("+", "%20");
        String dispositionType = allowInline ? "inline" : "attachment";
        String disposition = dispositionType + "; filename=\"" + fallback + "\"; filename*=UTF-8''" + encodedUtf8;

        StreamingResponseBody body = outputStream -> {
            try (ObjectStreamHandle autoClose = handle) {
                byte[] buffer = new byte[STREAM_BUFFER_BYTES];
                int read;
                while ((read = autoClose.inputStream().read(buffer)) != -1) {
                    outputStream.write(buffer, 0, read);
                }
                outputStream.flush();
            }
        };

        ResponseEntity.BodyBuilder builder = isPartial
                ? ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                    .header(HttpHeaders.CONTENT_RANGE, "bytes " + rangeStart + "-" + rangeEnd + "/" + totalSize)
                : ResponseEntity.ok();

        return builder
                .contentType(MediaType.parseMediaType(ref.contentType()))
                .contentLength(contentLength)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .header("X-Content-Type-Options", "nosniff")
                .header("Referrer-Policy", "no-referrer")
                .header("Content-Security-Policy", "default-src 'none'; sandbox")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(body);
    }

    @PostMapping("/files/{fileId}/download")
    ResponseEntity<SharedDownloadResponse> authorizeDownload(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        enforceRateLimit("shared:download:user:" + principal.userId(), MAX_DOWNLOAD_PER_MIN);
        // Strictly enforces DOWNLOADER (or OWNER). VIEWER always gets 403 SHARED_DOWNLOAD_FORBIDDEN.
        SharedFileAccessRef ref = accessService.requireFileAccess(principal.userId(), fileId, ResourceAction.DOWNLOAD);

        StorageProperties props = storagePropertiesProvider.getIfAvailable();
        StorageUrlSigner signer = urlSignerProvider.getIfAvailable();
        if (props != null && props.directDownloadsEnabled() && signer != null) {
            StorageUrlSigner.PresignedRequest signed = signer.presignDownload(
                    ref.objectKey(),
                    ref.displayName(),
                    ref.contentType(),
                    DIRECT_DOWNLOAD_TTL);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header("Referrer-Policy", "no-referrer")
                    .body(new SharedDownloadResponse(
                            "DIRECT",
                            signed.url().toString(),
                            signed.expiresAt(),
                            ref.displayName(),
                            ref.contentType(),
                            ref.sizeBytes()));
        }

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(new SharedDownloadResponse(
                        "PROXY",
                        "/api/v1/shared-with-me/files/" + fileId + "/stream",
                        null,
                        ref.displayName(),
                        ref.contentType(),
                        ref.sizeBytes()));
    }

    @GetMapping("/files/{fileId}/stream")
    ResponseEntity<StreamingResponseBody> streamDownload(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        enforceRateLimit("shared:stream:user:" + principal.userId(), MAX_DOWNLOAD_PER_MIN);
        SharedFileAccessRef ref = accessService.requireFileAccess(principal.userId(), fileId, ResourceAction.DOWNLOAD);

        ObjectStoragePort storage = storagePortProvider.getIfAvailable();
        if (storage == null) {
            throw storageUnavailable();
        }
        StorageResult<ObjectStreamHandle> result = storage.getObject(ref.objectKey());
        if (!result.isSuccess()) {
            throw storageUnavailable();
        }
        ObjectStreamHandle handle = result.value();
        String fallback = FilenameSanitizer.asciiFallback(ref.displayName());
        String encodedUtf8 = URLEncoder.encode(ref.displayName(), StandardCharsets.UTF_8).replace("+", "%20");
        String disposition = "attachment; filename=\"" + fallback + "\"; filename*=UTF-8''" + encodedUtf8;

        StreamingResponseBody body = outputStream -> {
            try (ObjectStreamHandle autoClose = handle) {
                byte[] buffer = new byte[STREAM_BUFFER_BYTES];
                int read;
                while ((read = autoClose.inputStream().read(buffer)) != -1) {
                    outputStream.write(buffer, 0, read);
                }
                outputStream.flush();
            }
        };

        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(ref.contentType()))
                .contentLength(ref.sizeBytes())
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .header("X-Content-Type-Options", "nosniff")
                .header("Referrer-Policy", "no-referrer")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(body);
    }

    @DeleteMapping("/{shareId}/leave")
    ResponseEntity<RevokeShareResultDto> leaveShare(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("shareId") UUID shareId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        enforceRateLimit("shared:leave:user:" + principal.userId(), MAX_LIST_PER_MIN);
        RevokeShareResultDto result = privateShareService.leaveByRecipient(principal.userId(), shareId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(result);
    }

    // --- Phase 20.2 Collaborative Editor Write Endpoints ---

    @PostMapping("/folders/{folderId}/subfolders")
    ResponseEntity<CollaborativeFolderDto> createSubfolder(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("folderId") UUID folderId,
            @RequestBody NameRequest req) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        enforceRateLimit("shared:write:user:" + principal.userId(), MAX_DOWNLOAD_PER_MIN);
        CollaborativeFolderDto created = collaborativeWriteService.createSubfolder(
                principal.userId(), folderId, req != null ? req.name() : null);
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(created);
    }

    @PatchMapping("/folders/{folderId}/rename")
    ResponseEntity<CollaborativeFolderDto> renameSubfolder(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("folderId") UUID folderId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestBody NameRequest req) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        enforceRateLimit("shared:write:user:" + principal.userId(), MAX_DOWNLOAD_PER_MIN);
        CollaborativeFolderDto renamed = collaborativeWriteService.renameSubfolder(
                principal.userId(), folderId, req != null ? req.name() : null, ifMatch);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag("\"v" + renamed.lockVersion() + "\"")
                .body(renamed);
    }

    @PatchMapping("/files/{fileId}/rename")
    ResponseEntity<CollaborativeFileMetadataDto> renameFile(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestBody NameRequest req) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        enforceRateLimit("shared:write:user:" + principal.userId(), MAX_DOWNLOAD_PER_MIN);
        CollaborativeFileMetadataDto renamed = collaborativeWriteService.renameFile(
                principal.userId(), fileId, req != null ? req.name() : null, ifMatch);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag("\"v" + renamed.lockVersion() + "\"")
                .body(renamed);
    }

    @PostMapping("/folders/{folderId}/files")
    ResponseEntity<?> uploadSimpleFile(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("folderId") UUID folderId,
            @RequestHeader(value = "X-Upload-Filename", required = false) String uploadFilename,
            @RequestHeader(value = "X-Filename", required = false) String legacyFilename,
            @RequestHeader(value = "X-Expected-File-Size", required = false) String expectedSize,
            @RequestHeader(value = "X-Duplicate-Policy", defaultValue = "KEEP_BOTH") String duplicatePolicy,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestHeader(value = "X-Content-SHA256", required = false) String expectedSha256,
            @RequestHeader(value = "X-Content-Type", required = false) String declaredContentTypeHeader,
            HttpServletRequest request) throws IOException {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        requireUploadsAvailable();
        enforceRateLimit("shared:upload:user:" + principal.userId(), MAX_DOWNLOAD_PER_MIN);
        rejectIfDirectOnly();
        String filename = (uploadFilename != null && !uploadFilename.isBlank()) ? uploadFilename : legacyFilename;
        String contentType = (declaredContentTypeHeader != null && !declaredContentTypeHeader.isBlank())
                ? declaredContentTypeHeader
                : request.getContentType();
        UploadResult result = collaborativeWriteService.uploadSimpleFile(
                principal.userId(),
                folderId,
                filename,
                expectedSize,
                request.getContentLengthLong(),
                duplicatePolicy,
                idempotencyKey,
                expectedSha256,
                contentType,
                request.getInputStream());
        HttpStatus status = result.replayed() ? HttpStatus.OK
                : (result.quarantined() ? HttpStatus.ACCEPTED : HttpStatus.CREATED);
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .eTag("\"v" + result.response().lockVersion() + "\"")
                .body(result.response());
    }

    @PostMapping("/files/{fileId}/versions")
    ResponseEntity<?> uploadNewVersion(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @RequestHeader(value = "X-Upload-Filename", required = false) String uploadFilename,
            @RequestHeader(value = "X-Filename", required = false) String legacyFilename,
            @RequestHeader(value = "X-Expected-File-Size", required = false) String expectedSize,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestHeader(value = "X-Content-SHA256", required = false) String expectedSha256,
            @RequestHeader(value = "X-Content-Type", required = false) String declaredContentTypeHeader,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            HttpServletRequest request) throws IOException {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        requireUploadsAvailable();
        enforceRateLimit("shared:upload:user:" + principal.userId(), MAX_DOWNLOAD_PER_MIN);
        rejectIfDirectOnly();
        String filename = (uploadFilename != null && !uploadFilename.isBlank()) ? uploadFilename : legacyFilename;
        String contentType = (declaredContentTypeHeader != null && !declaredContentTypeHeader.isBlank())
                ? declaredContentTypeHeader
                : request.getContentType();
        UploadResult result = collaborativeWriteService.uploadNewVersion(
                principal.userId(),
                fileId,
                filename,
                expectedSize,
                request.getContentLengthLong(),
                idempotencyKey,
                expectedSha256,
                contentType,
                ifMatch,
                request.getInputStream());
        HttpStatus status = result.replayed() ? HttpStatus.OK
                : (result.quarantined() ? HttpStatus.ACCEPTED : HttpStatus.CREATED);
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .eTag("\"v" + result.response().lockVersion() + "\"")
                .body(result.response());
    }

    @PostMapping("/folders/{folderId}/ensure-batch")
    ResponseEntity<EnsureFolderBatchResult> ensureFolderBatch(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("folderId") UUID folderId,
            @RequestBody CollaborativeFolderBatchRequest req) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        enforceRateLimit("shared:write:user:" + principal.userId(), MAX_DOWNLOAD_PER_MIN);
        EnsureFolderBatchResult result = collaborativeWriteService.ensureSharedFolderBatch(
                principal.userId(), folderId, req);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(result);
    }

    @GetMapping("/uploads/multipart")
    ResponseEntity<java.util.List<ResumableSessionItemDto>> listCollaborativeResumable(
            @AuthenticationPrincipal AuthenticatedUser principal) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(collaborativeWriteService.listResumableSessions(principal.userId()));
    }

    @GetMapping("/uploads/multipart/{uploadId}")
    ResponseEntity<MultipartSessionDto> getCollaborativeSession(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(collaborativeWriteService.getSession(principal.userId(), uploadId));
    }

    @PostMapping("/uploads/multipart/{uploadId}/pause")
    ResponseEntity<Void> pauseCollaborativeMultipart(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        collaborativeWriteService.recordPause(principal.userId(), uploadId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/uploads/multipart")
    ResponseEntity<MultipartSessionDto> initiateMultipart(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestBody CollaborativeMultipartInitRequest req) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        requireUploadsAvailable();
        enforceRateLimit("shared:upload:user:" + principal.userId(), MAX_DOWNLOAD_PER_MIN);
        InitiateResult result = collaborativeWriteService.initiateMultipart(
                principal.userId(), req, idempotencyKey, ifMatch);
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(result.session());
    }

    @PostMapping("/uploads/multipart/{uploadId}/parts/{partNumber}/presign")
    ResponseEntity<PresignedPartDto> presignPart(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId,
            @PathVariable("partNumber") int partNumber,
            @RequestBody PresignPartRequest req) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        requireUploadsAvailable();
        PresignedPartDto signed = collaborativeWriteService.presignPart(
                principal.userId(), uploadId, partNumber,
                req != null ? req.expectedPartSizeBytes() : null,
                req != null ? req.partSha256() : null);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(signed);
    }

    @PostMapping("/uploads/multipart/{uploadId}/parts/{partNumber}/confirm")
    ResponseEntity<ConfirmPartResult> confirmPart(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId,
            @PathVariable("partNumber") int partNumber,
            @RequestBody(required = false) ConfirmPartRequest req) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        ConfirmPartResult confirmed = collaborativeWriteService.confirmPart(
                principal.userId(), uploadId, partNumber,
                req != null ? req.partSha256() : null,
                req != null ? req.etag() : null);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(confirmed);
    }

    @PostMapping("/uploads/multipart/{uploadId}/parts/presign-batch")
    ResponseEntity<BatchPresignResult> presignPartsBatch(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId,
            @RequestBody PresignBatchRequest req) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        requireUploadsAvailable();
        BatchPresignResult signed = collaborativeWriteService.presignPartsBatch(
                principal.userId(), uploadId, req != null ? req.parts() : java.util.List.of());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(signed);
    }

    @PostMapping("/uploads/multipart/{uploadId}/parts/confirm-batch")
    ResponseEntity<BatchConfirmResult> confirmPartsBatch(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId,
            @RequestBody ConfirmBatchRequest req) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        BatchConfirmResult confirmed = collaborativeWriteService.confirmPartsBatch(
                principal.userId(), uploadId, req != null ? req.parts() : java.util.List.of());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(confirmed);
    }

    @PutMapping("/uploads/multipart/{uploadId}/parts/{partNumber}")
    ResponseEntity<PartUploadResult> uploadPart(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId,
            @PathVariable("partNumber") int partNumber,
            @RequestHeader(value = "X-Expected-Part-Size", required = false) String expectedPartSize,
            @RequestHeader(value = "X-Part-SHA256", required = false) String partSha256,
            HttpServletRequest request) throws IOException {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        requireUploadsAvailable();
        rejectIfDirectOnly();
        PartUploadResult result = collaborativeWriteService.uploadPart(
                principal.userId(), uploadId, partNumber,
                expectedPartSize, request.getContentLengthLong(),
                partSha256, request.getContentType(), request.getInputStream());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(result);
    }

    @PostMapping("/uploads/multipart/{uploadId}/resume")
    ResponseEntity<MultipartSessionDto> resumeMultipart(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(collaborativeWriteService.resume(principal.userId(), uploadId));
    }

    @PostMapping("/uploads/multipart/{uploadId}/complete")
    ResponseEntity<MultipartSessionDto> completeMultipart(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        CompleteResult result = collaborativeWriteService.complete(principal.userId(), uploadId);
        return ResponseEntity.status(result.httpStatus())
                .cacheControl(CacheControl.noStore())
                .body(result.session());
    }

    @PostMapping("/uploads/multipart/{uploadId}/verify")
    ResponseEntity<MultipartSessionDto> verifyMultipart(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(collaborativeWriteService.verify(principal.userId(), uploadId));
    }

    @DeleteMapping("/uploads/multipart/{uploadId}")
    ResponseEntity<Void> cancelMultipart(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("uploadId") UUID uploadId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        collaborativeWriteService.cancel(principal.userId(), uploadId);
        return ResponseEntity.noContent().build();
    }

    private void rejectIfDirectOnly() {
        StorageProperties props = storagePropertiesProvider.getIfAvailable();
        if (props != null && props.directOnlyTransfers()) {
            throw new ApiException(HttpStatus.CONFLICT, "direct-transfer-required",
                    "Direct Transfer Required",
                    "Use collaborative multipart direct uploads in this deployment mode.",
                    "DIRECT_TRANSFER_REQUIRED");
        }
    }

    private void enforceRateLimit(String key, int maxRequests) {
        var decision = rateLimiter.tryConsumeTokenBucket(key, maxRequests, RATE_WINDOW);
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }
    }

    private static ApiException storageUnavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "storage-unavailable",
                "Storage Temporarily Unavailable",
                "Could not read this file right now. Please try again shortly.",
                "STORAGE_UNAVAILABLE");
    }
}
