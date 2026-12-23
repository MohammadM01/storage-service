package com.objectstorage.security;

import java.time.Instant;

/**
 * Port for delivering durable security-alert emails.
 * Never include passwords, tokens, raw IPs, session IDs, credentials, or sensitive filenames.
 */
public interface SecurityAlertEmailSender {
    void sendSecurityAlert(String recipientEmail, String subject, String severity, String summary, Instant createdAt);
}
