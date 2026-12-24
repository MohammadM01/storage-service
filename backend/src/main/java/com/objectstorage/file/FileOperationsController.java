package com.objectstorage.file;

import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.file.FileOperationsService.OperationResultDto;
import com.objectstorage.file.FileOperationsService.OperationTarget;
import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.identity.RateLimiter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * REST endpoints for Phase 13 & 13.1 move, independent copy, recursive folder copy, bulk delete,
 * bulk restore, operation status, cancellation, retry of eligible failures, and bounded cloud
 * progress advancement.
 */
@RestController
@RequestMapping("/api/v1/operations")
class FileOperationsController {

    private final FileOperationsService operationsService;
    private final BulkOperationWorker bulkWorker;
    private final RateLimiter rateLimiter;

    FileOperationsController(FileOperationsService operationsService,
                             BulkOperationWorker bulkWorker,
                             RateLimiter rateLimiter) {
        this.operationsService = Objects.requireNonNull(operationsService);
        this.bulkWorker = Objects.requireNonNull(bulkWorker);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
    }

    record MoveCopyRequest(
            List<OperationTarget> items,
            UUID destinationFolderId,
            String conflictPolicy,
            String idempotencyKey
    ) {}

    record BulkTargetsRequest(List<OperationTarget> items) {}

    @PostMapping("/move")
    ResponseEntity<OperationResultDto> move(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestBody MoveCopyRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idemHeader) {
        enforceLimit(principal.userId(), "move", 30);
        String idem = (idemHeader != null && !idemHeader.isBlank()) ? idemHeader : request.idempotencyKey();
        OperationResultDto res = operationsService.moveItems(
                principal.userId(), request.items(), request.destinationFolderId(), request.conflictPolicy(), idem);
        return ResponseEntity.status(res.isAsyncPending() ? HttpStatus.ACCEPTED : HttpStatus.OK).body(res);
    }

    @PostMapping("/copy")
    ResponseEntity<OperationResultDto> copy(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestBody MoveCopyRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idemHeader) {
        enforceLimit(principal.userId(), "copy", 30);
        String idem = (idemHeader != null && !idemHeader.isBlank()) ? idemHeader : request.idempotencyKey();
        OperationResultDto res = operationsService.copyItems(
                principal.userId(), request.items(), request.destinationFolderId(), request.conflictPolicy(), idem);
        return ResponseEntity.status(res.isAsyncPending() ? HttpStatus.ACCEPTED : HttpStatus.OK).body(res);
    }

    @PostMapping("/delete")
    ResponseEntity<OperationResultDto> bulkDelete(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestBody BulkTargetsRequest request) {
        enforceLimit(principal.userId(), "delete", 30);
        OperationResultDto res = operationsService.bulkSoftDelete(principal.userId(), request.items());
        return ResponseEntity.status(res.isAsyncPending() ? HttpStatus.ACCEPTED : HttpStatus.OK).body(res);
    }

    @PostMapping("/restore")
    ResponseEntity<OperationResultDto> bulkRestore(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestBody BulkTargetsRequest request) {
        enforceLimit(principal.userId(), "restore", 30);
        OperationResultDto res = operationsService.bulkRestore(principal.userId(), request.items());
        return ResponseEntity.status(res.isAsyncPending() ? HttpStatus.ACCEPTED : HttpStatus.OK).body(res);
    }

    @GetMapping
    ResponseEntity<List<OperationResultDto>> listRecent(@AuthenticationPrincipal AuthenticatedUser principal) {
        return ResponseEntity.ok(operationsService.listRecentOperations(principal.userId()));
    }

    @GetMapping("/{operationId}")
    ResponseEntity<OperationResultDto> getOperation(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("operationId") UUID operationId) {
        return ResponseEntity.ok(operationsService.getOperation(principal.userId(), operationId));
    }

    @PostMapping("/{operationId}/cancel")
    ResponseEntity<OperationResultDto> cancelOperation(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("operationId") UUID operationId) {
        enforceLimit(principal.userId(), "cancel", 30);
        return ResponseEntity.ok(operationsService.cancelOperation(principal.userId(), operationId));
    }

    @PostMapping("/{operationId}/retry")
    ResponseEntity<OperationResultDto> retryOperation(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("operationId") UUID operationId) {
        enforceLimit(principal.userId(), "retry", 15);
        OperationResultDto res = operationsService.retryFailedItems(principal.userId(), operationId);
        return ResponseEntity.accepted().body(res);
    }

    /**
     * Bounded authenticated progress trigger for cloud scale-to-zero deployments where
     * background scheduling is disabled. Executes at most one bounded batch for the caller's op.
     */
    @PostMapping("/{operationId}/advance")
    ResponseEntity<OperationResultDto> advanceOperation(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable("operationId") UUID operationId) {
        enforceLimit(principal.userId(), "advance", 60);
        bulkWorker.processOwnedOperationBatch(principal.userId(), operationId);
        return ResponseEntity.ok(operationsService.getOperation(principal.userId(), operationId));
    }

    private void enforceLimit(UUID userId, String op, int perMin) {
        var decision = rateLimiter.tryConsumeTokenBucket("fileops:" + op + ":user:" + userId, perMin, Duration.ofMinutes(1));
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }
    }
}
