package com.objectstorage.identity;

import java.time.Instant;

/**
 * Port for Phase 11 account deletion and recovery email notifications.
 * Implementations must never log raw recovery tokens, passwords, or full URLs.
 */
public interface AccountDeletionEmailSender {

    void sendDeletionScheduled(String toEmail, Instant purgeAfter);

    void sendRecoveryLink(String toEmail, String recoveryUrl, Instant expiresAt);

    void sendAccountRecovered(String toEmail);
}
