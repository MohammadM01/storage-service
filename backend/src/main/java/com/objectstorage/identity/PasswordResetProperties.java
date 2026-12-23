package com.objectstorage.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Validated configuration properties for OBSTRIX forgot-password / password-reset flow.
 * Reuses {@link EmailVerificationProperties#getPublicBaseUrl()} and sender identity.
 */
@Component
@ConfigurationProperties(prefix = "app.password-reset")
public class PasswordResetProperties {

    private boolean enabled = true;
    private int tokenTtlMinutes = 15;
    private int resendCooldownSeconds = 60;
    private int maxRequestsPerHour = 5;
    private int requestIpMaxPerHour = 20;
    private int confirmIpMaxPer15m = 30;
    private int tokenCleanupBatchSize = 500;
    private int tokenCleanupRetentionHours = 2;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getTokenTtlMinutes() {
        return tokenTtlMinutes;
    }

    public void setTokenTtlMinutes(int tokenTtlMinutes) {
        if (tokenTtlMinutes < 1 || tokenTtlMinutes > 120) {
            throw new IllegalArgumentException("tokenTtlMinutes must be between 1 and 120");
        }
        this.tokenTtlMinutes = tokenTtlMinutes;
    }

    public Duration tokenTtl() {
        return Duration.ofMinutes(tokenTtlMinutes);
    }

    public int getResendCooldownSeconds() {
        return resendCooldownSeconds;
    }

    public void setResendCooldownSeconds(int resendCooldownSeconds) {
        if (resendCooldownSeconds < 0 || resendCooldownSeconds > 3600) {
            throw new IllegalArgumentException("resendCooldownSeconds must be between 0 and 3600");
        }
        this.resendCooldownSeconds = resendCooldownSeconds;
    }

    public int getMaxRequestsPerHour() {
        return maxRequestsPerHour;
    }

    public void setMaxRequestsPerHour(int maxRequestsPerHour) {
        if (maxRequestsPerHour < 1 || maxRequestsPerHour > 100) {
            throw new IllegalArgumentException("maxRequestsPerHour must be between 1 and 100");
        }
        this.maxRequestsPerHour = maxRequestsPerHour;
    }

    public int getRequestIpMaxPerHour() {
        return requestIpMaxPerHour;
    }

    public void setRequestIpMaxPerHour(int requestIpMaxPerHour) {
        if (requestIpMaxPerHour < 1 || requestIpMaxPerHour > 1000) {
            throw new IllegalArgumentException("requestIpMaxPerHour must be between 1 and 1000");
        }
        this.requestIpMaxPerHour = requestIpMaxPerHour;
    }

    public int getConfirmIpMaxPer15m() {
        return confirmIpMaxPer15m;
    }

    public void setConfirmIpMaxPer15m(int confirmIpMaxPer15m) {
        if (confirmIpMaxPer15m < 1 || confirmIpMaxPer15m > 1000) {
            throw new IllegalArgumentException("confirmIpMaxPer15m must be between 1 and 1000");
        }
        this.confirmIpMaxPer15m = confirmIpMaxPer15m;
    }

    public int getTokenCleanupBatchSize() {
        return tokenCleanupBatchSize;
    }

    public void setTokenCleanupBatchSize(int tokenCleanupBatchSize) {
        if (tokenCleanupBatchSize < 1 || tokenCleanupBatchSize > 5000) {
            throw new IllegalArgumentException("tokenCleanupBatchSize must be between 1 and 5000");
        }
        this.tokenCleanupBatchSize = tokenCleanupBatchSize;
    }

    public int getTokenCleanupRetentionHours() {
        return tokenCleanupRetentionHours;
    }

    public void setTokenCleanupRetentionHours(int tokenCleanupRetentionHours) {
        if (tokenCleanupRetentionHours < 2 || tokenCleanupRetentionHours > 720) {
            throw new IllegalArgumentException("tokenCleanupRetentionHours must be between 2 and 720");
        }
        this.tokenCleanupRetentionHours = tokenCleanupRetentionHours;
    }
}
