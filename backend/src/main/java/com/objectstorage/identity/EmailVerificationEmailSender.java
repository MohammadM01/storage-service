package com.objectstorage.identity;

import java.time.Duration;

/**
 * Application-owned port for sending email ownership verification messages.
 * Implementations must never log raw verification tokens, passwords, or complete URLs.
 */
public interface EmailVerificationEmailSender {
    void sendVerificationEmail(String recipientEmail, String verificationUrl, Duration tokenTtl);
}
