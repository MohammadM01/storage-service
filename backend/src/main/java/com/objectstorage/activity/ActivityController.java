package com.objectstorage.activity;

import com.objectstorage.activity.ActivityService.ActivityPageDto;
import com.objectstorage.activity.ActivityService.PersonalActivitySummaryDto;
import com.objectstorage.identity.AuthenticatedUser;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;

/**
 * Strictly owner-scoped personal activity & transfer statistics endpoints.
 * Never exposes another user's events or internal object keys.
 */
@RestController
@RequestMapping("/api/v1/activity")
class ActivityController {

    private final ActivityService activityService;

    ActivityController(ActivityService activityService) {
        this.activityService = Objects.requireNonNull(activityService);
    }

    @GetMapping
    ResponseEntity<ActivityPageDto> listMyActivity(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @RequestParam(value = "type", required = false) String eventType) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(activityService.getMyActivity(principal.userId(), page, size, eventType));
    }

    @GetMapping("/summary")
    ResponseEntity<PersonalActivitySummaryDto> getMySummary(
            @AuthenticationPrincipal AuthenticatedUser principal) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(activityService.getMySummary(principal.userId()));
    }
}
