package com.objectstorage.upload;

import java.util.UUID;

/**
 * Decoupled SPI checked immediately inside upload verification and malware-scan finalization
 * transactions for collaborative uploads ({@code collaborative_upload = TRUE}).
 * Keeps {@code com.objectstorage.upload} free of any circular dependency on {@code com.objectstorage.sharing}.
 */
public interface CollaborativeFinalizationGuard {

    /**
     * Returns {@code true} strictly if {@code actorUserId} still holds live {@code EDITOR}
     * permission (and both owner and actor remain eligible, destination active & inside shared root)
     * for the upload's destination folder or target file.
     */
    boolean isAuthorizedToFinalize(UUID actorUserId,
                                   UUID ownerUserId,
                                   UUID destinationFolderId,
                                   UUID targetFileId,
                                   boolean isReplacement);

    /**
     * Best-effort audit callback when a collaborative upload is rejected at finalization
     * because permission was revoked/downgraded or the destination became unavailable.
     */
    default void onFinalizationRejected(UUID actorUserId, UUID ownerUserId, UUID uploadId, String reasonCode) {
    }
}
