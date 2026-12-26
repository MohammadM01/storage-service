package com.objectstorage.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "app.sessions")
public class SessionProperties {

    private int activityUpdateIntervalSeconds = 300;
    private int loginHistoryRetentionDays = 30;
    private int revokedSessionRetentionDays = 7;
    private int cleanupBatchSize = 500;
    private int signinNoticeDedupMinutes = 15;
    private int signinNoticeMaxPerHour = 5;
    private String trustedProxies = "";
    private boolean vercelProxyEnabled = false;
    private boolean notificationsEnabled = true;

    public int getActivityUpdateIntervalSeconds() {
        return activityUpdateIntervalSeconds;
    }

    public void setActivityUpdateIntervalSeconds(int activityUpdateIntervalSeconds) {
        if (activityUpdateIntervalSeconds < 0 || activityUpdateIntervalSeconds > 3600) {
            throw new IllegalArgumentException("activityUpdateIntervalSeconds must be between 0 and 3600");
        }
        this.activityUpdateIntervalSeconds = activityUpdateIntervalSeconds;
    }

    public int getLoginHistoryRetentionDays() {
        return loginHistoryRetentionDays;
    }

    public void setLoginHistoryRetentionDays(int loginHistoryRetentionDays) {
        if (loginHistoryRetentionDays < 1 || loginHistoryRetentionDays > 365) {
            throw new IllegalArgumentException("loginHistoryRetentionDays must be between 1 and 365");
        }
        this.loginHistoryRetentionDays = loginHistoryRetentionDays;
    }

    public int getRevokedSessionRetentionDays() {
        return revokedSessionRetentionDays;
    }

    public void setRevokedSessionRetentionDays(int revokedSessionRetentionDays) {
        if (revokedSessionRetentionDays < 1 || revokedSessionRetentionDays > 90) {
            throw new IllegalArgumentException("revokedSessionRetentionDays must be between 1 and 90");
        }
        this.revokedSessionRetentionDays = revokedSessionRetentionDays;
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

    public int getSigninNoticeDedupMinutes() {
        return signinNoticeDedupMinutes;
    }

    public void setSigninNoticeDedupMinutes(int signinNoticeDedupMinutes) {
        if (signinNoticeDedupMinutes < 1 || signinNoticeDedupMinutes > 1440) {
            throw new IllegalArgumentException("signinNoticeDedupMinutes must be between 1 and 1440");
        }
        this.signinNoticeDedupMinutes = signinNoticeDedupMinutes;
    }

    public int getSigninNoticeMaxPerHour() {
        return signinNoticeMaxPerHour;
    }

    public void setSigninNoticeMaxPerHour(int signinNoticeMaxPerHour) {
        if (signinNoticeMaxPerHour < 1 || signinNoticeMaxPerHour > 50) {
            throw new IllegalArgumentException("signinNoticeMaxPerHour must be between 1 and 50");
        }
        this.signinNoticeMaxPerHour = signinNoticeMaxPerHour;
    }

    public String getTrustedProxies() {
        return trustedProxies;
    }

    public void setTrustedProxies(String trustedProxies) {
        this.trustedProxies = trustedProxies != null ? trustedProxies.trim() : "";
    }

    public boolean isVercelProxyEnabled() {
        return vercelProxyEnabled;
    }

    public void setVercelProxyEnabled(boolean vercelProxyEnabled) {
        this.vercelProxyEnabled = vercelProxyEnabled;
    }

    public boolean isNotificationsEnabled() {
        return notificationsEnabled;
    }

    public void setNotificationsEnabled(boolean notificationsEnabled) {
        this.notificationsEnabled = notificationsEnabled;
    }
}
