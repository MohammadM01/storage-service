package com.objectstorage.identity;

import java.time.Instant;

/**
 * Application-owned notification port for new sign-in and bulk session-revocation alerts.
 * Emails must NEVER contain raw session IDs, tokens, or one-click revocation URLs.
 */
public interface SessionNotificationSender {

    void sendNewSignInAlert(String recipientEmail,
                            String deviceLabel,
                            String authMethodLabel,
                            String maskedIp,
                            Instant occurredAt);

    void sendBulkRevocationAlert(String recipientEmail,
                                 String actionSummary,
                                 int revokedCount,
                                 String maskedIp,
                                 Instant occurredAt);
}
