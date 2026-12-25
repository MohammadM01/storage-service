package com.objectstorage.sharing;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.common.validation.FilenameSanitizer;
import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.identity.RateLimiter;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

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
    private final ResourceAccessService accessService;
    private final RateLimiter rateLimiter;
    private final ObjectProvider<ObjectStoragePort> storagePortProvider;
    private final ObjectProvider<StorageProperties> storagePropertiesProvider;
    private final ObjectProvider<StorageUrlSigner> urlSignerProvider;

    SharedWithMeController(PrivateShareService privateShareService,
                           ResourceAccessService accessService,
                           RateLimiter rateLimiter,
                           ObjectProvider<ObjectStoragePort> storagePortProvider,
                           ObjectProvider<StorageProperties> storagePropertiesProvider,
                           ObjectProvider<StorageUrlSigner> urlSignerProvider) {
        this.privateShareService = Objects.requireNonNull(privateShareService);
        this.accessService = Objects.requireNonNull(accessService);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.storagePortProvider = Objects.requireNonNull(storagePortProvider);
        this.storagePropertiesProvider = Objects.requireNonNull(storagePropertiesProvider);
        this.urlSignerProvider = Objects.requireNonNull(urlSignerProvider);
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
