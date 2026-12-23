package com.objectstorage.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "app.rate-limit")
public class RateLimitProperties {

    private String store = "postgres";
    private String hmacSecret = "";
    private boolean cleanupEnabled = true;
    private int cleanupBatchSize = 500;
    private long unavailableRetryAfterSeconds = 5L;

    public String getStore() {
        return store;
    }

    public void setStore(String store) {
        this.store = store != null && !store.isBlank() ? store.trim().toLowerCase() : "postgres";
    }

    public String getHmacSecret() {
        return hmacSecret;
    }

    public void setHmacSecret(String hmacSecret) {
        this.hmacSecret = hmacSecret != null ? hmacSecret.trim() : "";
    }

    public boolean isCleanupEnabled() {
        return cleanupEnabled;
    }

    public void setCleanupEnabled(boolean cleanupEnabled) {
        this.cleanupEnabled = cleanupEnabled;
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

    public long getUnavailableRetryAfterSeconds() {
        return unavailableRetryAfterSeconds;
    }

    public void setUnavailableRetryAfterSeconds(long unavailableRetryAfterSeconds) {
        if (unavailableRetryAfterSeconds < 1 || unavailableRetryAfterSeconds > 300) {
            throw new IllegalArgumentException("unavailableRetryAfterSeconds must be between 1 and 300");
        }
        this.unavailableRetryAfterSeconds = unavailableRetryAfterSeconds;
    }
}
