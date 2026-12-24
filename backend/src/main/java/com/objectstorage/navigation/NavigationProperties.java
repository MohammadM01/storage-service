package com.objectstorage.navigation;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configurable bounds for Phase 15 personalised navigation metadata.
 */
@ConfigurationProperties(prefix = "app.navigation")
public record NavigationProperties(
        Integer maxPinnedFolders,
        Integer maxRecentItems,
        Integer recentRetentionDays,
        Integer cleanupBatchSize
) {
    public NavigationProperties {
        maxPinnedFolders = (maxPinnedFolders != null && maxPinnedFolders > 0 && maxPinnedFolders <= 50)
                ? maxPinnedFolders : 10;
        maxRecentItems = (maxRecentItems != null && maxRecentItems > 0 && maxRecentItems <= 5_000)
                ? maxRecentItems : 500;
        recentRetentionDays = (recentRetentionDays != null && recentRetentionDays > 0 && recentRetentionDays <= 3650)
                ? recentRetentionDays : 90;
        cleanupBatchSize = (cleanupBatchSize != null && cleanupBatchSize > 0 && cleanupBatchSize <= 5_000)
                ? cleanupBatchSize : 500;
    }
}
