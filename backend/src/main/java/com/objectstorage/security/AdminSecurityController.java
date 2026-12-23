package com.objectstorage.security;

import com.objectstorage.identity.AuthenticatedUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin/security")
@PreAuthorize("hasRole('ADMIN')")
class AdminSecurityController {

    private final SecurityEventService securityEventService;

    AdminSecurityController(SecurityEventService securityEventService) {
        this.securityEventService = Objects.requireNonNull(securityEventService);
    }

    record UpdateIncidentRequest(
            @NotBlank @Size(max = 32) String incidentStatus,
            @Size(max = 1000) String internalNotes
    ) {}

    @GetMapping("/summary")
    ResponseEntity<SecurityEventService.AdminSecuritySummaryDto> summary() {
        return ResponseEntity.ok(securityEventService.getAdminSummary());
    }

    @GetMapping("/events")
    ResponseEntity<SecurityEventService.SecurityEventAdminPageDto> events(
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) String eventType,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok(securityEventService.listAdminEvents(severity, eventType, status, q, from, to, page, size));
    }

    @PatchMapping("/events/{eventId}")
    ResponseEntity<SecurityEventService.SecurityEventAdminItemDto> updateIncident(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable UUID eventId,
            @Valid @RequestBody UpdateIncidentRequest body) {
        return ResponseEntity.ok(securityEventService.updateIncidentStatus(
                actor.userId(), eventId, body.incidentStatus(), body.internalNotes()));
    }
}
