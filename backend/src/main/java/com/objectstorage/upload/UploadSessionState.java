package com.objectstorage.upload;

public enum UploadSessionState {
    INITIATING,
    UPLOADING,
    COMPLETING,
    PENDING_VERIFICATION,
    PENDING_SCAN,
    COMPLETED,
    CANCELLED,
    EXPIRED,
    FAILED;

    boolean isActive() {
        return this == INITIATING
                || this == UPLOADING
                || this == COMPLETING
                || this == PENDING_VERIFICATION
                || this == PENDING_SCAN;
    }
}
