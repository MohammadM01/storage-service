package com.objectstorage.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Duration;

/**
 * Validated configuration properties for OBSTRIX email ownership verification.
 * Verification URLs are built strictly from {@link #getPublicBaseUrl()} — never from
 * untrusted request {@code Host} or {@code Origin} headers.
 */
@Component
@ConfigurationProperties(prefix = "app.email-verification")
public class EmailVerificationProperties {

    private boolean required = true;
    private boolean enabled = true;
    private int tokenTtlMinutes = 30;
    private int resendCooldownSeconds = 60;
    private int maxResendsPerHour = 5;
    private int resendIpMaxPerHour = 20;
    private int confirmIpMaxPer15m = 30;
    private int tokenCleanupBatchSize = 500;
    private int tokenCleanupRetentionHours = 2;
    private String fromAddress = "no-reply@obstrix.local";
    private String fromName = "OBSTRIX";
    private String publicBaseUrl = "http://localhost:5174";

    public boolean isRequired() {
        return required;
    }

    public void setRequired(boolean required) {
        this.required = required;
    }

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
        if (tokenTtlMinutes < 1 || tokenTtlMinutes > 1440) {
            throw new IllegalArgumentException("tokenTtlMinutes must be between 1 and 1440");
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

    public Duration resendCooldown() {
        return Duration.ofSeconds(resendCooldownSeconds);
    }

    public int getMaxResendsPerHour() {
        return maxResendsPerHour;
    }

    public void setMaxResendsPerHour(int maxResendsPerHour) {
        if (maxResendsPerHour < 1 || maxResendsPerHour > 100) {
            throw new IllegalArgumentException("maxResendsPerHour must be between 1 and 100");
        }
        this.maxResendsPerHour = maxResendsPerHour;
    }

    public int getResendIpMaxPerHour() {
        return resendIpMaxPerHour;
    }

    public void setResendIpMaxPerHour(int resendIpMaxPerHour) {
        if (resendIpMaxPerHour < 1 || resendIpMaxPerHour > 1000) {
            throw new IllegalArgumentException("resendIpMaxPerHour must be between 1 and 1000");
        }
        this.resendIpMaxPerHour = resendIpMaxPerHour;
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
        // Keep >= 2 hours so 1-hour resend rate-limit windows and 60s cooldowns are never erased.
        if (tokenCleanupRetentionHours < 2 || tokenCleanupRetentionHours > 720) {
            throw new IllegalArgumentException("tokenCleanupRetentionHours must be between 2 and 720");
        }
        this.tokenCleanupRetentionHours = tokenCleanupRetentionHours;
    }

    public String getFromAddress() {
        return fromAddress;
    }

    public void setFromAddress(String fromAddress) {
        this.fromAddress = fromAddress != null ? fromAddress.trim() : "no-reply@obstrix.local";
    }

    public String getFromName() {
        return fromName;
    }

    public void setFromName(String fromName) {
        this.fromName = fromName != null && !fromName.isBlank() ? fromName.trim() : "OBSTRIX";
    }

    public String getPublicBaseUrl() {
        return publicBaseUrl;
    }

    public void setPublicBaseUrl(String publicBaseUrl) {
        if (publicBaseUrl == null || publicBaseUrl.isBlank()) {
            throw new IllegalArgumentException("app.email-verification.public-base-url must not be blank");
        }
        String trimmed = publicBaseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        URI parsed = URI.create(trimmed);
        String scheme = parsed.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || parsed.getHost() == null) {
            throw new IllegalArgumentException("public-base-url must be an absolute http(s) URL");
        }
        this.publicBaseUrl = trimmed;
    }
}
