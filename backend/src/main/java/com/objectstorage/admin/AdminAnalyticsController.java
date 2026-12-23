package com.objectstorage.admin;

import com.objectstorage.admin.AdminAnalyticsDtos.AdminOverviewDto;
import com.objectstorage.admin.AdminAnalyticsDtos.AdminStorageAnalyticsDto;
import com.objectstorage.admin.AdminAnalyticsDtos.AdminTransferAnalyticsDto;
import com.objectstorage.admin.AdminAnalyticsDtos.AdminUserPageDto;
import com.objectstorage.admin.AdminAnalyticsDtos.SystemHealthDto;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;

/**
 * Strictly read-only administrative analytics APIs ({@code /api/v1/admin/**}).
 * Enforces {@code ROLE_ADMIN} both at URL filter level and via method security.
 * Never grants access to download, inspect, or delete another user's private files.
 */
@RestController
@RequestMapping("/api/v1/admin")
@PreAuthorize("hasRole('ADMIN')")
class AdminAnalyticsController {

    private final AdminAnalyticsService service;

    AdminAnalyticsController(AdminAnalyticsService service) {
        this.service = Objects.requireNonNull(service);
    }

    @GetMapping("/overview")
    ResponseEntity<AdminOverviewDto> overview(
            @RequestParam(value = "range", defaultValue = "7d") String range,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to) {
        return ResponseEntity.ok(service.getOverview(range, from, to));
    }

    @GetMapping("/users")
    ResponseEntity<AdminUserPageDto> users(
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "status", defaultValue = "ALL") String status,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        return ResponseEntity.ok(service.listUsers(query, status, page, size));
    }

    @GetMapping("/storage")
    ResponseEntity<AdminStorageAnalyticsDto> storage() {
        return ResponseEntity.ok(service.getStorageAnalytics());
    }

    @GetMapping("/transfers")
    ResponseEntity<AdminTransferAnalyticsDto> transfers(
            @RequestParam(value = "range", defaultValue = "7d") String range,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "limit", defaultValue = "30") int limit) {
        return ResponseEntity.ok(service.getTransferAnalytics(range, from, to, limit));
    }

    @GetMapping("/health")
    ResponseEntity<SystemHealthDto> health() {
        return ResponseEntity.ok(service.checkSystemHealth());
    }
}
