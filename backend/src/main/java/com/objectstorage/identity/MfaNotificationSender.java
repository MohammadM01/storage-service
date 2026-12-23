package com.objectstorage.identity;

import java.time.Instant;

/**
 * Application-owned port for MFA security change notifications.
 * Implementations must never include or log secrets, OTPs, QR payloads, passwords, or recovery codes.
 */
public interface MfaNotificationSender {
    void sendMfaEventNotification(String recipientEmail, String eventSummary, String detail, Instant occurredAt);
}
