package com.objectstorage.file;

import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.file.FolderService.CleanupEmptyFoldersResult;
import com.objectstorage.file.FolderService.DirectoryContentsPageDto;
import com.objectstorage.file.FolderService.EnsureFolderBatchResult;
import com.objectstorage.file.FolderService.FolderDto;
import com.objectstorage.file.FolderService.FolderPermanentDeleteResponse;
import com.objectstorage.file.FolderService.FolderPropertiesDto;
import com.objectstorage.file.FolderService.FolderRestoreResultDto;
import com.objectstorage.file.FolderService.FolderTrashItemDto;
import com.objectstorage.file.FolderService.FolderTreePageDto;
import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.scanning.UploadAvailabilityGuard;
import org.springframework.beans.factory.ObjectProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Owner-scoped hierarchical folder REST API ({@code /api/v1/folders}).
 * Uses UUID-based addressing exclusively (never filesystem paths).
 */
@RestController
@RequestMapping("/api/v1/folders")
class FolderController {

    private final FolderService folderService;
    private final RateLimiter rateLimiter;
    private final ObjectProvider<UploadAvailabilityGuard> uploadAvailabilityGuardProvider;

    FolderController(FolderService folderService,
                     RateLimiter rateLimiter,
                     ObjectProvider<UploadAvailabilityGuard> uploadAvailabilityGuardProvider) {
        this.folderService = Objects.requireNonNull(folderService);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.uploadAvailabilityGuardProvider = Objects.requireNonNull(uploadAvailabilityGuardProvider);
    }

    record CreateFolderRequest(
            @NotBlank(message = "Folder name is required.")
            @Size(max = 255, message = "Folder name must not exceed 255 characters.")
            String name,
            UUID parentFolderId
    ) {
    }

    record RenameFolderRequest(
            @NotBlank(message = "Folder name is required.")
            @Size(max = 255, message = "Folder name must not exceed 255 characters.")
            String name
    ) {
    }

    record EnsureFolderBatchRequest(
            UUID batchId,
            UUID parentFolderId,
            List<String> paths,
            List<String> rootFileNames,
            String conflictPolicy,
            Boolean checkConflictsOnly
    ) {
    }

    record CleanupEmptyFoldersRequest(UUID batchId, List<UUID> folderIds) {
    }

    @PostMapping("/ensure-batch")
    ResponseEntity<EnsureFolderBatchResult> ensureFolderBatch(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestBody EnsureFolderBatchRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        boolean checkOnly = Boolean.TRUE.equals(request.checkConflictsOnly());
        if (!checkOnly) {
            // Prevent creating empty folder shells for folder uploads when uploads are paused.
            // Normal manual folder creation (POST /api/v1/folders) remains completely unaffected.
            UploadAvailabilityGuard guard = uploadAvailabilityGuardProvider.getIfAvailable();
            if (guard != null) {
                guard.requireUploadsAvailable();
            }
        }
        var limit = rateLimiter.tryConsumeTokenBucket(
                "folder:write:user:" + principal.userId(), 60, Duration.ofMinutes(1));
        if (!limit.allowed()) {
            throw new RateLimitExceededException(limit.retryAfterSeconds());
        }
        EnsureFolderBatchResult result = folderService.ensureFolderPaths(
                principal.userId(),
                request.batchId(),
                request.parentFolderId(),
                request.paths(),
                request.rootFileNames(),
                request.conflictPolicy(),
                checkOnly);
        return ResponseEntity.ok(result);
    }

    @PostMapping("/cleanup-empty")
    ResponseEntity<CleanupEmptyFoldersResult> cleanupEmptyFolders(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestBody CleanupEmptyFoldersRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        var limit = rateLimiter.tryConsumeTokenBucket(
                "folder:write:user:" + principal.userId(), 60, Duration.ofMinutes(1));
        if (!limit.allowed()) {
            throw new RateLimitExceededException(limit.retryAfterSeconds());
        }
        return ResponseEntity.ok(
                folderService.cleanupEmptyFolders(principal.userId(), request.batchId(), request.folderIds()));
    }

    @GetMapping("/tree")
    ResponseEntity<FolderTreePageDto> listChildFolders(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(value = "parentId", required = false) UUID parentId,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "50") int size) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(folderService.listChildFoldersPage(principal.userId(), parentId, page, size));
    }

    @GetMapping("/contents")
    ResponseEntity<DirectoryContentsPageDto> listContents(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(value = "folderId", required = false) UUID folderId,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "sort", defaultValue = "updatedAt,desc") String sort,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(
                folderService.listDirectoryContents(principal.userId(), folderId, query, sort, page, size));
    }

    @PostMapping
    ResponseEntity<FolderDto> createFolder(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @Valid @RequestBody CreateFolderRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        var limit = rateLimiter.tryConsumeTokenBucket(
                "folder:write:user:" + principal.userId(), 60, Duration.ofMinutes(1));
        if (!limit.allowed()) {
            throw new RateLimitExceededException(limit.retryAfterSeconds());
        }
        FolderDto created = folderService.createFolder(
                principal.userId(), request.parentFolderId(), request.name());
        return ResponseEntity.status(HttpStatus.CREATED)
                .header(HttpHeaders.ETAG, "\"v" + created.lockVersion() + "\"")
                .body(created);
    }

    @GetMapping("/trash")
    ResponseEntity<List<FolderTrashItemDto>> listTrashedFolders(
            @AuthenticationPrincipal AuthenticatedUser principal) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(folderService.listTrashedFolders(principal.userId()));
    }

    @GetMapping("/{folderId}")
    ResponseEntity<FolderDto> getFolder(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("folderId") UUID folderId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        FolderDto details = folderService.getFolderDetails(principal.userId(), folderId);
        return ResponseEntity.ok()
                .header(HttpHeaders.ETAG, "\"v" + details.lockVersion() + "\"")
                .body(details);
    }

    @GetMapping("/{folderId}/properties")
    ResponseEntity<FolderPropertiesDto> getFolderProperties(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("folderId") UUID folderId) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(folderService.getFolderProperties(principal.userId(), folderId));
    }

    @PatchMapping("/{folderId}")
    ResponseEntity<FolderDto> renameFolder(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("folderId") UUID folderId,
            @Valid @RequestBody RenameFolderRequest request,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        FolderDto updated = folderService.renameFolder(
                principal.userId(), folderId, request.name(), ifMatch);
        return ResponseEntity.ok()
                .header(HttpHeaders.ETAG, "\"v" + updated.lockVersion() + "\"")
                .body(updated);
    }

    @DeleteMapping("/{folderId}")
    ResponseEntity<Void> softDeleteFolder(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("folderId") UUID folderId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        folderService.softDeleteFolder(principal.userId(), folderId, ifMatch);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{folderId}/restore")
    ResponseEntity<FolderRestoreResultDto> restoreFolder(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("folderId") UUID folderId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        FolderRestoreResultDto result = folderService.restoreFolder(principal.userId(), folderId, ifMatch);
        return ResponseEntity.ok()
                .header(HttpHeaders.ETAG, "\"v" + result.lockVersion() + "\"")
                .body(result);
    }

    @DeleteMapping("/{folderId}/permanent")
    ResponseEntity<FolderPermanentDeleteResponse> permanentlyDeleteFolder(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("folderId") UUID folderId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        FolderPermanentDeleteResponse resp =
                folderService.permanentlyDeleteFolder(principal.userId(), folderId, ifMatch);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(resp);
    }
}
