package com.objectstorage.sharing;

import com.objectstorage.activity.ActivityEventType;
import com.objectstorage.activity.ActivityService;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.common.validation.FilenameSanitizer;
import com.objectstorage.identity.IpAddressMasker;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.sharing.ShareService.PublicDownloadTarget;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.ObjectStreamHandle;
import com.objectstorage.storage.StorageProperties;
import com.objectstorage.storage.StorageResult;
import com.objectstorage.storage.StorageUrlSigner;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

/**
 * Anonymous application-proxied streaming download endpoint for valid sharing tokens.
 * Enforces IP rate limiting, live link/version/owner validation, strict download headers,
 * non-disclosing error payloads, zero DB transactions during streaming, and zero raw token logging.
 */
@RestController
@RequestMapping("/api/v1/public/shares")
class PublicShareController {

    private static final int STREAM_BUFFER_BYTES = 16_384;
    private static final int MAX_DOWNLOADS_PER_MIN = 30;
    private static final Duration RATE_WINDOW = Duration.ofMinutes(1);

    private final ShareService shareService;
    private final ActivityService activityService;
    private final RateLimiter rateLimiter;
    private final IpAddressMasker ipAddressMasker;
    private final ObjectProvider<ObjectStoragePort> storagePortProvider;
    private final ObjectProvider<StorageProperties> storagePropertiesProvider;
    private final ObjectProvider<StorageUrlSigner> urlSignerProvider;
    private final Clock clock;

    PublicShareController(ShareService shareService,
                          ActivityService activityService,
                          RateLimiter rateLimiter,
                          IpAddressMasker ipAddressMasker,
                          ObjectProvider<ObjectStoragePort> storagePortProvider,
                          ObjectProvider<StorageProperties> storagePropertiesProvider,
                          ObjectProvider<StorageUrlSigner> urlSignerProvider,
                          Clock clock) {
        this.shareService = Objects.requireNonNull(shareService);
        this.activityService = Objects.requireNonNull(activityService);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.ipAddressMasker = Objects.requireNonNull(ipAddressMasker);
        this.storagePortProvider = Objects.requireNonNull(storagePortProvider);
        this.storagePropertiesProvider = Objects.requireNonNull(storagePropertiesProvider);
        this.urlSignerProvider = Objects.requireNonNull(urlSignerProvider);
        this.clock = Objects.requireNonNull(clock);
    }

    @GetMapping("/{token}")
    ResponseEntity<StreamingResponseBody> downloadShared(
            @PathVariable("token") String token,
            HttpServletRequest request) {
        String rateKey = "share:public:ip:" + ipAddressMasker.resolveEffectiveIp(request);
        var decision = rateLimiter.tryConsumeTokenBucket(rateKey, MAX_DOWNLOADS_PER_MIN, RATE_WINDOW);
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }

        // Read-only DB validation completes BEFORE opening storage stream or signing URL.
        PublicDownloadTarget target = shareService.resolvePublicShare(token);

        StorageProperties props = storagePropertiesProvider.getIfAvailable();
        StorageUrlSigner signer = urlSignerProvider.getIfAvailable();
        if (props != null && props.directOnlyTransfers() && props.directDownloadsEnabled() && signer != null) {
            // Presigned URL TTL must never exceed 120 seconds OR the remaining share lifetime.
            long remainingSeconds = Duration.between(clock.instant(), target.expiresAt()).toSeconds();
            if (remainingSeconds <= 0L) {
                throw ShareService.shareUnavailable();
            }
            Duration presignedTtl = Duration.ofSeconds(Math.min(120L, remainingSeconds));
            // Cloud mode: redirect directly to short-lived pre-signed storage GET URL (zero bytes through Vercel).
            activityService.recordEventBestEffort(
                    target.ownerUserId(), target.fileId(), target.versionId(), null, target.displayName(),
                    ActivityEventType.SHARE_PUBLIC_DOWNLOAD_REQUESTED, target.sizeBytes(), null, null);
            var signed = signer.presignDownload(
                    target.objectKey(), target.displayName(), target.contentType(), presignedTtl);
            return ResponseEntity.status(HttpStatus.FOUND)
                    .location(signed.url())
                    .cacheControl(CacheControl.noStore())
                    .header("Pragma", "no-cache")
                    .header("Referrer-Policy", "no-referrer")
                    .header("X-Content-Type-Options", "nosniff")
                    .build();
        }

        ObjectStoragePort storage = storagePortProvider.getIfAvailable();
        if (storage == null) {
            activityService.recordEventBestEffort(
                    target.ownerUserId(), target.fileId(), target.versionId(), null, target.displayName(),
                    ActivityEventType.SHARE_PUBLIC_DOWNLOAD_FAILED, 0L, 0L, "STORAGE_UNAVAILABLE");
            throw storageUnavailable();
        }

        long startNanos = System.nanoTime();
        activityService.recordEventBestEffort(
                target.ownerUserId(), target.fileId(), target.versionId(), null, target.displayName(),
                ActivityEventType.SHARE_PUBLIC_DOWNLOAD_REQUESTED, target.sizeBytes(), null, null);

        StorageResult<ObjectStreamHandle> result = storage.getObject(target.objectKey());
        if (!result.isSuccess()) {
            long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            activityService.recordEventBestEffort(
                    target.ownerUserId(), target.fileId(), target.versionId(), null, target.displayName(),
                    ActivityEventType.SHARE_PUBLIC_DOWNLOAD_FAILED, 0L, durationMs, "GET_" + result.outcome().name());
            throw storageUnavailable();
        }

        ObjectStreamHandle handle = result.value();
        String fallback = FilenameSanitizer.asciiFallback(target.displayName());
        String encodedUtf8 = URLEncoder.encode(target.displayName(), StandardCharsets.UTF_8).replace("+", "%20");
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
                        target.ownerUserId(),
                        target.fileId(),
                        target.versionId(),
                        null,
                        target.displayName(),
                        ok
                                ? ActivityEventType.SHARE_PUBLIC_DOWNLOAD_COMPLETED
                                : ActivityEventType.SHARE_PUBLIC_DOWNLOAD_FAILED,
                        streamedBytes,
                        durationMs,
                        errCode);
            }
        };

        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(target.contentType()))
                .contentLength(target.sizeBytes())
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("Referrer-Policy", "no-referrer")
                .body(body);
    }

    private static ApiException storageUnavailable() {
        return new ApiException(
                HttpStatus.SERVICE_UNAVAILABLE, "storage-unavailable", "Storage Unavailable",
                "Object storage is temporarily unavailable. Please try again later.", "STORAGE_UNAVAILABLE");
    }
}
