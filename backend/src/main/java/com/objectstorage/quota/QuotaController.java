package com.objectstorage.quota;

import com.objectstorage.identity.AuthenticatedUser;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;

/**
 * Authenticated storage quota summary endpoint ({@code GET /api/v1/quota}).
 *
 * Always resolves the owner strictly from the trusted Spring Security principal — never
 * accepts or honors any client-supplied user ID parameter or header.
 */
@RestController
@RequestMapping("/api/v1/quota")
class QuotaController {

    private final QuotaService quotaService;

    QuotaController(QuotaService quotaService) {
        this.quotaService = Objects.requireNonNull(quotaService, "quotaService must not be null");
    }

    @GetMapping
    ResponseEntity<QuotaSummary> getQuota(@AuthenticationPrincipal AuthenticatedUser principal) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(quotaService.getQuotaSummary(principal.userId()));
    }
}
