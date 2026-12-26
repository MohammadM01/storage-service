package com.objectstorage.scanning;

import com.objectstorage.common.exception.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Explicit fail-closed upload gate for restricted deployments where a private ClamAV
 * daemon cannot be co-located (for example, single-container free-tier hosts).
 *
 * When {@code malware.scan.restricted-uploads-disabled=true}
 * ({@code MALWARE_SCAN_RESTRICTED_MODE=true}), every cloud upload entry point rejects
 * immediately with HTTP 503 {@code SCANNER_UNAVAILABLE} before reserving quota or writing
 * bytes to object storage. Malware scanning is never bypassed, and unscanned files are
 * never marked CLEAN or exposed.
 */
@Component
public class UploadAvailabilityGuard {

    private final boolean restrictedUploadsDisabled;

    public UploadAvailabilityGuard(
            @Value("${malware.scan.restricted-uploads-disabled:false}") boolean restrictedUploadsDisabled) {
        this.restrictedUploadsDisabled = restrictedUploadsDisabled;
    }

    public boolean isRestrictedMode() {
        return restrictedUploadsDisabled;
    }

    public void requireUploadsAvailable() {
        if (restrictedUploadsDisabled) {
            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "scanner-unavailable",
                    "Uploads Temporarily Unavailable",
                    "Malware scanning is unavailable in this deployment, so new cloud uploads are paused. "
                            + "Nothing was uploaded or quarantined. "
                            + "Existing verified files, previews, downloads, sharing, and the local /demo workspace remain available.",
                    "SCANNER_UNAVAILABLE");
        }
    }
}
