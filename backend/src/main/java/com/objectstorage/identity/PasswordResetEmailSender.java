package com.objectstorage.identity;

import java.time.Duration;
import java.time.Instant;

/**
 * Application-owned port for password reset links and password-changed security notifications.
 * Implementations must never log tokens, URLs, passwords, or recipient email addresses.
 */
public interface PasswordResetEmailSender {
    void sendPasswordResetEmail(String recipientEmail, String resetUrl, Duration tokenTtl);

    void sendPasswordChangedNotification(String recipientEmail, Instant changedAt);
}
