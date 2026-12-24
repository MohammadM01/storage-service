package com.objectstorage.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Configuration properties for Phase 11 account deletion, 7-day recovery window,
 * and durable permanent purge engine.
 */
@Component
@ConfigurationProperties(prefix = "app.account-deletion")
public class AccountDeletionProperties {

    private boolean enabled = true;
    private int recoveryWindowDays = 7;
    private int tokenExpiryMinutes = 30;
    private int resendCooldownSeconds = 60;
    private int maxRequestsPerHour = 5;
    private int purgeBatchSize = 10;
    private int purgeLeaseDurationSeconds = 300;
    private int purgeMaxAttempts = 5;
    private long purgePollIntervalMs = 60_000L;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getRecoveryWindowDays() {
        return recoveryWindowDays;
    }

    public void setRecoveryWindowDays(int recoveryWindowDays) {
        this.recoveryWindowDays = recoveryWindowDays;
    }

    public int getTokenExpiryMinutes() {
        return tokenExpiryMinutes;
    }

    public void setTokenExpiryMinutes(int tokenExpiryMinutes) {
        this.tokenExpiryMinutes = tokenExpiryMinutes;
    }

    public int getResendCooldownSeconds() {
        return resendCooldownSeconds;
    }

    public void setResendCooldownSeconds(int resendCooldownSeconds) {
        this.resendCooldownSeconds = resendCooldownSeconds;
    }

    public int getMaxRequestsPerHour() {
        return maxRequestsPerHour;
    }

    public void setMaxRequestsPerHour(int maxRequestsPerHour) {
        this.maxRequestsPerHour = maxRequestsPerHour;
    }

    public int getPurgeBatchSize() {
        return purgeBatchSize;
    }

    public void setPurgeBatchSize(int purgeBatchSize) {
        this.purgeBatchSize = purgeBatchSize;
    }

    public int getPurgeLeaseDurationSeconds() {
        return purgeLeaseDurationSeconds;
    }

    public void setPurgeLeaseDurationSeconds(int purgeLeaseDurationSeconds) {
        this.purgeLeaseDurationSeconds = purgeLeaseDurationSeconds;
    }

    public int getPurgeMaxAttempts() {
        return purgeMaxAttempts;
    }

    public void setPurgeMaxAttempts(int purgeMaxAttempts) {
        this.purgeMaxAttempts = purgeMaxAttempts;
    }

    public long getPurgePollIntervalMs() {
        return purgePollIntervalMs;
    }

    public void setPurgePollIntervalMs(long purgePollIntervalMs) {
        this.purgePollIntervalMs = purgePollIntervalMs;
    }
}
