package com.objectstorage.navigation;

import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.navigation.NavigationService.BulkStarItem;
import com.objectstorage.navigation.NavigationService.BulkStarResultDto;
import com.objectstorage.navigation.NavigationService.NavigationPreferencesDto;
import com.objectstorage.navigation.NavigationService.PinnedFolderDto;
import com.objectstorage.navigation.NavigationService.QuickAccessDto;
import com.objectstorage.navigation.NavigationService.RecentPageDto;
import com.objectstorage.navigation.NavigationService.StarredPageDto;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Owner-scoped Phase 15 personalised navigation REST endpoints under {@code /api/v1}.
 */
@RestController
@RequestMapping("/api/v1")
class NavigationController {

    private static final Duration RATE_WINDOW = Duration.ofMinutes(1);
    private final NavigationService navigationService;
    private final RateLimiter rateLimiter;

    NavigationController(NavigationService navigationService, RateLimiter rateLimiter) {
        this.navigationService = Objects.requireNonNull(navigationService);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
    }

    private void enforceWriteLimit(UUID userId, String scope, int maxPerMin) {
        var res = rateLimiter.tryConsumeTokenBucket("nav:" + scope + ":user:" + userId, maxPerMin, RATE_WINDOW);
        if (!res.allowed()) {
            throw new RateLimitExceededException(res.retryAfterSeconds());
        }
    }

    // --- Starred ---

    @GetMapping("/starred")
    ResponseEntity<StarredPageDto> listStarred(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(value = "type", required = false) String type,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "sort", defaultValue = "starredAt,desc") String sort,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        Objects.requireNonNull(principal);
        return ResponseEntity.ok(navigationService.listStarred(principal.userId(), type, query, sort, page, size));
    }

    @PutMapping("/starred/{itemType}/{itemId}")
    ResponseEntity<Void> starItem(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("itemType") String itemType,
            @PathVariable("itemId") UUID itemId) {
        Objects.requireNonNull(principal);
        enforceWriteLimit(principal.userId(), "star", 120);
        navigationService.starItem(principal.userId(), itemType, itemId);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/starred/{itemType}/{itemId}")
    ResponseEntity<Void> unstarItem(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("itemType") String itemType,
            @PathVariable("itemId") UUID itemId) {
        Objects.requireNonNull(principal);
        enforceWriteLimit(principal.userId(), "star", 120);
        navigationService.unstarItem(principal.userId(), itemType, itemId);
        return ResponseEntity.noContent().build();
    }

    record BulkStarRequest(String action, List<BulkStarItem> items) {
    }

    @PostMapping("/starred/bulk")
    ResponseEntity<BulkStarResultDto> bulkStar(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestBody BulkStarRequest request) {
        Objects.requireNonNull(principal);
        enforceWriteLimit(principal.userId(), "star-bulk", 30);
        return ResponseEntity.ok(navigationService.bulkSetStar(principal.userId(), request.action(), request.items()));
    }

    // --- Recent ---

    @GetMapping("/recent")
    ResponseEntity<RecentPageDto> listRecent(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        Objects.requireNonNull(principal);
        return ResponseEntity.ok(navigationService.listRecent(principal.userId(), page, size));
    }

    @DeleteMapping("/recent/{fileId}")
    ResponseEntity<Void> removeRecent(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId) {
        Objects.requireNonNull(principal);
        enforceWriteLimit(principal.userId(), "recent", 60);
        navigationService.removeRecentFile(principal.userId(), fileId);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/recent")
    ResponseEntity<Void> clearRecent(@AuthenticationPrincipal AuthenticatedUser principal) {
        Objects.requireNonNull(principal);
        enforceWriteLimit(principal.userId(), "recent-clear", 15);
        navigationService.clearRecentHistory(principal.userId());
        return ResponseEntity.noContent().build();
    }

    // --- Navigation Preferences ---

    record UpdateNavPrefsRequest(
            Boolean recentTrackingEnabled,
            Boolean quickAccessVisible,
            Boolean quickAccessCollapsed
    ) {
    }

    @GetMapping("/preferences/navigation")
    ResponseEntity<NavigationPreferencesDto> getPreferences(@AuthenticationPrincipal AuthenticatedUser principal) {
        Objects.requireNonNull(principal);
        return ResponseEntity.ok(navigationService.getPreferences(principal.userId()));
    }

    @PatchMapping("/preferences/navigation")
    ResponseEntity<NavigationPreferencesDto> updatePreferences(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestBody UpdateNavPrefsRequest request) {
        Objects.requireNonNull(principal);
        enforceWriteLimit(principal.userId(), "prefs", 60);
        return ResponseEntity.ok(navigationService.updatePreferences(
                principal.userId(),
                request.recentTrackingEnabled(),
                request.quickAccessVisible(),
                request.quickAccessCollapsed()));
    }

    // --- Pinned Folders ---

    @GetMapping("/pinned-folders")
    ResponseEntity<List<PinnedFolderDto>> listPinnedFolders(@AuthenticationPrincipal AuthenticatedUser principal) {
        Objects.requireNonNull(principal);
        return ResponseEntity.ok(navigationService.listPinnedFolders(principal.userId()));
    }

    @PutMapping("/pinned-folders/{folderId}")
    ResponseEntity<PinnedFolderDto> pinFolder(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("folderId") UUID folderId) {
        Objects.requireNonNull(principal);
        enforceWriteLimit(principal.userId(), "pin", 60);
        return ResponseEntity.ok(navigationService.pinFolder(principal.userId(), folderId));
    }

    @DeleteMapping("/pinned-folders/{folderId}")
    ResponseEntity<Void> unpinFolder(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("folderId") UUID folderId) {
        Objects.requireNonNull(principal);
        enforceWriteLimit(principal.userId(), "pin", 60);
        navigationService.unpinFolder(principal.userId(), folderId);
        return ResponseEntity.noContent().build();
    }

    record ReorderPinsRequest(List<UUID> folderIds) {
    }

    @PutMapping("/pinned-folders/order")
    ResponseEntity<List<PinnedFolderDto>> reorderPins(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestBody ReorderPinsRequest request) {
        Objects.requireNonNull(principal);
        enforceWriteLimit(principal.userId(), "pin-order", 60);
        return ResponseEntity.ok(navigationService.reorderPinnedFolders(principal.userId(), request.folderIds()));
    }

    // --- Quick Access ---

    @GetMapping("/quick-access")
    ResponseEntity<QuickAccessDto> getQuickAccess(@AuthenticationPrincipal AuthenticatedUser principal) {
        Objects.requireNonNull(principal);
        return ResponseEntity.ok(navigationService.getQuickAccess(principal.userId()));
    }
}
