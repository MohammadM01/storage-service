package com.objectstorage.file;

import com.objectstorage.file.FileLifecycleService.FileMetadataDto;
import com.objectstorage.file.FileLifecycleService.PermanentDeleteResponse;
import com.objectstorage.file.FileLifecycleService.TrashPageDto;
import com.objectstorage.identity.AuthenticatedUser;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;
import java.util.UUID;

/**
 * Owner-scoped recycle bin endpoints ({@code /api/v1/trash}).
 * Restores preserve revoked sharing links; permanent deletion initiates durable async cleanup (202).
 */
@RestController
@RequestMapping("/api/v1/trash")
class TrashController {

    private final FileLifecycleService fileLifecycleService;

    TrashController(FileLifecycleService fileLifecycleService) {
        this.fileLifecycleService = Objects.requireNonNull(fileLifecycleService);
    }

    @GetMapping
    ResponseEntity<TrashPageDto> listTrash(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        return ResponseEntity.ok(fileLifecycleService.listTrash(principal.userId(), page, size));
    }

    @PostMapping("/{fileId}/restore")
    ResponseEntity<FileMetadataDto> restore(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        FileMetadataDto restored = fileLifecycleService.restoreFromTrash(principal.userId(), fileId, ifMatch);
        return ResponseEntity.ok()
                .header(HttpHeaders.ETAG, "\"v" + restored.lockVersion() + "\"")
                .body(restored);
    }

    @DeleteMapping("/{fileId}")
    ResponseEntity<PermanentDeleteResponse> permanentlyDelete(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("fileId") UUID fileId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        PermanentDeleteResponse response =
                fileLifecycleService.permanentlyDeleteTrashFile(principal.userId(), fileId, ifMatch);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }
}
