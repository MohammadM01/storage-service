package com.objectstorage.security;

import com.objectstorage.identity.AuthenticatedUser;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/notifications")
class NotificationController {

    private final SecurityEventService securityEventService;

    NotificationController(SecurityEventService securityEventService) {
        this.securityEventService = Objects.requireNonNull(securityEventService);
    }

    record UpdatePreferencesRequest(boolean quotaEmailEnabled, boolean suspiciousActivityEmailEnabled) {}

    @GetMapping
    ResponseEntity<SecurityEventService.NotificationPageDto> list(
            @AuthenticationPrincipal AuthenticatedUser user,
            @RequestParam(defaultValue = "false") boolean unreadOnly,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok(securityEventService.listNotifications(user.userId(), unreadOnly, page, size));
    }

    @GetMapping("/unread-count")
    ResponseEntity<Map<String, Long>> unreadCount(@AuthenticationPrincipal AuthenticatedUser user) {
        return ResponseEntity.ok(Map.of("unreadCount", securityEventService.getUnreadCount(user.userId())));
    }

    @PostMapping("/{notificationId}/read")
    ResponseEntity<Void> markRead(@AuthenticationPrincipal AuthenticatedUser user,
                                  @PathVariable UUID notificationId) {
        securityEventService.markAsRead(user.userId(), notificationId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/read-all")
    ResponseEntity<Map<String, Integer>> markAllRead(@AuthenticationPrincipal AuthenticatedUser user) {
        return ResponseEntity.ok(Map.of("updatedCount", securityEventService.markAllAsRead(user.userId())));
    }

    @GetMapping("/preferences")
    ResponseEntity<SecurityEventService.NotificationPreferencesDto> getPrefs(
            @AuthenticationPrincipal AuthenticatedUser user) {
        return ResponseEntity.ok(securityEventService.getPreferences(user.userId()));
    }

    @PutMapping("/preferences")
    ResponseEntity<SecurityEventService.NotificationPreferencesDto> updatePrefs(
            @AuthenticationPrincipal AuthenticatedUser user,
            @Valid @RequestBody UpdatePreferencesRequest body) {
        return ResponseEntity.ok(securityEventService.updatePreferences(
                user.userId(), body.quotaEmailEnabled(), body.suspiciousActivityEmailEnabled()));
    }
}
