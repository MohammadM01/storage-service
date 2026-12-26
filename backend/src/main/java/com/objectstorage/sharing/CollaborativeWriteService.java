package com.objectstorage.sharing;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.file.FileLifecycleService;
import com.objectstorage.file.FileLifecycleService.FileMetadataDto;
import com.objectstorage.file.FileLifecycleService.FileUploadResponse;
import com.objectstorage.file.FolderService;
import com.objectstorage.file.FolderService.EnsureFolderBatchResult;
import com.objectstorage.file.FolderService.FolderDto;
import com.objectstorage.security.SecurityEventService;
import com.objectstorage.sharing.ResourceAccessService.EffectiveAccess;
import com.objectstorage.sharing.ResourceAccessService.ResourceAction;
import com.objectstorage.sharing.ResourceAccessService.SharedFileAccessRef;
import com.objectstorage.upload.DirectMultipartService;
import com.objectstorage.upload.DirectMultipartService.ConfirmPartResult;
import com.objectstorage.upload.DirectMultipartService.PresignedPartDto;
import com.objectstorage.upload.MalwareScanWorker;
import com.objectstorage.upload.MultipartUploadService;
import com.objectstorage.upload.MultipartUploadService.CompleteResult;
import com.objectstorage.upload.MultipartUploadService.InitiateCommand;
import com.objectstorage.upload.MultipartUploadService.InitiateResult;
import com.objectstorage.upload.MultipartUploadService.MultipartSessionDto;
import com.objectstorage.upload.MultipartUploadService.PartUploadResult;
import com.objectstorage.upload.MultipartUploadService.ResumableSessionItemDto;
import com.objectstorage.upload.MultipartUploadService.UploadPartCommand;
import com.objectstorage.upload.MultipartVerificationWorker;
import com.objectstorage.upload.SimpleUploadService;
import com.objectstorage.upload.SimpleUploadService.UploadCommand;
import com.objectstorage.upload.SimpleUploadService.UploadResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Orchestrates Phase 20.2 collaborative write operations for {@code EDITOR} recipients.
 *
 * Security invariants:
 * - NEVER accepts or trusts client-supplied {@code ownerUserId}; always derives authoritative
 *   owner identity from PostgreSQL via {@link ResourceAccessService}.
 * - Reuses existing upload, folder, rename, quota, verification, and malware scanning pipelines
 *   without duplicating storage or quota engines.
 * - Charges the resource owner's quota atomically while shielding exact owner quota numbers from
 *   collaborators ({@code 409 SHARED_STORAGE_FULL}).
 * - Enforces live {@code EDITOR} checks before initiation, part transfer, completion, and
 *   finalization, plus {@code 403 CANNOT_RENAME_SHARED_ROOT} on top-level shared folders.
 */
@Service
public class CollaborativeWriteService {

    private static final long INLINE_VERIFY_MAX_BYTES = 64L * 1024L * 1024L;

    private final ResourceAccessService accessService;
    private final FolderService folderService;
    private final FileLifecycleService fileLifecycleService;
    private final SimpleUploadService simpleUploadService;
    private final MultipartUploadService multipartUploadService;
    private final DirectMultipartService directMultipartService;
    private final MultipartVerificationWorker verificationWorker;
    private final MalwareScanWorker malwareScanWorker;
    private final JdbcTemplate jdbcTemplate;
    private SecurityEventService securityEventService;

    @Autowired(required = false)
    void setSecurityEventService(SecurityEventService securityEventService) {
        this.securityEventService = securityEventService;
    }

    public CollaborativeWriteService(ResourceAccessService accessService,
                                     FolderService folderService,
                                     FileLifecycleService fileLifecycleService,
                                     SimpleUploadService simpleUploadService,
                                     MultipartUploadService multipartUploadService,
                                     DirectMultipartService directMultipartService,
                                     MultipartVerificationWorker verificationWorker,
                                     MalwareScanWorker malwareScanWorker,
                                     JdbcTemplate jdbcTemplate) {
        this.accessService = Objects.requireNonNull(accessService);
        this.folderService = Objects.requireNonNull(folderService);
        this.fileLifecycleService = Objects.requireNonNull(fileLifecycleService);
        this.simpleUploadService = Objects.requireNonNull(simpleUploadService);
        this.multipartUploadService = Objects.requireNonNull(multipartUploadService);
        this.directMultipartService = Objects.requireNonNull(directMultipartService);
        this.verificationWorker = Objects.requireNonNull(verificationWorker);
        this.malwareScanWorker = Objects.requireNonNull(malwareScanWorker);
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
    }

    public record CollaborativeFolderDto(
            UUID folderId,
            UUID parentFolderId,
            String displayName,
            long lockVersion,
            java.time.Instant createdAt,
            java.time.Instant updatedAt
    ) {
    }

    public record CollaborativeFileMetadataDto(
            UUID fileId,
            String displayName,
            long lockVersion,
            java.time.Instant updatedAt
    ) {
    }

    public record CollaborativeMultipartInitRequest(
            UUID folderId,
            UUID targetFileId,
            String filename,
            long expectedSizeBytes,
            String expectedSha256,
            String contentType,
            String duplicatePolicy,
            Integer partSizeBytes
    ) {
    }

    record SessionOwnershipRef(
            UUID uploadId,
            UUID ownerUserId,
            UUID actorUserId,
            boolean collaborativeUpload,
            UUID destinationFolderId,
            UUID targetFileId,
            boolean isReplacement,
            UUID targetVersionId,
            String sessionState
    ) {
    }

    @Transactional
    public CollaborativeFolderDto createSubfolder(UUID actorUserId, UUID parentFolderId, String rawName) {
        EffectiveAccess acc = accessService.requireFolderAccess(actorUserId, parentFolderId, ResourceAction.CREATE_SUBFOLDER);
        FolderDto created = folderService.createFolder(acc.ownerUserId(), parentFolderId, rawName);
        if (!actorUserId.equals(acc.ownerUserId())) {
            jdbcTemplate.update(
                    "UPDATE folders SET created_by_user_id = ?, last_modified_by_user_id = ? WHERE folder_id = ? AND owner_user_id = ?",
                    actorUserId, actorUserId, created.folderId(), acc.ownerUserId());
            recordCollabAudit("COLLAB_FOLDER_CREATED", actorUserId,
                    "Editor created a subfolder inside a shared folder.");
        }
        return new CollaborativeFolderDto(
                created.folderId(),
                created.parentFolderId(),
                created.displayName(),
                created.lockVersion(),
                created.createdAt(),
                created.updatedAt());
    }

    @Transactional
    public CollaborativeFolderDto renameSubfolder(UUID actorUserId, UUID folderId, String rawName, String ifMatchHeader) {
        // Blocks renaming the top-level shared root folder (403 CANNOT_RENAME_SHARED_ROOT).
        EffectiveAccess acc = accessService.requireFolderRenameAccess(actorUserId, folderId);
        FolderDto renamed = folderService.renameFolder(acc.ownerUserId(), folderId, rawName, ifMatchHeader);
        if (!actorUserId.equals(acc.ownerUserId())) {
            jdbcTemplate.update(
                    "UPDATE folders SET last_modified_by_user_id = ? WHERE folder_id = ? AND owner_user_id = ?",
                    actorUserId, folderId, acc.ownerUserId());
            recordCollabAudit("COLLAB_FOLDER_RENAMED", actorUserId,
                    "Editor renamed a subfolder inside a shared folder.");
        }
        return new CollaborativeFolderDto(
                renamed.folderId(),
                renamed.parentFolderId(),
                renamed.displayName(),
                renamed.lockVersion(),
                renamed.createdAt(),
                renamed.updatedAt());
    }

    @Transactional
    public CollaborativeFileMetadataDto renameFile(UUID actorUserId, UUID fileId, String rawName, String ifMatchHeader) {
        SharedFileAccessRef ref = accessService.requireFileAccess(actorUserId, fileId, ResourceAction.RENAME);
        FileMetadataDto renamed = fileLifecycleService.renameFile(ref.ownerUserId(), fileId, rawName, ifMatchHeader);
        if (!actorUserId.equals(ref.ownerUserId())) {
            jdbcTemplate.update(
                    "UPDATE files SET last_modified_by_user_id = ? WHERE file_id = ? AND owner_user_id = ?",
                    actorUserId, fileId, ref.ownerUserId());
            recordCollabAudit("COLLAB_FILE_RENAMED", actorUserId,
                    "Editor renamed a file inside a shared resource.");
        }
        return new CollaborativeFileMetadataDto(
                renamed.fileId(),
                renamed.displayName(),
                renamed.lockVersion(),
                renamed.updatedAt());
    }

    public UploadResult uploadSimpleFile(UUID actorUserId,
                                         UUID folderId,
                                         String rawFilenameHeader,
                                         String rawExpectedFileSize,
                                         long contentLengthHeader,
                                         String rawDuplicatePolicy,
                                         String rawIdempotencyKey,
                                         String rawExpectedSha256,
                                         String declaredContentType,
                                         InputStream bodyStream) {
        EffectiveAccess acc = accessService.requireFolderAccess(actorUserId, folderId, ResourceAction.UPLOAD_FILE);
        boolean collaborative = !actorUserId.equals(acc.ownerUserId());
        String policy = (rawDuplicatePolicy == null || rawDuplicatePolicy.isBlank()) ? "KEEP_BOTH" : rawDuplicatePolicy;
        // Reject NEW_VERSION via folder upload endpoint; new versions go through /files/{fileId}/versions.
        if ("NEW_VERSION".equalsIgnoreCase(policy.trim())) {
            policy = "KEEP_BOTH";
        }
        UploadCommand cmd = new UploadCommand(
                acc.ownerUserId(),
                rawFilenameHeader,
                rawExpectedFileSize,
                contentLengthHeader,
                policy,
                rawIdempotencyKey,
                rawExpectedSha256,
                declaredContentType,
                bodyStream,
                folderId,
                collaborative ? actorUserId : null,
                collaborative);
        UploadResult result = simpleUploadService.upload(cmd);
        if (collaborative) {
            recordCollabAudit("COLLAB_UPLOAD_STARTED", actorUserId,
                    "Editor uploaded a file into a shared folder.");
        }
        return result;
    }

    public UploadResult uploadNewVersion(UUID actorUserId,
                                         UUID fileId,
                                         String rawFilenameHeader,
                                         String rawExpectedFileSize,
                                         long contentLengthHeader,
                                         String rawIdempotencyKey,
                                         String rawExpectedSha256,
                                         String declaredContentType,
                                         String ifMatchHeader,
                                         InputStream bodyStream) {
        SharedFileAccessRef ref = accessService.requireFileAccess(actorUserId, fileId, ResourceAction.UPLOAD_NEW_VERSION);
        boolean collaborative = !actorUserId.equals(ref.ownerUserId());
        UploadCommand cmd = new UploadCommand(
                ref.ownerUserId(),
                rawFilenameHeader,
                rawExpectedFileSize,
                contentLengthHeader,
                "NEW_VERSION",
                rawIdempotencyKey,
                rawExpectedSha256,
                declaredContentType,
                bodyStream,
                ref.parentFolderId(),
                collaborative ? actorUserId : null,
                collaborative);
        UploadResult result = simpleUploadService.uploadNewVersion(cmd, fileId, ifMatchHeader);
        if (collaborative) {
            recordCollabAudit("COLLAB_VERSION_UPLOADED", actorUserId,
                    "Editor uploaded a new version of a shared file.");
        }
        return result;
    }

    public InitiateResult initiateMultipart(UUID actorUserId,
                                            CollaborativeMultipartInitRequest req,
                                            String idempotencyKey,
                                            String ifMatchHeader) {
        if (req == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-request", "Invalid Request",
                    "Multipart upload initiation body is required.", "INVALID_REQUEST");
        }
        UUID ownerUserId;
        UUID destFolderId;
        UUID targetFileId = req.targetFileId();
        String policy = req.duplicatePolicy();

        if (targetFileId != null) {
            SharedFileAccessRef ref = accessService.requireFileAccess(
                    actorUserId, targetFileId, ResourceAction.UPLOAD_NEW_VERSION);
            ownerUserId = ref.ownerUserId();
            destFolderId = ref.parentFolderId();
            policy = "NEW_VERSION";
        } else if (req.folderId() != null) {
            EffectiveAccess acc = accessService.requireFolderAccess(
                    actorUserId, req.folderId(), ResourceAction.UPLOAD_FILE);
            ownerUserId = acc.ownerUserId();
            destFolderId = req.folderId();
            if ("NEW_VERSION".equalsIgnoreCase(policy)) {
                policy = "KEEP_BOTH";
            }
        } else {
            throw new ApiException(HttpStatus.BAD_REQUEST, "destination-required", "Destination Required",
                    "Provide either folderId or targetFileId for a collaborative upload.", "INVALID_REQUEST");
        }

        boolean collaborative = !actorUserId.equals(ownerUserId);
        InitiateCommand cmd = new InitiateCommand(
                ownerUserId,
                req.filename(),
                req.expectedSizeBytes(),
                req.expectedSha256(),
                req.contentType(),
                policy,
                targetFileId,
                ifMatchHeader,
                idempotencyKey,
                req.partSizeBytes(),
                destFolderId,
                collaborative ? actorUserId : null,
                collaborative);
        InitiateResult result = multipartUploadService.initiate(cmd);
        if (collaborative && !result.replayed()) {
            recordCollabAudit("COLLAB_MULTIPART_INITIATED", actorUserId,
                    "Editor initiated a collaborative multipart upload.");
        }
        return result;
    }

    public PresignedPartDto presignPart(UUID actorUserId,
                                        UUID uploadId,
                                        int partNumber,
                                        Long expectedPartSizeBytes,
                                        String partSha256Hex) {
        SessionOwnershipRef ref = requireAuthorizedSessionForWrite(actorUserId, uploadId);
        return directMultipartService.presignPart(
                ref.ownerUserId(), uploadId, partNumber, expectedPartSizeBytes, partSha256Hex);
    }

    public ConfirmPartResult confirmPart(UUID actorUserId,
                                         UUID uploadId,
                                         int partNumber,
                                         String reportedSha256Hex,
                                         String reportedEtag) {
        SessionOwnershipRef ref = requireAuthorizedSessionForWrite(actorUserId, uploadId);
        return directMultipartService.confirmPart(
                ref.ownerUserId(), uploadId, partNumber, reportedSha256Hex, reportedEtag);
    }

    public DirectMultipartService.BatchPresignResult presignPartsBatch(
            UUID actorUserId,
            UUID uploadId,
            List<DirectMultipartService.PresignBatchItem> items) {
        SessionOwnershipRef ref = requireAuthorizedSessionForWrite(actorUserId, uploadId);
        return directMultipartService.presignPartsBatch(ref.ownerUserId(), uploadId, items);
    }

    public DirectMultipartService.BatchConfirmResult confirmPartsBatch(
            UUID actorUserId,
            UUID uploadId,
            List<DirectMultipartService.ConfirmBatchItem> items) {
        SessionOwnershipRef ref = requireAuthorizedSessionForWrite(actorUserId, uploadId);
        return directMultipartService.confirmPartsBatch(ref.ownerUserId(), uploadId, items);
    }

    public PartUploadResult uploadPart(UUID actorUserId,
                                       UUID uploadId,
                                       int partNumber,
                                       String expectedPartSizeHeader,
                                       long contentLength,
                                       String expectedPartSha256Header,
                                       String declaredContentType,
                                       InputStream bodyStream) {
        SessionOwnershipRef ref = requireAuthorizedSessionForWrite(actorUserId, uploadId);
        return multipartUploadService.uploadPart(new UploadPartCommand(
                ref.ownerUserId(),
                uploadId,
                partNumber,
                expectedPartSizeHeader,
                contentLength,
                expectedPartSha256Header,
                declaredContentType,
                bodyStream));
    }

    public MultipartSessionDto resume(UUID actorUserId, UUID uploadId) {
        SessionOwnershipRef ref = requireAuthorizedSessionForWrite(actorUserId, uploadId);
        return multipartUploadService.resume(ref.ownerUserId(), uploadId);
    }

    public record CollaborativeFolderBatchRequest(
            UUID batchId,
            List<String> paths,
            List<String> rootFileNames,
            String conflictPolicy,
            boolean checkConflictsOnly
    ) {
    }

    @Transactional
    public EnsureFolderBatchResult ensureSharedFolderBatch(UUID actorUserId,
                                                             UUID parentFolderId,
                                                             CollaborativeFolderBatchRequest req) {
        if (req == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-request", "Invalid Request",
                    "Folder batch payload is required.", "INVALID_REQUEST");
        }
        EffectiveAccess acc = accessService.requireFolderAccess(actorUserId, parentFolderId, ResourceAction.CREATE_SUBFOLDER);
        EnsureFolderBatchResult result = folderService.ensureFolderPaths(
                acc.ownerUserId(),
                req.batchId(),
                parentFolderId,
                req.paths(),
                req.rootFileNames(),
                req.conflictPolicy(),
                req.checkConflictsOnly());
        if (!actorUserId.equals(acc.ownerUserId()) && result.createdFolderIds() != null && !result.createdFolderIds().isEmpty()) {
            for (UUID createdId : result.createdFolderIds()) {
                jdbcTemplate.update(
                        "UPDATE folders SET created_by_user_id = ?, last_modified_by_user_id = ? WHERE folder_id = ? AND owner_user_id = ?",
                        actorUserId, actorUserId, createdId, acc.ownerUserId());
            }
            recordCollabAudit("COLLAB_FOLDER_BATCH_CREATED", actorUserId,
                    "Editor created " + result.createdFolderIds().size() + " subfolder(s) inside a shared folder.");
        }
        return result;
    }

    public List<ResumableSessionItemDto> listResumableSessions(UUID actorUserId) {
        return multipartUploadService.listCollaborativeResumableSessions(actorUserId);
    }

    public MultipartSessionDto getSession(UUID actorUserId, UUID uploadId) {
        SessionOwnershipRef ref = requireSessionForActorOrOwner(actorUserId, uploadId);
        return multipartUploadService.getSession(ref.ownerUserId(), uploadId);
    }

    public void recordPause(UUID actorUserId, UUID uploadId) {
        SessionOwnershipRef ref = requireSessionForActorOrOwner(actorUserId, uploadId);
        multipartUploadService.recordPause(ref.ownerUserId(), uploadId);
    }

    public CompleteResult complete(UUID actorUserId, UUID uploadId) {
        SessionOwnershipRef ref = requireSessionForActorOrOwner(actorUserId, uploadId);
        if (ref.collaborativeUpload()) {
            // Fail closed if contributor account was purged (actor_user_id IS NULL) — never fall back to owner!
            if (ref.actorUserId() == null) {
                multipartUploadService.cancel(ref.ownerUserId(), uploadId);
                recordCollabAudit("COLLAB_UPLOAD_REJECTED_REVOKED", ref.ownerUserId(),
                        "Collaborative multipart upload cancelled because contributor account no longer exists.");
                throw ResourceAccessService.sharedAccessRevoked();
            }
            boolean stillAllowed = accessService.canCollaborativeActorFinalize(
                    ref.actorUserId(), ref.ownerUserId(),
                    ref.isReplacement() ? ResourceAccessService.ResourceType.FILE : ResourceAccessService.ResourceType.FOLDER,
                    ref.destinationFolderId(), ref.targetFileId(), ref.isReplacement());
            if (!stillAllowed) {
                multipartUploadService.cancel(ref.ownerUserId(), uploadId);
                recordCollabAudit("COLLAB_UPLOAD_REJECTED_REVOKED", ref.actorUserId(),
                        "Collaborative multipart completion rejected because editor access was revoked.");
                throw ResourceAccessService.sharedAccessRevoked();
            }
        }
        CompleteResult result;
        try {
            result = multipartUploadService.complete(ref.ownerUserId(), uploadId);
        } catch (ApiException ex) {
            if ("SHARED_ACCESS_REVOKED".equals(ex.getErrorCode())) {
                multipartUploadService.cancel(ref.ownerUserId(), uploadId);
                recordCollabAudit("COLLAB_UPLOAD_REJECTED_REVOKED",
                        ref.actorUserId() != null ? ref.actorUserId() : ref.ownerUserId(),
                        "Collaborative multipart completion raced with revocation and was cancelled.");
            }
            throw ex;
        }
        if (result.httpStatus() == 202) {
            boolean verifiedInline = false;
            try {
                verifiedInline = verificationWorker.verifySingleUploadInlineIfEligible(uploadId, INLINE_VERIFY_MAX_BYTES);
            } catch (RuntimeException ignored) {
                // Durable background job will retry cleanly.
            }
            if (!verifiedInline && ref.targetVersionId() != null) {
                try {
                    malwareScanWorker.scanSingleVersion(ref.targetVersionId());
                } catch (RuntimeException ignored) {
                    // Durable scan worker will retry cleanly.
                }
            }
            return new CompleteResult(result.httpStatus(), multipartUploadService.getSession(ref.ownerUserId(), uploadId));
        }
        return result;
    }

    public MultipartSessionDto verify(UUID actorUserId, UUID uploadId) {
        SessionOwnershipRef ref = requireSessionForActorOrOwner(actorUserId, uploadId);
        if ("PENDING_SCAN".equals(ref.sessionState())) {
            if (ref.targetVersionId() != null) {
                try {
                    malwareScanWorker.scanSingleVersion(ref.targetVersionId());
                } catch (RuntimeException ignored) {
                }
            }
            return multipartUploadService.getSession(ref.ownerUserId(), uploadId);
        }
        boolean verified = false;
        try {
            verified = verificationWorker.verifySingleUpload(uploadId);
        } catch (RuntimeException ignored) {
        }
        if (!verified && ref.targetVersionId() != null) {
            try {
                malwareScanWorker.scanSingleVersion(ref.targetVersionId());
            } catch (RuntimeException ignored) {
            }
        }
        return multipartUploadService.getSession(ref.ownerUserId(), uploadId);
    }

    public void cancel(UUID actorUserId, UUID uploadId) {
        SessionOwnershipRef ref = requireSessionForActorOrOwner(actorUserId, uploadId);
        multipartUploadService.cancel(ref.ownerUserId(), uploadId);
    }

    private SessionOwnershipRef requireAuthorizedSessionForWrite(UUID actorUserId, UUID uploadId) {
        SessionOwnershipRef ref = requireSessionForActorOrOwner(actorUserId, uploadId);
        if (!actorUserId.equals(ref.ownerUserId())) {
            boolean allowed = accessService.canCollaborativeActorFinalize(
                    actorUserId, ref.ownerUserId(),
                    ref.isReplacement() ? ResourceAccessService.ResourceType.FILE : ResourceAccessService.ResourceType.FOLDER,
                    ref.destinationFolderId(), ref.targetFileId(), ref.isReplacement());
            if (!allowed) {
                throw ResourceAccessService.sharedAccessRevoked();
            }
        }
        return ref;
    }

    private SessionOwnershipRef requireSessionForActorOrOwner(UUID callerUserId, UUID uploadId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT upload_id, owner_user_id, actor_user_id, collaborative_upload,
                       destination_folder_id, target_file_id, target_version_id,
                       expected_active_version_id, session_state
                FROM upload_sessions
                WHERE upload_id = ?
                  AND upload_mode = 'MULTIPART'
                  AND (owner_user_id = ? OR (collaborative_upload = TRUE AND actor_user_id = ?))
                """, uploadId, callerUserId, callerUserId);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "upload-not-found", "Upload Session Not Found",
                    "The requested upload session was not found.", "UPLOAD_NOT_FOUND");
        }
        Map<String, Object> r = rows.get(0);
        return new SessionOwnershipRef(
                (UUID) r.get("upload_id"),
                (UUID) r.get("owner_user_id"),
                (UUID) r.get("actor_user_id"),
                Boolean.TRUE.equals(r.get("collaborative_upload")),
                (UUID) r.get("destination_folder_id"),
                (UUID) r.get("target_file_id"),
                r.get("expected_active_version_id") != null,
                (UUID) r.get("target_version_id"),
                (String) r.get("session_state"));
    }

    private void recordCollabAudit(String eventType, UUID actorUserId, String description) {
        if (securityEventService != null) {
            securityEventService.recordSafely(
                    eventType, "INFO", "COLLABORATION", actorUserId,
                    null, null, null, description,
                    null, false, null, null, "/shared-with-me",
                    false, false, null, null);
        }
    }
}
