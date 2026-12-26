package com.objectstorage.sharing;

import com.objectstorage.security.SecurityEventService;
import com.objectstorage.upload.CollaborativeFinalizationGuard;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.UUID;

/**
 * Bridges {@link ResourceAccessService} into {@code com.objectstorage.upload}'s finalization
 * transactions without introducing circular package dependencies.
 */
@Component
class ResourceAccessFinalizationGuard implements CollaborativeFinalizationGuard {

    private final ResourceAccessService accessService;
    private SecurityEventService securityEventService;

    @Autowired(required = false)
    void setSecurityEventService(SecurityEventService securityEventService) {
        this.securityEventService = securityEventService;
    }

    ResourceAccessFinalizationGuard(ResourceAccessService accessService) {
        this.accessService = Objects.requireNonNull(accessService);
    }

    @Override
    public boolean isAuthorizedToFinalize(UUID actorUserId,
                                          UUID ownerUserId,
                                          UUID destinationFolderId,
                                          UUID targetFileId,
                                          boolean isReplacement) {
        return accessService.canCollaborativeActorFinalize(
                actorUserId,
                ownerUserId,
                isReplacement ? ResourceAccessService.ResourceType.FILE : ResourceAccessService.ResourceType.FOLDER,
                destinationFolderId,
                targetFileId,
                isReplacement);
    }

    @Override
    public void onFinalizationRejected(UUID actorUserId, UUID ownerUserId, UUID uploadId, String reasonCode) {
        if (securityEventService != null) {
            securityEventService.recordSafely(
                    "COLLAB_UPLOAD_REJECTED_REVOKED", "MEDIUM", "SHARING", ownerUserId,
                    null, null, null,
                    "Collaborative upload rejected at finalization (" + reasonCode + ").",
                    null, false, null, null, "/shared-with-me",
                    false, false, null, null);
        }
    }
}
