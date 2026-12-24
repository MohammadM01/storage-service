package com.objectstorage.file;

import com.objectstorage.activity.ActivityEventType;
import com.objectstorage.activity.ActivityService;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.validation.FilenameSanitizer;
import com.objectstorage.file.FileLifecycleService.FileDownloadRef;
import com.objectstorage.file.FileLifecycleService.FileMetadataDto;
import com.objectstorage.file.FileLifecycleService.FilePageDto;
import com.objectstorage.identity.AuthService;
import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.navigation.NavigationService;
import com.objectstorage.navigation.NavigationService.AccessSource;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.ObjectStreamHandle;
import com.objectstorage.storage.StorageProperties;
import com.objectstorage.storage.StorageResult;
import com.objectstorage.storage.StorageUrlSigner;
import com.objectstorage.storage.s3.S3UrlSignerAdapter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/**
 * Owner-scoped file listing, metadata, streaming download, and soft-delete REST APIs.
 * Upload ({@code POST /api/v1/files}) lives in {@code com.objectstorage.upload.FileUploadController}
 * to keep module dependencies strictly acyclic ({@code upload -> file}).
 */
@RestController
@RequestMapping("/api/v1/files")
class FileController {

    private static final int STREAM_BUFFER_BYTES = 16_384;
    private static final java.util.Set<String> INLINE_PREVIEW_MIMES = java.util.Set.of(
            "image/png",
            "image/jpeg",
            "image/webp",
            "application/pdf",
            "video/mp4",
            "text/plain",
            "text/csv"
    );
    private static final java.util.Set<String> PRESIGNED_PREVIEW_MIMES = java.util.Set.of(
            "image/png",
            "image/jpeg",
            "image/webp",
            "application/pdf",
            "video/mp4"
    );
    private static final java.util.regex.Pattern RANGE_PATTERN =
            java.util.regex.Pattern.compile("^bytes=(\\d*)-(\\d*)$");

    private final FileLifecycleService fileLifecycleService;
    private final AuthService authService;
    private final ActivityService activityService;
    private final ObjectProvider<ObjectStoragePort> storagePortProvider;
    private final ObjectProvider<StorageUrlSigner> urlSignerProvider;
    private final ObjectProvider<StorageProperties> storagePropertiesProvider;
    private final ObjectProvider<NavigationService> navigationServiceProvider;

    FileController(FileLifecycleService fileLifecycleService,
                   AuthService authService,
                   ActivityService activityService,
                   ObjectProvider<ObjectStoragePort> storagePortProvider,
                   ObjectProvider<StorageUrlSigner> urlSignerProvider,
                   ObjectProvider<StorageProperties> storagePropertiesProvider,
                   ObjectProvider<NavigationService> navigationServiceProvider) {
        this.fileLifecycleService = Objects.requireNonNull(fileLifecycleService);
        this.authService = Objects.requireNonNull(authService);
        this.activityService = Objects.requireNonNull(activityService);
        this.storagePortProvider = Objects.requireNonNull(storagePortProvider);
        this.urlSignerProvider = Objects.requireNonNull(urlSignerProvider);
        this.storagePropertiesProvider = Objects.requireNonNull(storagePropertiesProvider);
        this.navigationServiceProvider = Objects.requireNonNull(navigationServiceProvider);
    }

    @GetMapping
    ResponseEntity<FilePageDto> listFiles(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @RequestParam(value = "sort", defaultValue = "updatedAt,desc") String sort,
            @RequestParam(value = "q", required = false) String query) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(fileLifecycleService.listActiveFiles(principal.userId(), query, page, size, sort));
    }

    @GetMapping("/{fileId}")
    ResponseEntity<FileMetadataDto> getFileMetadata(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @RequestParam(value = "recordAccess", defaultValue = "false") boolean recordAccess) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        FileMetadataDto metadata = fileLifecycleService.getActiveFileMetadata(principal.userId(), fileId);
        // Only record Recent access on explicit details view (never background scan/status polling!).
        if (recordAccess) {
            NavigationService nav = navigationServiceProvider.getIfAvailable();
            if (nav != null) {
                nav.recordMeaningfulAccessBestEffort(principal.userId(), metadata.fileId(), AccessSource.DETAILS_VIEW);
            }
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.ETAG, "\"v" + metadata.lockVersion() + "\"")
                .body(metadata);
    }

    @GetMapping("/{fileId}/content")
    ResponseEntity<StreamingResponseBody> downloadFile(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @RequestHeader(value = HttpHeaders.ACCEPT, required = false) String acceptHeader) {
        Objects.requireNonNull(principal, "Authenticated principal is required");

        // Read-only DB transaction completes BEFORE opening the object storage stream.
        FileDownloadRef ref = fileLifecycleService.getActiveDownloadInfo(principal.userId(), fileId);

        ObjectStoragePort storage = storagePortProvider.getIfAvailable();
        if (storage == null) {
            activityService.recordEventBestEffort(
                    principal.userId(), ref.fileId(), null, null, ref.displayName(),
                    ActivityEventType.DOWNLOAD_FAILED, 0L, 0L, "STORAGE_UNAVAILABLE");
            throw storageUnavailable();
        }

        // Skip thumbnail previews (Accept: image/*) when recording meaningful user downloads in Recent.
        boolean isThumbnailFetch = acceptHeader != null && acceptHeader.trim().toLowerCase(java.util.Locale.ROOT).startsWith("image/");
        if (!isThumbnailFetch) {
            NavigationService nav = navigationServiceProvider.getIfAvailable();
            if (nav != null) {
                nav.recordMeaningfulAccessBestEffort(principal.userId(), ref.fileId(), AccessSource.DOWNLOAD_REQUEST);
            }
        }

        // Record genuine download request before streaming begins (distinct from completion).
        long startNanos = System.nanoTime();
        activityService.recordEventBestEffort(
                principal.userId(), ref.fileId(), null, null, ref.displayName(),
                ActivityEventType.DOWNLOAD_REQUESTED, ref.sizeBytes(), null, null);

        StorageResult<ObjectStreamHandle> result = storage.getObject(ref.objectKey());
        if (!result.isSuccess()) {
            long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            activityService.recordEventBestEffort(
                    principal.userId(), ref.fileId(), null, null, ref.displayName(),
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
            boolean completedCleanly = false;
            String errorCode = null;
            try (ObjectStreamHandle autoClose = handle) {
                byte[] buffer = new byte[STREAM_BUFFER_BYTES];
                int read;
                while ((read = autoClose.inputStream().read(buffer)) != -1) {
                    outputStream.write(buffer, 0, read);
                    streamedBytes += read;
                }
                outputStream.flush();
                completedCleanly = true;
            } catch (Exception ex) {
                errorCode = "STREAM_INTERRUPTED";
                throw ex;
            } finally {
                // Zero DB writes per chunk; single isolated event recorded after stream closes.
                long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
                activityService.recordEventBestEffort(
                        ownerId,
                        ref.fileId(),
                        null,
                        null,
                        ref.displayName(),
                        completedCleanly
                                ? ActivityEventType.DOWNLOAD_STREAM_COMPLETED
                                : ActivityEventType.DOWNLOAD_FAILED,
                        streamedBytes,
                        durationMs,
                        errorCode);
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

    record DownloadUrlRequest(UUID versionId) {
    }

    record DownloadUrlResponse(
            String downloadUrl,
            String method,
            java.time.Instant expiresAt,
            String filename,
            String contentType,
            long sizeBytes
    ) {
        @Override
        public String toString() {
            return "DownloadUrlResponse{method='" + method + "', expiresAt=" + expiresAt + ", downloadUrl=[REDACTED]}";
        }
    }

    /**
     * Issues a short-lived (<= 5 min) SigV4 pre-signed GET URL for the authenticated owner.
     * Note: once issued, a pre-signed URL may remain usable until expiry after access changes.
     * Records {@code DOWNLOAD_URL_ISSUED} — never counted as a completed download.
     */
    @PostMapping("/{fileId}/download-url")
    ResponseEntity<DownloadUrlResponse> issueDownloadUrl(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @RequestParam(value = "versionId", required = false) UUID queryVersionId,
            @RequestBody(required = false) DownloadUrlRequest body) {
        Objects.requireNonNull(principal, "Authenticated principal is required");

        if (!authService.isUserActive(principal.userId())) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN, "account-disabled", "Account Disabled",
                    "This account is not active.", "ACCOUNT_DISABLED");
        }

        StorageProperties props = storagePropertiesProvider.getIfAvailable();
        StorageUrlSigner signer = urlSignerProvider.getIfAvailable();
        if (props == null || !props.directDownloadsEnabled() || signer == null) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "direct-download-disabled", "Direct Downloads Unavailable",
                    "Direct pre-signed downloads are disabled. Use the standard download endpoint.",
                    "DIRECT_TRANSFER_DISABLED");
        }

        UUID requestedVersionId = queryVersionId != null
                ? queryVersionId
                : (body != null ? body.versionId() : null);

        FileDownloadRef ref = requestedVersionId != null
                ? fileLifecycleService.getDownloadInfoForVersion(principal.userId(), fileId, requestedVersionId)
                : fileLifecycleService.getActiveDownloadInfo(principal.userId(), fileId);

        StorageUrlSigner.PresignedRequest signed = signer.presignDownload(
                ref.objectKey(),
                ref.displayName(),
                ref.contentType(),
                S3UrlSignerAdapter.MAX_DOWNLOAD_TTL);

        // Record URL issuance strictly WITHOUT bytesTransferred or completion claims.
        NavigationService nav = navigationServiceProvider.getIfAvailable();
        if (nav != null) {
            nav.recordMeaningfulAccessBestEffort(principal.userId(), ref.fileId(), AccessSource.DOWNLOAD_URL);
        }
        activityService.recordEventBestEffort(
                principal.userId(),
                ref.fileId(),
                requestedVersionId,
                null,
                ref.displayName(),
                ActivityEventType.DOWNLOAD_URL_ISSUED,
                null,
                null,
                null);

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Pragma", "no-cache")
                .body(new DownloadUrlResponse(
                        signed.url().toString(),
                        signed.method(),
                        signed.expiresAt(),
                        ref.displayName(),
                        ref.contentType(),
                        ref.sizeBytes()));
    }

    /**
     * Authenticated, sandboxed streaming preview endpoint supporting HTTP byte-range requests
     * ({@code 206 Partial Content}) for video seeking and bounded text/CSV reads.
     *
     * Security invariants:
     * - Reuses active-account, ownership, active ancestor, version, and malware-CLEAN gates.
     * - Serves {@code Content-Disposition: inline} strictly for server-validated safe preview MIMEs.
     * - Always sets {@code X-Content-Type-Options: nosniff}, {@code Referrer-Policy: no-referrer},
     *   {@code Cache-Control: private, no-store}, and {@code Content-Security-Policy: default-src 'none'; sandbox}.
     * - Records Recent access strictly when {@code recordAccess=true} (never on Range seek chunks).
     */
    @GetMapping("/{fileId}/preview")
    ResponseEntity<StreamingResponseBody> previewFile(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @RequestParam(value = "versionId", required = false) UUID versionId,
            @RequestParam(value = "recordAccess", defaultValue = "false") boolean recordAccess,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader) {
        Objects.requireNonNull(principal, "Authenticated principal is required");

        FileDownloadRef ref = versionId != null
                ? fileLifecycleService.getDownloadInfoForVersion(principal.userId(), fileId, versionId)
                : fileLifecycleService.getActiveDownloadInfo(principal.userId(), fileId);

        String normalizedMime = ref.contentType() == null
                ? ""
                : ref.contentType().split(";")[0].trim().toLowerCase(java.util.Locale.ROOT);
        boolean allowInline = INLINE_PREVIEW_MIMES.contains(normalizedMime);

        ObjectStoragePort storage = storagePortProvider.getIfAvailable();
        if (storage == null) {
            throw storageUnavailable();
        }

        if (recordAccess && rangeHeader == null) {
            NavigationService nav = navigationServiceProvider.getIfAvailable();
            if (nav != null) {
                nav.recordMeaningfulAccessBestEffort(
                        principal.userId(),
                        ref.fileId(),
                        versionId != null ? AccessSource.VERSION_ACCESS : AccessSource.DETAILS_VIEW);
            }
        }

        long totalSize = ref.sizeBytes();
        boolean isPartial = false;
        long rangeStart = 0L;
        long rangeEnd = totalSize > 0L ? totalSize - 1L : 0L;

        if (rangeHeader != null && !rangeHeader.isBlank()) {
            java.util.regex.Matcher matcher = RANGE_PATTERN.matcher(rangeHeader.trim());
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
                    if (suffix <= 0L) {
                        throw new NumberFormatException("Non-positive suffix");
                    }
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

        ResponseEntity.BodyBuilder builder = ResponseEntity
                .status(isPartial ? HttpStatus.PARTIAL_CONTENT : HttpStatus.OK)
                .contentType(MediaType.parseMediaType(allowInline ? normalizedMime : "application/octet-stream"))
                .contentLength(contentLength)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("Referrer-Policy", "no-referrer")
                .header("Content-Security-Policy", "default-src 'none'; sandbox");
        if (isPartial) {
            builder.header(HttpHeaders.CONTENT_RANGE, "bytes " + rangeStart + "-" + rangeEnd + "/" + totalSize);
        }
        return builder.body(body);
    }

    /**
     * Issues a short-lived (<= 5 min) SigV4 inline pre-signed GET URL strictly for server-validated
     * safe binary preview types (PNG, JPEG, WEBP, PDF, MP4).
     */
    @PostMapping("/{fileId}/preview-url")
    ResponseEntity<DownloadUrlResponse> issuePreviewUrl(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @RequestParam(value = "versionId", required = false) UUID queryVersionId,
            @RequestParam(value = "renewal", defaultValue = "false") boolean renewal,
            @RequestBody(required = false) DownloadUrlRequest body) {
        Objects.requireNonNull(principal, "Authenticated principal is required");

        if (!authService.isUserActive(principal.userId())) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN, "account-disabled", "Account Disabled",
                    "This account is not active.", "ACCOUNT_DISABLED");
        }

        StorageProperties props = storagePropertiesProvider.getIfAvailable();
        StorageUrlSigner signer = urlSignerProvider.getIfAvailable();
        if (props == null || !props.directDownloadsEnabled() || signer == null) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "direct-download-disabled", "Direct Preview Unavailable",
                    "Direct pre-signed previews are disabled. Use the authenticated preview stream.",
                    "DIRECT_TRANSFER_DISABLED");
        }

        UUID requestedVersionId = queryVersionId != null
                ? queryVersionId
                : (body != null ? body.versionId() : null);

        FileDownloadRef ref = requestedVersionId != null
                ? fileLifecycleService.getDownloadInfoForVersion(principal.userId(), fileId, requestedVersionId)
                : fileLifecycleService.getActiveDownloadInfo(principal.userId(), fileId);

        String normalizedMime = ref.contentType() == null
                ? ""
                : ref.contentType().split(";")[0].trim().toLowerCase(java.util.Locale.ROOT);
        if (!PRESIGNED_PREVIEW_MIMES.contains(normalizedMime)) {
            throw new ApiException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "preview-not-supported",
                    "Preview Not Supported",
                    "Direct inline preview is not available for this file type.",
                    "PREVIEW_UNSUPPORTED");
        }

        StorageUrlSigner.PresignedRequest signed = signer.presignPreview(
                ref.objectKey(),
                ref.displayName(),
                normalizedMime,
                S3UrlSignerAdapter.MAX_DOWNLOAD_TTL);

        if (!renewal) {
            NavigationService nav = navigationServiceProvider.getIfAvailable();
            if (nav != null) {
                nav.recordMeaningfulAccessBestEffort(
                        principal.userId(),
                        ref.fileId(),
                        requestedVersionId != null ? AccessSource.VERSION_ACCESS : AccessSource.DETAILS_VIEW);
            }
        }

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Pragma", "no-cache")
                .header("Referrer-Policy", "no-referrer")
                .body(new DownloadUrlResponse(
                        signed.url().toString(),
                        signed.method(),
                        signed.expiresAt(),
                        ref.displayName(),
                        normalizedMime,
                        ref.sizeBytes()));
    }

    record RenameFileRequest(
            @NotBlank(message = "Display name is required.")
            @Size(max = 255, message = "Display name must not exceed 255 characters.")
            String displayName
    ) {
    }

    @PatchMapping("/{fileId}")
    ResponseEntity<FileMetadataDto> renameFile(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @Valid @RequestBody RenameFileRequest request,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        FileMetadataDto updated = fileLifecycleService.renameFile(
                principal.userId(), fileId, request.displayName(), ifMatch);
        return ResponseEntity.ok()
                .header(HttpHeaders.ETAG, "\"v" + updated.lockVersion() + "\"")
                .body(updated);
    }

    @DeleteMapping("/{fileId}")
    ResponseEntity<Void> softDeleteFile(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        fileLifecycleService.softDeleteFile(principal.userId(), fileId, ifMatch);
        return ResponseEntity.noContent().build();
    }

    private static ApiException storageUnavailable() {
        return new ApiException(
                HttpStatus.SERVICE_UNAVAILABLE, "storage-unavailable", "Storage Unavailable",
                "Object storage is temporarily unavailable. Please try again later.", "STORAGE_UNAVAILABLE");
    }
}
