package com.objectstorage.sharing;

import com.objectstorage.activity.ActivityEventType;
import com.objectstorage.activity.ActivityService;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.common.validation.FilenameSanitizer;
import com.objectstorage.identity.IpAddressMasker;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.security.SecurityEventService;
import com.objectstorage.sharing.ShareService.PublicDownloadTarget;
import com.objectstorage.sharing.ShareService.PublicShareMetaDto;
import com.objectstorage.sharing.ShareService.PublicShareSnapshot;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.ObjectStreamHandle;
import com.objectstorage.storage.StorageProperties;
import com.objectstorage.storage.StorageResult;
import com.objectstorage.storage.StorageUrlSigner;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Anonymous public sharing endpoints supporting:
 * - Safe metadata discovery ({@code GET /{token}/meta}) that hides ALL file info when locked.
 * - CSRF-protected, rate-limited password unlock ({@code POST /{token}/unlock}) with session-bound grants.
 * - Sandboxed streaming preview with RFC 9110 Range support ({@code GET /{token}/preview}).
 * - Atomic download authorization ({@code POST /{token}/download}) returning direct SigV4 GET or
 *   single-use proxy stream URL ({@code GET /{token}/stream}).
 * - Backward-compatible direct download ({@code GET /{token}}) strictly enforcing password, access mode,
 *   expiration, revocation, and atomic download limits.
 */
@RestController
@RequestMapping("/api/v1/public/shares")
class PublicShareController {

    private static final int STREAM_BUFFER_BYTES = 16_384;
    private static final int MAX_DOWNLOADS_PER_MIN = 30;
    private static final int MAX_META_PER_MIN = 60;
    private static final int MAX_PREVIEW_PER_MIN = 120;
    private static final int MAX_UNLOCK_IP_PER_MIN = 10;
    private static final int MAX_UNLOCK_LINK_PER_15M = 20;
    private static final Duration ONE_MIN = Duration.ofMinutes(1);
    private static final Duration FIFTEEN_MIN = Duration.ofMinutes(15);
    private static final Pattern RANGE_PATTERN = Pattern.compile("^bytes=(\\d*)-(\\d*)$");
    private static final String DIRECT_TRANSFER_CAVEAT =
            "Short-lived direct download links remain valid briefly until expiration even if the download limit is reached.";

    private final ShareService shareService;
    private final ShareSessionGrantManager grantManager;
    private final ActivityService activityService;
    private final RateLimiter rateLimiter;
    private final IpAddressMasker ipAddressMasker;
    private final ObjectProvider<ObjectStoragePort> storagePortProvider;
    private final ObjectProvider<StorageProperties> storagePropertiesProvider;
    private final ObjectProvider<StorageUrlSigner> urlSignerProvider;
    private final Clock clock;
    private SecurityEventService securityEventService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSecurityEventService(SecurityEventService securityEventService) {
        this.securityEventService = securityEventService;
    }

    PublicShareController(ShareService shareService,
                          ShareSessionGrantManager grantManager,
                          ActivityService activityService,
                          RateLimiter rateLimiter,
                          IpAddressMasker ipAddressMasker,
                          ObjectProvider<ObjectStoragePort> storagePortProvider,
                          ObjectProvider<StorageProperties> storagePropertiesProvider,
                          ObjectProvider<StorageUrlSigner> urlSignerProvider,
                          Clock clock) {
        this.shareService = Objects.requireNonNull(shareService);
        this.grantManager = Objects.requireNonNull(grantManager);
        this.activityService = Objects.requireNonNull(activityService);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.ipAddressMasker = Objects.requireNonNull(ipAddressMasker);
        this.storagePortProvider = Objects.requireNonNull(storagePortProvider);
        this.storagePropertiesProvider = Objects.requireNonNull(storagePropertiesProvider);
        this.urlSignerProvider = Objects.requireNonNull(urlSignerProvider);
        this.clock = Objects.requireNonNull(clock);
    }

    record UnlockShareRequest(
            @NotBlank(message = "Password is required.")
            @Size(max = ShareService.MAX_PASSWORD_LENGTH, message = "Password exceeds maximum length.")
            String password
    ) {
        @Override
        public String toString() {
            return "UnlockShareRequest{password=[REDACTED]}";
        }
    }

    record PublicDownloadResponse(
            String mode,
            String downloadUrl,
            Instant expiresAt,
            String displayName,
            String contentType,
            long sizeBytes,
            Integer maxDownloads,
            int downloadsConsumed,
            Integer remainingDownloads,
            boolean alreadyRedeemed,
            String directTransferCaveat
    ) {
        @Override
        public String toString() {
            return "PublicDownloadResponse{mode=" + mode + ", downloadUrl=[REDACTED]}";
        }
    }

    @GetMapping("/{token}/meta")
    ResponseEntity<PublicShareMetaDto> getShareMeta(
            @PathVariable("token") String token,
            @RequestParam(value = "recordView", defaultValue = "true") boolean recordView,
            HttpServletRequest request) {
        enforceRateLimit("share:meta:ip:" + ipAddressMasker.resolveEffectiveIp(request), MAX_META_PER_MIN, ONE_MIN);

        PublicShareSnapshot snap = shareService.loadValidSnapshot(token);
        ShareSessionGrantManager.ValidGrant grant = snap.passwordProtected()
                ? grantManager.getValidGrant(request, snap.shareLinkId(), snap.policyRevision())
                : null;
        if (snap.passwordProtected() && grant == null) {
            // Disclose ZERO file metadata, filename, size, expiry, or access policy before unlock!
            PublicShareMetaDto locked = new PublicShareMetaDto(
                    true, true, null, null, 0L, null, null,
                    false, false, false, false,
                    null, null, null, null, null);
            return applyPublicHeaders(ResponseEntity.ok()).body(locked);
        }

        if (recordView) {
            shareService.recordAuthorizedView(snap.shareLinkId());
        }
        return applyPublicHeaders(ResponseEntity.ok()).body(toUnlockedMeta(snap, grant != null ? grant.expiresAt() : null));
    }

    @PostMapping("/{token}/unlock")
    ResponseEntity<PublicShareMetaDto> unlockShare(
            @PathVariable("token") String token,
            @Valid @RequestBody UnlockShareRequest body,
            HttpServletRequest request) {
        String ip = ipAddressMasker.resolveEffectiveIp(request);
        // Apply strict IP + link-hash rate limits BEFORE running Argon2id verification.
        enforceRateLimit("share:unlock:ip:" + ip, MAX_UNLOCK_IP_PER_MIN, ONE_MIN);
        String tokenHashPrefix = ShareService.sha256Hex(token == null ? "" : token.trim()).substring(0, 16);
        enforceRateLimit("share:unlock:link:" + tokenHashPrefix, MAX_UNLOCK_LINK_PER_15M, FIFTEEN_MIN);

        PublicShareSnapshot snap = shareService.loadValidSnapshot(token);
        if (!snap.passwordProtected()) {
            return applyPublicHeaders(ResponseEntity.ok()).body(toUnlockedMeta(snap, null));
        }

        if (!shareService.verifySharePassword(snap, body.password())) {
            if (securityEventService != null) {
                securityEventService.recordSafely(
                        "SHARE_PASSWORD_FAILED",
                        "LOW",
                        "CONFIRMED",
                        snap.ownerUserId(),
                        null,
                        null,
                        null,
                        "Failed password attempt on a protected share link.",
                        "share-pw-fail:" + snap.shareLinkId(),
                        false,
                        null,
                        null,
                        "/shares",
                        false,
                        false,
                        null,
                        null);
            }
            throw ShareService.sharePasswordInvalid();
        }

        Instant grantExpiresAt = grantManager.storeGrant(
                request, snap.shareLinkId(), snap.policyRevision(), snap.expiresAt());
        shareService.recordAuthorizedView(snap.shareLinkId());
        return applyPublicHeaders(ResponseEntity.ok()).body(toUnlockedMeta(snap, grantExpiresAt));
    }

    @GetMapping("/{token}/preview")
    ResponseEntity<StreamingResponseBody> previewShared(
            @PathVariable("token") String token,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader,
            HttpServletRequest request) {
        enforceRateLimit("share:preview:ip:" + ipAddressMasker.resolveEffectiveIp(request), MAX_PREVIEW_PER_MIN, ONE_MIN);

        PublicShareSnapshot snap = shareService.loadValidSnapshot(token);
        if (snap.passwordProtected()
                && grantManager.getValidGrant(request, snap.shareLinkId(), snap.policyRevision()) == null) {
            throw ShareService.sharePasswordRequired();
        }
        if (!snap.canPreview()) {
            throw ShareService.sharePreviewForbidden();
        }
        String normalizedMime = snap.normalizedMime();
        boolean isInlineSafe = ShareService.INLINE_PREVIEW_MIMES.contains(normalizedMime);
        boolean isClientDoc = ShareService.CLIENT_DOCUMENT_PREVIEW_MIMES.contains(normalizedMime);
        if (!isInlineSafe && !isClientDoc) {
            throw new ApiException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "preview-not-supported", "Preview Not Supported",
                    "Online preview is not supported for this file type.", "PREVIEW_UNSUPPORTED");
        }

        ObjectStoragePort storage = storagePortProvider.getIfAvailable();
        if (storage == null) {
            throw storageUnavailable();
        }

        long totalSize = snap.sizeBytes();
        boolean isPartial = false;
        long rangeStart = 0L;
        long rangeEnd = totalSize > 0L ? totalSize - 1L : 0L;

        if (rangeHeader != null && !rangeHeader.isBlank()) {
            Matcher matcher = RANGE_PATTERN.matcher(rangeHeader.trim());
            if (!matcher.matches() || totalSize <= 0L) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + Math.max(0L, totalSize))
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .header("X-Robots-Tag", "noindex, nofollow")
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
                        .header("X-Robots-Tag", "noindex, nofollow")
                        .build();
            }
            if (rangeStart < 0L || rangeStart >= totalSize || rangeEnd < rangeStart) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + totalSize)
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .header("X-Robots-Tag", "noindex, nofollow")
                        .build();
            }
            isPartial = true;
        }

        StorageResult<ObjectStreamHandle> result = isPartial
                ? storage.getObjectRange(snap.objectKey(), rangeStart, rangeEnd)
                : storage.getObject(snap.objectKey());
        if (!result.isSuccess()) {
            throw storageUnavailable();
        }

        ObjectStreamHandle handle = result.value();
        long contentLength = isPartial ? (rangeEnd - rangeStart + 1L) : totalSize;
        String fallback = FilenameSanitizer.asciiFallback(snap.displayName());
        String encodedUtf8 = URLEncoder.encode(snap.displayName(), StandardCharsets.UTF_8).replace("+", "%20");
        String disposition = (isInlineSafe ? "inline" : "attachment")
                + "; filename=\"" + fallback + "\"; filename*=UTF-8''" + encodedUtf8;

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

        ResponseEntity.BodyBuilder builder = applyPublicHeaders(
                ResponseEntity.status(isPartial ? HttpStatus.PARTIAL_CONTENT : HttpStatus.OK))
                .contentType(MediaType.parseMediaType(isInlineSafe ? normalizedMime : "application/octet-stream"))
                .contentLength(contentLength)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .header("Content-Security-Policy", "default-src 'none'; sandbox");
        if (isPartial) {
            builder.header(HttpHeaders.CONTENT_RANGE, "bytes " + rangeStart + "-" + rangeEnd + "/" + totalSize);
        }
        return builder.body(body);
    }

    @PostMapping("/{token}/download")
    ResponseEntity<PublicDownloadResponse> authorizeDownload(
            @PathVariable("token") String token,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            HttpServletRequest request) {
        enforceRateLimit("share:public:ip:" + ipAddressMasker.resolveEffectiveIp(request), MAX_DOWNLOADS_PER_MIN, ONE_MIN);

        PublicShareSnapshot snap = shareService.loadValidSnapshot(token);
        boolean grantValid = !snap.passwordProtected()
                || grantManager.getValidGrant(request, snap.shareLinkId(), snap.policyRevision()) != null;

        StorageProperties props = storagePropertiesProvider.getIfAvailable();
        StorageUrlSigner signer = urlSignerProvider.getIfAvailable();
        boolean useDirect = props != null && props.directOnlyTransfers() && props.directDownloadsEnabled() && signer != null;
        if (!useDirect && storagePortProvider.getIfAvailable() == null) {
            throw storageUnavailable();
        }

        PublicDownloadTarget target = shareService.consumeDownloadAuthorization(token, grantValid, idempotencyKey);

        if (useDirect) {
            long remainingSeconds = Duration.between(clock.instant(), target.expiresAt()).toSeconds();
            if (remainingSeconds <= 0L) {
                if (!target.alreadyRedeemed()) {
                    shareService.releaseFailedDownloadAuthorization(target.shareLinkId(), idempotencyKey);
                }
                throw ShareService.shareUnavailable();
            }
            Duration presignedTtl = Duration.ofSeconds(Math.min(120L, remainingSeconds));
            StorageUrlSigner.PresignedRequest signed;
            try {
                signed = signer.presignDownload(
                        target.objectKey(), target.displayName(), target.contentType(), presignedTtl);
            } catch (RuntimeException ex) {
                if (!target.alreadyRedeemed()) {
                    shareService.releaseFailedDownloadAuthorization(target.shareLinkId(), idempotencyKey);
                }
                activityService.recordEventBestEffort(
                        target.ownerUserId(), target.fileId(), target.versionId(), null, target.displayName(),
                        ActivityEventType.SHARE_PUBLIC_DOWNLOAD_FAILED, 0L, 0L, "SIGN_FAILED");
                throw storageUnavailable();
            }
            activityService.recordEventBestEffort(
                    target.ownerUserId(), target.fileId(), target.versionId(), null, target.displayName(),
                    ActivityEventType.SHARE_PUBLIC_DOWNLOAD_REQUESTED, target.sizeBytes(), null, null);
            return applyPublicHeaders(ResponseEntity.ok()).body(new PublicDownloadResponse(
                    "DIRECT",
                    signed.url().toString(),
                    signed.expiresAt(),
                    target.displayName(),
                    target.contentType(),
                    target.sizeBytes(),
                    target.maxDownloads(),
                    target.downloadsConsumed(),
                    target.remainingDownloads(),
                    target.alreadyRedeemed(),
                    DIRECT_TRANSFER_CAVEAT));
        }

        // Local/proxy mode: issue a short-lived single-use nonce bound to this session.
        String nonce = grantManager.issueStreamNonce(request, target.shareLinkId(), snap.policyRevision(), target.expiresAt());
        Instant streamExpires = clock.instant().plus(ShareSessionGrantManager.STREAM_NONCE_TTL);
        if (target.expiresAt().isBefore(streamExpires)) {
            streamExpires = target.expiresAt();
        }
        String streamPath = "/api/v1/public/shares/" + token.trim() + "/stream?grant=" + nonce;
        return applyPublicHeaders(ResponseEntity.ok()).body(new PublicDownloadResponse(
                "PROXY",
                streamPath,
                streamExpires,
                target.displayName(),
                target.contentType(),
                target.sizeBytes(),
                target.maxDownloads(),
                target.downloadsConsumed(),
                target.remainingDownloads(),
                target.alreadyRedeemed(),
                null));
    }

    @GetMapping("/{token}/stream")
    ResponseEntity<StreamingResponseBody> streamAuthorizedDownload(
            @PathVariable("token") String token,
            @RequestParam("grant") String nonce,
            HttpServletRequest request) {
        enforceRateLimit("share:stream:ip:" + ipAddressMasker.resolveEffectiveIp(request), MAX_DOWNLOADS_PER_MIN, ONE_MIN);

        PublicShareSnapshot snap = shareService.loadValidSnapshot(token);
        if (!grantManager.consumeStreamNonce(request, nonce, snap.shareLinkId(), snap.policyRevision())) {
            throw new ApiException(
                    HttpStatus.UNAUTHORIZED, "share-download-grant-invalid", "Download Authorization Expired",
                    "This download authorization has expired or was already used. Click Download again.",
                    "SHARE_DOWNLOAD_GRANT_INVALID");
        }
        if (!snap.canDownload()) {
            throw ShareService.shareDownloadForbidden();
        }
        return streamObjectAttachment(snap.ownerUserId(), snap.fileId(), snap.versionId(),
                snap.displayName(), snap.objectKey(), snap.contentType(), snap.sizeBytes());
    }

    /**
     * Backward-compatible direct download endpoint for unprotected download-allowed links.
     * Strictly enforces password protection, access mode, expiry, revocation, and atomic download limits.
     */
    @GetMapping("/{token}")
    ResponseEntity<StreamingResponseBody> downloadShared(
            @PathVariable("token") String token,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            HttpServletRequest request) {
        enforceRateLimit("share:public:ip:" + ipAddressMasker.resolveEffectiveIp(request), MAX_DOWNLOADS_PER_MIN, ONE_MIN);

        PublicShareSnapshot snap = shareService.loadValidSnapshot(token);
        boolean grantValid = !snap.passwordProtected()
                || grantManager.getValidGrant(request, snap.shareLinkId(), snap.policyRevision()) != null;

        StorageProperties props = storagePropertiesProvider.getIfAvailable();
        StorageUrlSigner signer = urlSignerProvider.getIfAvailable();
        boolean useDirect = props != null && props.directOnlyTransfers() && props.directDownloadsEnabled() && signer != null;
        if (!useDirect && storagePortProvider.getIfAvailable() == null) {
            throw storageUnavailable();
        }

        PublicDownloadTarget target = shareService.consumeDownloadAuthorization(token, grantValid, idempotencyKey);

        if (useDirect) {
            long remainingSeconds = Duration.between(clock.instant(), target.expiresAt()).toSeconds();
            if (remainingSeconds <= 0L) {
                if (!target.alreadyRedeemed()) {
                    shareService.releaseFailedDownloadAuthorization(target.shareLinkId(), idempotencyKey);
                }
                throw ShareService.shareUnavailable();
            }
            Duration presignedTtl = Duration.ofSeconds(Math.min(120L, remainingSeconds));
            StorageUrlSigner.PresignedRequest signed;
            try {
                signed = signer.presignDownload(
                        target.objectKey(), target.displayName(), target.contentType(), presignedTtl);
            } catch (RuntimeException ex) {
                if (!target.alreadyRedeemed()) {
                    shareService.releaseFailedDownloadAuthorization(target.shareLinkId(), idempotencyKey);
                }
                activityService.recordEventBestEffort(
                        target.ownerUserId(), target.fileId(), target.versionId(), null, target.displayName(),
                        ActivityEventType.SHARE_PUBLIC_DOWNLOAD_FAILED, 0L, 0L, "SIGN_FAILED");
                throw storageUnavailable();
            }
            activityService.recordEventBestEffort(
                    target.ownerUserId(), target.fileId(), target.versionId(), null, target.displayName(),
                    ActivityEventType.SHARE_PUBLIC_DOWNLOAD_REQUESTED, target.sizeBytes(), null, null);
            return applyPublicHeaders(ResponseEntity.status(HttpStatus.FOUND))
                    .location(signed.url())
                    .build();
        }

        try {
            return streamObjectAttachment(target.ownerUserId(), target.fileId(), target.versionId(),
                    target.displayName(), target.objectKey(), target.contentType(), target.sizeBytes());
        } catch (RuntimeException ex) {
            if (!target.alreadyRedeemed()) {
                shareService.releaseFailedDownloadAuthorization(target.shareLinkId(), idempotencyKey);
            }
            throw ex;
        }
    }

    private ResponseEntity<StreamingResponseBody> streamObjectAttachment(java.util.UUID ownerUserId,
                                                                         java.util.UUID fileId,
                                                                         java.util.UUID versionId,
                                                                         String displayName,
                                                                         String objectKey,
                                                                         String contentType,
                                                                         long sizeBytes) {
        ObjectStoragePort storage = storagePortProvider.getIfAvailable();
        if (storage == null) {
            activityService.recordEventBestEffort(
                    ownerUserId, fileId, versionId, null, displayName,
                    ActivityEventType.SHARE_PUBLIC_DOWNLOAD_FAILED, 0L, 0L, "STORAGE_UNAVAILABLE");
            throw storageUnavailable();
        }

        long startNanos = System.nanoTime();
        activityService.recordEventBestEffort(
                ownerUserId, fileId, versionId, null, displayName,
                ActivityEventType.SHARE_PUBLIC_DOWNLOAD_REQUESTED, sizeBytes, null, null);

        StorageResult<ObjectStreamHandle> result = storage.getObject(objectKey);
        if (!result.isSuccess()) {
            long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            activityService.recordEventBestEffort(
                    ownerUserId, fileId, versionId, null, displayName,
                    ActivityEventType.SHARE_PUBLIC_DOWNLOAD_FAILED, 0L, durationMs, "GET_" + result.outcome().name());
            throw storageUnavailable();
        }

        ObjectStreamHandle handle = result.value();
        String fallback = FilenameSanitizer.asciiFallback(displayName);
        String encodedUtf8 = URLEncoder.encode(displayName, StandardCharsets.UTF_8).replace("+", "%20");
        String disposition = "attachment; filename=\"" + fallback + "\"; filename*=UTF-8''" + encodedUtf8;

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
                        ownerUserId,
                        fileId,
                        versionId,
                        null,
                        displayName,
                        ok
                                ? ActivityEventType.SHARE_PUBLIC_DOWNLOAD_COMPLETED
                                : ActivityEventType.SHARE_PUBLIC_DOWNLOAD_FAILED,
                        streamedBytes,
                        durationMs,
                        errCode);
            }
        };

        return applyPublicHeaders(ResponseEntity.ok())
                .contentType(MediaType.parseMediaType(contentType))
                .contentLength(sizeBytes)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .body(body);
    }

    private void enforceRateLimit(String key, int max, Duration window) {
        var decision = rateLimiter.tryConsumeTokenBucket(key, max, window);
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }
    }

    private static PublicShareMetaDto toUnlockedMeta(PublicShareSnapshot s, Instant grantExpiresAt) {
        boolean exhausted = s.maxDownloads() != null && s.downloadsConsumed() >= s.maxDownloads();
        return new PublicShareMetaDto(
                false,
                s.passwordProtected(),
                s.displayName(),
                s.normalizedMime(),
                s.sizeBytes(),
                s.versionNumber(),
                s.accessMode(),
                s.canPreview(),
                s.canDownload(),
                s.previewSupported(),
                exhausted,
                s.maxDownloads(),
                s.downloadsConsumed(),
                s.remainingDownloads(),
                s.expiresAt(),
                grantExpiresAt);
    }

    private static ResponseEntity.BodyBuilder applyPublicHeaders(ResponseEntity.BodyBuilder builder) {
        return builder
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("Pragma", "no-cache")
                .header("Referrer-Policy", "no-referrer")
                .header("X-Robots-Tag", "noindex, nofollow")
                .header("X-Content-Type-Options", "nosniff");
    }

    private static ApiException storageUnavailable() {
        return new ApiException(
                HttpStatus.SERVICE_UNAVAILABLE, "storage-unavailable", "Storage Unavailable",
                "Object storage is temporarily unavailable. Please try again later.", "STORAGE_UNAVAILABLE");
    }
}
