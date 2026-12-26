package com.objectstorage.scanning;

import com.objectstorage.common.exception.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UploadAvailabilityGuardTest {

    @Test
    void allowsUploadsByDefaultWhenNotRestricted() {
        UploadAvailabilityGuard guard = new UploadAvailabilityGuard(false);
        assertFalse(guard.isRestrictedMode());
        assertDoesNotThrow(guard::requireUploadsAvailable);
    }

    @Test
    void failsClosedWith503ScannerUnavailableInRestrictedMode() {
        UploadAvailabilityGuard guard = new UploadAvailabilityGuard(true);
        assertTrue(guard.isRestrictedMode());
        ApiException ex = assertThrows(ApiException.class, guard::requireUploadsAvailable);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatus());
        assertEquals("SCANNER_UNAVAILABLE", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("Malware scanning is unavailable"));
        assertTrue(ex.getMessage().contains("Nothing was uploaded or quarantined"));
    }
}
