package com.objectstorage.maintenance;

import com.objectstorage.common.exception.ProblemDetailFactory;
import com.objectstorage.maintenance.CloudMaintenanceService.MaintenanceReport;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;

/**
 * Secret-protected daily maintenance endpoint invoked by Vercel Cron:
 * {@code GET /api/internal/maintenance} with {@code Authorization: Bearer <CRON_SECRET>}.
 *
 * Fails closed whenever {@code CRON_SECRET} is blank or missing, compares tokens in constant time,
 * and never reflects secret material in logs or error payloads.
 */
@RestController
@RequestMapping("/api/internal")
class InternalMaintenanceController {

    private static final String BEARER_PREFIX = "Bearer ";

    private final CloudMaintenanceService maintenanceService;
    private final ProblemDetailFactory problemDetailFactory;
    private final byte[] expectedSecretBytes;

    InternalMaintenanceController(CloudMaintenanceService maintenanceService,
                                  ProblemDetailFactory problemDetailFactory,
                                  @Value("${app.maintenance.cron-secret:}") String cronSecret) {
        this.maintenanceService = Objects.requireNonNull(maintenanceService);
        this.problemDetailFactory = Objects.requireNonNull(problemDetailFactory);
        String trimmed = cronSecret != null ? cronSecret.trim() : "";
        this.expectedSecretBytes = trimmed.isEmpty() ? null : trimmed.getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping("/maintenance")
    ResponseEntity<MaintenanceReport> runDailyMaintenance(HttpServletRequest request,
                                                          HttpServletResponse response) throws Exception {
        if (!isAuthorized(request.getHeader(HttpHeaders.AUTHORIZATION))) {
            problemDetailFactory.writeResponse(
                    request,
                    response,
                    HttpStatus.UNAUTHORIZED,
                    "unauthorized",
                    "Unauthorized",
                    "Valid maintenance authorization is required.",
                    "CRON_UNAUTHORIZED");
            return null;
        }
        MaintenanceReport report = maintenanceService.runAll();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(report);
    }

    private boolean isAuthorized(String authHeader) {
        if (expectedSecretBytes == null || authHeader == null || !authHeader.startsWith(BEARER_PREFIX)) {
            return false;
        }
        String supplied = authHeader.substring(BEARER_PREFIX.length()).trim();
        if (supplied.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(expectedSecretBytes, supplied.getBytes(StandardCharsets.UTF_8));
    }
}
