package com.objectstorage.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "app.security-monitoring")
public class SecurityMonitoringProperties {

    private boolean workerEnabled = true;
    private int failedLoginThreshold = 5;
    private int failedLoginWindowMinutes = 15;
    private int failedMfaThreshold = 3;
    private int failedMfaWindowMinutes = 15;
    private int passwordResetSpikeThreshold = 4;
    private int passwordResetWindowMinutes = 60;
    private int downloadSpikeThreshold = 50;
    private int downloadWindowMinutes = 15;
    private int sharingSpikeThreshold = 15;
    private int sharingWindowMinutes = 60;
    private int eventRetentionDays = 90;
    private int readNotificationRetentionDays = 60;
    private int outboxRetentionDays = 30;
    private int cleanupBatchSize = 500;
    private int outboxBatchSize = 20;

    public boolean isWorkerEnabled() { return workerEnabled; }
    public void setWorkerEnabled(boolean workerEnabled) { this.workerEnabled = workerEnabled; }
    public int getFailedLoginThreshold() { return failedLoginThreshold; }
    public void setFailedLoginThreshold(int v) { this.failedLoginThreshold = Math.max(1, v); }
    public int getFailedLoginWindowMinutes() { return failedLoginWindowMinutes; }
    public void setFailedLoginWindowMinutes(int v) { this.failedLoginWindowMinutes = Math.max(1, v); }
    public int getFailedMfaThreshold() { return failedMfaThreshold; }
    public void setFailedMfaThreshold(int v) { this.failedMfaThreshold = Math.max(1, v); }
    public int getFailedMfaWindowMinutes() { return failedMfaWindowMinutes; }
    public void setFailedMfaWindowMinutes(int v) { this.failedMfaWindowMinutes = Math.max(1, v); }
    public int getPasswordResetSpikeThreshold() { return passwordResetSpikeThreshold; }
    public void setPasswordResetSpikeThreshold(int v) { this.passwordResetSpikeThreshold = Math.max(1, v); }
    public int getPasswordResetWindowMinutes() { return passwordResetWindowMinutes; }
    public void setPasswordResetWindowMinutes(int v) { this.passwordResetWindowMinutes = Math.max(1, v); }
    public int getDownloadSpikeThreshold() { return downloadSpikeThreshold; }
    public void setDownloadSpikeThreshold(int v) { this.downloadSpikeThreshold = Math.max(1, v); }
    public int getDownloadWindowMinutes() { return downloadWindowMinutes; }
    public void setDownloadWindowMinutes(int v) { this.downloadWindowMinutes = Math.max(1, v); }
    public int getSharingSpikeThreshold() { return sharingSpikeThreshold; }
    public void setSharingSpikeThreshold(int v) { this.sharingSpikeThreshold = Math.max(1, v); }
    public int getSharingWindowMinutes() { return sharingWindowMinutes; }
    public void setSharingWindowMinutes(int v) { this.sharingWindowMinutes = Math.max(1, v); }
    public int getEventRetentionDays() { return eventRetentionDays; }
    public void setEventRetentionDays(int v) { this.eventRetentionDays = Math.max(1, v); }
    public int getReadNotificationRetentionDays() { return readNotificationRetentionDays; }
    public void setReadNotificationRetentionDays(int v) { this.readNotificationRetentionDays = Math.max(1, v); }
    public int getOutboxRetentionDays() { return outboxRetentionDays; }
    public void setOutboxRetentionDays(int v) { this.outboxRetentionDays = Math.max(1, v); }
    public int getCleanupBatchSize() { return cleanupBatchSize; }
    public void setCleanupBatchSize(int v) { this.cleanupBatchSize = Math.max(1, Math.min(5000, v)); }
    public int getOutboxBatchSize() { return outboxBatchSize; }
    public void setOutboxBatchSize(int v) { this.outboxBatchSize = Math.max(1, Math.min(200, v)); }
}
