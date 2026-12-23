package com.objectstorage.quota;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * Synchronizes {@code platform_storage_config.max_platform_bytes} with the configured
 * {@code app.quota.platform-budget-bytes} environment property on application startup.
 */
@Component
class PlatformStorageBudgetRunner implements ApplicationRunner {

    private final QuotaService quotaService;

    PlatformStorageBudgetRunner(QuotaService quotaService) {
        this.quotaService = Objects.requireNonNull(quotaService);
    }

    @Override
    public void run(ApplicationArguments args) {
        quotaService.syncConfiguredPlatformBudget();
    }
}
