package com.objectstorage.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
@ConfigurationProperties(prefix = "app.mfa")
public class MfaProperties {

    private boolean enabled = true;
    private String issuer = "OBSTRIX";
    private int enrollmentTtlMinutes = 10;
    private int challengeTtlMinutes = 5;
    private int challengeMaxAttempts = 5;
    private int recoveryCodeCount = 10;
    private String encryptionKeyId = "";
    private String encryptionKey = "";
    private String previousKeys = "";
    private int cleanupBatchSize = 500;
    private int cleanupRetentionHours = 2;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getIssuer() {
        return issuer;
    }

    public void setIssuer(String issuer) {
        this.issuer = issuer != null && !issuer.isBlank() ? issuer.trim() : "OBSTRIX";
    }

    public int getEnrollmentTtlMinutes() {
        return enrollmentTtlMinutes;
    }

    public void setEnrollmentTtlMinutes(int enrollmentTtlMinutes) {
        if (enrollmentTtlMinutes < 1 || enrollmentTtlMinutes > 60) {
            throw new IllegalArgumentException("enrollmentTtlMinutes must be between 1 and 60");
        }
        this.enrollmentTtlMinutes = enrollmentTtlMinutes;
    }

    public Duration enrollmentTtl() {
        return Duration.ofMinutes(enrollmentTtlMinutes);
    }

    public int getChallengeTtlMinutes() {
        return challengeTtlMinutes;
    }

    public void setChallengeTtlMinutes(int challengeTtlMinutes) {
        if (challengeTtlMinutes < 1 || challengeTtlMinutes > 30) {
            throw new IllegalArgumentException("challengeTtlMinutes must be between 1 and 30");
        }
        this.challengeTtlMinutes = challengeTtlMinutes;
    }

    public Duration challengeTtl() {
        return Duration.ofMinutes(challengeTtlMinutes);
    }

    public int getChallengeMaxAttempts() {
        return challengeMaxAttempts;
    }

    public void setChallengeMaxAttempts(int challengeMaxAttempts) {
        if (challengeMaxAttempts < 1 || challengeMaxAttempts > 10) {
            throw new IllegalArgumentException("challengeMaxAttempts must be between 1 and 10");
        }
        this.challengeMaxAttempts = challengeMaxAttempts;
    }

    public int getRecoveryCodeCount() {
        return recoveryCodeCount;
    }

    public void setRecoveryCodeCount(int recoveryCodeCount) {
        if (recoveryCodeCount < 4 || recoveryCodeCount > 20) {
            throw new IllegalArgumentException("recoveryCodeCount must be between 4 and 20");
        }
        this.recoveryCodeCount = recoveryCodeCount;
    }

    public String getEncryptionKeyId() {
        return encryptionKeyId;
    }

    public void setEncryptionKeyId(String encryptionKeyId) {
        this.encryptionKeyId = encryptionKeyId != null ? encryptionKeyId.trim() : "";
    }

    public String getEncryptionKey() {
        return encryptionKey;
    }

    public void setEncryptionKey(String encryptionKey) {
        this.encryptionKey = encryptionKey != null ? encryptionKey.trim() : "";
    }

    public String getPreviousKeys() {
        return previousKeys;
    }

    public void setPreviousKeys(String previousKeys) {
        this.previousKeys = previousKeys != null ? previousKeys.trim() : "";
    }

    public int getCleanupBatchSize() {
        return cleanupBatchSize;
    }

    public void setCleanupBatchSize(int cleanupBatchSize) {
        if (cleanupBatchSize < 1 || cleanupBatchSize > 5000) {
            throw new IllegalArgumentException("cleanupBatchSize must be between 1 and 5000");
        }
        this.cleanupBatchSize = cleanupBatchSize;
    }

    public int getCleanupRetentionHours() {
        return cleanupRetentionHours;
    }

    public void setCleanupRetentionHours(int cleanupRetentionHours) {
        if (cleanupRetentionHours < 1 || cleanupRetentionHours > 720) {
            throw new IllegalArgumentException("cleanupRetentionHours must be between 1 and 720");
        }
        this.cleanupRetentionHours = cleanupRetentionHours;
    }
}
